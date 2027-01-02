package com.velvet.core.data

import android.content.Context
import androidx.room.withTransaction
import com.velvet.core.model.*
import com.velvet.core.storage.data.*
import com.velvet.core.stremio.*
import java.security.MessageDigest
import java.util.Collections
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient

/**
 * Production [VelvetDataClient] backed by:
 * - One process-wide singleton per database ([create]) sharing a single [OkHttpClient] pool.
 * - Parallel read-only cache hits and JSON decoding on `Dispatchers.IO` off the write actor.
 * - One single-threaded state actor for credential/session/Room mutations and startup ownership checks.
 * - One serialized, account-stamped intent queue (`offline_mutations`) with a single flusher at a
 *   time ([queueMutex]), immutable session snapshots captured at creation and verified before every
 *   dispatch and local commit, and UI flows overlaying pending intents onto cached Room state.
 */
class DefaultVelvetDataClient private constructor(
    private val database: VelvetDataDatabase,
    private val credentialsStore: SecureCredentialsStore,
    private val addonClient: StremioAddonClient,
    private val accountClient: StremioAccountClient,
    rawTraktClient: TraktClient,
    private val mdbListClient: MdbListClient,
    private val remoteServerClient: RemoteStreamingServerClient,
    private val defaultTraktClientId: String = "",
    private val mdbListApiKey: String = "",
    private val clockMs: () -> Long = System::currentTimeMillis,
    internal val catalogCacheTtlMs: Long = DEFAULT_CATALOG_CACHE_TTL_MS,
    internal val metaCacheTtlMs: Long = DEFAULT_META_CACHE_TTL_MS,
    internal val ratingsCacheTtlMs: Long = DEFAULT_RATINGS_CACHE_TTL_MS,
    internal val progressSyncIntervalMs: Long = DEFAULT_PROGRESS_SYNC_INTERVAL_MS,
    private val tmdbClient: TmdbClient = TmdbClient(),
    private val ratingsMemoryCacheMax: Int = RATINGS_MEMORY_CACHE_MAX,
    private val tmdbCastCacheMax: Int = TMDB_CAST_CACHE_MAX,
) : VelvetDataClient {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val traktClient: TraktClient = rawTraktClient.withSessionGuard(::resolveLiveTraktToken)
    private data class ActorCommand(val execute: suspend () -> Unit, val cancelWith: (Throwable) -> Unit)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val actorJob = SupervisorJob()
    @OptIn(ExperimentalCoroutinesApi::class)
    private val actorScope = CoroutineScope(actorJob + Dispatchers.IO.limitedParallelism(1))
    private val backgroundScope = CoroutineScope(actorJob + Dispatchers.IO)
    private val commandChannel = Channel<ActorCommand>(Channel.UNLIMITED)
    private val metaUpdates = MutableSharedFlow<MetaUpdate>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private data class EstablishedPlay(
        val timeWatchedBaselineMs: Long,
        val overallTimeWatchedBaselineMs: Long,
        var completedInThisSession: Boolean,
        var explicitlyMarkedWatched: Boolean,
        var resetPendingCommit: Boolean,
    )

    private class PlaySessionSlot(
        val itemId: String,
        val videoId: String,
        val isNewPlay: Boolean,
        var elapsedMs: Long = 0L,
        var lastPositionMs: Long? = null,
        var hasUncommittedSeek: Boolean = false,
        var established: EstablishedPlay? = null,
        var closed: Boolean = false,
        var episodeOrderFetched: Boolean = false,
        var lastEpisodeOrderFailureMs: Long? = null,
        var lastPushAttemptMs: Long? = null,
        var lastAttemptFailed: Boolean = false,
    )

    @Volatile private var stremioStartupValidated: Boolean = false
    @Volatile private var traktStartupValidated: Boolean = false
    @Volatile private var stremioSessionGen: Long = 0L
    private val stremioDataEpoch = MutableStateFlow(0L) // even = coherent, odd = Stremio transition in progress
    @Volatile private var traktSessionGen: Long = 0L
    private var watchlistMutationEpoch: Long = 0L
    private val recentWatchlistIntents = mutableMapOf<WatchlistKey, WatchlistIntent>()
    private val playSessions = mutableMapOf<Long, PlaySessionSlot>()
    private var stremioOwnerInMemory: String? = null
    private var stremioOwnerKnown: Boolean = false
    private var nextPlaySessionId: Long = 0L

    private val queueMutex = Mutex()
    private val libraryLocks = ConcurrentHashMap<String, Mutex>()
    private val rowWaiters = mutableMapOf<Long, RowWaiter>()
    private val activeWatchlistWaiterPins = mutableMapOf<Pair<String, String>, MutableSet<WaiterPin>>()
    private val watchlistQueueTypes = OfflineMutationTypes.TRAKT_WATCHLIST_TYPES + OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE
    // Actor-owned, keyed by account scope and canonical watchlist storage key across reconnects.
    private val inFlightDisconnectedWatchlistToggles = mutableMapOf<Pair<String, String>, Int>()
    private data class WatchlistKeyOutcome(val rowId: Long, val result: TraktMutationSendResult)
    private val lastWatchlistOutcomes = LinkedHashMap<Pair<String, String>, WatchlistKeyOutcome>()
    private var inFlightTraktRefresh: Pair<TraktSessionKey, CompletableDeferred<TraktRefreshOutcome>>? = null
    private val accountRevision = MutableStateFlow(0L)
    private val traktRatingsMemoryCache = boundedLruMap<String, Pair<Long, TraktRating>>(ratingsMemoryCacheMax)
    private val mdbListRatingsMemoryCache = boundedLruMap<String, Pair<Long, MdbListRatings>>(ratingsMemoryCacheMax)
    private val tmdbCastMemoryCache = boundedLruMap<String, List<TmdbCastMember>>(tmdbCastCacheMax)
    private val pendingLateMetaCounts = mutableMapOf<Pair<StremioSessionKey?, String>, Int>()
    private val failedLateMetaPersist = mutableSetOf<Pair<StremioSessionKey?, String>>()
    private val metaWriteSeqCounter = java.util.concurrent.atomic.AtomicLong(0L)
    private val lastMetaWriteSeq = ConcurrentHashMap<String, Long>()
    private val lastCatalogWriteStamp = mutableMapOf<String, Pair<Long, Long>>()

    internal suspend fun pendingLateMetaCountForTesting(cacheKey: String): Int = runActor {
        val current = readStremioSessionInActor()
        pendingLateMetaCounts[current.key to cacheKey] ?: 0
    }

    private fun hasCountryMetadataSchema(metaJson: String): Boolean =
        runCatching {
            (json.parseToJsonElement(metaJson) as? kotlinx.serialization.json.JsonObject)?.containsKey("countryMetadataPresent") == true
        }.getOrDefault(false)

    private fun decodeMatchingMeta(metaJson: String, expectedType: String, expectedId: String): MetaItem? =
        runCatching { json.decodeFromString(MetaItem.serializer(), metaJson) }
            .getOrNull()
            ?.takeIf {
                it.id == expectedId &&
                    WatchlistKey.normalizeType(it.type) == WatchlistKey.normalizeType(expectedType)
            }

    private suspend fun findMatchingMetaRows(type: String, id: String): List<Pair<MetaCacheEntity, MetaItem>> {
        val normType = WatchlistKey.normalizeType(type)
        val keys = buildList {
            add("$type|$id")
            if (normType != type) add("$normType|$id")
            if (normType == "series" && type != "show") add("show|$id")
        }.distinct()
        return keys.mapNotNull { key ->
            database.metaCacheDao().get(key)
                ?.let { row -> decodeMatchingMeta(row.metaJson, type, id)?.let { row to it } }
        }
    }

    private suspend fun mergeFreshestCachedRatings(
        type: String,
        id: String,
        now: Long,
        meta: MetaItem,
        metaRowFetchedAtMs: Long?,
    ): MetaItem {
        val cleanId = id.trim()
        val normType = WatchlistKey.normalizeType(type)
        val memKey = "$normType|$cleanId"
        val rows = findMatchingMetaRows(type, cleanId)

        val bestTrakt = buildList {
            traktRatingsMemoryCache[memKey]?.takeIf { (now - it.first) <= ratingsCacheTtlMs }?.let { (at, r) ->
                add(at to (r.rating to r.votes))
            }
            for ((row, parsed) in rows) {
                val at = parsed.traktRatingFetchedAtMs ?: row.fetchedAtMs
                val rating = parsed.traktRating
                if (rating != null && (now - at) <= ratingsCacheTtlMs) {
                    add(at to (rating to parsed.traktVotes))
                }
            }
        }.maxByOrNull { it.first }

        val bestMdb = buildList {
            mdbListRatingsMemoryCache[memKey]?.takeIf { (now - it.first) <= ratingsCacheTtlMs }?.let { (at, m) ->
                add(at to m)
            }
            for ((row, parsed) in rows) {
                val at = parsed.mdbListFetchedAtMs ?: row.fetchedAtMs
                val mdb = parsed.mdbListRatings
                if (mdb != null && (now - at) <= ratingsCacheTtlMs) {
                    add(at to mdb)
                }
            }
        }.maxByOrNull { it.first }

        var out = meta
        val curTraktAt = out.traktRatingFetchedAtMs ?: metaRowFetchedAtMs
        val curTraktFresh = out.traktRating != null && curTraktAt != null && (now - curTraktAt) <= ratingsCacheTtlMs
        if (bestTrakt != null && (!curTraktFresh || bestTrakt.first > curTraktAt!!)) {
            out = out.copy(
                traktRating = bestTrakt.second.first,
                traktVotes = bestTrakt.second.second,
                traktRatingFetchedAtMs = bestTrakt.first,
            )
        } else if (!curTraktFresh && out.traktRating != null) {
            out = out.copy(traktRating = null, traktVotes = null, traktRatingFetchedAtMs = null)
        }
        val curMdbAt = out.mdbListFetchedAtMs ?: metaRowFetchedAtMs
        val curMdbFresh = out.mdbListRatings != null && curMdbAt != null && (now - curMdbAt) <= ratingsCacheTtlMs
        if (bestMdb != null && (!curMdbFresh || bestMdb.first > curMdbAt!!)) {
            out = out.copy(
                mdbListRatings = bestMdb.second,
                mdbListFetchedAtMs = bestMdb.first,
            )
        } else if (!curMdbFresh && out.mdbListRatings != null) {
            out = out.copy(mdbListRatings = null, mdbListFetchedAtMs = null)
        }
        return out
    }

    val titleTrackMemoryStore: TitleTrackMemoryStore by lazy { TitleTrackMemoryStore(database.titleTrackMemoryDao(), clockMs) }
    val subtitleOffsetStore: SubtitleOffsetStore by lazy { SubtitleOffsetStore(database.subtitleOffsetDao(), clockMs) }
    val kitsuMalCacheStore: KitsuMalCacheStore by lazy { KitsuMalCacheStore(database.kitsuMalCacheDao()) }

    init {
        actorScope.launch { for (cmd in commandChannel) cmd.execute() }
    }

    internal fun closeActor() {
        val cause = CancellationException("VelvetDataClient closed")
        commandChannel.close(cause)
        actorJob.cancel(cause)
        while (true) { (commandChannel.tryReceive().getOrNull() ?: break).cancelWith(cause) }
    }

    private suspend fun <T> runActor(block: suspend () -> T): T {
        val deferred = CompletableDeferred<T>()
        val cmd = ActorCommand(
            execute = {
                try { ensureStartupValidatedInActor(); deferred.complete(block()) } catch (t: Throwable) { deferred.completeExceptionally(t) }
            },
            cancelWith = { deferred.completeExceptionally(it) },
        )
        try { commandChannel.send(cmd) } catch (t: Throwable) { deferred.completeExceptionally(t); throw t }
        return deferred.await()
    }

    private suspend fun <T> runActorNonCancellable(block: suspend () -> T): T = withContext(NonCancellable) { runActor(block) }
    private fun libraryMutex(itemId: String): Mutex = libraryLocks.computeIfAbsent(itemId) { Mutex() }

    override val catalogs: CatalogRepository = DefaultCatalogRepository()
    override val meta: MetaRepository = DefaultMetaRepository()
    override val streams: StreamRepository = DefaultStreamRepository()
    override val library: LibraryRepository = DefaultLibraryRepository()
    override val watchlist: WatchlistRepository = DefaultWatchlistRepository()
    override val search: SearchRepository = DefaultSearchRepository()
    override val subtitles: SubtitleRepository = DefaultSubtitleRepository()
    override val scrobble: TraktScrobbleRepository = DefaultTraktScrobbleRepository()
    override val account: AccountRepository = DefaultAccountRepository()

    // --- Immutable Session Snapshot & Queue Types ---

    private data class StremioSessionKey(val userId: String?, val generation: Long) {
        val accountScope: String? get() = userId?.takeIf { it.isNotBlank() }?.let { "stremio:$it" }
    }

    private sealed interface StremioSessionState {
        val key: StremioSessionKey?
        val isUnreadable: Boolean get() = this is Unreadable
        data class SignedIn(override val key: StremioSessionKey, val authKey: String, val user: StremioUser) : StremioSessionState {
            val userId: String get() = user.id
        }
        data class SignedOut(override val key: StremioSessionKey) : StremioSessionState
        data object Unreadable : StremioSessionState { override val key: StremioSessionKey? = null }
    }

    private data class TraktSessionKey(val accountSlug: String?, val generation: Long) {
        val accountScope: String? get() = accountSlug?.takeIf { it.isNotBlank() }?.let { "trakt:$it" }
    }

    private sealed interface TraktSessionState {
        val key: TraktSessionKey?
        val isUnreadable: Boolean get() = this is Unreadable
        data class Connected(
            override val key: TraktSessionKey,
            val credentials: TraktClientCredentials,
            val token: TraktToken,
            val accountSlug: String,
            val justRefreshed: Boolean = false,
        ) : TraktSessionState {
            val accountScope: String get() = "trakt:$accountSlug"
        }
        data class Disconnected(override val key: TraktSessionKey, val credentials: TraktClientCredentials?) : TraktSessionState
        data object Unreadable : TraktSessionState { override val key: TraktSessionKey? = null }
    }

    private data class SessionSnapshot(
        val stremio: StremioSessionState,
        val stremioGen: Long,
        val stremioOwner: String?,
        val stremioOwnerKnown: Boolean,
        val trakt: TraktSessionState,
        val traktGen: Long,
    ) {
        fun stremioChanged(live: SessionSnapshot): Boolean =
            live.stremioGen != stremioGen || (!live.stremio.isUnreadable &&
                ((stremio.key != null && live.stremio.key != stremio.key) || (stremioOwnerKnown && live.stremioOwnerKnown && live.stremioOwner != stremioOwner)))

        fun traktChanged(live: SessionSnapshot): Boolean =
            live.traktGen != traktGen || (!live.trakt.isUnreadable && trakt.key != null && live.trakt.key != trakt.key)
    }

    @Serializable
    private data class DurableScrobbleAttempt(
        val playId: String,
        val request: TraktScrobbleRequest,
        val originalAttemptEpochMs: Long,
        val attemptTimestampsEpochMs: List<Long> = emptyList(),
        val unresolvedConflict: Boolean = false,
        val conflictWatchedAtEpochMs: Long? = null,
        val conflictExpiresAtEpochMs: Long? = null,
        val conflictParked: Boolean = false,
        val firstSendDeviceMs: Long? = null,
        val firstResponseServerDateMs: Long? = null,
        val firstResponseRecorded: Boolean = false,
        val stremioUserId: String? = null,
        val stremioOwnerKnown: Boolean = true,
    ) {
        fun historyLowerBoundMs(): Long? = (firstResponseServerDateMs ?: firstSendDeviceMs)?.let { Math.floorDiv(it, 1000L) * 1000L }
        fun serverClockOffsetMs(): Long {
            val date = firstResponseServerDateMs ?: return 0L
            val send = firstSendDeviceMs ?: return 0L
            return Math.floorDiv(date, 1000L) * 1000L - send
        }
        fun allAttemptTimestamps(): List<Long> = (attemptTimestampsEpochMs + listOf(originalAttemptEpochMs, request.occurredAtEpochMs)).distinct().sorted()
    }

    @Serializable
    private data class DeferredWatchlistToggle(
        val item: MetaPreview,
        val add: Boolean,
        val explicitIds: TraktMediaIds? = null,
        val stremioUserId: String? = null,
        val stremioOwnerKnown: Boolean = false,
        val createdAtEpochMs: Long,
    )

    private class RowWaiter(val deferred: CompletableDeferred<TraktMutationSendResult> = CompletableDeferred()) {
        val pins = mutableSetOf<WaiterPin>()
    }

    private class WaiterPin(val rowId: Long, val waiter: RowWaiter, val scopeKey: Pair<String, String>?)

    private sealed interface TraktRefreshOutcome {
        data class Succeeded(val session: TraktSessionState.Connected) : TraktRefreshOutcome
        data object Cancelled : TraktRefreshOutcome
        data object Failed : TraktRefreshOutcome
    }

    private sealed interface TraktRefreshPlan {
        data class Ready(val session: TraktSessionState.Connected) : TraktRefreshPlan
        data object Unavailable : TraktRefreshPlan
        data class WaitOn(val deferred: CompletableDeferred<TraktRefreshOutcome>) : TraktRefreshPlan
        data class PerformRefresh(val session: TraktSessionState.Connected, val deferred: CompletableDeferred<TraktRefreshOutcome>) : TraktRefreshPlan
    }

    internal sealed interface TraktMutationSendResult {
        data object SUCCEEDED : TraktMutationSendResult
        data object QUEUED_OFFLINE : TraktMutationSendResult
        data object UNMATCHED : TraktMutationSendResult
        data object SESSION_CHANGED : TraktMutationSendResult
        data object ALREADY_HANDLED : TraktMutationSendResult
        data object DROPPED_OTHER_ACCOUNT : TraktMutationSendResult
        data class Rejected(val reason: String) : TraktMutationSendResult
    }

    private enum class DispatchCheck { READY, TRAKT_CHANGED, UNREADABLE, DROPPED_OTHER_ACCOUNT }
    private enum class EpisodeOrderNeed { NONE, FETCH, REFRESH }

    private data class WatchlistIntent(val epoch: Long, val add: Boolean, val ids: TraktMediaIds)
    private data class MirrorMetadata(val isMirror: Boolean, val traktAccountScope: String?, val matchedIdsJson: String?)

    private data class OnlineLibraryTransformOutcome(
        val updatedItem: StremioLibraryItem,
        val mirror: MirrorMetadata,
        val onCommitInActor: (suspend () -> Unit)? = null,
        val successResult: LibraryWriteResult = LibraryWriteResult.Saved,
    )

    private sealed interface OnlineLibraryTransformResult {
        data class Write(val outcome: OnlineLibraryTransformOutcome) : OnlineLibraryTransformResult
        data class LocalOnlyCommit(val commitInActor: suspend () -> Unit) : OnlineLibraryTransformResult
        data object NoOp : OnlineLibraryTransformResult
        data class Abort(val result: LibraryWriteResult) : OnlineLibraryTransformResult
    }

    // --- Startup validation & session reads ---

    private suspend inline fun <T> withStremioTransitionInActor(block: suspend () -> T): T {
        stremioDataEpoch.value += 1L
        return try {
            block()
        } finally {
            stremioDataEpoch.value += 1L
        }
    }

    private suspend fun ensureStartupValidatedInActor() {
        if (!stremioStartupValidated) {
            val keyRes = credentialsStore.readStremioAuthKeyResult()
            val userRes = credentialsStore.readStremioUserResult()
            if (keyRes !is SecretReadResult.Unreadable && userRes !is SecretReadResult.Unreadable) {
                withStremioTransitionInActor {
                    val stremioKey = (keyRes as? SecretReadResult.Present)?.value
                    val stremioUser = (userRes as? SecretReadResult.Present)?.value
                    val roomOwner = database.syncMetadataDao().get(KEY_STREMIO_DATA_OWNER)?.value
                    if ((stremioKey == null) != (stremioUser == null)) {
                        stampUnknownOwnerIntentsInActor(roomOwner ?: "")
                        credentialsStore.clearStremioSession(); clearStremioLocalDataInActor(); stremioSessionGen++
                    } else if (stremioUser != null) {
                        if (roomOwner != null && roomOwner != stremioUser.id) {
                            stampUnknownOwnerIntentsInActor(roomOwner); clearStremioLocalDataInActor(); stremioSessionGen++
                        }
                        database.syncMetadataDao().upsert(SyncMetadataEntity(KEY_STREMIO_DATA_OWNER, stremioUser.id, clockMs()))
                    } else if (roomOwner != null) {
                        stampUnknownOwnerIntentsInActor(roomOwner); clearStremioLocalDataInActor(); stremioSessionGen++
                    }
                    stremioStartupValidated = true
                }
            }
        }
        if (!traktStartupValidated) {
            val credsRes = credentialsStore.readTraktCredentialsResult()
            val tokenRes = credentialsStore.readTraktTokenResult()
            val accountRes = credentialsStore.readTraktAccountIdResult()
            if (credsRes !is SecretReadResult.Unreadable && tokenRes !is SecretReadResult.Unreadable && accountRes !is SecretReadResult.Unreadable) {
                val traktToken = (tokenRes as? SecretReadResult.Present)?.value
                val traktAccountId = (accountRes as? SecretReadResult.Present)?.value
                val roomOwner = database.syncMetadataDao().get(KEY_TRAKT_DATA_OWNER)?.value
                val tokenWithoutOwner = traktToken != null && traktAccountId == null
                val unverifiedReconnectOwner = traktToken == null && traktAccountId != null && roomOwner != traktAccountId
                if (tokenWithoutOwner || unverifiedReconnectOwner) {
                    credentialsStore.clearTraktToken(); clearTraktLocalDataInActor()
                } else if (traktAccountId != null) {
                    if (roomOwner != null && roomOwner != traktAccountId) clearTraktLocalDataInActor()
                    val activeScope = "trakt:$traktAccountId"
                    database.offlineMutationDao().getAllPending()
                        .filter { it.mutationType in OfflineMutationTypes.TRAKT_TYPES && it.accountScope != activeScope }
                        .forEach { database.offlineMutationDao().deleteById(it.id) }
                    database.syncMetadataDao().upsert(SyncMetadataEntity(KEY_TRAKT_DATA_OWNER, traktAccountId, clockMs()))
                } else if (roomOwner != null) {
                    clearTraktLocalDataInActor()
                }
                traktStartupValidated = true
            }
        }
    }

    private suspend fun stampUnknownOwnerIntentsInActor(previousOwner: String?, invalidateDeferredWatchlist: Boolean = false) {
        for (row in database.offlineMutationDao().getAllPending()) {
            val updatedJson = when (row.mutationType) {
                OfflineMutationTypes.TRAKT_SCROBBLE -> decodeDurableScrobbleAttempt(row.payloadJson)
                    ?.takeIf { !it.stremioOwnerKnown }
                    ?.let { json.encodeToString(DurableScrobbleAttempt.serializer(), it.copy(stremioUserId = previousOwner, stremioOwnerKnown = true)) }
                OfflineMutationTypes.TRAKT_WATCHLIST_ADD, OfflineMutationTypes.TRAKT_WATCHLIST_REMOVE -> row.decodeWatchlistMutation()
                    ?.takeIf { !it.stremioOwnerKnown }
                    ?.let { json.encodeToString(TraktWatchlistMutation.serializer(), it.copy(stremioUserId = previousOwner, stremioOwnerKnown = true)) }
                OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE -> row.decodeDeferredWatchlistToggle()?.let { d ->
                    when {
                        invalidateDeferredWatchlist -> d.copy(stremioUserId = "", stremioOwnerKnown = true)
                        !d.stremioOwnerKnown -> d.copy(stremioUserId = previousOwner, stremioOwnerKnown = true)
                        else -> null
                    }?.let { json.encodeToString(DeferredWatchlistToggle.serializer(), it) }
                }
                else -> null
            } ?: continue
            database.offlineMutationDao().updatePayloadAndAttempt(row.id, updatedJson, row.attemptCount)
        }
    }

    private fun readStremioSessionFromStore(gen: Long): StremioSessionState {
        val authKeyRes = credentialsStore.readStremioAuthKeyResult()
        val userRes = credentialsStore.readStremioUserResult()
        if (authKeyRes is SecretReadResult.Unreadable || userRes is SecretReadResult.Unreadable) return StremioSessionState.Unreadable
        val authKey = (authKeyRes as? SecretReadResult.Present)?.value
        val user = (userRes as? SecretReadResult.Present)?.value
        return if (!authKey.isNullOrBlank() && user != null && user.id.isNotBlank()) {
            StremioSessionState.SignedIn(StremioSessionKey(user.id, gen), authKey, user)
        } else {
            StremioSessionState.SignedOut(StremioSessionKey(null, gen))
        }
    }

    private fun readStremioSessionInActor(): StremioSessionState {
        if (!stremioStartupValidated) return StremioSessionState.Unreadable
        val state = readStremioSessionFromStore(stremioSessionGen)
        if (!state.isUnreadable) {
            stremioOwnerInMemory = (state as? StremioSessionState.SignedIn)?.userId
            stremioOwnerKnown = true
        }
        return state
    }

    private data class CoherentStremioRead<T>(val session: StremioSessionState, val epoch: Long, val value: T, val sessionChanged: Boolean = false)

    /**
     * Lock-free coherent read of Stremio session + Room data off the write actor via an even/odd
     * transition epoch (seqlock). If the Stremio session generation changes mid-read, returns
     * [CoherentStremioRead.sessionChanged] = true so in-flight calls never dispatch to the next
     * viewer's addons; if only the same session's data changed, falls back to the actor.
     */
    private suspend fun <T> readStremioCoherentParallel(empty: T, read: suspend (StremioSessionState) -> T): CoherentStremioRead<T> {
        if (stremioStartupValidated) {
            val e1 = stremioDataEpoch.value
            if ((e1 and 1L) == 0L) {
                val gen = stremioSessionGen
                val state = readStremioSessionFromStore(gen)
                if (state.isUnreadable) return CoherentStremioRead(state, e1, empty)
                val value = read(state)
                val e2 = stremioDataEpoch.value
                if (e2 == e1 && stremioSessionGen == gen) {
                    val verify = readStremioSessionFromStore(gen)
                    if (!verify.isUnreadable && verify.key == state.key) return CoherentStremioRead(state, e1, value)
                }
                if (stremioSessionGen != gen) return CoherentStremioRead(state, e2, empty, sessionChanged = true)
            }
        }
        return runActor { val s = readStremioSessionInActor(); CoherentStremioRead(s, stremioDataEpoch.value, if (s.isUnreadable) empty else read(s)) }
    }

    private fun readTraktSessionInActor(): TraktSessionState {
        if (!traktStartupValidated) return TraktSessionState.Unreadable
        val credsRes = credentialsStore.readTraktCredentialsResult()
        val tokenRes = credentialsStore.readTraktTokenResult()
        val slugRes = credentialsStore.readTraktAccountIdResult()
        if (credsRes is SecretReadResult.Unreadable || tokenRes is SecretReadResult.Unreadable || slugRes is SecretReadResult.Unreadable) {
            return TraktSessionState.Unreadable
        }
        val creds = (credsRes as? SecretReadResult.Present)?.value
        val token = (tokenRes as? SecretReadResult.Present)?.value
        val slug = (slugRes as? SecretReadResult.Present)?.value?.takeIf { it.isNotBlank() }
        return if (creds != null && token != null && slug != null) {
            TraktSessionState.Connected(TraktSessionKey(slug, traktSessionGen), creds, token, slug)
        } else {
            TraktSessionState.Disconnected(TraktSessionKey(slug.takeIf { token == null }, traktSessionGen), creds)
        }
    }

    private fun captureSessionInActor(): SessionSnapshot = SessionSnapshot(
        stremio = readStremioSessionInActor(), stremioGen = stremioSessionGen,
        stremioOwner = stremioOwnerInMemory, stremioOwnerKnown = stremioOwnerKnown,
        trakt = readTraktSessionInActor(), traktGen = traktSessionGen,
    )

    private fun verifyTraktDispatchInActor(expectedTraktKey: TraktSessionKey, expectedStremioOwner: String?): DispatchCheck {
        val liveTrakt = readTraktSessionInActor()
        if (liveTrakt is TraktSessionState.Unreadable) return DispatchCheck.UNREADABLE
        if (liveTrakt !is TraktSessionState.Connected || liveTrakt.key != expectedTraktKey) return DispatchCheck.TRAKT_CHANGED
        readStremioSessionInActor()
        if (!stremioOwnerKnown) return DispatchCheck.UNREADABLE
        return if (stremioOwnerInMemory != expectedStremioOwner) DispatchCheck.DROPPED_OTHER_ACCOUNT else DispatchCheck.READY
    }

    private fun notifyAccountChangedInActor() { accountRevision.value += 1L }

    private suspend fun getInstalledAddonsDirect(): List<AddonDescriptor> =
        database.installedAddonDao().getAll().mapNotNull { runCatching { json.decodeFromString(AddonDescriptor.serializer(), it.descriptorJson) }.getOrNull() }

    private suspend fun getOrderedVideoIdsFromCache(type: String, id: String): List<String> =
        database.metaCacheDao().get("$type|$id")?.let { row ->
            decodeMatchingMeta(row.metaJson, type, id)?.let { runCatching { episodeWatchedOrder(it.videos) }.getOrNull() }
        }.orEmpty()

    private suspend fun clearStremioLocalDataInActor() {
        database.withTransaction {
            database.installedAddonDao().deleteAll(); database.catalogCacheDao().deleteAll()
            database.metaCacheDao().deleteAll(); database.libraryItemDao().deleteAll()
            database.syncMetadataDao().deleteByKey(KEY_LAST_SYNC_MS)
            database.syncMetadataDao().deleteByKey(KEY_STREMIO_DATA_OWNER)
        }
        playSessions.clear(); traktRatingsMemoryCache.clear(); mdbListRatingsMemoryCache.clear()
    }

    private suspend fun clearTraktLocalDataInActor() {
        database.withTransaction {
            database.watchlistDao().deleteAll(); database.personalListDao().deleteAllItems(); database.personalListDao().deleteAllLists()
            database.offlineMutationDao().deleteByMutationTypes(OfflineMutationTypes.TRAKT_TYPES)
            database.completedScrobbleDao().deleteAll(); database.consumedTraktHistoryDao().deleteAll()
            database.syncMetadataDao().deleteByKey(KEY_TRAKT_ACTIVITIES); database.syncMetadataDao().deleteByKey(KEY_TRAKT_DATA_OWNER)
            database.libraryItemDao().getVelvetAddedMirrorIds().forEach { database.libraryItemDao().setVelvetAddedMirror(it, false, null, null) }
        }
        watchlistMutationEpoch++; recentWatchlistIntents.clear(); lastWatchlistOutcomes.clear(); inFlightTraktRefresh = null
        rowWaiters.values.forEach { if (!it.deferred.isCompleted) it.deferred.complete(TraktMutationSendResult.SESSION_CHANGED) }
        rowWaiters.clear(); activeWatchlistWaiterPins.clear()
    }

    // --- Entity / domain codecs ---

    private fun LibraryItemEntity.toDomain(): StremioLibraryItem? = runCatching { json.decodeFromString(StremioLibraryItem.serializer(), itemJson) }.getOrNull()
    private fun StremioLibraryItem.toEntity(isMirror: Boolean, scope: String?, matchedIds: String?): LibraryItemEntity =
        LibraryItemEntity(id, type, name, poster, removed, temp, mtimeEpochMs, state.lastWatchedEpochMs, state.timeOffsetMs, state.durationMs, state.timesWatched, isMirror, json.encodeToString(StremioLibraryItem.serializer(), this), scope, matchedIds)
    private fun WatchlistItem.toEntity(): WatchlistItemEntity =
        WatchlistItemEntity(key.storageKey, key.type, title, year, poster, listedAtEpochMs, source.name, json.encodeToString(WatchlistItem.serializer(), this))
    private fun WatchlistItemEntity.toDomain(): WatchlistItem? = runCatching { json.decodeFromString(WatchlistItem.serializer(), itemJson) }.getOrNull()
    private fun OfflineMutationEntity.decodeWatchlistMutation(): TraktWatchlistMutation? =
        runCatching { json.decodeFromString(TraktWatchlistMutation.serializer(), payloadJson) }.getOrNull()
    private fun OfflineMutationEntity.decodeDeferredWatchlistToggle(): DeferredWatchlistToggle? =
        runCatching { json.decodeFromString(DeferredWatchlistToggle.serializer(), payloadJson) }.getOrNull()
    private fun decodeDurableScrobbleAttempt(payloadJson: String): DurableScrobbleAttempt? =
        runCatching { json.decodeFromString(DurableScrobbleAttempt.serializer(), payloadJson) }.getOrNull()
    private fun inheritedMirror(existing: LibraryItemEntity?, writtenType: String): MirrorMetadata =
        if (existing != null && WatchlistKey.normalizeType(existing.type) == WatchlistKey.normalizeType(writtenType)) {
            MirrorMetadata(existing.velvetAddedMirror, existing.mirrorTraktAccountScope, existing.mirrorMatchedIdsJson)
        } else {
            MirrorMetadata(false, null, null)
        }
    private fun isSeries(item: MetaPreview): Boolean = WatchlistKey.normalizeType(item.type) == "series"
    private fun isTypeConflict(expectedType: String?, row: StremioLibraryItem?): Boolean =
        expectedType != null && row != null && WatchlistKey.normalizeType(row.type) != WatchlistKey.normalizeType(expectedType)

    // --- Online-only Stremio library write executor (shared by LibraryRepository & WatchlistRepository) ---

    private suspend fun executeOnlineStremioLibraryWrite(
        itemId: String,
        expectedSessionKey: StremioSessionKey? = null,
        expectedSessionGeneration: Long? = null,
        expectedType: String? = null,
        beforeRemoteCheckInActor: (suspend (StremioSessionState, LibraryItemEntity?) -> LibraryWriteResult?)? = null,
        beforeTransformOutsideActor: (suspend (StremioSessionState, StremioLibraryItem?) -> Unit)? = null,
        transform: suspend (StremioSessionState, LibraryItemEntity?, StremioLibraryItem?, Long) -> OnlineLibraryTransformResult,
    ): LibraryWriteResult {
        val origin = runActor { captureSessionInActor() }
        if (expectedSessionGeneration != null && origin.stremioGen != expectedSessionGeneration) return LibraryWriteResult.SessionChanged
        if (origin.stremio.isUnreadable) return LibraryWriteResult.NotSaved("credentials_unreadable")
        if (expectedSessionKey != null && origin.stremio.key != expectedSessionKey) return LibraryWriteResult.SessionChanged
        val pinnedKey = expectedSessionKey ?: origin.stremio.key!!
        return libraryMutex(itemId).withLock {
            executeOnlineStremioLibraryWriteLocked(
                itemId, pinnedKey, expectedSessionGeneration, expectedType,
                beforeRemoteCheckInActor, beforeTransformOutsideActor, transform,
            )
        }
    }

    /** Executes Stremio GET -> transform -> PUT -> atomic Room commit while caller holds [libraryMutex]. */
    private suspend fun executeOnlineStremioLibraryWriteLocked(
        itemId: String,
        pinnedKey: StremioSessionKey,
        expectedSessionGeneration: Long? = null,
        expectedType: String? = null,
        beforeRemoteCheckInActor: (suspend (StremioSessionState, LibraryItemEntity?) -> LibraryWriteResult?)? = null,
        beforeTransformOutsideActor: (suspend (StremioSessionState, StremioLibraryItem?) -> Unit)? = null,
        transform: suspend (StremioSessionState, LibraryItemEntity?, StremioLibraryItem?, Long) -> OnlineLibraryTransformResult,
    ): LibraryWriteResult {
        val activeSession = runActor {
            if (expectedSessionGeneration != null && stremioSessionGen != expectedSessionGeneration) return@runActor null to LibraryWriteResult.SessionChanged
            val live = readStremioSessionInActor()
            when {
                live.isUnreadable -> null to LibraryWriteResult.NotSaved("credentials_unreadable")
                live.key != pinnedKey -> null to LibraryWriteResult.SessionChanged
                else -> live to null
            }
        }
        activeSession.second?.let { return it }
        val session = activeSession.first!!
        val activeKey = session.key!!

        if (beforeRemoteCheckInActor != null) {
            val early = runActor {
                val live = readStremioSessionInActor()
                when {
                    live.isUnreadable -> LibraryWriteResult.NotSaved("credentials_unreadable")
                    live.key != activeKey -> LibraryWriteResult.SessionChanged
                    else -> beforeRemoteCheckInActor(live, database.libraryItemDao().getById(itemId))
                }
            }
            if (early != null) return early
        }

        val fetchedRemote: StremioLibraryItem? = if (session is StremioSessionState.SignedIn) {
            try {
                accountClient.getLibraryItems(session.authKey, ids = listOf(itemId), all = false).firstOrNull { it.id == itemId }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return LibraryWriteResult.Offline
            }
        } else {
            null
        }

        val baseForPrep = if (session is StremioSessionState.SignedIn) fetchedRemote else database.libraryItemDao().getById(itemId)?.toDomain()
        if (isTypeConflict(expectedType, baseForPrep)) return LibraryWriteResult.NotSaved(TYPE_CONFLICT)
        beforeTransformOutsideActor?.invoke(session, baseForPrep)

        val planned = runActor {
            val current = readStremioSessionInActor()
            if (current.isUnreadable) return@runActor OnlineLibraryTransformResult.Abort(LibraryWriteResult.NotSaved("credentials_unreadable"))
            if (current.key != activeKey) return@runActor OnlineLibraryTransformResult.Abort(LibraryWriteResult.SessionChanged)
            val liveExisting = database.libraryItemDao().getById(itemId)
            val baseItem = if (current is StremioSessionState.SignedIn) fetchedRemote else liveExisting?.toDomain()
            if (isTypeConflict(expectedType, baseItem)) return@runActor OnlineLibraryTransformResult.Abort(LibraryWriteResult.NotSaved(TYPE_CONFLICT))
            transform(current, liveExisting, baseItem, clockMs())
        }
        val outcome = when (planned) {
            is OnlineLibraryTransformResult.Abort -> return planned.result
            OnlineLibraryTransformResult.NoOp -> return LibraryWriteResult.Saved
            is OnlineLibraryTransformResult.LocalOnlyCommit -> return runActorNonCancellable {
                val current = readStremioSessionInActor()
                when {
                    current.isUnreadable -> LibraryWriteResult.NotSaved("credentials_unreadable")
                    current.key != activeKey -> LibraryWriteResult.SessionChanged
                    else -> { database.withTransaction { planned.commitInActor() }; LibraryWriteResult.Saved }
                }
            }
            is OnlineLibraryTransformResult.Write -> planned.outcome
        }

        if (session is StremioSessionState.SignedIn) {
            val ack = try {
                accountClient.putLibraryItems(session.authKey, listOf(outcome.updatedItem))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return LibraryWriteResult.Offline
            }
            if (!ack) return LibraryWriteResult.Offline
        }

        return runActorNonCancellable {
            val current = readStremioSessionInActor()
            when {
                current.isUnreadable -> LibraryWriteResult.NotSaved("credentials_unreadable")
                current.key != activeKey -> LibraryWriteResult.SessionChanged
                else -> {
                    database.withTransaction {
                        database.libraryItemDao().upsert(
                            outcome.updatedItem.toEntity(outcome.mirror.isMirror, outcome.mirror.traktAccountScope, outcome.mirror.matchedIdsJson),
                        )
                        outcome.onCommitInActor?.invoke()
                    }
                    outcome.successResult
                }
            }
        }
    }

    // --- Single-flight Trakt token refresh (bound to captured session key) ---

    private suspend fun requireValidTraktSession(
        expectedKey: TraktSessionKey,
        rejectedToken: TraktToken? = null,
    ): TraktSessionState.Connected? {
        while (true) {
            val plan: TraktRefreshPlan = runActorNonCancellable {
                val current = readTraktSessionInActor()
                if (current !is TraktSessionState.Connected || current.key != expectedKey) return@runActorNonCancellable TraktRefreshPlan.Unavailable
                if (current.token != rejectedToken && !current.token.isExpired(clockMs() / 1000L)) {
                    return@runActorNonCancellable TraktRefreshPlan.Ready(current)
                }
                inFlightTraktRefresh?.takeIf { it.first == current.key }?.let { return@runActorNonCancellable TraktRefreshPlan.WaitOn(it.second) }
                val deferred = CompletableDeferred<TraktRefreshOutcome>()
                inFlightTraktRefresh = current.key to deferred
                TraktRefreshPlan.PerformRefresh(current, deferred)
            }
            when (plan) {
                is TraktRefreshPlan.Ready -> return plan.session
                TraktRefreshPlan.Unavailable -> return null
                is TraktRefreshPlan.WaitOn -> when (val awaited = plan.deferred.await()) {
                    is TraktRefreshOutcome.Succeeded -> return awaited.session.takeIf { it.key == expectedKey }
                    TraktRefreshOutcome.Cancelled -> continue
                    TraktRefreshOutcome.Failed -> return null
                }
                is TraktRefreshPlan.PerformRefresh -> {
                    var outcome: TraktRefreshOutcome = TraktRefreshOutcome.Failed
                    try {
                        currentCoroutineContext().ensureActive()
                        val refreshed = withTraktRequestContext(plan.session, attachBearer = false) {
                            traktClient.refreshToken(plan.session.credentials, plan.session.token.refreshToken)
                        }
                        val committed = runActorNonCancellable {
                            val latest = readTraktSessionInActor()
                            if (latest !is TraktSessionState.Connected || latest.key != plan.session.key || latest.token.refreshToken != plan.session.token.refreshToken) {
                                return@runActorNonCancellable null
                            }
                            credentialsStore.saveTraktSession(latest.accountSlug, refreshed)
                            notifyAccountChangedInActor()
                            latest.copy(token = refreshed, justRefreshed = true)
                        }
                        outcome = if (committed != null) TraktRefreshOutcome.Succeeded(committed) else TraktRefreshOutcome.Failed
                        return committed
                    } catch (e: CancellationException) {
                        outcome = TraktRefreshOutcome.Cancelled; throw e
                    } catch (e: TraktApiException) {
                        if (e.httpStatus == 400 || e.httpStatus == 401) invalidateTraktSession(plan.session)
                        return null
                    } catch (_: Exception) {
                        return null
                    } finally {
                        runActorNonCancellable { if (inFlightTraktRefresh?.second === plan.deferred) inFlightTraktRefresh = null }
                        if (!plan.deferred.isCompleted) plan.deferred.complete(outcome)
                    }
                }
            }
        }
    }

    // --- Unified Intent Queue & Single Serialized Flusher ---

    private fun retainRowWaiterInActor(rowId: Long, scopeKey: Pair<String, String>? = null): WaiterPin {
        val waiter = rowWaiters.getOrPut(rowId) { RowWaiter() }
        val pin = WaiterPin(rowId, waiter, scopeKey)
        waiter.pins.add(pin)
        if (scopeKey != null) activeWatchlistWaiterPins.getOrPut(scopeKey) { mutableSetOf() }.add(pin)
        return pin
    }
    private fun releaseRowWaiterInActor(pin: WaiterPin) {
        pin.scopeKey?.let { sk ->
            activeWatchlistWaiterPins[sk]?.let { pins ->
                pins.remove(pin)
                if (pins.isEmpty()) activeWatchlistWaiterPins.remove(sk)
            }
        }
        val liveWaiter = rowWaiters[pin.rowId]
        if (liveWaiter === pin.waiter) {
            liveWaiter.pins.remove(pin)
            if (liveWaiter.pins.isEmpty()) rowWaiters.remove(pin.rowId)
        }
    }
    private fun completeRowWaiterInActor(rowId: Long, result: TraktMutationSendResult) {
        rowWaiters[rowId]?.let { if (!it.deferred.isCompleted) it.deferred.complete(result) }
    }
    private fun recordWatchlistIntentInActor(key: WatchlistKey, add: Boolean, ids: TraktMediaIds) {
        recentWatchlistIntents[key] = WatchlistIntent(++watchlistMutationEpoch, add, ids)
    }
    private fun isTraktMutationUnmatched(add: Boolean, counts: TraktSyncCounts): Boolean =
        add && counts.addedMovies == 0 && counts.addedShows == 0 && counts.existingMovies == 0 && counts.existingShows == 0 && (counts.notFoundMovies > 0 || counts.notFoundShows > 0)
    private fun terminalTraktRejectionReason(e: TraktApiException): String? = when (val status = e.httpStatus) {
        420 -> "account_limit"
        in 400..499 -> if (status == 401 || status == 408 || status == 429) null else "http_$status"
        else -> null
    }
    private fun recordWatchlistOutcomeInActor(scope: String, dedupeKey: String, rowId: Long, result: TraktMutationSendResult) {
        val k = scope to dedupeKey
        val prev = lastWatchlistOutcomes[k]
        if (prev == null || rowId >= prev.rowId) {
            lastWatchlistOutcomes.remove(k)
            if (lastWatchlistOutcomes.size >= 1024) {
                lastWatchlistOutcomes.keys.firstOrNull { it !in activeWatchlistWaiterPins }?.let { lastWatchlistOutcomes.remove(it) }
            }
            lastWatchlistOutcomes[k] = WatchlistKeyOutcome(rowId, result)
        }
    }

    /** Lock-free live-session lookup invoked by [TraktSessionInterceptor] right before every authenticated Trakt HTTP dispatch. */
    private fun resolveLiveTraktToken(expectedSessionId: String): String? {
        val sep = expectedSessionId.indexOf(':')
        if (sep <= 0) return null
        val expectedGen = expectedSessionId.substring(0, sep).toLongOrNull() ?: return null
        val expectedSlug = expectedSessionId.substring(sep + 1)
        if (traktSessionGen != expectedGen) return null
        val slug = (credentialsStore.readTraktAccountIdResult() as? SecretReadResult.Present)?.value ?: return null
        if (slug != expectedSlug) return null
        val token = (credentialsStore.readTraktTokenResult() as? SecretReadResult.Present)?.value?.accessToken?.takeIf { it.isNotBlank() } ?: return null
        return if (traktSessionGen == expectedGen) token else null
    }

    private suspend fun invalidateTraktSession(rejected: TraktSessionState.Connected): Boolean = runActorNonCancellable {
        val current = readTraktSessionInActor()
        if (current !is TraktSessionState.Connected || current.key != rejected.key ||
            current.token != rejected.token || current.credentials != rejected.credentials
        ) {
            return@runActorNonCancellable false
        }
        if (!credentialsStore.clearRejectedTraktToken()) return@runActorNonCancellable false
        traktSessionGen++
        notifyAccountChangedInActor()
        true
    }

    private suspend fun <T> withTraktSession(
        session: TraktSessionState.Connected,
        retryRead: Boolean = false,
        block: suspend (TraktSessionState.Connected) -> T,
    ): T {
        val rejected = try {
            return withTraktRequestContext(session) { block(session) }
        } catch (e: TraktApiException) {
            if (e.httpStatus != 401) throw e
            e
        }
        if (session.justRefreshed) {
            if (invalidateTraktSession(session)) throw TraktSessionInvalidatedException()
            throw rejected
        }
        val refreshed = requireValidTraktSession(session.key, rejectedToken = session.token)
        if (refreshed == null) {
            if (runActor { readTraktSessionInActor().key != session.key }) throw TraktSessionInvalidatedException()
            throw rejected
        }
        try {
            if (retryRead) return withTraktRequestContext(refreshed) { block(refreshed) }
            // A write may have succeeded earlier in this operation. Validate the new
            // token with a read and leave write retries to the existing queue.
            withTraktRequestContext(refreshed) {
                traktClient.getLastActivities(refreshed.credentials, refreshed.token.accessToken)
            }
        } catch (retryError: TraktApiException) {
            if (retryError.httpStatus == 401 && invalidateTraktSession(refreshed)) {
                throw TraktSessionInvalidatedException()
            }
            throw retryError
        }
        throw rejected
    }

    private suspend fun <T> withTraktRequestContext(
        session: TraktSessionState.Connected,
        attachBearer: Boolean = true,
        block: suspend () -> T,
    ): T = withContext(TraktSessionContext(TraktRequestSession("${session.key.generation}:${session.accountSlug}", attachBearer))) { block() }

    private suspend fun latestWatchlistRowInActor(scope: String, dedupeKey: String): OfflineMutationEntity? =
        database.offlineMutationDao().findLatestForDedupeKey(scope, OfflineMutationTypes.TRAKT_WATCHLIST_TYPES, dedupeKey)

    private suspend fun hasPendingWatchlistIntentInActor(scope: String, dedupeKey: String): Boolean =
        latestWatchlistRowInActor(scope, dedupeKey) != null ||
            database.offlineMutationDao().findByDedupeKey(scope, OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE, dedupeKey) != null

    private suspend fun rollbackWatchlistAddInActor(expectedTraktKey: TraktSessionKey, mutation: TraktWatchlistMutation, rowId: Long) {
        if (readTraktSessionInActor().key != expectedTraktKey) return
        val key = WatchlistKey.of(mutation.type, mutation.itemId)
        if (latestWatchlistRowInActor(expectedTraktKey.accountScope!!, key.storageKey)?.id != rowId) return
        database.withTransaction {
            database.offlineMutationDao().deleteById(rowId)
            database.watchlistDao().deleteById(key.storageKey)
            val existing = database.libraryItemDao().getById(mutation.itemId)
            if (existing != null && existing.mirrorTraktAccountScope == expectedTraktKey.accountScope && WatchlistKey.normalizeType(existing.type) == key.type) {
                database.libraryItemDao().setVelvetAddedMirror(mutation.itemId, false, null, null)
            }
        }
    }

    private suspend fun restoreWatchlistRemovalInActor(mutation: TraktWatchlistMutation, rowId: Long) {
        val key = WatchlistKey.of(mutation.type, mutation.itemId)
        database.withTransaction {
            database.offlineMutationDao().deleteById(rowId)
            database.watchlistDao().upsert(
                WatchlistItem(key.contentId, key.type, mutation.title ?: key.contentId, poster = mutation.poster, ids = mutation.ids, listedAtEpochMs = clockMs(), source = WatchlistSource.TRAKT).toEntity(),
            )
        }
        recordWatchlistIntentInActor(key, add = true, ids = mutation.ids)
    }

    private suspend fun dropForeignWatchlistRowInActor(expectedTraktKey: TraktSessionKey, mutation: TraktWatchlistMutation, rowId: Long) {
        if (mutation.add) rollbackWatchlistAddInActor(expectedTraktKey, mutation, rowId) else restoreWatchlistRemovalInActor(mutation, rowId)
        database.offlineMutationDao().deleteById(rowId)
        expectedTraktKey.accountScope?.let { recordWatchlistOutcomeInActor(it, WatchlistKey.of(mutation.type, mutation.itemId).storageKey, rowId, TraktMutationSendResult.DROPPED_OTHER_ACCOUNT) }
        completeRowWaiterInActor(rowId, TraktMutationSendResult.DROPPED_OTHER_ACCOUNT)
    }

    private suspend fun recordWatchlistSendErrorInActor(
        expectedTraktKey: TraktSessionKey,
        rowId: Long,
        dedupeKey: String,
        mutation: TraktWatchlistMutation,
        rejection: String?,
        errorCode: String,
    ): TraktMutationSendResult {
        val live = readTraktSessionInActor()
        if (live !is TraktSessionState.Connected || live.key != expectedTraktKey) {
            completeRowWaiterInActor(rowId, TraktMutationSendResult.SESSION_CHANGED)
            return TraktMutationSendResult.SESSION_CHANGED
        }
        if (rejection != null && latestWatchlistRowInActor(live.accountScope, dedupeKey)?.id == rowId) {
            if (mutation.add) rollbackWatchlistAddInActor(expectedTraktKey, mutation, rowId) else restoreWatchlistRemovalInActor(mutation, rowId)
            val rejected = TraktMutationSendResult.Rejected(rejection)
            recordWatchlistOutcomeInActor(live.accountScope, dedupeKey, rowId, rejected)
            return rejected.also { completeRowWaiterInActor(rowId, it) }
        }
        return if (database.offlineMutationDao().findById(rowId) != null) {
            database.offlineMutationDao().recordFailure(rowId, errorCode)
            TraktMutationSendResult.QUEUED_OFFLINE
        } else if (hasPendingWatchlistIntentInActor(live.accountScope, dedupeKey)) {
            TraktMutationSendResult.QUEUED_OFFLINE
        } else {
            TraktMutationSendResult.ALREADY_HANDLED
        }
    }

    /** Flushes one queued `TRAKT_WATCHLIST_ADD`/`REMOVE` row; MUST be called while holding [queueMutex]. */
    private suspend fun flushWatchlistRowLocked(expectedTraktKey: TraktSessionKey, rowId: Long, dedupeKey: String): TraktMutationSendResult {
        data class PreparedRow(val session: TraktSessionState.Connected, val row: OfflineMutationEntity, val mutation: TraktWatchlistMutation)

        val prep = runActorNonCancellable {
            val trakt = readTraktSessionInActor()
            if (trakt.isUnreadable) return@runActorNonCancellable null to TraktMutationSendResult.QUEUED_OFFLINE
            if (trakt !is TraktSessionState.Connected || trakt.key != expectedTraktKey) return@runActorNonCancellable null to TraktMutationSendResult.SESSION_CHANGED
            val liveRow = latestWatchlistRowInActor(trakt.accountScope, dedupeKey)
            if (liveRow == null || liveRow.id != rowId) return@runActorNonCancellable null to TraktMutationSendResult.ALREADY_HANDLED
            val decoded = liveRow.decodeWatchlistMutation() ?: run {
                database.offlineMutationDao().deleteById(liveRow.id)
                return@runActorNonCancellable null to TraktMutationSendResult.ALREADY_HANDLED
            }
            readStremioSessionInActor()
            if (!stremioOwnerKnown) return@runActorNonCancellable null to TraktMutationSendResult.QUEUED_OFFLINE
            val resolved = if (!decoded.stremioOwnerKnown) {
                decoded.copy(stremioUserId = stremioOwnerInMemory, stremioOwnerKnown = true).also {
                    database.offlineMutationDao().updatePayloadAndAttempt(liveRow.id, json.encodeToString(TraktWatchlistMutation.serializer(), it), liveRow.attemptCount)
                }
            } else {
                decoded
            }
            if (resolved.stremioUserId != stremioOwnerInMemory) {
                dropForeignWatchlistRowInActor(trakt.key, resolved, liveRow.id)
                return@runActorNonCancellable null to TraktMutationSendResult.DROPPED_OTHER_ACCOUNT
            }
            PreparedRow(trakt, liveRow, resolved) to null
        }
        prep.second?.let { return it }
        val active = prep.first!!

        val validTrakt = requireValidTraktSession(expectedKey = active.session.key)
        val preAbort = runActorNonCancellable {
            when (verifyTraktDispatchInActor(active.session.key, active.mutation.stremioUserId)) {
                DispatchCheck.TRAKT_CHANGED -> TraktMutationSendResult.SESSION_CHANGED
                DispatchCheck.UNREADABLE -> TraktMutationSendResult.QUEUED_OFFLINE
                DispatchCheck.DROPPED_OTHER_ACCOUNT -> if (latestWatchlistRowInActor(active.session.accountScope, dedupeKey)?.id == active.row.id) {
                    dropForeignWatchlistRowInActor(active.session.key, active.mutation, active.row.id)
                    TraktMutationSendResult.DROPPED_OTHER_ACCOUNT
                } else {
                    TraktMutationSendResult.ALREADY_HANDLED
                }
                DispatchCheck.READY -> when {
                    latestWatchlistRowInActor(active.session.accountScope, dedupeKey)?.id != active.row.id -> TraktMutationSendResult.ALREADY_HANDLED
                    validTrakt == null -> TraktMutationSendResult.QUEUED_OFFLINE
                    else -> null
                }
            }
        }
        if (preAbort != null) {
            if (preAbort != TraktMutationSendResult.QUEUED_OFFLINE) runActorNonCancellable { completeRowWaiterInActor(active.row.id, preAbort) }
            return preAbort
        }
        val ready = validTrakt!!

        return try {
            val counts = withTraktSession(ready) {
                if (active.mutation.add) traktClient.addToWatchlist(ready.credentials, ready.token.accessToken, active.mutation)
                else traktClient.removeFromWatchlist(ready.credentials, ready.token.accessToken, active.mutation)
            }
            val unmatched = isTraktMutationUnmatched(active.mutation.add, counts)
            runActorNonCancellable {
                if (readTraktSessionInActor().key != active.session.key) {
                    completeRowWaiterInActor(active.row.id, TraktMutationSendResult.SESSION_CHANGED)
                    return@runActorNonCancellable TraktMutationSendResult.SESSION_CHANGED
                }
                if (latestWatchlistRowInActor(active.session.accountScope, dedupeKey)?.id != active.row.id) {
                    return@runActorNonCancellable TraktMutationSendResult.ALREADY_HANDLED
                }
                if (unmatched) {
                    rollbackWatchlistAddInActor(active.session.key, active.mutation, active.row.id)
                    TraktMutationSendResult.UNMATCHED
                } else {
                    val key = WatchlistKey.of(active.mutation.type, active.mutation.itemId)
                    database.withTransaction {
                        database.offlineMutationDao().deleteById(active.row.id)
                        if (!active.mutation.add) database.watchlistDao().deleteById(key.storageKey)
                    }
                    recordWatchlistIntentInActor(key, active.mutation.add, active.mutation.ids)
                    TraktMutationSendResult.SUCCEEDED
                }.also {
                    recordWatchlistOutcomeInActor(active.session.accountScope, dedupeKey, active.row.id, it)
                    completeRowWaiterInActor(active.row.id, it)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: TraktSessionInvalidatedException) {
            runActorNonCancellable { completeRowWaiterInActor(active.row.id, TraktMutationSendResult.SESSION_CHANGED) }
            TraktMutationSendResult.SESSION_CHANGED
        } catch (e: TraktApiException) {
            runActorNonCancellable { recordWatchlistSendErrorInActor(active.session.key, active.row.id, dedupeKey, active.mutation, terminalTraktRejectionReason(e), e.errorCode) }
        } catch (_: Exception) {
            runActorNonCancellable { recordWatchlistSendErrorInActor(active.session.key, active.row.id, dedupeKey, active.mutation, null, "trakt_watchlist_error") }
        }
    }

    /** Replays one `DEFERRED_WATCHLIST_TOGGLE` row Stremio-first and sends to Trakt; MUST hold [queueMutex]. */
    private suspend fun flushDeferredWatchlistRowLocked(expectedTraktKey: TraktSessionKey, rowId: Long): TraktMutationSendResult {
        data class ReadyDeferred(val trakt: TraktSessionState.Connected, val deferred: DeferredWatchlistToggle, val stremioKey: StremioSessionKey, val dedupeKey: String)

        val prep = runActorNonCancellable {
            val trakt = readTraktSessionInActor()
            if (trakt.isUnreadable) return@runActorNonCancellable null to TraktMutationSendResult.QUEUED_OFFLINE
            if (trakt !is TraktSessionState.Connected || trakt.key != expectedTraktKey) return@runActorNonCancellable null to TraktMutationSendResult.SESSION_CHANGED
            val liveRow = database.offlineMutationDao().findById(rowId) ?: return@runActorNonCancellable null to TraktMutationSendResult.ALREADY_HANDLED
            if (liveRow.mutationType in OfflineMutationTypes.TRAKT_WATCHLIST_TYPES) return@runActorNonCancellable null to null
            if (liveRow.mutationType != OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE) return@runActorNonCancellable null to TraktMutationSendResult.ALREADY_HANDLED
            val decoded = liveRow.decodeDeferredWatchlistToggle() ?: run {
                database.offlineMutationDao().deleteByIdAndType(rowId, OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE)
                return@runActorNonCancellable null to TraktMutationSendResult.ALREADY_HANDLED
            }
            val stremio = readStremioSessionInActor()
            if (stremio.isUnreadable || !stremioOwnerKnown) return@runActorNonCancellable null to TraktMutationSendResult.QUEUED_OFFLINE
            val resolved = if (!decoded.stremioOwnerKnown) {
                if (stremioOwnerInMemory == null) {
                    database.offlineMutationDao().deleteByIdAndType(rowId, OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE)
                    return@runActorNonCancellable null to TraktMutationSendResult.DROPPED_OTHER_ACCOUNT
                }
                decoded.copy(stremioUserId = stremioOwnerInMemory, stremioOwnerKnown = true).also {
                    database.offlineMutationDao().updatePayloadAndAttempt(rowId, json.encodeToString(DeferredWatchlistToggle.serializer(), it), liveRow.attemptCount)
                }
            } else {
                decoded
            }
            if (resolved.stremioUserId != stremioOwnerInMemory) {
                database.offlineMutationDao().deleteByIdAndType(rowId, OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE)
                recordWatchlistOutcomeInActor(trakt.accountScope, liveRow.dedupeKey, rowId, TraktMutationSendResult.DROPPED_OTHER_ACCOUNT)
                return@runActorNonCancellable null to TraktMutationSendResult.DROPPED_OTHER_ACCOUNT
            }
            val sKey = stremio.key ?: return@runActorNonCancellable null to TraktMutationSendResult.QUEUED_OFFLINE
            ReadyDeferred(trakt, resolved, sKey, liveRow.dedupeKey) to null
        }
        prep.second?.let { return it }
        val ready = prep.first ?: run {
            val row = runActorNonCancellable { database.offlineMutationDao().findById(rowId) } ?: return TraktMutationSendResult.ALREADY_HANDLED
            return flushWatchlistRowLocked(expectedTraktKey, row.id, row.dedupeKey)
        }

        val key = WatchlistKey.of(ready.deferred.item.type, ready.deferred.item.id)
        var promotedRowId: Long? = null
        var deferredNoOpConfirmed = false
        var traktCommitFailure: WatchlistToggleResult? = null
        var alreadyPromotedRow: Pair<Long, String>? = null
        var staleDeferred = false
        val stremioRes = libraryMutex(ready.deferred.item.id).withLock {
            val revalidated = runActorNonCancellable {
                val liveRow = database.offlineMutationDao().findById(rowId)
                when {
                    liveRow == null -> { staleDeferred = true; null }
                    liveRow.mutationType in OfflineMutationTypes.TRAKT_WATCHLIST_TYPES -> { alreadyPromotedRow = liveRow.id to liveRow.dedupeKey; null }
                    liveRow.mutationType != OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE -> { staleDeferred = true; null }
                    else -> liveRow.decodeDeferredWatchlistToggle() ?: run {
                        database.offlineMutationDao().deleteByIdAndType(rowId, OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE)
                        staleDeferred = true; null
                    }
                }
            } ?: return@withLock LibraryWriteResult.Saved
            (watchlist as DefaultWatchlistRepository).executeStremioWatchlistPartLocked(
                revalidated.item, revalidated.add, revalidated.explicitIds, key,
                ready.stremioKey, ready.trakt, rowId, { id, _ -> promotedRowId = id }, { traktCommitFailure = it },
                onDeferredCancelled = { deferredNoOpConfirmed = true },
            )
        }
        if (staleDeferred || stremioRes == LibraryWriteResult.NotSaved(STALE_DEFERRED_ROW)) return TraktMutationSendResult.ALREADY_HANDLED
        alreadyPromotedRow?.let { (id, dk) -> return flushWatchlistRowLocked(expectedTraktKey, id, dk) }
        if (stremioRes == LibraryWriteResult.NotSaved(UNMAPPED_FOR_TRAKT)) {
            runActorNonCancellable {
                database.offlineMutationDao().deleteByIdAndType(rowId, OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE)
                recordWatchlistOutcomeInActor(ready.trakt.accountScope, ready.dedupeKey, rowId, TraktMutationSendResult.UNMATCHED)
            }
            return TraktMutationSendResult.UNMATCHED
        }
        if (stremioRes !is LibraryWriteResult.Saved && stremioRes !is LibraryWriteResult.SavedWithoutEpisodeBitfield && stremioRes !is LibraryWriteResult.Throttled) {
            return when (stremioRes) {
                LibraryWriteResult.Offline -> {
                    runActorNonCancellable {
                        if (database.offlineMutationDao().findById(rowId)?.mutationType == OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE) {
                            database.offlineMutationDao().recordFailure(rowId, "stremio_offline")
                        }
                    }
                    TraktMutationSendResult.QUEUED_OFFLINE
                }
                LibraryWriteResult.SessionChanged -> runActorNonCancellable {
                    val live = captureSessionInActor()
                    if (live.stremioOwnerKnown && ready.deferred.stremioOwnerKnown && ready.deferred.stremioUserId != live.stremioOwner) {
                        database.offlineMutationDao().deleteByIdAndType(rowId, OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE)
                        recordWatchlistOutcomeInActor(ready.trakt.accountScope, ready.dedupeKey, rowId, TraktMutationSendResult.DROPPED_OTHER_ACCOUNT)
                        TraktMutationSendResult.DROPPED_OTHER_ACCOUNT
                    } else {
                        TraktMutationSendResult.QUEUED_OFFLINE
                    }
                }
                is LibraryWriteResult.NotSaved -> if (stremioRes.reason == "credentials_unreadable") {
                    TraktMutationSendResult.QUEUED_OFFLINE
                } else {
                    val rejected = TraktMutationSendResult.Rejected(stremioRes.reason)
                    runActorNonCancellable {
                        database.offlineMutationDao().deleteByIdAndType(rowId, OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE)
                        recordWatchlistOutcomeInActor(ready.trakt.accountScope, ready.dedupeKey, rowId, rejected)
                    }
                    rejected
                }
                else -> TraktMutationSendResult.QUEUED_OFFLINE
            }
        }
        traktCommitFailure?.let { failure ->
            if (failure == WatchlistToggleResult.SessionChanged) {
                return runActorNonCancellable {
                    if (readTraktSessionInActor().key?.accountScope == ready.trakt.accountScope) {
                        TraktMutationSendResult.QUEUED_OFFLINE
                    } else {
                        database.offlineMutationDao().deleteByIdAndType(rowId, OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE)
                        TraktMutationSendResult.SESSION_CHANGED
                    }
                }
            }
            return TraktMutationSendResult.QUEUED_OFFLINE
        }
        val rowIdToSend = promotedRowId ?: run {
            val confirmed = runActorNonCancellable {
                val deleted = database.offlineMutationDao().deleteByIdAndType(rowId, OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE)
                if (deleted > 0 || deferredNoOpConfirmed) {
                    recordWatchlistOutcomeInActor(ready.trakt.accountScope, ready.dedupeKey, rowId, TraktMutationSendResult.SUCCEEDED)
                    true
                } else {
                    false
                }
            }
            return if (confirmed) TraktMutationSendResult.SUCCEEDED else TraktMutationSendResult.ALREADY_HANDLED
        }
        return flushWatchlistRowLocked(expectedTraktKey, rowIdToSend, key.storageKey)
    }

    /** Returns null when a disconnected Stremio write is in flight for this key. Caller holds [queueMutex]. */
    private suspend fun replayWatchlistRowLocked(expectedTraktKey: TraktSessionKey, row: OfflineMutationEntity): TraktMutationSendResult? {
        if (runActor { (row.accountScope to row.dedupeKey) in inFlightDisconnectedWatchlistToggles }) return null
        return if (row.mutationType == OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE) {
            flushDeferredWatchlistRowLocked(expectedTraktKey, row.id)
        } else {
            flushWatchlistRowLocked(expectedTraktKey, row.id, row.dedupeKey)
        }
    }

    /** Drains queued watchlist intents for [expectedTraktKey] in `id ASC` order up to [upToRowId] (inclusive if non-null). */
    private suspend fun drainWatchlistLocked(expectedTraktKey: TraktSessionKey, upToRowId: Long? = null): TraktMutationSendResult? {
        val rows = runActor {
            val trakt = readTraktSessionInActor()
            if (trakt !is TraktSessionState.Connected || trakt.key != expectedTraktKey) return@runActor null
            database.offlineMutationDao().getPendingForAccount(trakt.accountScope)
                .filter { it.mutationType in watchlistQueueTypes }
                .filter { upToRowId == null || it.id <= upToRowId }
        } ?: return TraktMutationSendResult.SESSION_CHANGED

        var targetResult: TraktMutationSendResult? = null
        for (row in rows) {
            val res = replayWatchlistRowLocked(expectedTraktKey, row)
            if (res == null) {
                if (row.id == upToRowId) targetResult = TraktMutationSendResult.QUEUED_OFFLINE
                continue
            }
            if (upToRowId != null && row.id == upToRowId) targetResult = res
            if (res == TraktMutationSendResult.QUEUED_OFFLINE || res == TraktMutationSendResult.SESSION_CHANGED) return targetResult ?: res
        }
        return targetResult
    }

    private fun <T, R> observeStremioFlow(source: Flow<T>, empty: R, read: suspend (T) -> R): Flow<R> =
        combine(accountRevision, source) { _, v ->
            val snap = readStremioCoherentParallel(empty) { read(v) }
            if (snap.sessionChanged) runActor { if (readStremioSessionInActor().isUnreadable) empty else read(v) } else snap.value
        }.onStart { runActor { } }.flowOn(Dispatchers.IO)

    /** Room rows read while [stremioDataEpoch] was [epoch]. Under a later epoch they may belong to the previous account. */
    private data class EpochRows<T>(val epoch: Long, val rows: T)
    private class Current<T>(val value: T)

    /** Restarts [query] after every Stremio transition, so each emission was read no earlier than its [EpochRows.epoch]. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> stremioEpochRows(query: () -> Flow<T>): Flow<EpochRows<T>> =
        stremioDataEpoch.filter { (it and 1L) == 0L }.flatMapLatest { epoch -> query().map { EpochRows(epoch, it) } }

    /**
     * Like [observeStremioFlow], but serves the emitted rows instead of reading Room again. Rows from an earlier
     * epoch are skipped, never emitted: [stremioEpochRows] is already reading the current account's rows.
     */
    private fun <T, R> observeStremioRows(source: Flow<EpochRows<T>>, empty: R, transform: (T) -> R): Flow<R> =
        combine(accountRevision, source) { _, v ->
            val snap = readStremioCoherentParallel<Current<R>?>(Current(empty)) {
                if (v.epoch == stremioDataEpoch.value) Current(transform(v.rows)) else null
            }
            snap.value.takeUnless { snap.sessionChanged }
        }.filterNotNull().map { it.value }.onStart { runActor { } }.flowOn(Dispatchers.IO)

    private class LibrarySnapshot(val fingerprint: LibraryFingerprint, val activeItems: List<StremioLibraryItem>)

    /** The one full-library read and JSON decode per database change, shared by every library observer. */
    private val sharedLibrary: SharedFlow<Result<EpochRows<LibrarySnapshot>>> =
        stremioEpochRows {
            database.libraryItemDao().observeAll().map { rows ->
                LibrarySnapshot(rows.fingerprint(), LibrarySyncMerger.activeLibrary(rows.mapNotNull { it.toDomain() }))
            }
        }.map { Result.success(it) }
            .catch { emit(Result.failure(it)) } // a Room failure belongs to the observers, not to backgroundScope
            .conflate()
            .shareIn(backgroundScope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0L), replay = 1)

    /** [sharedLibrary] starting from rows at least as new as this subscription, so a read after a write sees the write. */
    private fun observeLibrarySnapshots(): Flow<EpochRows<LibrarySnapshot>> =
        sharedLibrary.map { it.getOrThrow() }
            .dropWhile { it.rows.fingerprint != database.libraryItemDao().getFingerprint() }

    private fun <T, R> observeTraktConnectedFlow(source: Flow<T>, empty: R, read: suspend (T) -> R): Flow<R> =
        combine(accountRevision, source) { _, v ->
            runActor { if (readTraktSessionInActor() !is TraktSessionState.Connected) empty else read(v) }
        }.onStart { runActor { } }.flowOn(Dispatchers.IO)

    // --- CatalogRepository & MetaRepository (parallel read-only cache hits off the write actor) ---

    private inner class DefaultCatalogRepository : CatalogRepository {
        override fun observeCatalogs(): Flow<List<CatalogRef>> =
            observeStremioFlow(database.installedAddonDao().observeAll(), emptyList()) {
                getInstalledAddonsDirect().flatMap { addon ->
                    addon.manifest.catalogs.map { cat ->
                        CatalogRef(
                            addon.manifest.id, addon.manifest.name, addon.transportUrl, cat.type, cat.id,
                            cat.name ?: "${addon.manifest.name} (${cat.type})", cat.supportsSearch(),
                            cat.extra.firstOrNull { it.name == "genre" }?.options.orEmpty(),
                            cat.extra.filter { it.isRequired }.map { it.name }.toSet(),
                        )
                    }
                }
            }

        override suspend fun loadCatalogPage(ref: CatalogRef, extra: Map<String, String>, forceRefresh: Boolean): CatalogPage = withContext(Dispatchers.IO) {
            val now = clockMs()
            val extraKey = extra.entries.sortedBy { it.key }.joinToString("&") { "${it.key}=${it.value}" }
            val cacheKey = "${sha256Hex(ref.transportUrl.trim())}|${ref.addonId}|${ref.type}|${ref.catalogId}|$extraKey"
            data class CatalogSnap(val addon: AddonDescriptor?, val cached: CatalogCacheEntity?, val decoded: List<MetaPreview>?)
            val emptySnap = CatalogSnap(null, null, null)
            val snap = readStremioCoherentParallel(emptySnap) {
                val addon = getInstalledAddonsDirect().firstOrNull { it.transportUrl.trim() == ref.transportUrl.trim() }
                    ?: return@readStremioCoherentParallel emptySnap
                val cached = database.catalogCacheDao().get(cacheKey)
                val decoded = if (!forceRefresh && cached != null && (now - cached.fetchedAtMs) <= catalogCacheTtlMs) {
                    runCatching { json.decodeFromString(ListSerializer(MetaPreview.serializer()), cached.itemsJson) }.getOrNull()
                } else null
                CatalogSnap(addon, cached, decoded)
            }
            if (snap.sessionChanged || snap.session.isUnreadable) return@withContext CatalogPage(ref, emptyList(), false, false, now)
            val startSession = snap.session
            val ownedAddon = snap.value.addon ?: return@withContext CatalogPage(ref, emptyList(), false, false, now)
            val cached = snap.value.cached
            val sourceKey = MetaPreview.catalogSourceKey(ref.addonId, ref.transportUrl, ref.type, ref.catalogId)
            snap.value.decoded?.let { decoded ->
                val stamped = decoded.map { it.withCatalogFreshness(cached!!.fetchedAtMs, fromCache = true, fallbackSourceKey = sourceKey) }
                return@withContext CatalogPage(ref, stamped, stamped.size >= 20, true, cached!!.fetchedAtMs)
            }

            try {
                var capturedFetchedAt = 0L
                var capturedFetchSeq = 0L
                val fetched = addonClient.fetchCatalog(
                    addon = ownedAddon,
                    type = ref.type,
                    catalogId = ref.catalogId,
                    extra = extra,
                    clockMs = clockMs,
                    onFetched = { at, seq ->
                        capturedFetchedAt = at
                        capturedFetchSeq = seq
                    },
                )
                val fetchedAt = capturedFetchedAt.takeIf { it > 0L }
                    ?: fetched.firstOrNull()?.languageSources?.values?.firstOrNull()?.fetchedAtMs?.takeIf { it > 0L }
                    ?: now
                val fetchSeq = capturedFetchSeq.takeIf { it > 0L }
                    ?: fetched.firstOrNull()?.languageSources?.values?.firstOrNull()?.fetchSeq
                    ?: 0L
                val items = fetched.map { item ->
                    if (item.languageSources.isEmpty()) item.withCatalogFreshness(fetchedAt, fromCache = false, fallbackSourceKey = sourceKey)
                    else item
                }
                val encoded = json.encodeToString(ListSerializer(MetaPreview.serializer()), items)
                val ok = runActor {
                    if (readStremioSessionInActor().key != startSession.key) return@runActor false
                    val existingRow = database.catalogCacheDao().get(cacheKey)
                    val shouldWrite = if (existingRow == null) {
                        true
                    } else if (fetchedAt != existingRow.fetchedAtMs) {
                        fetchedAt > existingRow.fetchedAtMs
                    } else {
                        val localSeq = lastCatalogWriteStamp[cacheKey]?.takeIf { it.first == existingRow.fetchedAtMs }?.second ?: 0L
                        val decodedSeq = runCatching {
                            json.decodeFromString(ListSerializer(MetaPreview.serializer()), existingRow.itemsJson)
                        }.getOrNull()?.firstOrNull()?.languageSources?.values?.firstOrNull()?.takeIf {
                            it.fetchEpoch == CatalogLanguageEvidence.currentProcessEpoch()
                        }?.fetchSeq ?: 0L
                        val existingSeq = maxOf(localSeq, decodedSeq)
                        existingSeq == 0L || fetchSeq == 0L || fetchSeq >= existingSeq
                    }
                    if (shouldWrite) {
                        database.catalogCacheDao().upsert(CatalogCacheEntity(cacheKey, ref.addonId, ref.type, ref.catalogId, encoded, fetchedAt))
                        if (fetchSeq > 0L) lastCatalogWriteStamp[cacheKey] = fetchedAt to fetchSeq
                    }
                    true
                }
                if (ok) CatalogPage(ref, items, items.size >= 20, false, fetchedAt) else CatalogPage(ref, emptyList(), false, false, fetchedAt)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (cached != null && runActor { readStremioSessionInActor().key == startSession.key }) {
                    val stale = runCatching { json.decodeFromString(ListSerializer(MetaPreview.serializer()), cached.itemsJson) }
                        .getOrDefault(emptyList())
                        .map { it.withCatalogFreshness(cached.fetchedAtMs, fromCache = true, fallbackSourceKey = sourceKey) }
                    CatalogPage(ref, stale, false, true, cached.fetchedAtMs, stale = true)
                } else {
                    throw e
                }
            }
        }
    }

    private inner class DefaultMetaRepository : MetaRepository {
        override suspend fun getMeta(type: String, id: String, forceRefresh: Boolean): MetaItem? =
            fetchMetaForSession(type, id, forceRefresh, null, forDisplay = true)

        override fun observeMetaUpdates(): Flow<MetaUpdate> = metaUpdates.asSharedFlow()

        override suspend fun getTraktRating(type: String, id: String): TraktRating? = fetchRating(
            type, id, traktRatingsMemoryCache,
            extractCached = { meta, rowMs ->
                val at = meta.traktRatingFetchedAtMs ?: rowMs
                val r = meta.traktRating; val v = meta.traktVotes
                if (r != null && v != null && v > 0) at to TraktRating(r, v, fetchedAtMs = at) else null
            },
            resolveKey = {
                (credentialsStore.readTraktCredentialsResult() as? SecretReadResult.Present)?.value?.clientId?.trim()?.takeIf { it.isNotEmpty() }
                    ?: defaultTraktClientId.trim().takeIf { it.isNotEmpty() }
            },
            fetchRemote = { key, normType, cleanId -> traktClient.fetchRatings(key, normType, cleanId) },
            stampTime = { v, ts -> v.copy(fetchedAtMs = ts) },
            mergeIntoMeta = { meta, v, ts -> meta.copy(traktRating = v.rating, traktVotes = v.votes, traktRatingFetchedAtMs = ts) },
        )

        override suspend fun getMdbListRatings(type: String, id: String): MdbListRatings? = fetchRating(
            type, id, mdbListRatingsMemoryCache,
            extractCached = { meta, rowMs ->
                val at = meta.mdbListFetchedAtMs ?: rowMs
                meta.mdbListRatings?.takeUnless { it.isEmpty }?.let { at to it.copy(fetchedAtMs = at) }
            },
            resolveKey = { mdbListApiKey.trim().takeIf { it.isNotEmpty() } },
            fetchRemote = { key, normType, cleanId -> mdbListClient.fetchRatings(key, normType, cleanId) },
            stampTime = { v, ts -> v.copy(fetchedAtMs = ts) },
            mergeIntoMeta = { meta, v, ts -> meta.copy(mdbListRatings = v, mdbListFetchedAtMs = ts) },
        )

        override suspend fun getTmdbCast(type: String, id: String, season: Int?, episode: Int?): List<TmdbCastMember>? = withContext(Dispatchers.IO) {
            val apiKey = credentialsStore.getTmdbApiKey() ?: return@withContext null
            // Keyed by the API key too, so a lookup finishing after the key changed cannot answer for the new key.
            val cacheKey = "${apiKey.hashCode()}|${WatchlistKey.normalizeType(type)}|${id.trim()}|$season|$episode"
            tmdbCastMemoryCache[cacheKey]?.let { return@withContext it }
            tmdbClient.fetchCast(apiKey, type, id, season, episode)?.also { tmdbCastMemoryCache[cacheKey] = it }
        }
    }

    private suspend fun <R : Any> fetchRating(
        type: String,
        id: String,
        memCache: MutableMap<String, Pair<Long, R>>,
        extractCached: (MetaItem, Long) -> Pair<Long, R>?,
        resolveKey: () -> String?,
        fetchRemote: suspend (String, String, String) -> R?,
        stampTime: (R, Long) -> R,
        mergeIntoMeta: (MetaItem, R, Long) -> MetaItem,
    ): R? = withContext(Dispatchers.IO) {
        val cleanId = id.trim()
        if (!TRAKT_RATING_IMDB_ID.matches(cleanId)) return@withContext null
        val normType = WatchlistKey.normalizeType(type)
        val memKey = "$normType|$cleanId"
        val now = clockMs()
        val snap = readStremioCoherentParallel<R?>(null) {
            memCache[memKey]?.takeIf { (now - it.first) <= ratingsCacheTtlMs }?.let { return@readStremioCoherentParallel stampTime(it.second, it.first) }
            findMatchingMetaRows(type, cleanId)
                .mapNotNull { (row, parsed) ->
                    extractCached(parsed, row.fetchedAtMs)?.takeIf { (now - it.first) <= ratingsCacheTtlMs }
                }
                .maxByOrNull { it.first }
                ?.second
        }
        val startSession = snap.session
        if (snap.sessionChanged || startSession.isUnreadable) return@withContext null
        snap.value?.let { return@withContext it }
        val apiKey = resolveKey() ?: return@withContext null
        val fetched = try { fetchRemote(apiKey, normType, cleanId) } catch (e: CancellationException) { throw e } catch (_: Exception) { null } ?: return@withContext null
        val stamped = stampTime(fetched, now)
        val persisted = runActor {
            val current = readStremioSessionInActor()
            if (current.isUnreadable || current.key != startSession.key) return@runActor false
            memCache[memKey] = now to stamped
            for ((existing, existingMeta) in findMatchingMetaRows(type, cleanId)) {
                val mergedRating = mergeIntoMeta(existingMeta, stamped, now).let { updated ->
                    if (hasCountryMetadataSchema(existing.metaJson)) updated else updated.copy(languageLookupPending = true)
                }
                database.metaCacheDao().upsert(existing.copy(metaJson = json.encodeToString(MetaItem.serializer(), mergedRating)))
            }
            true
        }
        if (persisted) stamped else null
    }

    private val metaRefreshes: MutableSet<Pair<StremioSessionKey?, String>> = ConcurrentHashMap.newKeySet()

    /** Fetches a title again while [shown], its stale cached version, is on screen. One refresh per title at a time. */
    private fun refreshMetaInBackground(type: String, id: String, sessionKey: StremioSessionKey?, shown: MetaItem) {
        val refresh = sessionKey to "$type|$id"
        if (!metaRefreshes.add(refresh)) return
        backgroundScope.launch {
            try {
                fetchMetaForSession(type, id, forceRefresh = false, expectedKey = sessionKey, shown = shown)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The stale row stays in Room, so the next read tries again.
            }
        }.invokeOnCompletion { metaRefreshes.remove(refresh) }
    }

    private suspend fun fetchMetaForSession(
        type: String,
        id: String,
        forceRefresh: Boolean,
        expectedKey: StremioSessionKey?,
        // A screen is waiting: prefer a stale or lower-priority answer now over the best one later. Library
        // writes and background refreshes wait, because they need the current title from the preferred addon.
        forDisplay: Boolean = false,
        // What the caller already shows, when this is the background refresh of it.
        shown: MetaItem? = null,
        reportFresh: (Boolean) -> Unit = {},
    ): MetaItem? = withContext(Dispatchers.IO) {
        val now = clockMs()
        val cacheKey = "$type|$id"
        data class MetaSnap(
            val cached: MetaCacheEntity?,
            val parsed: MetaItem?,
            val freshHit: Boolean,
            val staleHit: Boolean,
            val addons: List<AddonDescriptor>,
            val startMetaSeq: Long,
        )
        val emptyMeta = MetaSnap(null, null, false, false, emptyList(), 0L)
        val snap = readStremioCoherentParallel(emptyMeta) { session ->
            if (expectedKey != null && session.key != expectedKey) return@readStremioCoherentParallel emptyMeta
            val seqBeforeRead = lastMetaWriteSeq[cacheKey] ?: 0L
            val cached = database.metaCacheDao().get(cacheKey)
            val parsed = cached?.let { decodeMatchingMeta(it.metaJson, type, id) }
                ?.let { mergeFreshestCachedRatings(type, id, now, it, cached.fetchedAtMs) }
            val hasCountrySchema = cached?.metaJson?.let(::hasCountryMetadataSchema) == true
            val usable = !forceRefresh && shown == null && parsed != null
            val freshHit = usable && hasCountrySchema && !parsed!!.languageLookupPending && (now - cached!!.fetchedAtMs) <= metaCacheTtlMs
            val staleHit = usable && !freshHit && forDisplay
            // A row from before country metadata cannot vouch for its language, so it is shown with that still pending.
            val known = if (staleHit && !hasCountrySchema) parsed!!.copy(languageLookupPending = true) else parsed
            MetaSnap(cached, known, freshHit, staleHit, if (freshHit || staleHit) emptyList() else getInstalledAddonsDirect(), seqBeforeRead)
        }
        val startSession = snap.session
        if (snap.sessionChanged || startSession.isUnreadable || (expectedKey != null && startSession.key != expectedKey)) return@withContext null
        val parsed = snap.value.parsed
        if (snap.value.freshHit) { reportFresh(true); return@withContext parsed }
        if (snap.value.staleHit) {
            refreshMetaInBackground(type, id, startSession.key, parsed!!)
            return@withContext parsed
        }

        val startMetaSeq = snap.value.startMetaSeq
        var hasPendingLate = false
        var countedPending = false
        val pendingKey = startSession.key to cacheKey
        val primaryCommitted = CompletableDeferred<Boolean>()
        val fresh = try {
            addonClient.fetchMetaParallel(
                addons = snap.value.addons,
                type = type,
                id = id,
                priorityGraceMs = if (forDisplay) StremioAddonClient.DEFAULT_PRIORITY_GRACE_MS else StremioAddonClient.DEFAULT_ADDON_TIMEOUT_MS,
                lateScope = backgroundScope,
                onLateStart = { hasPendingLate = true },
                onLateMeta = { lateMerged, replacesContent ->
                    if (!primaryCommitted.await()) return@fetchMetaParallel
                    var emitAuthoritative = false
                    val updatedMeta = runActor {
                        val current = readStremioSessionInActor()
                        if (current.isUnreadable || current.key != startSession.key) return@runActor null
                        val latestRow = database.metaCacheDao().get(cacheKey)
                        val latestParsed = latestRow?.let { decodeMatchingMeta(it.metaJson, type, id) } ?: return@runActor null
                        val replaceCarriedForward = latestParsed.languageLookupPending && lateMerged.originalLanguage != null
                        val baseForMerge = if (replaceCarriedForward) latestParsed.copy(originalLanguage = null) else latestParsed
                        val mergedLate = if (replacesContent) {
                            lateMerged.mergeLanguageMetadata(latestParsed).copy(languageLookupPending = latestParsed.languageLookupPending)
                        } else {
                            baseForMerge.mergeLanguageMetadata(lateMerged)
                        }
                        val resolvedLate = if (lateMerged.originalLanguage != null && mergedLate.languageLookupPending) {
                            mergedLate.copy(languageLookupPending = false)
                        } else {
                            mergedLate
                        }.let { mergeFreshestCachedRatings(type, id, clockMs(), it, latestRow.fetchedAtMs) }
                        if (resolvedLate == latestParsed) return@runActor null
                        database.metaCacheDao().upsert(
                            latestRow.copy(metaJson = json.encodeToString(MetaItem.serializer(), resolvedLate)),
                        )
                        lastMetaWriteSeq[cacheKey] = metaWriteSeqCounter.incrementAndGet()
                        if (lateMerged.originalLanguage != null && !resolvedLate.languageLookupPending) {
                            pendingLateMetaCounts.remove(pendingKey)
                            failedLateMetaPersist.remove(pendingKey)
                        }
                        emitAuthoritative = replaceCarriedForward || replacesContent
                        resolvedLate
                    }
                    if (updatedMeta != null) {
                        metaUpdates.tryEmit(MetaUpdate(startSession.key?.userId, updatedMeta, authoritativeRefresh = emitAuthoritative))
                    }
                },
                onLateComplete = { allPersisted ->
                    val committed = primaryCommitted.await()
                    runActor {
                        val current = readStremioSessionInActor()
                        if (current.isUnreadable || current.key != startSession.key) {
                            if (countedPending) {
                                countedPending = false
                                val remaining = ((pendingLateMetaCounts[pendingKey] ?: 0) - 1).coerceAtLeast(0)
                                if (remaining == 0) {
                                    pendingLateMetaCounts.remove(pendingKey)
                                    failedLateMetaPersist.remove(pendingKey)
                                } else {
                                    pendingLateMetaCounts[pendingKey] = remaining
                                }
                            }
                            return@runActor
                        }
                        if (!countedPending) return@runActor
                        countedPending = false
                        if (!allPersisted) failedLateMetaPersist.add(pendingKey)
                        val remaining = ((pendingLateMetaCounts[pendingKey] ?: 0) - 1).coerceAtLeast(0)
                        if (remaining == 0) pendingLateMetaCounts.remove(pendingKey) else pendingLateMetaCounts[pendingKey] = remaining
                        if (remaining > 0) return@runActor
                        val hadFailure = failedLateMetaPersist.remove(pendingKey) || !allPersisted
                        if (!committed || hadFailure) return@runActor
                        val latestRow = database.metaCacheDao().get(cacheKey)
                        val latestParsed = latestRow?.let { decodeMatchingMeta(it.metaJson, type, id) } ?: return@runActor
                        if (latestParsed.languageLookupPending) {
                            val cleared = latestParsed.copy(languageLookupPending = false)
                            database.metaCacheDao().upsert(
                                latestRow.copy(metaJson = json.encodeToString(MetaItem.serializer(), cleared)),
                            )
                        }
                    }
                },
            )
        } catch (t: Throwable) {
            primaryCommitted.complete(false)
            throw t
        }
        if (fresh != null) {
            var stored: MetaItem = fresh
            var languageEvidenceChanged = false
            var authoritativeRefresh = forceRefresh
            val ok = try {
                runActor {
                    val current = readStremioSessionInActor()
                    if (current.isUnreadable || current.key != startSession.key) return@runActor false
                    val latestRow = database.metaCacheDao().get(cacheKey)
                    val latestParsed = latestRow?.let { decodeMatchingMeta(it.metaJson, type, id) }
                    val overlappedWithFreshMeta = !forceRefresh &&
                        (lastMetaWriteSeq[cacheKey] ?: 0L) > startMetaSeq &&
                        latestRow != null &&
                        latestParsed != null &&
                        (now - latestRow.fetchedAtMs) <= metaCacheTtlMs
                    val freshHasExplicitLanguage = fresh.originalLanguage != null ||
                        (overlappedWithFreshMeta && !latestParsed.languageLookupPending && latestParsed.originalLanguage != null)
                    val replacedCarriedForward = overlappedWithFreshMeta &&
                        latestParsed.languageLookupPending &&
                        fresh.originalLanguage != null
                    if (overlappedWithFreshMeta) {
                        val baseLatest = if (replacedCarriedForward) latestParsed.copy(originalLanguage = null) else latestParsed
                        stored = baseLatest.mergeLanguageMetadata(stored)
                    } else if (stored.originalLanguage == null && latestParsed?.originalLanguage != null) {
                        stored = stored.copy(originalLanguage = latestParsed.originalLanguage)
                    }
                    authoritativeRefresh = forceRefresh || ((!overlappedWithFreshMeta || replacedCarriedForward) && latestParsed != null)
                    val thisPending = hasPendingLate && !freshHasExplicitLanguage
                    val anyPending = !freshHasExplicitLanguage && (thisPending || (pendingLateMetaCounts[pendingKey] ?: 0) > 0)
                    if (stored.languageLookupPending != anyPending) {
                        stored = stored.copy(languageLookupPending = anyPending)
                    }
                    stored = mergeFreshestCachedRatings(type, id, now, stored, metaRowFetchedAtMs = null)
                    val persistedAt = if (overlappedWithFreshMeta) maxOf(now, latestRow!!.fetchedAtMs) else now
                    database.metaCacheDao().upsert(MetaCacheEntity(cacheKey, type, id, json.encodeToString(MetaItem.serializer(), stored), persistedAt))
                    lastMetaWriteSeq[cacheKey] = metaWriteSeqCounter.incrementAndGet()
                    languageEvidenceChanged = if (latestParsed == null) {
                        stored.originalLanguage != null || stored.countryLanguage != null || stored.countryMetadataPresent
                    } else {
                        stored.originalLanguage != latestParsed.originalLanguage ||
                            stored.countryLanguage != latestParsed.countryLanguage ||
                            stored.countryMetadataPresent != latestParsed.countryMetadataPresent
                    }
                    if (thisPending) {
                        pendingLateMetaCounts[pendingKey] = (pendingLateMetaCounts[pendingKey] ?: 0) + 1
                        countedPending = true
                    } else if (freshHasExplicitLanguage) {
                        pendingLateMetaCounts.remove(pendingKey)
                        failedLateMetaPersist.remove(pendingKey)
                    }
                    true
                }
            } catch (t: Throwable) {
                primaryCommitted.complete(false)
                throw t
            }
            if (ok && (languageEvidenceChanged || (shown != null && stored != shown))) {
                metaUpdates.tryEmit(MetaUpdate(startSession.key?.userId, stored, authoritativeRefresh = authoritativeRefresh))
            }
            primaryCommitted.complete(ok)
            reportFresh(ok)
            return@withContext if (ok) stored else null
        }
        primaryCommitted.complete(false)
        if (runActor { val l = readStremioSessionInActor(); !l.isUnreadable && l.key == startSession.key }) parsed else null
    }

    // --- StreamRepository, SearchRepository, SubtitleRepository ---

    private suspend fun <T> runAddonFanOut(fetch: suspend (List<AddonDescriptor>) -> AddonFanOutResult<T>): AddonFanOutResult<T> {
        val snap = readStremioCoherentParallel<List<AddonDescriptor>?>(null) { getInstalledAddonsDirect() }
        if (snap.sessionChanged || snap.session.isUnreadable) return AddonFanOutResult(emptyList())
        val addons = snap.value ?: return AddonFanOutResult(emptyList())
        val result = fetch(addons)
        val live = runActor { readStremioSessionInActor() }
        return if (!live.isUnreadable && live.key == snap.session.key) result else AddonFanOutResult(emptyList())
    }

    private inner class DefaultStreamRepository : StreamRepository {
        override fun observeStreams(type: String, id: String): Flow<AddonStreamBatch> = flow {
            val nothing = AddonStreamBatch(AddonFanOutResult(emptyList()), complete = true)
            val snap = readStremioCoherentParallel<List<AddonDescriptor>?>(null) { getInstalledAddonsDirect() }
            val addons = snap.value
            if (snap.sessionChanged || snap.session.isUnreadable || addons == null) return@flow emit(nothing)
            emitAll(
                addonClient.fetchStreamsIncremental(addons, type, id).transformWhile { batch ->
                    val live = runActor { readStremioSessionInActor() }
                    val sameSession = !live.isUnreadable && live.key == snap.session.key
                    emit(if (sameSession) batch else nothing)
                    sameSession
                },
            )
        }

        override suspend fun getStreams(type: String, id: String): AddonFanOutResult<AddonStream> = runAddonFanOut { addonClient.fetchStreamsParallel(it, type, id) }
        override suspend fun resolveStreamUrl(source: StreamSource, serverConfig: RemoteServerConfig?): String = when (source) {
            is StreamSource.DirectHttp -> source.url
            is StreamSource.RemoteTorrent -> remoteServerClient.resolveTorrent(
                serverConfig ?: runActor { credentialsStore.getRemoteServerConfig() } ?: throw IllegalStateException("Remote streaming server is not configured"),
                source,
            ).url
        }
    }

    private inner class DefaultSearchRepository : SearchRepository {
        override suspend fun search(query: String, typeFilter: String?): AddonFanOutResult<MetaPreview> = runAddonFanOut {
            addonClient.searchCatalogsParallel(it, query, typeFilter, clockMs = clockMs)
        }

        override fun observeSearch(query: String, typeFilter: String?): Flow<List<MetaPreview>> = flow {
            val snap = readStremioCoherentParallel<List<AddonDescriptor>?>(null) { getInstalledAddonsDirect() }
            if (snap.sessionChanged || snap.session.isUnreadable) return@flow
            val addons = snap.value ?: return@flow
            addonClient.searchCatalogsIncremental(addons, query, typeFilter, clockMs = clockMs).collect { batch ->
                val live = runActor { readStremioSessionInActor() }
                if (!live.isUnreadable && live.key == snap.session.key) emit(batch)
            }
        }
    }

    private inner class DefaultSubtitleRepository : SubtitleRepository {
        override suspend fun getSubtitles(type: String, id: String, extra: Map<String, String>): AddonFanOutResult<ExternalSubtitle> =
            runAddonFanOut { addonClient.fetchSubtitlesParallel(it, type, id, extra) }

        override fun observeSubtitles(type: String, id: String, extra: Map<String, String>, perAddonTimeoutMs: Long?): Flow<List<ExternalSubtitle>> = flow {
            val snap = readStremioCoherentParallel<List<AddonDescriptor>?>(null) { getInstalledAddonsDirect() }
            if (snap.sessionChanged || snap.session.isUnreadable) return@flow
            val addons = snap.value ?: return@flow
            val upstream = if (perAddonTimeoutMs != null) addonClient.fetchSubtitlesIncremental(addons, type, id, extra, perAddonTimeoutMs)
            else addonClient.fetchSubtitlesIncremental(addons, type, id, extra)
            upstream.collect { batch ->
                val live = runActor { readStremioSessionInActor() }
                if (!live.isUnreadable && live.key == snap.session.key && batch.isNotEmpty()) emit(batch)
            }
        }

        override suspend fun loadExternalSubtitle(subtitle: ExternalSubtitle): SubtitleParseResult = addonClient.fetchAndParseSubtitle(subtitle)
        override fun selectSubtitleTrack(
            availableTracks: List<SubtitleTrackDescriptor>,
            subtitlesEnabledByUser: Boolean,
            preferredSubtitleLanguage: String?,
            activeAudioLanguage: String?,
            preferredAudioLanguage: String?,
        ): SubtitleSelectionResult = SubtitleTrackPolicy.selectTrack(
            availableTracks, subtitlesEnabledByUser, preferredSubtitleLanguage, activeAudioLanguage, preferredAudioLanguage,
        )
    }

    // --- LibraryRepository ---

    private inner class DefaultLibraryRepository : LibraryRepository {
        override fun observeLibrary(): Flow<List<StremioLibraryItem>> =
            observeStremioRows(observeLibrarySnapshots(), emptyList()) { it.activeItems }

        override fun observeContinueWatching(): Flow<List<StremioLibraryItem>> =
            observeStremioRows(
                stremioEpochRows {
                    database.libraryItemDao().observeContinueWatchingCandidates()
                        .map { rows -> LibrarySyncMerger.continueWatching(rows.mapNotNull { it.toDomain() }) }
                },
                emptyList(),
            ) { it }

        override fun observeItem(id: String): Flow<StremioLibraryItem?> =
            observeStremioRows(stremioEpochRows { database.libraryItemDao().observeById(id).map { it?.toDomain() } }, null) { it }

        override suspend fun syncWithRemote(): LibrarySyncOutcome {
            val start = runActor { readStremioSessionInActor() } as? StremioSessionState.SignedIn ?: return LibrarySyncOutcome(0)
            val remoteItems = accountClient.getLibraryItems(start.authKey, all = true)
            val synced = runActor {
                val current = readStremioSessionInActor()
                if (current !is StremioSessionState.SignedIn || current.key != start.key) return@runActor 0
                val existingMap = database.libraryItemDao().getAll().associateBy { it.id }
                val toUpsert = remoteItems.mapNotNull { remote ->
                    if (libraryLocks[remote.id]?.isLocked == true) return@mapNotNull null
                    val prev = existingMap[remote.id]
                    if (prev != null && (prev.mtimeEpochMs > remote.mtimeEpochMs || (prev.mtimeEpochMs == remote.mtimeEpochMs && prev.removed && !remote.removed))) return@mapNotNull null
                    val keepMirror = !remote.removed && prev != null && WatchlistKey.normalizeType(prev.type) == WatchlistKey.normalizeType(remote.type)
                    remote.toEntity(keepMirror && prev!!.velvetAddedMirror, if (keepMirror) prev!!.mirrorTraktAccountScope else null, if (keepMirror) prev!!.mirrorMatchedIdsJson else null)
                }
                database.withTransaction {
                    if (toUpsert.isNotEmpty()) database.libraryItemDao().upsertAll(toUpsert)
                    database.syncMetadataDao().upsert(SyncMetadataEntity(KEY_LAST_SYNC_MS, clockMs().toString(), clockMs()))
                }
                notifyAccountChangedInActor()
                toUpsert.size
            }
            return LibrarySyncOutcome(synced)
        }

        override suspend fun openPlaySession(item: MetaPreview, videoId: String, isNewPlay: Boolean): PlaySessionHandle {
            require(videoId.isNotBlank()) { "videoId is required" }
            when (WatchlistKey.normalizeType(item.type)) {
                "series" -> require(videoId != item.id) { "a series play must name the episode" }
                "movie" -> require(videoId == item.id) { "a movie play's videoId is the movie id" }
            }
            return runActorNonCancellable {
                playSessions.entries.removeAll { it.value.itemId == item.id }
                val id = ++nextPlaySessionId
                playSessions[id] = PlaySessionSlot(item.id, videoId, isNewPlay)
                PlaySessionHandle(id, stremioSessionGen, item, videoId, isNewPlay)
            }
        }

        private fun establishSessionInActor(slot: PlaySessionSlot, base: StremioLibraryItem?, pos: Long): EstablishedPlay {
            slot.established?.let { return it }
            val switched = base?.state?.videoId != null && base.state.videoId != slot.videoId
            val reset = if (slot.closed) switched else (slot.isNewPlay || switched)
            if (slot.closed) { slot.elapsedMs = 0L; slot.lastPositionMs = pos; slot.hasUncommittedSeek = false }
            return EstablishedPlay(
                timeWatchedBaselineMs = if (reset) 0L else (base?.state?.timeWatchedMs ?: 0L),
                overallTimeWatchedBaselineMs = base?.state?.overallTimeWatchedMs ?: 0L,
                completedInThisSession = if (reset) false else (base?.state?.flaggedWatched == 1),
                explicitlyMarkedWatched = false,
                resetPendingCommit = reset,
            ).also { slot.established = it }
        }

        private fun reestablishAfterExplicitMarkInActor(slot: PlaySessionSlot, committed: StremioLibraryItem, watched: Boolean) {
            if (slot.closed) return
            val wasUncommittedNew = slot.established?.resetPendingCommit ?: slot.isNewPlay
            val sameVideo = committed.state.videoId == slot.videoId
            slot.elapsedMs = 0L; slot.hasUncommittedSeek = false
            slot.established = if (watched) {
                EstablishedPlay(if (sameVideo && !wasUncommittedNew) committed.state.timeWatchedMs else 0L, committed.state.overallTimeWatchedMs, true, true, !sameVideo || wasUncommittedNew)
            } else {
                EstablishedPlay(0L, committed.state.overallTimeWatchedMs, false, false, true)
            }
        }

        private fun openSlotsInActor(itemId: String, videoId: String?) =
            playSessions.values.filter { it.itemId == itemId && (videoId == null || it.videoId == videoId) }

        private suspend fun episodeOrderNeedInActor(handleId: Long, item: MetaPreview, base: StremioLibraryItem?, durationMs: Long): EpisodeOrderNeed {
            val slot = playSessions[handleId] ?: return EpisodeOrderNeed.NONE
            if (slot.closed) return EpisodeOrderNeed.NONE
            val clampedDur = if (durationMs > 0L) durationMs else (base?.state?.durationMs ?: 0L)
            val switched = base?.state?.videoId != null && base.state.videoId != slot.videoId
            val willReset = slot.established?.resetPendingCommit ?: (slot.isNewPlay || switched)
            val alreadyFlagged = (!willReset && (base?.state?.flaggedWatched ?: 0) != 0) || (slot.established?.completedInThisSession == true)
            val baseTw = slot.established?.timeWatchedBaselineMs ?: if (willReset) 0L else (base?.state?.timeWatchedMs ?: 0L)
            val candTw = maxOf(if (willReset) 0L else (base?.state?.timeWatchedMs ?: 0L), baseTw + slot.elapsedMs)
            val willComplete = clampedDur > 0L && !alreadyFlagged && LibraryProgressCalculator.crossesWatchedThresholdInThisPlay(baseTw, candTw, clampedDur)
            if (!willComplete && !alreadyFlagged) return EpisodeOrderNeed.NONE
            val hasRow = database.metaCacheDao().get("${item.type}|${item.id}")
                ?.let { decodeMatchingMeta(it.metaJson, item.type, item.id) } != null
            if (getOrderedVideoIdsFromCache(item.type, item.id).contains(slot.videoId)) return EpisodeOrderNeed.NONE
            if (slot.episodeOrderFetched) return EpisodeOrderNeed.NONE
            if (slot.lastEpisodeOrderFailureMs?.let { clockMs() - it < EPISODE_ORDER_RETRY_SPACING_MS } == true) return EpisodeOrderNeed.NONE
            return if (!hasRow) EpisodeOrderNeed.FETCH else EpisodeOrderNeed.REFRESH
        }

        private suspend fun fetchEpisodeOrderIfNeeded(handleId: Long, item: MetaPreview, session: StremioSessionState, base: StremioLibraryItem?, durationMs: Long): Triple<MetaItem?, Boolean, Boolean> {
            if (!isSeries(item)) return Triple(null, false, false)
            val need = runActor { episodeOrderNeedInActor(handleId, item, base, durationMs) }
            if (need == EpisodeOrderNeed.NONE) return Triple(null, false, false)
            var fresh = false
            val (meta, failed) = try {
                fetchMetaForSession(item.type, item.id, need == EpisodeOrderNeed.REFRESH, expectedKey = session.key) { fresh = it } to false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null to true
            }
            runActorNonCancellable {
                playSessions[handleId]?.let { if (fresh) it.episodeOrderFetched = true else it.lastEpisodeOrderFailureMs = clockMs() }
            }
            return Triple(meta, true, failed)
        }

        private suspend fun episodeOrderInActor(item: MetaPreview, targetVideoId: String, fetched: MetaItem?): List<String> {
            if (!isSeries(item)) return emptyList()
            val fetchedOrder = fetched?.let { episodeWatchedOrder(it.videos) }.orEmpty()
            return if (fetchedOrder.contains(targetVideoId)) fetchedOrder else getOrderedVideoIdsFromCache(item.type, item.id).ifEmpty { fetchedOrder }
        }

        private fun ensureWatchedEpisodeBit(
            state: LibraryItemState,
            targetVideoId: String,
            orderedVideoIds: List<String>,
            metaAttempted: Boolean,
            metaFailed: Boolean,
            fetchedMeta: MetaItem?,
        ): Pair<LibraryItemState, LibraryWriteResult> {
            if (state.flaggedWatched != 1 || state.videoId != targetVideoId) return state to LibraryWriteResult.Saved
            if (orderedVideoIds.isEmpty()) {
                return state to LibraryWriteResult.SavedWithoutEpisodeBitfield(if (metaAttempted && (metaFailed || fetchedMeta == null)) "meta_unreachable" else "episode_order_unavailable")
            }
            if (!orderedVideoIds.contains(targetVideoId)) return state to LibraryWriteResult.SavedWithoutEpisodeBitfield("episode_order_unavailable")
            val bf = StremioWatchedBitfield.tryConstructAndResize(state.watchedBitfield, orderedVideoIds)
                ?: return state to LibraryWriteResult.SavedWithoutEpisodeBitfield("episode_order_changed")
            if (bf.getVideo(targetVideoId)) return state to LibraryWriteResult.Saved
            bf.setVideo(targetVideoId, true)
            return state.copy(watchedBitfield = bf.serialize()) to LibraryWriteResult.Saved
        }

        private fun upsertRowFromBase(item: MetaPreview, base: StremioLibraryItem?, state: LibraryItemState, now: Long, tempOnProgress: Boolean): StremioLibraryItem =
            base?.copy(
                name = item.name.ifBlank { base.name }, poster = item.poster ?: base.poster,
                mtimeEpochMs = maxOf(now, base.mtimeEpochMs + 1L),
                temp = if (tempOnProgress) base.temp || (base.removed && state.timeOffsetMs > 0L) else base.temp,
                state = state,
            ) ?: StremioLibraryItem(item.id, item.name, item.type, item.poster, item.posterShape, removed = true, temp = true, ctimeEpochMs = now, mtimeEpochMs = now, state = state)

        override suspend fun recordPlaybackProgress(handle: PlaySessionHandle, positionMs: Long, durationMs: Long, isSeek: Boolean): LibraryWriteResult {
            val item = handle.item
            var metaFetch = Triple<MetaItem?, Boolean, Boolean>(null, false, false)
            val res = executeOnlineStremioLibraryWrite(
                itemId = item.id, expectedSessionGeneration = handle.accountSessionGeneration, expectedType = item.type,
                beforeRemoteCheckInActor = { session, existingEntity ->
                    val slot = playSessions[handle.id]
                    if (slot == null || slot.closed) return@executeOnlineStremioLibraryWrite LibraryWriteResult.PlaySessionClosed
                    val now = clockMs()
                    val clampedPos = positionMs.coerceAtLeast(0L)
                    val prevPos = slot.lastPositionMs
                    slot.elapsedMs += if (isSeek || prevPos == null) 0L else (clampedPos - prevPos).coerceAtLeast(0L)
                    slot.lastPositionMs = clampedPos
                    if (isSeek) slot.hasUncommittedSeek = true
                    if (session !is StremioSessionState.SignedIn) return@executeOnlineStremioLibraryWrite null

                    val existing = existingEntity?.toDomain()
                    val switched = existing?.state?.videoId != null && existing.state.videoId != slot.videoId
                    val previewNew = slot.established?.resetPendingCommit ?: (slot.isNewPlay || switched)
                    val baseTw = slot.established?.timeWatchedBaselineMs ?: if (previewNew) 0L else (existing?.state?.timeWatchedMs ?: 0L)
                    val baseOw = slot.established?.overallTimeWatchedBaselineMs ?: (existing?.state?.overallTimeWatchedMs ?: 0L)
                    val preview = LibraryProgressCalculator.applyProgress(
                        prevState = existing?.state ?: LibraryItemState(), previousPlaybackPositionMs = prevPos,
                        positionMs = clampedPos, durationMs = durationMs, videoId = slot.videoId, nowEpochMs = now,
                        isSeek = isSeek || slot.hasUncommittedSeek, isNewPlaySession = previewNew,
                        sessionTimeWatchedTargetMs = baseTw + slot.elapsedMs, sessionOverallTimeWatchedTargetMs = baseOw + slot.elapsedMs,
                        alreadyCompletedInSession = slot.established?.completedInThisSession ?: false, playStartTimeWatchedMs = baseTw,
                    )
                    val withinWindow = slot.lastPushAttemptMs?.let { (now - it) < progressSyncIntervalMs } == true
                    val shouldPush = (preview.newlyCompleted && !(slot.lastAttemptFailed && withinWindow)) || isSeek || !withinWindow
                    if (!shouldPush) LibraryWriteResult.Throttled else { slot.lastPushAttemptMs = now; null }
                },
                beforeTransformOutsideActor = { session, base -> metaFetch = fetchEpisodeOrderIfNeeded(handle.id, item, session, base, durationMs) },
            ) { _, existingEntity, baseItem, now ->
                val slot = playSessions[handle.id]
                if (slot == null || slot.closed) return@executeOnlineStremioLibraryWrite OnlineLibraryTransformResult.Abort(LibraryWriteResult.PlaySessionClosed)
                val (fetchedMeta, metaAttempted, metaFailed) = metaFetch
                val orderedIds = episodeOrderInActor(item, slot.videoId, fetchedMeta)
                val clampedPos = positionMs.coerceAtLeast(0L)
                val est = establishSessionInActor(slot, baseItem, clampedPos)
                val prog = LibraryProgressCalculator.applyProgress(
                    prevState = baseItem?.state ?: LibraryItemState(), previousPlaybackPositionMs = slot.lastPositionMs,
                    positionMs = clampedPos, durationMs = durationMs, videoId = slot.videoId, nowEpochMs = now,
                    orderedVideoIds = orderedIds, isSeek = isSeek || slot.hasUncommittedSeek, isNewPlaySession = est.resetPendingCommit,
                    sessionTimeWatchedTargetMs = est.timeWatchedBaselineMs + slot.elapsedMs,
                    sessionOverallTimeWatchedTargetMs = est.overallTimeWatchedBaselineMs + slot.elapsedMs,
                    alreadyCompletedInSession = est.completedInThisSession, playStartTimeWatchedMs = est.timeWatchedBaselineMs,
                )
                val (finalState, successRes) = if (isSeries(item)) {
                    ensureWatchedEpisodeBit(prog.state, slot.videoId, orderedIds, metaAttempted, metaFailed, fetchedMeta)
                } else {
                    prog.state to LibraryWriteResult.Saved
                }
                val updated = upsertRowFromBase(item, baseItem, finalState, now, tempOnProgress = true)
                OnlineLibraryTransformResult.Write(
                    OnlineLibraryTransformOutcome(
                        updated, inheritedMirror(existingEntity, updated.type),
                        onCommitInActor = {
                            est.resetPendingCommit = false; slot.hasUncommittedSeek = false
                            if (finalState.flaggedWatched == 1) est.completedInThisSession = true
                            slot.lastPositionMs = prog.lastPlaybackPositionMs; slot.lastAttemptFailed = false
                        },
                        successResult = successRes,
                    ),
                )
            }
            if (res == LibraryWriteResult.Offline) runActorNonCancellable { playSessions[handle.id]?.lastAttemptFailed = true }
            return res
        }

        override suspend fun finishPlaybackSession(handle: PlaySessionHandle, positionMs: Long, durationMs: Long): LibraryWriteResult {
            val item = handle.item
            var metaFetch = Triple<MetaItem?, Boolean, Boolean>(null, false, false)
            return executeOnlineStremioLibraryWrite(
                itemId = item.id, expectedSessionGeneration = handle.accountSessionGeneration, expectedType = item.type,
                beforeRemoteCheckInActor = { session, _ ->
                    val slot = playSessions[handle.id] ?: return@executeOnlineStremioLibraryWrite LibraryWriteResult.PlaySessionClosed
                    if (slot.closed) return@executeOnlineStremioLibraryWrite LibraryWriteResult.Saved
                    val clampedPos = positionMs.coerceAtLeast(0L)
                    slot.lastPositionMs?.let { slot.elapsedMs += (clampedPos - it).coerceAtLeast(0L) }
                    slot.lastPositionMs = clampedPos
                    if (session is StremioSessionState.SignedIn) slot.lastPushAttemptMs = clockMs()
                    null
                },
                beforeTransformOutsideActor = { session, base -> metaFetch = fetchEpisodeOrderIfNeeded(handle.id, item, session, base, durationMs) },
            ) { _, existingEntity, baseItem, now ->
                val slot = playSessions[handle.id] ?: return@executeOnlineStremioLibraryWrite OnlineLibraryTransformResult.Abort(LibraryWriteResult.PlaySessionClosed)
                if (slot.closed) return@executeOnlineStremioLibraryWrite OnlineLibraryTransformResult.NoOp
                val (fetchedMeta, metaAttempted, metaFailed) = metaFetch
                val orderedIds = episodeOrderInActor(item, slot.videoId, fetchedMeta)
                val clampedPos = positionMs.coerceAtLeast(0L)
                val est = establishSessionInActor(slot, baseItem, clampedPos)
                val ended = LibraryProgressCalculator.applyPlaybackEnded(
                    prevState = baseItem?.state ?: LibraryItemState(videoId = slot.videoId), positionMs = clampedPos,
                    durationMs = durationMs, nowEpochMs = now, explicitlyMarkedWatchedInPlay = est.explicitlyMarkedWatched,
                    videoId = slot.videoId, orderedVideoIds = orderedIds, isNewPlaySession = est.resetPendingCommit,
                    sessionTimeWatchedTargetMs = est.timeWatchedBaselineMs + slot.elapsedMs,
                    sessionOverallTimeWatchedTargetMs = est.overallTimeWatchedBaselineMs + slot.elapsedMs,
                    alreadyCompletedInSession = est.completedInThisSession, hasPendingSeek = slot.hasUncommittedSeek,
                    playStartTimeWatchedMs = est.timeWatchedBaselineMs,
                )
                val (finalState, successRes) = if (isSeries(item)) {
                    ensureWatchedEpisodeBit(ended, slot.videoId, orderedIds, metaAttempted, metaFailed, fetchedMeta)
                } else {
                    ended to LibraryWriteResult.Saved
                }
                val updated = upsertRowFromBase(item, baseItem, finalState, now, tempOnProgress = true)
                OnlineLibraryTransformResult.Write(
                    OnlineLibraryTransformOutcome(
                        updated, inheritedMirror(existingEntity, updated.type),
                        onCommitInActor = { slot.closed = true; slot.lastAttemptFailed = false },
                        successResult = successRes,
                    ),
                )
            }
        }

        override suspend fun markWatched(item: MetaPreview, watched: Boolean, videoId: String?): LibraryWriteResult {
            if (videoId != null && videoId != item.id) return markEpisodeWatched(item, videoId, emptyList(), watched)
            return executeOnlineStremioLibraryWrite(itemId = item.id, expectedType = item.type) { _, existingEntity, baseItem, now ->
                val prev = baseItem?.state ?: LibraryItemState()
                val targetVideoId = videoId ?: prev.videoId ?: item.id
                val nextState = if (watched) {
                    prev.copy(timesWatched = (prev.timesWatched + 1).coerceAtLeast(1), flaggedWatched = 1, timeOffsetMs = 0L, lastWatchedEpochMs = now, videoId = targetVideoId)
                } else {
                    prev.copy(timesWatched = 0, flaggedWatched = 0, watchedBitfield = if (videoId == null) null else prev.watchedBitfield, videoId = videoId ?: prev.videoId)
                }
                val updated = upsertRowFromBase(item, baseItem, nextState, now, tempOnProgress = false)
                OnlineLibraryTransformResult.Write(
                    OnlineLibraryTransformOutcome(
                        updated, inheritedMirror(existingEntity, updated.type),
                        onCommitInActor = { openSlotsInActor(item.id, videoId?.let { targetVideoId }).forEach { reestablishAfterExplicitMarkInActor(it, updated, watched) } },
                    ),
                )
            }
        }

        override suspend fun markEpisodeWatched(item: MetaPreview, videoId: String, orderedVideoIds: List<String>, watched: Boolean): LibraryWriteResult {
            val startSession = runActor { readStremioSessionInActor() }
            if (startSession.isUnreadable) return LibraryWriteResult.NotSaved("credentials_unreadable")
            val startKey = startSession.key!!

            var metaFailed = false
            suspend fun fetchOrder(force: Boolean): MetaItem? = try {
                fetchMetaForSession(item.type, item.id, force, expectedKey = startKey)
            } catch (e: CancellationException) { throw e } catch (_: Exception) { metaFailed = true; null }

            var fetchedMeta = fetchOrder(false)
            if (fetchedMeta != null && !episodeWatchedOrder(fetchedMeta.videos).contains(videoId)) fetchOrder(true)?.let { fetchedMeta = it }
            val metaOrder = fetchedMeta?.let { episodeWatchedOrder(it.videos) }.orEmpty()
            if (!runActor { val l = readStremioSessionInActor(); !l.isUnreadable && l.key == startKey }) return LibraryWriteResult.SessionChanged

            val refusalAfterType: LibraryWriteResult? = when {
                orderedVideoIds.isEmpty() && (metaFailed || fetchedMeta == null) -> LibraryWriteResult.Offline
                orderedVideoIds.isEmpty() && (metaOrder.isEmpty() || !metaOrder.contains(videoId)) -> LibraryWriteResult.NotSaved("episode_order_unavailable")
                orderedVideoIds.isNotEmpty() && !orderedVideoIds.contains(videoId) -> LibraryWriteResult.NotSaved("episode_order_unavailable")
                else -> null
            }
            val effectiveOrder = orderedVideoIds.ifEmpty { metaOrder }

            return executeOnlineStremioLibraryWrite(itemId = item.id, expectedSessionKey = startKey, expectedType = item.type) { _, existingEntity, baseItem, now ->
                if (refusalAfterType != null) return@executeOnlineStremioLibraryWrite OnlineLibraryTransformResult.Abort(refusalAfterType)
                val currentItem = baseItem ?: StremioLibraryItem(item.id, item.name, item.type, item.poster, item.posterShape, removed = true, temp = true, ctimeEpochMs = now, mtimeEpochMs = now)
                val hasBitfield = !currentItem.state.watchedBitfield.isNullOrBlank()
                if (hasBitfield) {
                    if (metaOrder.isEmpty()) return@executeOnlineStremioLibraryWrite OnlineLibraryTransformResult.Abort(if (metaFailed || fetchedMeta == null) LibraryWriteResult.Offline else LibraryWriteResult.NotSaved("episode_order_unavailable"))
                    if (effectiveOrder != metaOrder) return@executeOnlineStremioLibraryWrite OnlineLibraryTransformResult.Abort(LibraryWriteResult.NotSaved("incompatible_episode_order"))
                } else if (metaOrder.isNotEmpty() && effectiveOrder != metaOrder) {
                    return@executeOnlineStremioLibraryWrite OnlineLibraryTransformResult.Abort(LibraryWriteResult.NotSaved("incompatible_episode_order"))
                }
                if (StremioWatchedBitfield.tryConstructAndResize(currentItem.state.watchedBitfield, effectiveOrder) == null) {
                    return@executeOnlineStremioLibraryWrite OnlineLibraryTransformResult.Abort(LibraryWriteResult.NotSaved(if (hasBitfield && effectiveOrder == metaOrder) "episode_order_changed" else "incompatible_episode_order"))
                }
                val updated = currentItem.copy(
                    name = item.name.ifBlank { currentItem.name }, poster = item.poster ?: currentItem.poster,
                    mtimeEpochMs = maxOf(now, currentItem.mtimeEpochMs + 1L),
                    state = LibraryProgressCalculator.applyMarkEpisodeWatched(currentItem.state, videoId, effectiveOrder, watched, now),
                )
                OnlineLibraryTransformResult.Write(
                    OnlineLibraryTransformOutcome(
                        updated, inheritedMirror(existingEntity, updated.type),
                        onCommitInActor = { openSlotsInActor(item.id, videoId).forEach { reestablishAfterExplicitMarkInActor(it, updated, watched) } },
                    ),
                )
            }
        }

        override suspend fun removeFromLibrary(type: String, itemId: String): LibraryWriteResult =
            executeOnlineStremioLibraryWrite(itemId = itemId, expectedType = type) { _, existingEntity, baseItem, now ->
                val clearItemState = {
                    openSlotsInActor(itemId, null).forEach { slot ->
                        if (!slot.closed) {
                            slot.established = null; slot.elapsedMs = 0L; slot.lastPositionMs = null
                            slot.hasUncommittedSeek = false; slot.lastPushAttemptMs = null; slot.lastAttemptFailed = false
                        }
                    }
                }
                if (baseItem == null) {
                    return@executeOnlineStremioLibraryWrite if (existingEntity != null) {
                        OnlineLibraryTransformResult.LocalOnlyCommit { database.libraryItemDao().deleteById(itemId); clearItemState() }
                    } else {
                        OnlineLibraryTransformResult.NoOp
                    }
                }
                OnlineLibraryTransformResult.Write(
                    OnlineLibraryTransformOutcome(
                        baseItem.copy(removed = true, temp = false, mtimeEpochMs = maxOf(now, baseItem.mtimeEpochMs + 1L)),
                        MirrorMetadata(false, null, null),
                        onCommitInActor = { clearItemState() },
                    ),
                )
            }
    }

    // --- WatchlistRepository (UI = Room cache overlaid with pending account-stamped intents) ---

    private inner class DefaultWatchlistRepository : WatchlistRepository {
        @OptIn(ExperimentalCoroutinesApi::class)
        override fun observeWatchlist(): Flow<List<WatchlistItem>> =
            accountRevision.map { runActor { readTraktSessionInActor() is TraktSessionState.Connected } }.distinctUntilChanged()
                .flatMapLatest { traktConnected -> observeWatchlistRows(if (traktConnected) flowOf(null) else observeLibrarySnapshots()) }
                .flowOn(Dispatchers.IO)

        /** [library] is the disconnected fallback's source; null while Trakt is connected, so library writes wake nothing. */
        private fun observeWatchlistRows(library: Flow<EpochRows<LibrarySnapshot>?>): Flow<List<WatchlistItem>> =
            combine(accountRevision, database.watchlistDao().observeAll(), library, database.offlineMutationDao().observePendingCount()) { _, _, fallback, _ ->
                runActor {
                    val trakt = readTraktSessionInActor()
                    val stremio = readStremioSessionInActor()
                    if (trakt.isUnreadable || stremio.isUnreadable) return@runActor Current(emptyList())
                    if (trakt !is TraktSessionState.Connected) {
                        // Skipped rows are superseded: by the current epoch's rows, or by the switch to the fallback source.
                        return@runActor fallback?.takeIf { it.epoch == stremioDataEpoch.value }
                            ?.let { Current(WatchlistSyncEngine.fallbackWatchlistFromStremioLibrary(it.rows.activeItems)) }
                    }
                    val merged = LinkedHashMap<WatchlistKey, WatchlistItem>()
                    database.watchlistDao().getAll().mapNotNull { it.toDomain() }.forEach { merged[it.key] = it }
                    for (row in database.offlineMutationDao().getPendingForAccount(trakt.accountScope).filter { it.mutationType in OfflineMutationTypes.TRAKT_WATCHLIST_TYPES }) {
                        val m = row.decodeWatchlistMutation() ?: continue
                        if (m.stremioOwnerKnown && m.stremioUserId != stremioOwnerInMemory) continue
                        val key = WatchlistKey.of(m.type, m.itemId)
                        if (m.add) merged.putIfAbsent(key, WatchlistItem(key.contentId, key.type, m.title ?: key.contentId, poster = m.poster, ids = m.ids, listedAtEpochMs = m.createdAtEpochMs, source = WatchlistSource.TRAKT))
                        else merged.remove(key)
                    }
                    Current(merged.values.sortedByDescending { it.listedAtEpochMs })
                }
            }.filterNotNull().map { it.value }

        override fun observeIsOnWatchlist(type: String, id: String): Flow<Boolean> =
            WatchlistKey.of(type, id).let { key -> observeWatchlist().map { list -> list.any { it.key == key } } }

        private fun PersonalListEntity.toDomain() = PersonalList(id, slug, name, description, itemCount, updatedAtEpochMs, enabledOnHome)

        override fun observePersonalLists(): Flow<List<PersonalList>> =
            observeTraktConnectedFlow(database.personalListDao().observeLists(), emptyList()) { database.personalListDao().getLists().map { it.toDomain() } }

        override fun observeHomePersonalLists(): Flow<List<PersonalList>> =
            observeTraktConnectedFlow(database.personalListDao().observeHomeLists(), emptyList()) { database.personalListDao().getLists().filter { it.enabledOnHome }.map { it.toDomain() } }

        override fun observePersonalListItems(listId: String): Flow<List<PersonalListItem>> =
            observeTraktConnectedFlow(database.personalListDao().observeItems(listId), emptyList()) { entities ->
                entities.mapNotNull { runCatching { json.decodeFromString(PersonalListItem.serializer(), it.itemJson) }.getOrNull() }
            }

        override suspend fun toggleWatchlist(item: MetaPreview, add: Boolean, explicitIds: TraktMediaIds?): WatchlistToggleResult {
            val key = WatchlistKey.of(item.type, item.id)
            val origin = runActor { captureSessionInActor() }
            var enqueuedRowId: Long? = null
            var pendingRemoveRowId: Long? = null
            var trackedWaiter: WaiterPin? = null
            var traktCommitFailure: WatchlistToggleResult? = null
            var startTrakt: TraktSessionState.Connected? = null
            var activeStremioKey: StremioSessionKey? = null
            var disconnectedPin: Pair<String, String>? = null
            var supersededThroughRowId: Long? = null

            try {
                // Step 1: Under item's library lock, validate/defer/write Stremio + enqueue Trakt intent atomically.
                val preResult: WatchlistToggleResult? = libraryMutex(item.id).withLock {
                    val step = runActorNonCancellable {
                        val live = captureSessionInActor()
                        if (origin.stremioChanged(live) || origin.traktChanged(live)) return@runActorNonCancellable WatchlistToggleResult.SessionChanged
                        if (live.trakt.isUnreadable) return@runActorNonCancellable WatchlistToggleResult.NotSaved("credentials_unreadable")
                        if (live.stremio.isUnreadable) {
                            if (live.trakt is TraktSessionState.Connected) {
                                val now = clockMs()
                                val deferred = DeferredWatchlistToggle(item, add, explicitIds, live.stremioOwner, live.stremioOwnerKnown, now)
                                database.withTransaction {
                                    database.offlineMutationDao().deleteByDedupeKey(live.trakt.accountScope, OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE, key.storageKey)
                                    database.offlineMutationDao().insert(
                                        OfflineMutationEntity(
                                            accountScope = live.trakt.accountScope, mutationType = OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE,
                                            dedupeKey = key.storageKey, payloadJson = json.encodeToString(DeferredWatchlistToggle.serializer(), deferred), createdAtMs = now,
                                        ),
                                    )
                                }
                                notifyAccountChangedInActor()
                                return@runActorNonCancellable WatchlistToggleResult.QueuedOffline
                            }
                            return@runActorNonCancellable WatchlistToggleResult.NotSaved("credentials_unreadable")
                        }
                        startTrakt = live.trakt as? TraktSessionState.Connected
                        if (live.trakt is TraktSessionState.Disconnected) {
                            live.trakt.key.accountScope?.let { scope ->
                                supersededThroughRowId = database.offlineMutationDao()
                                    .findLatestForDedupeKey(scope, watchlistQueueTypes, key.storageKey)?.id
                                val pin = scope to key.storageKey
                                inFlightDisconnectedWatchlistToggles[pin] = (inFlightDisconnectedWatchlistToggles[pin] ?: 0) + 1
                                disconnectedPin = pin
                            }
                        }
                        activeStremioKey = live.stremio.key!!
                        null
                    }
                    if (step != null) return@withLock step

                    val stremioRes = executeStremioWatchlistPartLocked(
                        item, add, explicitIds, key, activeStremioKey!!, startTrakt, deferredRowId = null,
                        onRowReady = { rowId, isExistingPendingRemove ->
                            if (isExistingPendingRemove) pendingRemoveRowId = rowId else enqueuedRowId = rowId
                            val sk = startTrakt?.let { it.accountScope to key.storageKey }
                            if (trackedWaiter?.rowId != rowId) {
                                trackedWaiter?.let { releaseRowWaiterInActor(it) }
                                trackedWaiter = retainRowWaiterInActor(rowId, sk)
                            }
                        },
                        onTraktCommitFailure = { traktCommitFailure = it },
                        onDisconnectedCommitInActor = disconnectedPin?.let { (scope, dedupeKey) ->
                            supersededThroughRowId?.let { maxId ->
                                {
                                    for (type in watchlistQueueTypes) {
                                        database.offlineMutationDao().deleteByDedupeKeyUpToId(scope, type, dedupeKey, maxId)
                                    }
                                    // The cached watchlist may still reflect the superseded intent.
                                    database.syncMetadataDao().deleteByKey(KEY_TRAKT_ACTIVITIES)
                                }
                            }
                        },
                    )
                    if (stremioRes == LibraryWriteResult.NotSaved(UNMAPPED_FOR_TRAKT)) return@withLock WatchlistToggleResult.UnmappedForTrakt(item.id)
                    if (stremioRes !is LibraryWriteResult.Saved && stremioRes !is LibraryWriteResult.SavedWithoutEpisodeBitfield && stremioRes !is LibraryWriteResult.Throttled) {
                        return@withLock mapToggleWatchlistResult(item.id, stremioRes, null)
                    }
                    traktCommitFailure
                }
                if (preResult != null) return preResult

                val trakt = startTrakt ?: return WatchlistToggleResult.Synced
                val targetRowId = enqueuedRowId ?: pendingRemoveRowId
                if (targetRowId == null) {
                    return runActorNonCancellable {
                        val live = readTraktSessionInActor()
                        when {
                            live !is TraktSessionState.Connected || live.key != trakt.key -> WatchlistToggleResult.SessionChanged
                            hasPendingWatchlistIntentInActor(trakt.accountScope, key.storageKey) -> WatchlistToggleResult.QueuedOffline
                            else -> WatchlistToggleResult.Synced
                        }
                    }
                }
                val waiter = trackedWaiter?.waiter

                // Step 2: Flush through the ONE serialized flusher (outside libraryMutex -> zero lock cycles).
                // Derive result structurally from queue state + recorded per-key outcome: Synced ONLY when
                // the server confirmed the latest intent; QueuedOffline while pending; exact failure on rejection/drop.
                val sendRes = queueMutex.withLock {
                    var raw = if (waiter != null && waiter.deferred.isCompleted) {
                        waiter.deferred.await()
                    } else {
                        drainWatchlistLocked(trakt.key, upToRowId = targetRowId)
                            ?: if (waiter != null && waiter.deferred.isCompleted) waiter.deferred.await()
                            else TraktMutationSendResult.ALREADY_HANDLED
                    }
                    if (raw == TraktMutationSendResult.ALREADY_HANDLED) {
                        val replacement = runActorNonCancellable {
                            val live = readTraktSessionInActor()
                            if (live is TraktSessionState.Connected && live.key == trakt.key) latestWatchlistRowInActor(trakt.accountScope, key.storageKey) else null
                        }
                        if (replacement != null && replacement.id > targetRowId) {
                            raw = drainWatchlistLocked(trakt.key, upToRowId = replacement.id) ?: TraktMutationSendResult.ALREADY_HANDLED
                        }
                    }
                    runActorNonCancellable {
                        val live = readTraktSessionInActor()
                        when {
                            live !is TraktSessionState.Connected || live.key != trakt.key -> TraktMutationSendResult.SESSION_CHANGED
                            hasPendingWatchlistIntentInActor(trakt.accountScope, key.storageKey) ->
                                if (raw == TraktMutationSendResult.SUCCEEDED || raw == TraktMutationSendResult.ALREADY_HANDLED) TraktMutationSendResult.QUEUED_OFFLINE else raw
                            raw == TraktMutationSendResult.ALREADY_HANDLED -> {
                                val last = lastWatchlistOutcomes[trakt.accountScope to key.storageKey]
                                if (last != null && last.rowId >= targetRowId) last.result
                                else TraktMutationSendResult.Rejected("intent_dropped")
                            }
                            else -> raw
                        }
                    }
                }
                return mapToggleWatchlistResult(item.id, LibraryWriteResult.Saved, sendRes)
            } finally {
                disconnectedPin?.let { pin ->
                    runActorNonCancellable {
                        val count = inFlightDisconnectedWatchlistToggles.getValue(pin)
                        if (count == 1) inFlightDisconnectedWatchlistToggles.remove(pin)
                        else inFlightDisconnectedWatchlistToggles[pin] = count - 1
                    }
                }
                trackedWaiter?.let { pin -> runActorNonCancellable { releaseRowWaiterInActor(pin) } }
            }
        }

        /** Executes Stremio GET/PUT + atomic Room & Trakt-intent commit while caller holds [libraryMutex]. */
        suspend fun executeStremioWatchlistPartLocked(
            item: MetaPreview,
            add: Boolean,
            explicitIds: TraktMediaIds?,
            key: WatchlistKey,
            expectedStremioKey: StremioSessionKey,
            startTrakt: TraktSessionState.Connected?,
            deferredRowId: Long?,
            onRowReady: (Long, Boolean) -> Unit,
            onTraktCommitFailure: (WatchlistToggleResult) -> Unit,
            onDeferredCancelled: (() -> Unit)? = null,
            onDisconnectedCommitInActor: (suspend () -> Unit)? = null,
        ): LibraryWriteResult = executeOnlineStremioLibraryWriteLocked(
            itemId = item.id, pinnedKey = expectedStremioKey, expectedType = item.type,
            beforeRemoteCheckInActor = if (deferredRowId != null) {
                { _, _ ->
                    if (database.offlineMutationDao().findById(deferredRowId)?.mutationType != OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE) {
                        LibraryWriteResult.NotSaved(STALE_DEFERRED_ROW)
                    } else null
                }
            } else null,
        ) { _, liveExisting, baseItem, now ->
            if (deferredRowId != null && database.offlineMutationDao().findById(deferredRowId)?.mutationType != OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE) {
                return@executeOnlineStremioLibraryWriteLocked OnlineLibraryTransformResult.Abort(LibraryWriteResult.NotSaved(STALE_DEFERRED_ROW))
            }
            val storedRow = if (startTrakt != null) database.watchlistDao().getById(key.storageKey)?.toDomain() else null
            if (!add && startTrakt != null && storedRow == null) {
                // Retain any pending remove's waiter BEFORE Stremio PUT so a concurrent HTTP 423 cannot slip past.
                val liveTraktPre = readTraktSessionInActor()
                if (liveTraktPre is TraktSessionState.Connected && liveTraktPre.key == startTrakt.key) {
                    database.offlineMutationDao().findByDedupeKey(liveTraktPre.accountScope, OfflineMutationTypes.TRAKT_WATCHLIST_REMOVE, key.storageKey)?.id?.let { onRowReady(it, true) }
                }
                val cancelDeferred: suspend () -> Unit = {
                    val liveTrakt = readTraktSessionInActor()
                    when {
                        liveTrakt.isUnreadable -> onTraktCommitFailure(WatchlistToggleResult.NotSaved("credentials_unreadable"))
                        liveTrakt !is TraktSessionState.Connected || liveTrakt.key != startTrakt.key -> onTraktCommitFailure(WatchlistToggleResult.SessionChanged)
                        else -> {
                            if (deferredRowId != null) {
                                if (database.offlineMutationDao().deleteByIdAndType(deferredRowId, OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE) > 0) {
                                    onDeferredCancelled?.invoke()
                                }
                            } else {
                                database.offlineMutationDao().deleteByDedupeKey(liveTrakt.accountScope, OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE, key.storageKey)
                            }
                            database.offlineMutationDao().findByDedupeKey(liveTrakt.accountScope, OfflineMutationTypes.TRAKT_WATCHLIST_REMOVE, key.storageKey)?.id?.let { onRowReady(it, true) }
                            notifyAccountChangedInActor()
                        }
                    }
                }
                if (baseItem == null || baseItem.removed) return@executeOnlineStremioLibraryWriteLocked OnlineLibraryTransformResult.LocalOnlyCommit(cancelDeferred)
                val subPlan = WatchlistSyncEngine.buildTogglePlan(item, false, true, baseItem, now, explicitIds)
                return@executeOnlineStremioLibraryWriteLocked OnlineLibraryTransformResult.Write(OnlineLibraryTransformOutcome(subPlan.stremioLibraryMutation, MirrorMetadata(false, null, null), cancelDeferred))
            }

            val sendIds = if (!add && storedRow?.ids?.hasAnyTraktMappableId() == true) storedRow.ids else explicitIds
            val subPlan = WatchlistSyncEngine.buildTogglePlan(item, add, startTrakt != null, baseItem, now, sendIds)
            if (subPlan.unmappedForTrakt) return@executeOnlineStremioLibraryWriteLocked OnlineLibraryTransformResult.Abort(LibraryWriteResult.NotSaved(UNMAPPED_FOR_TRAKT))
            val sendMutation = subPlan.traktMutation?.copy(itemId = key.contentId, type = key.type, title = item.name, poster = item.poster)
            val mirror = when {
                subPlan.markAsVelvetAddedMirror && startTrakt != null -> MirrorMetadata(true, startTrakt.accountScope, sendMutation?.ids?.let { json.encodeToString(TraktMediaIds.serializer(), it) })
                !add -> MirrorMetadata(false, null, null)
                else -> inheritedMirror(liveExisting, item.type)
            }
            val traktCommit: (suspend () -> Unit)? = if (startTrakt != null && sendMutation != null) {
                {
                    val liveTrakt = readTraktSessionInActor()
                    if (liveTrakt.isUnreadable) {
                        onTraktCommitFailure(WatchlistToggleResult.NotSaved("credentials_unreadable"))
                        database.libraryItemDao().setVelvetAddedMirror(item.id, false, null, null)
                    } else if (liveTrakt !is TraktSessionState.Connected || liveTrakt.key != startTrakt.key) {
                        onTraktCommitFailure(WatchlistToggleResult.SessionChanged)
                        database.libraryItemDao().setVelvetAddedMirror(item.id, false, null, null)
                    } else {
                        val traktNow = clockMs()
                        val scope = liveTrakt.accountScope
                        readStremioSessionInActor()
                        val mutType = if (add) OfflineMutationTypes.TRAKT_WATCHLIST_ADD else OfflineMutationTypes.TRAKT_WATCHLIST_REMOVE
                        val payload = json.encodeToString(TraktWatchlistMutation.serializer(), sendMutation.copy(stremioUserId = stremioOwnerInMemory, stremioOwnerKnown = stremioOwnerKnown))
                        recordWatchlistIntentInActor(key, add, sendMutation.ids)
                        if (add) database.watchlistDao().upsert(WatchlistItem(key.contentId, key.type, item.name, poster = item.poster, ids = sendMutation.ids, listedAtEpochMs = traktNow, source = WatchlistSource.TRAKT).toEntity())
                        else database.watchlistDao().deleteById(key.storageKey)

                        if (deferredRowId != null) {
                            if (deferredRowId > 1L) watchlistQueueTypes.forEach { database.offlineMutationDao().deleteByDedupeKeyUpToId(scope, it, key.storageKey, deferredRowId - 1L) }
                            if (database.offlineMutationDao().promoteInPlace(deferredRowId, OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE, mutType, payload, traktNow) > 0) onRowReady(deferredRowId, false)
                        } else {
                            watchlistQueueTypes.forEach { database.offlineMutationDao().deleteByDedupeKey(scope, it, key.storageKey) }
                            onRowReady(database.offlineMutationDao().insert(OfflineMutationEntity(accountScope = scope, mutationType = mutType, dedupeKey = key.storageKey, payloadJson = payload, createdAtMs = traktNow)), false)
                        }
                    }
                }
            } else onDisconnectedCommitInActor
            OnlineLibraryTransformResult.Write(OnlineLibraryTransformOutcome(subPlan.stremioLibraryMutation, mirror, traktCommit))
        }

        override suspend fun setPersonalListEnabledOnHome(listId: String, enabled: Boolean) {
            runActor {
                if (readTraktSessionInActor() !is TraktSessionState.Connected) return@runActor
                database.personalListDao().setEnabledOnHome(listId, enabled)
                notifyAccountChangedInActor()
            }
        }

        override suspend fun syncWatchlistAndLists(forceRefresh: Boolean): WatchlistSyncOutcome {
            queueMutex.withLock {
                val trakt = runActor { readTraktSessionInActor() as? TraktSessionState.Connected }
                if (trakt != null) drainWatchlistLocked(trakt.key)
            }
            data class SyncStart(val trakt: TraktSessionState, val stremio: StremioSessionState, val startEpoch: Long, val savedFp: String?, val ownedMirrors: Map<String, Long>)
            val snap = runActor {
                val trakt = readTraktSessionInActor()
                val mirrors = if (trakt is TraktSessionState.Connected) database.libraryItemDao().getVelvetAddedMirrorsForAccount(trakt.accountScope).associate { it.id to it.mtimeEpochMs } else emptyMap()
                SyncStart(trakt, readStremioSessionInActor(), watchlistMutationEpoch, database.syncMetadataDao().get(KEY_TRAKT_ACTIVITIES)?.value, mirrors)
            }
            val startTrakt = snap.trakt as? TraktSessionState.Connected ?: return WatchlistSyncOutcome(0, 0)
            val validTrakt = requireValidTraktSession(startTrakt.key) ?: return WatchlistSyncOutcome(0, 0)
            data class SyncPayload(val fp: String?, val wl: List<WatchlistItem>, val lists: List<PersonalList>, val items: Map<String, List<PersonalListItem>>, val skipped: WatchlistSyncOutcome? = null)
            val payload = try {
                withTraktSession(validTrakt, retryRead = true) { session ->
                    val creds = session.credentials
                    val token = session.token.accessToken
                    val activities = try {
                        traktClient.getLastActivities(creds, token)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: TraktSessionInvalidatedException) {
                        throw e
                    } catch (e: TraktApiException) {
                        if (e.httpStatus == 401) throw e
                        null
                    } catch (_: Exception) {
                        null
                    }
                    val activityFp = activities?.let { listOf(it.moviesWatchlistedAtIso.orEmpty(), it.showsWatchlistedAtIso.orEmpty(), it.listsUpdatedAtIso.orEmpty()).joinToString("|") }
                    if (!forceRefresh && activityFp != null && activityFp == snap.savedFp) {
                        val skipped = runActor {
                            if (readTraktSessionInActor().key != startTrakt.key) WatchlistSyncOutcome(0, 0)
                            else WatchlistSyncOutcome(database.watchlistDao().getAll().size, database.personalListDao().getLists().size, skippedUnchangedByLastActivities = true)
                        }
                        return@withTraktSession SyncPayload(activityFp, emptyList(), emptyList(), emptyMap(), skipped)
                    }
                    val wl = traktClient.getWatchlist(creds, token)
                    val lists = traktClient.getPersonalLists(creds, token)
                    // Commit the activity fingerprint only with a complete snapshot.
                    val listItems = lists.associate { list ->
                        list.id to traktClient.getPersonalListItems(creds, token, list.id)
                    }
                    SyncPayload(activityFp, wl, lists, listItems)
                }
            } catch (_: TraktSessionInvalidatedException) {
                return WatchlistSyncOutcome(0, 0)
            }
            payload.skipped?.let { return it }
            val fp = payload.fp; val traktWatchlist = payload.wl; val remoteLists = payload.lists; val remoteListItems = payload.items

            data class SyncCommit(val itemCount: Int, val listsCount: Int, val stremio: StremioSessionState, val removals: List<Triple<String, Long, String>>)
            val committed = runActor {
                val curTrakt = readTraktSessionInActor()
                if (curTrakt !is TraktSessionState.Connected || curTrakt.key != startTrakt.key) return@runActor SyncCommit(0, 0, snap.stremio, emptyList())
                val activeScope = curTrakt.accountScope
                val curStremio = readStremioSessionInActor()
                val now = clockMs()
                val pendingRows = database.offlineMutationDao().getPendingForAccount(activeScope).filter { it.mutationType in OfflineMutationTypes.TRAKT_WATCHLIST_TYPES }
                val intentAdd = LinkedHashMap<WatchlistKey, Boolean>()
                val intentIds = LinkedHashMap<WatchlistKey, TraktMediaIds>()
                recentWatchlistIntents.forEach { (k, intent) -> if (intent.epoch > snap.startEpoch) { intentAdd[k] = intent.add; intentIds[k] = intent.ids } }
                pendingRows.sortedBy { it.id }.forEach { row -> row.decodeWatchlistMutation()?.let { m -> val k = WatchlistKey.of(m.type, m.itemId); intentAdd[k] = m.add; intentIds[k] = m.ids } }

                val currentLocal = database.watchlistDao().getAll().mapNotNull { it.toDomain() }
                val currentByKey = currentLocal.associateBy { it.key }
                val intentOnlyKnown = intentIds.filterKeys { it !in currentByKey }.map { (k, ids) -> WatchlistItem(k.contentId, k.type, k.contentId, ids = ids) }
                val allLib = database.libraryItemDao().getAll()
                val velvetKeys = allLib.filter { it.velvetAddedMirror && it.mirrorTraktAccountScope == activeScope }.map { WatchlistKey.of(it.type, it.id) }.toSet() + intentIds.keys
                val canonical = WatchlistSyncEngine.canonicalizeTraktWatchlist(traktWatchlist, currentLocal + intentOnlyKnown, velvetKeys)
                val mergedMap = LinkedHashMap<WatchlistKey, WatchlistItem>().apply { canonical.forEach { put(it.key, it) } }
                // A reconnect snapshot must not persist the older intent in the cache while its replacement is pending.
                intentAdd.forEach { (k, addIntent) ->
                    if ((activeScope to k.storageKey) in inFlightDisconnectedWatchlistToggles) return@forEach
                    if (addIntent) { if (k !in mergedMap) currentByKey[k]?.let { mergedMap[k] = it } } else mergedMap.remove(k)
                }
                val finalWatchlist = mergedMap.values.toList()

                val canReconcileMirrors = !curStremio.isUnreadable && curStremio.key == snap.stremio.key && snap.ownedMirrors.isNotEmpty()
                val removals = mutableListOf<Triple<String, Long, String>>()
                if (canReconcileMirrors) {
                    val libMap = allLib.mapNotNull { it.toDomain() }.associateBy { it.id }
                    val mirrorMatched = allLib.mapNotNull { e ->
                        if (e.id in snap.ownedMirrors && e.mirrorTraktAccountScope == activeScope) {
                            e.mirrorMatchedIdsJson?.let { runCatching { json.decodeFromString(TraktMediaIds.serializer(), it) }.getOrNull() }?.let { e.id to it }
                        } else null
                    }.toMap()
                    val rec = WatchlistSyncEngine.reconcileExternalTraktWatchlist(
                        traktWatchlist = canonical, localLibrary = libMap, velvetAddedMirrorIds = snap.ownedMirrors.keys,
                        nowEpochMs = now, protectedKeys = intentAdd.filterValues { it }.keys, velvetMirrorMatchedIds = mirrorMatched,
                    )
                    rec.stremioMirrorRemovals.forEach { rem -> snap.ownedMirrors[rem.id]?.let { removals.add(Triple(rem.id, it, rem.type)) } }
                }

                val existingEnabled = database.personalListDao().getLists().associate { it.id to it.enabledOnHome }
                database.withTransaction {
                    database.watchlistDao().replaceAll(finalWatchlist.map { it.toEntity() })
                    val listEntities = remoteLists.map { list ->
                        PersonalListEntity(list.id, list.slug, list.name, list.description, list.itemCount, list.updatedAtEpochMs, existingEnabled[list.id] ?: list.enabledOnHome)
                    }
                    if (listEntities.isEmpty()) { database.personalListDao().deleteAllItems(); database.personalListDao().deleteAllLists() }
                    else { database.personalListDao().deleteListsNotIn(listEntities.map { it.id }); database.personalListDao().upsertLists(listEntities) }
                    remoteListItems.forEach { (listId, items) ->
                        database.personalListDao().replaceItemsForList(
                            listId, items.map { PersonalListItemEntity("$listId|${it.type}|${it.id}|${it.rank}", listId, it.rank, it.id, it.type, it.title, json.encodeToString(PersonalListItem.serializer(), it)) },
                        )
                    }
                    if (fp != null) database.syncMetadataDao().upsert(SyncMetadataEntity(KEY_TRAKT_ACTIVITIES, fp, now))
                }
                notifyAccountChangedInActor()
                SyncCommit(finalWatchlist.size, remoteLists.size, curStremio, removals)
            }

            var mirrorsRemoved = 0
            for ((mirrorId, expectedMtime, expectedType) in committed.removals) {
                val res = executeOnlineStremioLibraryWrite(itemId = mirrorId, expectedSessionKey = committed.stremio.key, expectedType = expectedType) { _, existingEntity, baseItem, now ->
                    val stillOwned = existingEntity != null && existingEntity.velvetAddedMirror &&
                        existingEntity.mirrorTraktAccountScope == startTrakt.accountScope && existingEntity.mtimeEpochMs == expectedMtime
                    if (!stillOwned || baseItem == null || baseItem.removed || baseItem.hasWatchProgressOrHistory || baseItem.mtimeEpochMs > expectedMtime) {
                        return@executeOnlineStremioLibraryWrite OnlineLibraryTransformResult.NoOp
                    }
                    OnlineLibraryTransformResult.Write(
                        OnlineLibraryTransformOutcome(baseItem.copy(removed = true, temp = false, mtimeEpochMs = maxOf(now, baseItem.mtimeEpochMs + 1L)), MirrorMetadata(false, null, null)),
                    )
                }
                if (res is LibraryWriteResult.Saved) mirrorsRemoved++
            }
            return WatchlistSyncOutcome(committed.itemCount, committed.listsCount, skippedUnchangedByLastActivities = false, stremioMirrorsRemoved = mirrorsRemoved)
        }
    }

    // --- TraktScrobbleRepository ---

    private inner class DefaultTraktScrobbleRepository : TraktScrobbleRepository {
        override suspend fun scrobble(request: TraktScrobbleRequest): ScrobbleExecutionResult {
            val origin = runActor { captureSessionInActor() }
            if (origin.trakt.isUnreadable) return ScrobbleExecutionResult.Skipped("credentials_unreadable")
            val trakt = origin.trakt as? TraktSessionState.Connected ?: return ScrobbleExecutionResult.Skipped("trakt_disconnected")

            // Ephemeral START / PAUSE: bind immutable session and re-verify before POST.
            if (!request.completesHistoryEntry) {
                if (!origin.stremioOwnerKnown) return ScrobbleExecutionResult.Skipped("credentials_unreadable")
                val decision = TraktScrobblePolicy.evaluate(true, request, emptySet())
                if (decision is ScrobbleDecision.Skip) return ScrobbleExecutionResult.Skipped(decision.reason)
                val valid = requireValidTraktSession(trakt.key)
                val abortReason = runActorNonCancellable {
                    val live = captureSessionInActor()
                    when {
                        live.trakt.isUnreadable || !live.stremioOwnerKnown -> "credentials_unreadable"
                        live.trakt !is TraktSessionState.Connected || live.trakt.key != trakt.key -> "trakt_session_changed"
                        live.stremioGen != origin.stremioGen || live.stremioOwner != origin.stremioOwner -> DROPPED_OTHER_ACCOUNT_REASON
                        valid == null -> "trakt_session_changed"
                        else -> null
                    }
                }
                if (abortReason != null) return ScrobbleExecutionResult.Skipped(abortReason)
                return try {
                    withTraktSession(valid!!) { ScrobbleExecutionResult.Sent(traktClient.scrobble(valid.credentials, valid.token.accessToken, request)) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: TraktSessionInvalidatedException) {
                    ScrobbleExecutionResult.Skipped("trakt_session_changed")
                } catch (e: Exception) {
                    ScrobbleExecutionResult.Skipped((e as? TraktApiException)?.errorCode ?: "trakt_scrobble_network_error")
                }
            }

            // Durable STOP: validate and persist account-stamped intent BEFORE waiting on queueMutex
            // so cancelling a caller while another request holds the queue lock never loses the STOP.
            val playId = request.idempotencyKey
            val scopedCompletion = "${trakt.accountScope}:$playId"
            val persisted = runActorNonCancellable {
                val live = captureSessionInActor()
                if (live.trakt.isUnreadable) return@runActorNonCancellable null to ScrobbleExecutionResult.Skipped("credentials_unreadable")
                if (live.trakt !is TraktSessionState.Connected || live.trakt.key != trakt.key) return@runActorNonCancellable null to ScrobbleExecutionResult.Skipped("account_scope_mismatch")
                if (live.stremioGen != origin.stremioGen || (origin.stremioOwnerKnown && live.stremioOwnerKnown && live.stremioOwner != origin.stremioOwner)) {
                    return@runActorNonCancellable null to ScrobbleExecutionResult.Skipped(DROPPED_OTHER_ACCOUNT_REASON)
                }
                val alreadyDone = database.completedScrobbleDao().exists(scopedCompletion)
                val decision = TraktScrobblePolicy.evaluate(true, request, if (alreadyDone) setOf(playId) else emptySet())
                if (decision is ScrobbleDecision.Skip) return@runActorNonCancellable null to ScrobbleExecutionResult.Skipped(decision.reason)

                val existing = database.offlineMutationDao().findByDedupeKey(trakt.accountScope, OfflineMutationTypes.TRAKT_SCROBBLE, playId)
                var reusableId: Long? = null
                if (existing != null) {
                    val decoded = decodeDurableScrobbleAttempt(existing.payloadJson)
                    if (!live.stremioOwnerKnown) {
                        return@runActorNonCancellable null to ScrobbleExecutionResult.QueuedOffline(playId)
                    }
                    val resolved = if (decoded != null && !decoded.stremioOwnerKnown) {
                        decoded.copy(stremioUserId = live.stremioOwner, stremioOwnerKnown = true).also {
                            database.offlineMutationDao().updatePayloadAndAttempt(existing.id, json.encodeToString(DurableScrobbleAttempt.serializer(), it), existing.attemptCount)
                        }
                    } else decoded
                    if (resolved?.stremioUserId != live.stremioOwner) {
                        database.offlineMutationDao().deleteById(existing.id)
                    } else {
                        reusableId = existing.id
                    }
                }
                val rowId = reusableId ?: run {
                    val att = DurableScrobbleAttempt(playId, request, request.occurredAtEpochMs, listOf(request.occurredAtEpochMs), stremioUserId = live.stremioOwner, stremioOwnerKnown = live.stremioOwnerKnown)
                    database.offlineMutationDao().enqueueReplacingDedupe(
                        OfflineMutationEntity(accountScope = trakt.accountScope, mutationType = OfflineMutationTypes.TRAKT_SCROBBLE, dedupeKey = playId, payloadJson = json.encodeToString(DurableScrobbleAttempt.serializer(), att), createdAtMs = clockMs(), attemptCount = 1),
                    )
                }
                if (!live.stremioOwnerKnown) return@runActorNonCancellable null to ScrobbleExecutionResult.QueuedOffline(playId)
                rowId to null
            }
            persisted.second?.let { return it }
            val persistedRowId = persisted.first!!

            return queueMutex.withLock {
                executeDurableStopLocked(request, trakt.key, trakt.accountScope, existingRowId = persistedRowId, origin.stremioGen, origin.stremioOwner, origin.stremioOwnerKnown)
            }
        }

        /** Executes or replays one durable STOP scrobble; MUST be called while holding [queueMutex]. */
        suspend fun executeDurableStopLocked(
            request: TraktScrobbleRequest,
            expectedTraktKey: TraktSessionKey?,
            expectedAccountScope: String,
            existingRowId: Long?,
            originStremioGen: Long? = null,
            originStremioOwner: String? = null,
            originStremioOwnerKnown: Boolean = false,
        ): ScrobbleExecutionResult {
            val playId = request.idempotencyKey
            val scopedCompletion = "$expectedAccountScope:$playId"
            fun encode(a: DurableScrobbleAttempt) = json.encodeToString(DurableScrobbleAttempt.serializer(), a)

            data class PreparedStop(val session: TraktSessionState.Connected, val rowId: Long, val priorExists: Boolean, val attempt: DurableScrobbleAttempt, val stremioOwner: String?)
            val prep = runActorNonCancellable {
                val live = captureSessionInActor()
                if (live.trakt.isUnreadable) return@runActorNonCancellable null to if (existingRowId != null) ScrobbleExecutionResult.QueuedOffline(playId) else ScrobbleExecutionResult.Skipped("credentials_unreadable")
                if (live.trakt !is TraktSessionState.Connected) {
                    if (existingRowId != null && live.trakt.key?.accountScope == expectedAccountScope) {
                        return@runActorNonCancellable null to ScrobbleExecutionResult.QueuedOffline(playId)
                    }
                    existingRowId?.let { database.offlineMutationDao().deleteById(it) }
                    return@runActorNonCancellable null to ScrobbleExecutionResult.Skipped("trakt_disconnected")
                }
                if (live.trakt.accountScope != expectedAccountScope) {
                    existingRowId?.let { database.offlineMutationDao().deleteById(it) }
                    return@runActorNonCancellable null to ScrobbleExecutionResult.Skipped("account_scope_mismatch")
                }
                if (expectedTraktKey != null && live.trakt.key != expectedTraktKey) {
                    return@runActorNonCancellable null to if (existingRowId != null) ScrobbleExecutionResult.QueuedOffline(playId) else ScrobbleExecutionResult.Skipped("trakt_disconnected")
                }
                if (originStremioGen != null &&
                    (live.stremioGen != originStremioGen || (originStremioOwnerKnown && live.stremioOwnerKnown && live.stremioOwner != originStremioOwner))
                ) {
                    existingRowId?.let { database.offlineMutationDao().deleteById(it) }
                    return@runActorNonCancellable null to ScrobbleExecutionResult.Skipped(DROPPED_OTHER_ACCOUNT_REASON)
                }
                val decision = TraktScrobblePolicy.evaluate(true, request, if (database.completedScrobbleDao().exists(scopedCompletion)) setOf(playId) else emptySet())
                if (decision is ScrobbleDecision.Skip) { existingRowId?.let { database.offlineMutationDao().deleteById(it) }; return@runActorNonCancellable null to ScrobbleExecutionResult.Skipped(decision.reason) }

                val existingRow = database.offlineMutationDao().findByDedupeKey(expectedAccountScope, OfflineMutationTypes.TRAKT_SCROBBLE, playId)
                if (existingRowId != null && existingRow?.id != existingRowId) return@runActorNonCancellable null to ScrobbleExecutionResult.Skipped("stale_queued_row")

                var reusableRow = existingRow
                var resolvedAttempt: DurableScrobbleAttempt? = null
                if (existingRow != null) {
                    if (!live.stremioOwnerKnown) return@runActorNonCancellable null to ScrobbleExecutionResult.QueuedOffline(playId)
                    val decoded = decodeDurableScrobbleAttempt(existingRow.payloadJson)
                    val resolved = if (decoded != null && !decoded.stremioOwnerKnown) {
                        decoded.copy(stremioUserId = live.stremioOwner, stremioOwnerKnown = true).also {
                            database.offlineMutationDao().updatePayloadAndAttempt(existingRow.id, encode(it), existingRow.attemptCount)
                        }
                    } else decoded
                    if (resolved?.stremioUserId != live.stremioOwner) {
                        database.offlineMutationDao().deleteById(existingRow.id)
                        if (existingRowId != null) return@runActorNonCancellable null to ScrobbleExecutionResult.Skipped(DROPPED_OTHER_ACCOUNT_REASON)
                        reusableRow = null
                    } else {
                        resolvedAttempt = resolved
                    }
                }
                if (reusableRow != null) {
                    val att = resolvedAttempt ?: DurableScrobbleAttempt(playId, request, request.occurredAtEpochMs, listOf(request.occurredAtEpochMs), stremioUserId = live.stremioOwner, stremioOwnerKnown = true)
                    PreparedStop(live.trakt, reusableRow.id, true, att, att.stremioUserId) to null
                } else {
                    val fresh = DurableScrobbleAttempt(playId, request, request.occurredAtEpochMs, listOf(request.occurredAtEpochMs), stremioUserId = live.stremioOwner, stremioOwnerKnown = live.stremioOwnerKnown)
                    val rowId = database.offlineMutationDao().enqueueReplacingDedupe(
                        OfflineMutationEntity(accountScope = expectedAccountScope, mutationType = OfflineMutationTypes.TRAKT_SCROBBLE, dedupeKey = playId, payloadJson = encode(fresh), createdAtMs = clockMs(), attemptCount = 1),
                    )
                    if (!live.stremioOwnerKnown) return@runActorNonCancellable null to ScrobbleExecutionResult.QueuedOffline(playId)
                    PreparedStop(live.trakt, rowId, false, fresh, fresh.stremioUserId) to null
                }
            }
            prep.second?.let { return it }
            val plan = prep.first!!

            suspend fun checkDispatch(persist: DurableScrobbleAttempt? = null): ScrobbleExecutionResult? = runActorNonCancellable {
                when (verifyTraktDispatchInActor(plan.session.key, plan.stremioOwner)) {
                    DispatchCheck.TRAKT_CHANGED, DispatchCheck.UNREADABLE -> ScrobbleExecutionResult.QueuedOffline(playId)
                    DispatchCheck.DROPPED_OTHER_ACCOUNT -> { database.offlineMutationDao().deleteById(plan.rowId); ScrobbleExecutionResult.Skipped(DROPPED_OTHER_ACCOUNT_REASON) }
                    DispatchCheck.READY -> {
                        val liveRow = database.offlineMutationDao().findById(plan.rowId) ?: return@runActorNonCancellable ScrobbleExecutionResult.Skipped("stale_queued_row")
                        if (persist != null) database.offlineMutationDao().updatePayloadAndAttempt(plan.rowId, encode(persist), liveRow.attemptCount + 1)
                        null
                    }
                }
            }

            suspend fun claimHistory(candidates: List<TraktHistoryEntry>): Pair<TraktHistoryEntry?, ScrobbleExecutionResult?> = runActorNonCancellable {
                when (verifyTraktDispatchInActor(plan.session.key, plan.stremioOwner)) {
                    DispatchCheck.TRAKT_CHANGED, DispatchCheck.UNREADABLE -> return@runActorNonCancellable null to ScrobbleExecutionResult.QueuedOffline(playId)
                    DispatchCheck.DROPPED_OTHER_ACCOUNT -> { database.offlineMutationDao().deleteById(plan.rowId); return@runActorNonCancellable null to ScrobbleExecutionResult.Skipped(DROPPED_OTHER_ACCOUNT_REASON) }
                    DispatchCheck.READY -> Unit
                }
                if (database.offlineMutationDao().findById(plan.rowId) == null) return@runActorNonCancellable null to ScrobbleExecutionResult.Skipped("stale_queued_row")
                for (c in candidates) {
                    val hKey = "$expectedAccountScope:${c.historyId}"
                    if (database.consumedTraktHistoryDao().exists(hKey)) continue
                    val now = clockMs()
                    database.withTransaction {
                        database.consumedTraktHistoryDao().insert(ConsumedTraktHistoryEntity(hKey, expectedAccountScope, playId, now))
                        database.completedScrobbleDao().insert(CompletedScrobbleEntity(scopedCompletion, now))
                        database.offlineMutationDao().deleteById(plan.rowId)
                    }
                    return@runActorNonCancellable c to null
                }
                null to null
            }

            var postSentAtMs: Long? = null
            try {
                val valid = requireValidTraktSession(plan.session.key)
                checkDispatch()?.let { return it }
                if (valid == null) return ScrobbleExecutionResult.QueuedOffline(playId)
                val creds = valid.credentials; val accessToken = valid.token.accessToken
                return withTraktSession(valid) {
                // Step 1: Prior-attempt reconciliation before re-POSTing.
                if (plan.priorExists) {
                    if (plan.attempt.unresolvedConflict) {
                        if (plan.attempt.conflictParked) return@withTraktSession ScrobbleExecutionResult.Skipped("scrobble_conflict_parked")
                        val cAt = plan.attempt.conflictWatchedAtEpochMs
                        val expired = clockMs() >= (plan.attempt.conflictExpiresAtEpochMs ?: (plan.attempt.originalAttemptEpochMs + DEFAULT_CONFLICT_PARK_DURATION_MS))
                        if (cAt == null) {
                            if (expired) { parkConflictInActor(plan.session.key, plan.rowId, plan.attempt); return@withTraktSession ScrobbleExecutionResult.Skipped("scrobble_conflict_parked") }
                            return@withTraktSession ScrobbleExecutionResult.QueuedOffline(playId)
                        }
                        val exact = findExactConflictMatches(creds, accessToken, request, cAt)
                        if (exact.size == 1) {
                            val (claimed, abort) = claimHistory(exact)
                            if (abort != null) return@withTraktSession abort
                            if (claimed != null) return@withTraktSession ScrobbleExecutionResult.Sent(TraktScrobbleResult("scrobble", request.progressPercent, true, true, claimed.historyId))
                            if (!expired) return@withTraktSession ScrobbleExecutionResult.QueuedOffline(playId)
                        } else {
                            checkDispatch()?.let { return@withTraktSession it }
                            if (expired) { parkConflictInActor(plan.session.key, plan.rowId, plan.attempt); return@withTraktSession ScrobbleExecutionResult.Skipped("scrobble_conflict_parked") }
                            return@withTraktSession ScrobbleExecutionResult.QueuedOffline(playId)
                        }
                    } else {
                        val lower = plan.attempt.historyLowerBoundMs()
                        val candidates = if (lower == null) emptyList() else {
                            val off = plan.attempt.serverClockOffsetMs()
                            findMatchingHistoryCandidates(creds, accessToken, request, plan.attempt.allAttemptTimestamps().map { it + off }, lower)
                        }
                        if (candidates.isNotEmpty()) {
                            val (claimed, abort) = claimHistory(candidates)
                            if (abort != null) return@withTraktSession abort
                            if (claimed != null) return@withTraktSession ScrobbleExecutionResult.Sent(TraktScrobbleResult("scrobble", request.progressPercent, true, true, claimed.historyId))
                        }
                    }
                }

                // Step 2: Re-verify ownership & persist attempt timestamp before POST.
                val sendTimeMs = clockMs()
                val updatedAttempt = plan.attempt.copy(
                    attemptTimestampsEpochMs = (plan.attempt.allAttemptTimestamps() + sendTimeMs).distinct().sorted(),
                    firstSendDeviceMs = plan.attempt.firstSendDeviceMs ?: sendTimeMs,
                    unresolvedConflict = false, conflictWatchedAtEpochMs = null, conflictExpiresAtEpochMs = null, conflictParked = false,
                )
                checkDispatch(persist = updatedAttempt)?.let { return@withTraktSession it }

                // Step 3: POST /scrobble/stop using bound session credentials.
                postSentAtMs = sendTimeMs
                val result = traktClient.scrobble(creds, accessToken, request)

                // Step 4: Strict HTTP 409 conflict resolution.
                if (result.alreadyRecorded && result.historyId == null) {
                    val cAt = result.conflictWatchedAtEpochMs
                    val persistedConflict = updatedAttempt.copy(
                        unresolvedConflict = true, conflictWatchedAtEpochMs = cAt,
                        conflictExpiresAtEpochMs = result.conflictExpiresAtEpochMs ?: (clockMs() + DEFAULT_CONFLICT_PARK_DURATION_MS), conflictParked = false,
                    )
                    val postConflictAbort = runActorNonCancellable {
                        when (verifyTraktDispatchInActor(plan.session.key, plan.stremioOwner)) {
                            DispatchCheck.TRAKT_CHANGED -> ScrobbleExecutionResult.Skipped("account_scope_mismatch")
                            DispatchCheck.UNREADABLE -> ScrobbleExecutionResult.QueuedOffline(playId)
                            DispatchCheck.DROPPED_OTHER_ACCOUNT -> { database.offlineMutationDao().deleteById(plan.rowId); ScrobbleExecutionResult.Skipped(DROPPED_OTHER_ACCOUNT_REASON) }
                            DispatchCheck.READY -> {
                                database.offlineMutationDao().findById(plan.rowId)?.let { existing ->
                                    database.offlineMutationDao().updatePayloadAndAttempt(plan.rowId, encode(persistedConflict), existing.attemptCount)
                                    database.offlineMutationDao().recordFailure(plan.rowId, "scrobble_conflict_unresolved_or_owned")
                                }
                                null
                            }
                        }
                    }
                    if (postConflictAbort != null) return@withTraktSession postConflictAbort
                    if (cAt != null) {
                        val exact = findExactConflictMatches(creds, accessToken, request, cAt)
                        if (exact.size == 1) {
                            val (claimed, abort) = claimHistory(exact)
                            if (abort != null) return@withTraktSession abort
                            if (claimed != null) return@withTraktSession ScrobbleExecutionResult.Sent(result.copy(historyId = claimed.historyId))
                        }
                    }
                    return@withTraktSession ScrobbleExecutionResult.QueuedOffline(playId)
                }

                // Step 5: Normal 2xx completion (verify live session before applying).
                if (result.historyEntryRecorded) {
                    runActorNonCancellable {
                        if (verifyTraktDispatchInActor(plan.session.key, plan.stremioOwner) != DispatchCheck.READY) return@runActorNonCancellable
                        val now = clockMs()
                        database.withTransaction {
                            result.historyId?.let { database.consumedTraktHistoryDao().insert(ConsumedTraktHistoryEntity("$expectedAccountScope:$it", expectedAccountScope, playId, now)) }
                            database.completedScrobbleDao().insert(CompletedScrobbleEntity(scopedCompletion, now))
                            database.offlineMutationDao().deleteById(plan.rowId)
                        }
                    }
                }
                ScrobbleExecutionResult.Sent(result)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: TraktSessionInvalidatedException) {
                return ScrobbleExecutionResult.Skipped("account_scope_mismatch")
            } catch (e: Exception) {
                val errorCode = (e as? TraktApiException)?.errorCode ?: "trakt_scrobble_network_error"
                runActorNonCancellable {
                    if (readTraktSessionInActor().key == plan.session.key) {
                        postSentAtMs?.let { sentAt ->
                            val row = database.offlineMutationDao().findById(plan.rowId)
                            val att = row?.let { decodeDurableScrobbleAttempt(it.payloadJson) }
                            if (row != null && att != null && !att.firstResponseRecorded && att.firstSendDeviceMs == sentAt) {
                                database.offlineMutationDao().updatePayloadAndAttempt(
                                    plan.rowId, encode(att.copy(firstResponseServerDateMs = (e as? TraktApiException)?.serverDateEpochMs, firstResponseRecorded = true)), row.attemptCount,
                                )
                            }
                        }
                        database.offlineMutationDao().recordFailure(plan.rowId, errorCode)
                    }
                }
                return ScrobbleExecutionResult.QueuedOffline(playId)
            }
        }

        private suspend fun parkConflictInActor(expectedKey: TraktSessionKey, rowId: Long, attempt: DurableScrobbleAttempt) {
            runActorNonCancellable {
                if (readTraktSessionInActor().key == expectedKey) {
                    database.offlineMutationDao().findById(rowId)?.let { existing ->
                        database.offlineMutationDao().updatePayloadAndAttempt(
                            rowId, json.encodeToString(DurableScrobbleAttempt.serializer(), attempt.copy(unresolvedConflict = true, conflictParked = true)), existing.attemptCount,
                        )
                        database.offlineMutationDao().recordFailure(rowId, "scrobble_conflict_parked")
                    }
                }
            }
        }

        private suspend fun findExactConflictMatches(creds: TraktClientCredentials, accessToken: String, request: TraktScrobbleRequest, conflictWatchedAt: Long): List<TraktHistoryEntry> =
            traktClient.getHistory(creds, accessToken, request.mediaType, request.ids, conflictWatchedAt - CONFLICT_HISTORY_QUERY_PAD_MS, conflictWatchedAt + CONFLICT_HISTORY_QUERY_PAD_MS, 100)
                .distinctBy { it.historyId }.filter { matchesHistoryEntry(request, it) && it.watchedAtEpochMs == conflictWatchedAt }

        private suspend fun findMatchingHistoryCandidates(
            creds: TraktClientCredentials,
            accessToken: String,
            request: TraktScrobbleRequest,
            timestamps: List<Long>,
            lowerBoundMs: Long,
        ): List<TraktHistoryEntry> {
            if (timestamps.isEmpty()) return emptyList()
            val sorted = timestamps.sorted()
            val windows = mutableListOf<Pair<Long, Long>>()
            var curStart = sorted.first() - SCROBBLE_CLOCK_SKEW_MS
            var curEnd = sorted.first() + SCROBBLE_HISTORY_RECONCILE_WINDOW_MS
            for (i in 1 until sorted.size) {
                val s = sorted[i] - SCROBBLE_CLOCK_SKEW_MS; val e = sorted[i] + SCROBBLE_HISTORY_RECONCILE_WINDOW_MS
                if (s <= curEnd) curEnd = maxOf(curEnd, e) else { windows.add(curStart to curEnd); curStart = s; curEnd = e }
            }
            windows.add(curStart to curEnd)
            val all = mutableListOf<TraktHistoryEntry>()
            for ((ws, we) in windows) {
                if (we >= lowerBoundMs) all.addAll(traktClient.getHistory(creds, accessToken, request.mediaType, request.ids, maxOf(ws, lowerBoundMs), we, 100))
            }
            return all.distinctBy { it.historyId }
                .filter { e -> matchesHistoryEntry(request, e) && e.watchedAtEpochMs >= lowerBoundMs && timestamps.any { ts -> e.watchedAtEpochMs in (ts - SCROBBLE_CLOCK_SKEW_MS)..(ts + SCROBBLE_HISTORY_RECONCILE_WINDOW_MS) } }
                .sortedBy { e -> timestamps.minOf { abs(e.watchedAtEpochMs - it) } }
        }

        private fun matchesHistoryEntry(req: TraktScrobbleRequest, entry: TraktHistoryEntry): Boolean =
            entry.mediaType == req.mediaType && req.ids.matches(entry.ids) && (req.mediaType != TraktMediaType.EPISODE || (req.season == entry.season && req.episode == entry.episode))
    }

    // --- AccountRepository ---

    private inner class DefaultAccountRepository : AccountRepository {
        override fun observeAccountState(): Flow<AccountState> =
            combine(accountRevision, database.installedAddonDao().observeAll(), database.offlineMutationDao().observePendingCount()) { _, _, _ ->
                runActor {
                    val stremio = readStremioSessionInActor(); val trakt = readTraktSessionInActor()
                    val remoteServer = credentialsStore.getRemoteServerConfig()
                    if (stremio.isUnreadable || trakt.isUnreadable) return@runActor AccountState(false, null, 0, false, false, false, remoteServer != null, 0, null, tmdbKeyConfigured = credentialsStore.getTmdbApiKey() != null)
                    val user = (stremio as? StremioSessionState.SignedIn)?.user
                    val traktConfigured = trakt is TraktSessionState.Connected || (trakt as? TraktSessionState.Disconnected)?.credentials != null
                    AccountState(
                        stremio is StremioSessionState.SignedIn, user, database.installedAddonDao().getAll().size,
                        trakt is TraktSessionState.Connected, traktConfigured, user?.traktLinked == true,
                        remoteServer != null, database.offlineMutationDao().getPendingCount(),
                        database.syncMetadataDao().get(KEY_LAST_SYNC_MS)?.value?.toLongOrNull(),
                        tmdbKeyConfigured = credentialsStore.getTmdbApiKey() != null,
                    )
                }
            }.onStart { runActor { } }.flowOn(Dispatchers.IO)

        override fun observeInstalledAddons(): Flow<List<AddonDescriptor>> =
            observeStremioFlow(database.installedAddonDao().observeAll(), emptyList()) { getInstalledAddonsDirect() }

        override suspend fun startStremioQrLogin(): StremioQrLinkCode = accountClient.createQrLink()

        override suspend fun pollStremioQrLogin(code: String): Boolean {
            val startGen = runActor { stremioSessionGen }
            val authKey = accountClient.readQrLink(code) ?: return false
            val user = accountClient.getUser(authKey)
            if (!completeStremioSignIn(authKey, user, startGen)) { bestEffort { accountClient.logout(authKey) }; return false }
            bestEffort { refreshAddons() }
            return true
        }

        override suspend fun signInStremioWithPassword(email: String, password: String): StremioUser {
            val startGen = runActor { stremioSessionGen }
            val result = accountClient.loginWithPassword(email, password)
            if (!completeStremioSignIn(result.authKey, result.user, startGen)) {
                bestEffort { accountClient.logout(result.authKey) }
                throw StremioAccountException("stale_login_rejected")
            }
            bestEffort { refreshAddons() }
            return result.user
        }

        private suspend fun bestEffort(block: suspend () -> Unit) = try { block() } catch (e: CancellationException) { throw e } catch (_: Exception) {}

        private suspend fun completeStremioSignIn(authKey: String, user: StremioUser, expectedStartGen: Long): Boolean = runActor {
            if (stremioSessionGen != expectedStartGen) return@runActor false
            withStremioTransitionInActor {
                val currentOwner = database.syncMetadataDao().get(KEY_STREMIO_DATA_OWNER)?.value
                val prevUserId = credentialsStore.getStremioUser()?.id
                if (currentOwner != user.id || (prevUserId != null && prevUserId != user.id)) {
                    stampUnknownOwnerIntentsInActor(currentOwner ?: prevUserId ?: ""); clearStremioLocalDataInActor()
                }
                credentialsStore.saveStremioSession(authKey, user)
                database.syncMetadataDao().upsert(SyncMetadataEntity(KEY_STREMIO_DATA_OWNER, user.id, clockMs()))
                stremioSessionGen++; stremioStartupValidated = true; stremioOwnerInMemory = user.id; stremioOwnerKnown = true
                notifyAccountChangedInActor()
            }
            true
        }

        override suspend fun signOutStremio() {
            val (persisted, keyToRevoke) = runActorNonCancellable {
                withStremioTransitionInActor {
                    val key = credentialsStore.getStremioAuthKey()
                    val currentOwner = database.syncMetadataDao().get(KEY_STREMIO_DATA_OWNER)?.value
                    if (!credentialsStore.clearStremioSession()) return@withStremioTransitionInActor false to null
                    stampUnknownOwnerIntentsInActor(currentOwner ?: "", invalidateDeferredWatchlist = true)
                    clearStremioLocalDataInActor()
                    stremioSessionGen++; stremioStartupValidated = true; stremioOwnerInMemory = null; stremioOwnerKnown = true
                    notifyAccountChangedInActor()
                    true to key
                }
            }
            if (!persisted) throw CredentialsNotPersistedException("stremio_sign_out")
            if (!keyToRevoke.isNullOrBlank()) bestEffort { accountClient.logout(keyToRevoke) }
        }

        override suspend fun refreshAddons(): List<AddonDescriptor> {
            val start = runActor { readStremioSessionInActor() }
            if (start.isUnreadable) return emptyList()
            if (start !is StremioSessionState.SignedIn) {
                val snap = readStremioCoherentParallel(emptyList<AddonDescriptor>()) { getInstalledAddonsDirect() }
                return if (snap.sessionChanged || snap.session.isUnreadable) emptyList() else snap.value
            }
            val addons = accountClient.getAddonCollection(start.authKey)
            val now = clockMs()
            val entities = addons.mapIndexed { idx, addon -> InstalledAddonEntity(addon.transportUrl, addon.manifest.id, idx, json.encodeToString(AddonDescriptor.serializer(), addon), now) }
            val committed = runActor {
                if (readStremioSessionInActor().key != start.key) return@runActor false
                withStremioTransitionInActor { database.installedAddonDao().replaceAll(entities); notifyAccountChangedInActor() }
                true
            }
            return if (committed) addons else emptyList()
        }

        override suspend fun configureTraktCredentials(credentials: TraktClientCredentials) {
            runActor { credentialsStore.saveTraktCredentials(credentials); notifyAccountChangedInActor() }
        }

        override suspend fun startTraktDeviceAuth(): TraktDeviceCode =
            traktClient.requestDeviceCode(runActor { credentialsStore.getTraktCredentials() } ?: throw IllegalStateException("Trakt client credentials are not configured"))

        override suspend fun pollTraktDeviceAuth(deviceCode: String): TraktDevicePollResult {
            val (startGen, creds) = runActor { traktSessionGen to (credentialsStore.getTraktCredentials() ?: throw IllegalStateException("Trakt client credentials are not configured")) }
            val result = traktClient.pollDeviceToken(creds, deviceCode)
            if (result is TraktDevicePollResult.Authorized) {
                val newSlug = traktClient.getAccountSlug(creds, result.token.accessToken)
                val accepted = runActor {
                    if (traktSessionGen != startGen) return@runActor false
                    val prevSlug = credentialsStore.getTraktAccountId()
                    val newScope = "trakt:$newSlug"
                    if (prevSlug != newSlug) { clearTraktLocalDataInActor(); traktSessionGen++ }
                    else database.offlineMutationDao().getAllPending().filter { it.mutationType in OfflineMutationTypes.TRAKT_TYPES && it.accountScope != newScope }.forEach { database.offlineMutationDao().deleteById(it.id) }
                    database.syncMetadataDao().deleteByKey(KEY_TRAKT_ACTIVITIES)
                    credentialsStore.saveTraktSession(newSlug, result.token)
                    database.syncMetadataDao().upsert(SyncMetadataEntity(KEY_TRAKT_DATA_OWNER, newSlug, clockMs()))
                    notifyAccountChangedInActor(); true
                }
                if (!accepted) return TraktDevicePollResult.Expired
            }
            return result
        }

        override suspend fun disconnectTrakt() {
            val persisted = runActorNonCancellable {
                if (!credentialsStore.clearTraktToken()) return@runActorNonCancellable false
                traktSessionGen++; clearTraktLocalDataInActor(); notifyAccountChangedInActor(); true
            }
            if (!persisted) throw CredentialsNotPersistedException("trakt_disconnect")
        }

        override suspend fun getRemoteServerConfig(): RemoteServerConfig? = runActor { credentialsStore.getRemoteServerConfig() }
        override suspend fun setRemoteServerConfig(config: RemoteServerConfig) { runActor { credentialsStore.saveRemoteServerConfig(config); notifyAccountChangedInActor() } }
        override suspend fun setTmdbApiKey(key: String) {
            val clean = key.trim()
            require(clean.isNotEmpty()) { "A blank TMDB key is not saved" }
            runActor { credentialsStore.saveTmdbApiKey(clean); tmdbCastMemoryCache.clear(); notifyAccountChangedInActor() }
        }

        override suspend fun clearTmdbApiKey() {
            runActor {
                check(credentialsStore.clearTmdbApiKey()) { "The TMDB key could not be removed" }
                tmdbCastMemoryCache.clear(); notifyAccountChangedInActor()
            }
        }
        override suspend fun probeRemoteServer(config: RemoteServerConfig): ServerHealth = remoteServerClient.probeHealth(config)

        /** Single serialized queue flusher: drains all pending account-stamped intents strictly in order. */
        override suspend fun flushOfflineQueue(): OfflineQueueFlushResult = queueMutex.withLock {
            data class FlushSnap(val trakt: TraktSessionState, val owned: List<OfflineMutationEntity>, val dropped: Int, val unreadableCount: Int)
            val snap = runActor {
                val trakt = readTraktSessionInActor()
                val all = database.offlineMutationDao().getAllPending()
                if (trakt.isUnreadable) return@runActor FlushSnap(trakt, emptyList(), 0, all.size)
                val owned = mutableListOf<OfflineMutationEntity>(); var dropped = 0
                for (entity in all) {
                    if (entity.mutationType !in OfflineMutationTypes.TRAKT_TYPES || entity.accountScope != trakt.key?.accountScope) {
                        database.offlineMutationDao().deleteById(entity.id); dropped++
                    } else owned.add(entity)
                }
                FlushSnap(trakt, owned, dropped, 0)
            }
            if (snap.trakt.isUnreadable) return@withLock OfflineQueueFlushResult(0, 0, 0, snap.unreadableCount)
            if (snap.trakt !is TraktSessionState.Connected) return@withLock OfflineQueueFlushResult(0, 0, snap.dropped, snap.owned.size)

            var succeeded = 0; var failed = 0; var droppedAsStale = snap.dropped; var skipped = 0; var alreadyHandled = 0; var rejected = 0
            val connectedKey = snap.trakt.key
            val scrobbleRepo = scrobble as DefaultTraktScrobbleRepository
            var watchlistBlocked = false

            for (entity in snap.owned) {
                when (entity.mutationType) {
                    OfflineMutationTypes.TRAKT_SCROBBLE -> {
                        val attempt = decodeDurableScrobbleAttempt(entity.payloadJson)
                        if (attempt == null || !attempt.request.completesHistoryEntry) {
                            runActorNonCancellable { database.offlineMutationDao().deleteById(entity.id) }; skipped++; continue
                        }
                        if (attempt.conflictParked) {
                            val droppedForeign = runActorNonCancellable {
                                readStremioSessionInActor()
                                if (stremioOwnerKnown && attempt.stremioOwnerKnown && attempt.stremioUserId != stremioOwnerInMemory) {
                                    database.offlineMutationDao().deleteById(entity.id); true
                                } else false
                            }
                            if (droppedForeign) droppedAsStale++ else skipped++; continue
                        }
                        when (val replay = scrobbleRepo.executeDurableStopLocked(attempt.request, connectedKey, entity.accountScope, entity.id)) {
                            is ScrobbleExecutionResult.Sent -> succeeded++
                            is ScrobbleExecutionResult.Skipped -> if (replay.reason == DROPPED_OTHER_ACCOUNT_REASON) droppedAsStale++ else skipped++
                            is ScrobbleExecutionResult.QueuedOffline -> failed++
                        }
                    }
                    OfflineMutationTypes.TRAKT_WATCHLIST_ADD, OfflineMutationTypes.TRAKT_WATCHLIST_REMOVE, OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE -> {
                        if (watchlistBlocked) { failed++; continue }
                        val res = replayWatchlistRowLocked(connectedKey, entity)
                        if (res == null) { skipped++; continue }
                        when (res) {
                            TraktMutationSendResult.SUCCEEDED -> succeeded++
                            TraktMutationSendResult.QUEUED_OFFLINE -> { failed++; watchlistBlocked = true }
                            TraktMutationSendResult.UNMATCHED -> skipped++
                            is TraktMutationSendResult.Rejected -> rejected++
                            TraktMutationSendResult.SESSION_CHANGED -> { droppedAsStale++; watchlistBlocked = true }
                            TraktMutationSendResult.ALREADY_HANDLED -> alreadyHandled++
                            TraktMutationSendResult.DROPPED_OTHER_ACCOUNT -> droppedAsStale++
                        }
                    }
                }
            }
            runActor { notifyAccountChangedInActor() }
            OfflineQueueFlushResult(succeeded, failed, droppedAsStale, skipped, alreadyHandled, rejected)
        }
    }

    companion object {
        const val DEFAULT_CATALOG_CACHE_TTL_MS = 15L * 60L * 1000L
        const val DEFAULT_META_CACHE_TTL_MS = 6L * 60L * 60L * 1000L
        const val DEFAULT_RATINGS_CACHE_TTL_MS = 24L * 60L * 60L * 1000L
        private const val RATINGS_MEMORY_CACHE_MAX = 512
        private const val TMDB_CAST_CACHE_MAX = 512
        const val DEFAULT_PROGRESS_SYNC_INTERVAL_MS = 30L * 1000L
        private const val SCROBBLE_HISTORY_RECONCILE_WINDOW_MS = 10L * 60L * 1000L
        private const val SCROBBLE_CLOCK_SKEW_MS = 60L * 1000L
        private const val CONFLICT_HISTORY_QUERY_PAD_MS = 60L * 1000L
        private const val DEFAULT_CONFLICT_PARK_DURATION_MS = 24L * 60L * 60L * 1000L
        private const val TYPE_CONFLICT = "type_conflict"
        private const val UNMAPPED_FOR_TRAKT = "unmapped_for_trakt"
        private const val STALE_DEFERRED_ROW = "stale_deferred_row"
        private const val EPISODE_ORDER_RETRY_SPACING_MS = 60_000L
        private const val DROPPED_OTHER_ACCOUNT_REASON = "stremio_account_changed"
        private const val KEY_LAST_SYNC_MS = "stremio_last_sync_ms"
        private const val KEY_STREMIO_DATA_OWNER = "stremio_data_owner"
        private const val KEY_TRAKT_DATA_OWNER = "trakt_data_owner"
        private const val KEY_TRAKT_ACTIVITIES = "trakt_last_activities_fp"

        internal fun mapToggleWatchlistResult(itemId: String, stremioResult: LibraryWriteResult, traktSendResult: TraktMutationSendResult?): WatchlistToggleResult {
            when (stremioResult) {
                LibraryWriteResult.Saved, is LibraryWriteResult.SavedWithoutEpisodeBitfield, LibraryWriteResult.Throttled -> Unit
                LibraryWriteResult.Offline -> return WatchlistToggleResult.Offline
                LibraryWriteResult.SessionChanged -> return WatchlistToggleResult.SessionChanged
                LibraryWriteResult.PlaySessionClosed -> return WatchlistToggleResult.NotSaved("play_session_closed")
                is LibraryWriteResult.NotSaved -> return WatchlistToggleResult.NotSaved(stremioResult.reason)
            }
            return when (traktSendResult) {
                null, TraktMutationSendResult.SUCCEEDED, TraktMutationSendResult.ALREADY_HANDLED -> WatchlistToggleResult.Synced
                TraktMutationSendResult.QUEUED_OFFLINE -> WatchlistToggleResult.QueuedOffline
                TraktMutationSendResult.UNMATCHED -> WatchlistToggleResult.UnmatchedOnTrakt(itemId)
                is TraktMutationSendResult.Rejected -> WatchlistToggleResult.RejectedByTrakt(itemId, traktSendResult.reason)
                TraktMutationSendResult.SESSION_CHANGED, TraktMutationSendResult.DROPPED_OTHER_ACCOUNT -> WatchlistToggleResult.SessionChanged
            }
        }

        private fun sharedBaseHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS).callTimeout(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false).build()

        private val processInstances = ConcurrentHashMap<String, DefaultVelvetDataClient>()

        /** Returns the process-wide singleton [DefaultVelvetDataClient] sharing one [OkHttpClient] pool across all 5 clients. */
        fun create(
            context: Context,
            catalogCacheTtlMs: Long = DEFAULT_CATALOG_CACHE_TTL_MS,
            metaCacheTtlMs: Long = DEFAULT_META_CACHE_TTL_MS,
            progressSyncIntervalMs: Long = DEFAULT_PROGRESS_SYNC_INTERVAL_MS,
            defaultTraktClientId: String = "",
            mdbListApiKey: String = "",
        ): DefaultVelvetDataClient = processInstances.computeIfAbsent(VelvetDataDatabase.DB_NAME) {
            val appContext = context.applicationContext
            val baseHttp = sharedBaseHttpClient()
            val addonClient = StremioAddonClient(baseHttp.newBuilder().retryOnConnectionFailure(true).build())
            val remoteHttp = baseHttp.newBuilder().readTimeout(60, TimeUnit.SECONDS).writeTimeout(10, TimeUnit.SECONDS)
                .callTimeout(0, TimeUnit.MILLISECONDS).retryOnConnectionFailure(true).build()
            DefaultVelvetDataClient(
                VelvetDataDatabase.create(appContext), SecureCredentialsStore(appContext), addonClient,
                StremioAccountClient(baseHttp, addonClient = addonClient), TraktClient(baseHttp), MdbListClient(baseHttp),
                RemoteStreamingServerClient(remoteHttp), defaultTraktClientId, mdbListApiKey,
                catalogCacheTtlMs = catalogCacheTtlMs, metaCacheTtlMs = metaCacheTtlMs, progressSyncIntervalMs = progressSyncIntervalMs,
                tmdbClient = TmdbClient(baseHttp),
            )
        }

        internal fun createForTesting(
            database: VelvetDataDatabase,
            credentialsStore: SecureCredentialsStore,
            addonClient: StremioAddonClient = StremioAddonClient(),
            accountClient: StremioAccountClient = StremioAccountClient(),
            traktClient: TraktClient = TraktClient(),
            mdbListClient: MdbListClient = MdbListClient(),
            remoteServerClient: RemoteStreamingServerClient = RemoteStreamingServerClient(),
            defaultTraktClientId: String = "",
            mdbListApiKey: String = "",
            clockMs: () -> Long = System::currentTimeMillis,
            catalogCacheTtlMs: Long = DEFAULT_CATALOG_CACHE_TTL_MS,
            metaCacheTtlMs: Long = DEFAULT_META_CACHE_TTL_MS,
            ratingsCacheTtlMs: Long = DEFAULT_RATINGS_CACHE_TTL_MS,
            progressSyncIntervalMs: Long = DEFAULT_PROGRESS_SYNC_INTERVAL_MS,
            tmdbClient: TmdbClient = TmdbClient(),
            ratingsMemoryCacheMax: Int = RATINGS_MEMORY_CACHE_MAX,
            tmdbCastCacheMax: Int = TMDB_CAST_CACHE_MAX,
        ): DefaultVelvetDataClient = DefaultVelvetDataClient(
            database, credentialsStore, addonClient, accountClient, traktClient, mdbListClient, remoteServerClient,
            defaultTraktClientId, mdbListApiKey, clockMs, catalogCacheTtlMs, metaCacheTtlMs, ratingsCacheTtlMs, progressSyncIntervalMs, tmdbClient,
            ratingsMemoryCacheMax, tmdbCastCacheMax,
        )

        internal fun clearInstancesForTesting() {
            processInstances.values.forEach { it.closeActor() }
            processInstances.clear()
        }

        private val TRAKT_RATING_IMDB_ID = Regex("^tt[0-9]{7,}$")
        private fun <K, V> boundedLruMap(maxEntries: Int): MutableMap<K, V> =
            Collections.synchronizedMap(
                object : LinkedHashMap<K, V>(minOf(maxEntries, 64), 0.75f, true) {
                    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean = size > maxEntries
                },
            )
        private fun sha256Hex(input: String): String =
            MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
