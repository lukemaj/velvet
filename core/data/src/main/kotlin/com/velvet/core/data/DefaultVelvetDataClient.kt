package com.velvet.core.data

import android.content.Context
import androidx.room.withTransaction
import com.velvet.core.model.AccountState
import com.velvet.core.model.AddonDescriptor
import com.velvet.core.model.AddonStream
import com.velvet.core.model.CatalogPage
import com.velvet.core.model.CatalogRef
import com.velvet.core.model.ExternalSubtitle
import com.velvet.core.model.LibraryItemState
import com.velvet.core.model.LibraryProgressCalculator
import com.velvet.core.model.LibrarySyncMerger
import com.velvet.core.model.MetaItem
import com.velvet.core.model.MetaPreview
import com.velvet.core.model.PersonalList
import com.velvet.core.model.PersonalListItem
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.ScrobbleDecision
import com.velvet.core.model.StreamSource
import com.velvet.core.model.StremioLibraryItem
import com.velvet.core.model.StremioQrLinkCode
import com.velvet.core.model.StremioUser
import com.velvet.core.model.SubtitleParseResult
import com.velvet.core.model.SubtitleSelectionResult
import com.velvet.core.model.SubtitleTrackDescriptor
import com.velvet.core.model.SubtitleTrackPolicy
import com.velvet.core.model.TraktClientCredentials
import com.velvet.core.model.TraktDeviceCode
import com.velvet.core.model.TraktLastActivities
import com.velvet.core.model.TraktMediaIds
import com.velvet.core.model.TraktMediaType
import com.velvet.core.model.TraktScrobblePolicy
import com.velvet.core.model.TraktScrobbleRequest
import com.velvet.core.model.TraktScrobbleResult
import com.velvet.core.model.TraktToken
import com.velvet.core.model.TraktWatchlistMutation
import com.velvet.core.model.VideoEpisode
import com.velvet.core.model.WatchlistItem
import com.velvet.core.model.WatchlistSource
import com.velvet.core.model.WatchlistSyncEngine
import com.velvet.core.storage.data.CatalogCacheEntity
import com.velvet.core.storage.data.CompletedScrobbleEntity
import com.velvet.core.storage.data.ConsumedTraktHistoryEntity
import com.velvet.core.storage.data.InstalledAddonEntity
import com.velvet.core.storage.data.LibraryItemEntity
import com.velvet.core.storage.data.MetaCacheEntity
import com.velvet.core.storage.data.OfflineMutationEntity
import com.velvet.core.storage.data.OfflineMutationTypes
import com.velvet.core.storage.data.PendingEpisodeWatchIntentEntity
import com.velvet.core.storage.data.PersonalListEntity
import com.velvet.core.storage.data.PersonalListItemEntity
import com.velvet.core.storage.data.SecretReadResult
import com.velvet.core.storage.data.SecureCredentialsStore
import com.velvet.core.storage.data.SyncMetadataEntity
import com.velvet.core.storage.data.VelvetDataDatabase
import com.velvet.core.storage.data.WatchlistItemEntity
import com.velvet.core.stremio.AddonFanOutResult
import com.velvet.core.stremio.RemoteStreamingServerClient
import com.velvet.core.stremio.ServerHealth
import com.velvet.core.stremio.StremioAccountClient
import com.velvet.core.stremio.StremioAccountException
import com.velvet.core.stremio.StremioAddonClient
import com.velvet.core.stremio.TraktApiException
import com.velvet.core.stremio.TraktClient
import com.velvet.core.stremio.TraktDevicePollResult
import com.velvet.core.stremio.TraktHistoryEntry
import com.velvet.core.stremio.TraktSyncCounts
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * Production Milestone 2 [VelvetDataClient] backed by:
 * - One process-wide singleton owner per database ([DefaultVelvetDataClient.create]); the primary
 *   constructor is `private` so callers always share one serialized state actor.
 * - One single-threaded serialized state actor (`Channel`-fed coroutine on `Dispatchers.IO.limitedParallelism(1)`)
 *   that owns all mutations to credentials, Room tables, Trakt queues, mirrors, and session generations.
 *   Network calls execute outside the actor with an immutable session snapshot and re-validate the
 *   session inside the actor before committing; gate claim/release steps run under [NonCancellable]
 *   so caller cancellation (e.g., `viewModelScope`) never strands waiters.
 * - Online-only Stremio library writes (no offline Stremio library write queue in Velvet v1): on a
 *   local cache miss, fetches the remote row first, applies the exact operation, PUTs with brief
 *   in-memory retry, commits on ack, or returns [LibraryWriteResult.Offline] leaving local state unchanged.
 * - Durable Trakt STOP scrobble queue and ordered Trakt watchlist queue.
 */
class DefaultVelvetDataClient private constructor(
    private val database: VelvetDataDatabase,
    private val credentialsStore: SecureCredentialsStore,
    private val addonClient: StremioAddonClient = StremioAddonClient(),
    private val accountClient: StremioAccountClient = StremioAccountClient(),
    private val traktClient: TraktClient = TraktClient(),
    private val remoteServerClient: RemoteStreamingServerClient = RemoteStreamingServerClient(),
    private val clockMs: () -> Long = System::currentTimeMillis,
    internal val catalogCacheTtlMs: Long = DEFAULT_CATALOG_CACHE_TTL_MS,
    internal val metaCacheTtlMs: Long = DEFAULT_META_CACHE_TTL_MS,
    internal val progressSyncIntervalMs: Long = DEFAULT_PROGRESS_SYNC_INTERVAL_MS,
    private val libraryWriteRetryDelaysMs: List<Long> = DEFAULT_WRITE_RETRY_DELAYS_MS,
) : VelvetDataClient {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private data class ActorCommand(
        val execute: suspend () -> Unit,
        val cancelWith: (Throwable) -> Unit,
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    private val actorDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val actorJob = SupervisorJob()
    private val actorScope = CoroutineScope(actorJob + actorDispatcher)
    private val commandChannel = Channel<ActorCommand>(Channel.UNLIMITED)

    // Actor-owned state (accessed EXCLUSIVELY inside `runActor` / `runActorNonCancellable`):
    private var startupValidated: Boolean = false
    private var stremioSessionGen: Long = 0L
    private var traktSessionGen: Long = 0L
    private var watchlistMutationEpoch: Long = 0L
    private val recentWatchlistMutations = mutableMapOf<String, Long>()
    private val lastPlaybackPositions = mutableMapOf<String, Long>()
    private val explicitlyMarkedWatchedInPlay = mutableSetOf<String>()
    private val lastProgressPushAttemptMs = mutableMapOf<String, Long>()
    private val inFlightLibraryWrites = mutableMapOf<String, CompletableDeferred<Unit>>()
    private val inFlightScrobbles = mutableMapOf<String, CompletableDeferred<Unit>>()
    private val inFlightTraktWatchlistOps = mutableMapOf<String, CompletableDeferred<Unit>>()
    private var inFlightTraktRefresh: Pair<TraktSessionKey, CompletableDeferred<TraktRefreshOutcome>>? = null

    private val accountRevision = MutableStateFlow(0L)

    init {
        actorScope.launch {
            for (cmd in commandChannel) {
                cmd.execute()
            }
        }
    }

    internal fun closeActor() {
        val cause = CancellationException("VelvetDataClient closed")
        commandChannel.close(cause)
        actorJob.cancel(cause)
        while (true) {
            val pending = commandChannel.tryReceive().getOrNull() ?: break
            pending.cancelWith(cause)
        }
    }

    /**
     * Test-only helper that occupies the single-threaded actor until [release] is counted down,
     * allowing deterministic cancellation probes right at the actor claim boundary.
     */
    internal suspend fun holdActorForTesting(entered: CountDownLatch, release: CountDownLatch) {
        runActor {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
    }

    /**
     * Test-only entry directly into [requireValidTraktSession] so claim-boundary cancellation
     * tests queue directly on the refresh-claim actor command behind [holdActorForTesting].
     */
    internal suspend fun requireValidTraktSessionForTesting(): Boolean =
        requireValidTraktSession() != null

    private suspend fun <T> runActor(block: suspend () -> T): T {
        val deferred = CompletableDeferred<T>()
        val cmd = ActorCommand(
            execute = {
                try {
                    ensureStartupValidatedInActor()
                    deferred.complete(block())
                } catch (t: Throwable) {
                    deferred.completeExceptionally(t)
                }
            },
            cancelWith = { cause -> deferred.completeExceptionally(cause) },
        )
        try {
            commandChannel.send(cmd)
        } catch (t: Throwable) {
            deferred.completeExceptionally(t)
            throw t
        }
        return deferred.await()
    }

    private suspend fun <T> runActorNonCancellable(block: suspend () -> T): T =
        withContext(NonCancellable) { runActor(block) }

    override val catalogs: CatalogRepository = DefaultCatalogRepository()
    override val meta: MetaRepository = DefaultMetaRepository()
    override val streams: StreamRepository = DefaultStreamRepository()
    override val library: LibraryRepository = DefaultLibraryRepository()
    override val watchlist: WatchlistRepository = DefaultWatchlistRepository()
    override val search: SearchRepository = DefaultSearchRepository()
    override val subtitles: SubtitleRepository = DefaultSubtitleRepository()
    override val scrobble: TraktScrobbleRepository = DefaultTraktScrobbleRepository()
    override val account: AccountRepository = DefaultAccountRepository()

    // --- Actor-only types & helpers (NEVER call `runActor` inside `*InActor`) ---

    private data class StremioSessionKey(
        val userId: String?,
        val generation: Long,
    ) {
        val accountScope: String? get() = userId?.takeIf { it.isNotBlank() }?.let { "stremio:$it" }
    }

    private data class StremioSessionSnapshot(
        val key: StremioSessionKey,
        val authKey: String?,
    ) {
        val userId: String? get() = key.userId
        val accountScope: String? get() = key.accountScope
        val isSignedIn: Boolean get() = !authKey.isNullOrBlank() && !userId.isNullOrBlank()
    }

    private data class TraktSessionKey(
        val accountSlug: String?,
        val generation: Long,
    ) {
        val accountScope: String? get() = accountSlug?.takeIf { it.isNotBlank() }?.let { "trakt:$it" }
    }

    private data class TraktSessionSnapshot(
        val key: TraktSessionKey,
        val credentials: TraktClientCredentials?,
        val token: TraktToken?,
    ) {
        val accountSlug: String? get() = key.accountSlug
        val accountScope: String? get() = key.accountScope
        val isConnected: Boolean get() = credentials != null && token != null && !accountSlug.isNullOrBlank()
    }

    @Serializable
    private data class DurableScrobbleAttempt(
        val playId: String,
        val request: TraktScrobbleRequest,
        val originalAttemptEpochMs: Long,
        val attemptTimestampsEpochMs: List<Long> = emptyList(),
    ) {
        fun allAttemptTimestamps(): List<Long> =
            (attemptTimestampsEpochMs + listOf(originalAttemptEpochMs, request.occurredAtEpochMs))
                .distinct()
                .sorted()
    }

    private sealed interface TraktRefreshOutcome {
        data class Succeeded(val session: TraktSessionSnapshot) : TraktRefreshOutcome
        data object Cancelled : TraktRefreshOutcome
        data object Failed : TraktRefreshOutcome
    }

    private sealed interface TraktRefreshPlan {
        data class Ready(val session: TraktSessionSnapshot) : TraktRefreshPlan
        data object Unavailable : TraktRefreshPlan
        data class WaitOn(val deferred: CompletableDeferred<TraktRefreshOutcome>) : TraktRefreshPlan
        data class PerformRefresh(
            val session: TraktSessionSnapshot,
            val deferred: CompletableDeferred<TraktRefreshOutcome>,
        ) : TraktRefreshPlan
    }

    private sealed interface TraktWatchlistClaim {
        data object DoneNothingToSend : TraktWatchlistClaim
        data object SessionMismatch : TraktWatchlistClaim
        data class WaitOn(val deferred: CompletableDeferred<Unit>) : TraktWatchlistClaim
        data class Claimed(
            val gateKey: String,
            val gate: CompletableDeferred<Unit>,
            val session: TraktSessionSnapshot,
            val row: OfflineMutationEntity,
            val mutation: TraktWatchlistMutation,
        ) : TraktWatchlistClaim
    }

    private enum class TraktMutationSendResult {
        SUCCEEDED,
        QUEUED_OFFLINE,
        UNMATCHED,
        SKIPPED_STALE,
    }

    private sealed interface ScrobbleClaim {
        data class SkipNow(val reason: String) : ScrobbleClaim
        data class WaitOn(val deferred: CompletableDeferred<Unit>) : ScrobbleClaim
        data class Claimed(
            val gateKey: String,
            val gate: CompletableDeferred<Unit>,
            val session: TraktSessionSnapshot,
            val playId: String,
            val durableRowId: Long?,
            val priorAttemptExists: Boolean,
            val attempt: DurableScrobbleAttempt?,
        ) : ScrobbleClaim
    }

    private sealed interface LibraryWriteGateClaim {
        data class WaitOn(val deferred: CompletableDeferred<Unit>) : LibraryWriteGateClaim
        data class Claimed(
            val gateKey: String,
            val gate: CompletableDeferred<Unit>,
            val session: StremioSessionSnapshot,
            val existingEntity: LibraryItemEntity?,
        ) : LibraryWriteGateClaim
    }

    private data class MirrorMetadata(
        val isMirror: Boolean,
        val traktAccountScope: String?,
        val matchedIdsJson: String?,
    )

    private data class OnlineLibraryTransformOutcome(
        val updatedItem: StremioLibraryItem,
        val mirror: MirrorMetadata,
        val onCommitInActor: (suspend () -> Unit)? = null,
    )

    /**
     * Validates credential pairs and Room ownership metadata on startup before exposing data or
     * replaying Trakt queues. Distinguishes [SecretReadResult.Missing] from [SecretReadResult.Unreadable]:
     * on a credential-read error, preserves Room and Trakt queues untouched and leaves
     * [startupValidated] `false` so validation retries once credentials become readable.
     */
    private suspend fun ensureStartupValidatedInActor() {
        if (startupValidated) return

        val stremioKeyRes = credentialsStore.readStremioAuthKeyResult()
        val stremioUserRes = credentialsStore.readStremioUserResult()
        val traktTokenRes = credentialsStore.readTraktTokenResult()
        val traktAccountRes = credentialsStore.readTraktAccountIdResult()

        if (stremioKeyRes is SecretReadResult.Unreadable ||
            stremioUserRes is SecretReadResult.Unreadable ||
            traktTokenRes is SecretReadResult.Unreadable ||
            traktAccountRes is SecretReadResult.Unreadable
        ) {
            // Transient or Keystore read failure: NEVER wipe Room or Trakt queues!
            return
        }

        // 1. Validate Stremio credentials pair & Room ownership
        val stremioKey = (stremioKeyRes as? SecretReadResult.Present)?.value
        val stremioUser = (stremioUserRes as? SecretReadResult.Present)?.value
        val roomStremioOwner = database.syncMetadataDao().get(KEY_STREMIO_DATA_OWNER)?.value
        if ((stremioKey == null) != (stremioUser == null)) {
            credentialsStore.clearStremioSession()
            clearStremioLocalDataInActor()
        } else if (stremioUser != null) {
            if (roomStremioOwner != null && roomStremioOwner != stremioUser.id) {
                clearStremioLocalDataInActor()
            }
            database.syncMetadataDao().upsert(
                SyncMetadataEntity(KEY_STREMIO_DATA_OWNER, stremioUser.id, clockMs()),
            )
        } else if (roomStremioOwner != null) {
            clearStremioLocalDataInActor()
        }

        // 2. Validate Trakt credentials pair & Room ownership
        val traktToken = (traktTokenRes as? SecretReadResult.Present)?.value
        val traktAccountId = (traktAccountRes as? SecretReadResult.Present)?.value
        val roomTraktOwner = database.syncMetadataDao().get(KEY_TRAKT_DATA_OWNER)?.value
        if ((traktToken == null) != (traktAccountId == null)) {
            credentialsStore.clearTraktToken()
            clearTraktLocalDataInActor()
        } else if (traktAccountId != null) {
            if (roomTraktOwner != null && roomTraktOwner != traktAccountId) {
                clearTraktLocalDataInActor()
            }
            val activeScope = "trakt:$traktAccountId"
            val foreignTrakt = database.offlineMutationDao().getAllPending()
                .filter { it.mutationType in OfflineMutationTypes.TRAKT_TYPES && it.accountScope != activeScope }
            for (row in foreignTrakt) {
                database.offlineMutationDao().deleteById(row.id)
            }
            database.syncMetadataDao().upsert(
                SyncMetadataEntity(KEY_TRAKT_DATA_OWNER, traktAccountId, clockMs()),
            )
        } else if (roomTraktOwner != null) {
            clearTraktLocalDataInActor()
        }

        // Mark validated ONLY after all checks & updates succeed.
        startupValidated = true
    }

    private fun readStremioSessionInActor(): StremioSessionSnapshot {
        val authKey = credentialsStore.getStremioAuthKey()
        val userId = credentialsStore.getStremioUser()?.id
        return StremioSessionSnapshot(
            key = StremioSessionKey(userId = userId, generation = stremioSessionGen),
            authKey = authKey,
        )
    }

    private fun readTraktSessionInActor(): TraktSessionSnapshot {
        val creds = credentialsStore.getTraktCredentials()
        val token = credentialsStore.getTraktToken()
        val slug = if (creds != null && token != null) {
            credentialsStore.getTraktAccountId()?.takeIf { it.isNotBlank() }
        } else {
            null
        }
        return TraktSessionSnapshot(
            key = TraktSessionKey(accountSlug = slug, generation = traktSessionGen),
            credentials = creds,
            token = token,
        )
    }

    private fun notifyAccountChangedInActor() {
        accountRevision.value = accountRevision.value + 1L
    }

    private suspend fun getInstalledAddonsInActor(): List<AddonDescriptor> =
        database.installedAddonDao().getAll().mapNotNull { entity ->
            runCatching { json.decodeFromString(AddonDescriptor.serializer(), entity.descriptorJson) }.getOrNull()
        }

    private fun sortVideosToOrderedIds(videos: List<VideoEpisode>): List<String> =
        videos
            .sortedWith(
                compareBy<VideoEpisode>(
                    { it.season ?: Int.MIN_VALUE },
                    { it.episode ?: Int.MIN_VALUE },
                    { it.releasedIso ?: "" },
                ),
            )
            .map { it.id }

    private suspend fun getOrderedVideoIdsFromCacheInActor(type: String, id: String): List<String> {
        val cached = database.metaCacheDao().get("$type|$id") ?: return emptyList()
        val metaItem = runCatching { json.decodeFromString(MetaItem.serializer(), cached.metaJson) }.getOrNull()
            ?: return emptyList()
        return sortVideosToOrderedIds(metaItem.videos)
    }

    private suspend fun clearStremioLocalDataInActor() {
        lastPlaybackPositions.clear()
        explicitlyMarkedWatchedInPlay.clear()
        lastProgressPushAttemptMs.clear()
        database.withTransaction {
            database.installedAddonDao().deleteAll()
            database.catalogCacheDao().deleteAll()
            database.metaCacheDao().deleteAll()
            database.libraryItemDao().deleteAll()
            database.pendingEpisodeWatchIntentDao().deleteAll()
            database.syncMetadataDao().deleteByKey(KEY_LAST_SYNC_MS)
            database.syncMetadataDao().deleteByKey(KEY_STREMIO_DATA_OWNER)
        }
    }

    private suspend fun clearTraktLocalDataInActor() {
        watchlistMutationEpoch++
        recentWatchlistMutations.clear()
        database.withTransaction {
            database.watchlistDao().deleteAll()
            database.personalListDao().deleteAllItems()
            database.personalListDao().deleteAllLists()
            database.offlineMutationDao().deleteByMutationTypes(OfflineMutationTypes.TRAKT_TYPES)
            database.completedScrobbleDao().deleteAll()
            database.consumedTraktHistoryDao().deleteAll()
            database.syncMetadataDao().deleteByKey(KEY_TRAKT_ACTIVITIES)
            database.syncMetadataDao().deleteByKey(KEY_TRAKT_DATA_OWNER)
        }
    }

    private fun LibraryItemEntity.toDomain(): StremioLibraryItem? =
        runCatching { json.decodeFromString(StremioLibraryItem.serializer(), itemJson) }.getOrNull()

    private fun StremioLibraryItem.toEntity(
        velvetAddedMirror: Boolean,
        mirrorTraktAccountScope: String? = null,
        mirrorMatchedIdsJson: String? = null,
    ): LibraryItemEntity = LibraryItemEntity(
        id = id,
        type = type,
        name = name,
        poster = poster,
        removed = removed,
        temp = temp,
        mtimeEpochMs = mtimeEpochMs,
        lastWatchedEpochMs = state.lastWatchedEpochMs,
        timeOffsetMs = state.timeOffsetMs,
        durationMs = state.durationMs,
        timesWatched = state.timesWatched,
        velvetAddedMirror = velvetAddedMirror,
        itemJson = json.encodeToString(StremioLibraryItem.serializer(), this),
        mirrorTraktAccountScope = if (velvetAddedMirror) mirrorTraktAccountScope else null,
        mirrorMatchedIdsJson = if (velvetAddedMirror) mirrorMatchedIdsJson else null,
    )

    private fun WatchlistItem.toEntity(): WatchlistItemEntity = WatchlistItemEntity(
        id = id,
        type = type,
        title = title,
        year = year,
        poster = poster,
        listedAtEpochMs = listedAtEpochMs,
        source = source.name,
        itemJson = json.encodeToString(WatchlistItem.serializer(), this),
    )

    private fun WatchlistItemEntity.toDomain(): WatchlistItem? =
        runCatching { json.decodeFromString(WatchlistItem.serializer(), itemJson) }.getOrNull()

    private fun decodeDurableScrobbleAttempt(payloadJson: String): DurableScrobbleAttempt? =
        runCatching { json.decodeFromString(DurableScrobbleAttempt.serializer(), payloadJson) }.getOrNull()
            ?: runCatching {
                val req = json.decodeFromString(TraktScrobbleRequest.serializer(), payloadJson)
                DurableScrobbleAttempt(
                    playId = req.idempotencyKey,
                    request = req,
                    originalAttemptEpochMs = req.occurredAtEpochMs,
                    attemptTimestampsEpochMs = listOf(req.occurredAtEpochMs),
                )
            }.getOrNull()

    private suspend fun <T> retryBrieflyOnline(block: suspend () -> T): T {
        var lastError: Exception? = null
        val totalAttempts = 1 + libraryWriteRetryDelaysMs.size
        for (attempt in 0 until totalAttempts) {
            currentCoroutineContext().ensureActive()
            try {
                return block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                if (attempt < libraryWriteRetryDelaysMs.size) {
                    val delayMs = libraryWriteRetryDelaysMs[attempt]
                    if (delayMs > 0L) {
                        delay(delayMs)
                    }
                }
            }
        }
        throw lastError ?: IllegalStateException("Online Stremio write failed")
    }

    /**
     * Online-only Stremio library write executor serialized per `itemId` via [inFlightLibraryWrites]:
     * - Gate claim and cleanup both run under [runActorNonCancellable] so cancellation never strands waiters.
     * - When signed in: on a local cache miss fetches the remote row first (brief retry), computes the
     *   exact updated row via [transform], PUTs to Stremio (brief retry), and commits to Room ONLY on
     *   positive ack after re-verifying the originating [StremioSessionKey]. On network failure returns
     *   [LibraryWriteResult.Offline] without mutating local Room state.
     * - When signed out: updates local Room directly and returns [LibraryWriteResult.Saved].
     */
    private suspend fun executeOnlineStremioLibraryWrite(
        itemId: String,
        expectedSessionKey: StremioSessionKey? = null,
        beforeRemoteCheckInActor: (suspend (StremioSessionSnapshot, LibraryItemEntity?) -> LibraryWriteResult?)? = null,
        transform: suspend (
            session: StremioSessionSnapshot,
            existingEntity: LibraryItemEntity?,
            baseItem: StremioLibraryItem?,
            now: Long,
        ) -> OnlineLibraryTransformOutcome?,
    ): LibraryWriteResult {
        var claimed: LibraryWriteGateClaim.Claimed? = null
        try {
            while (claimed == null) {
                val claim = runActorNonCancellable {
                    val busyGate = inFlightLibraryWrites[itemId]
                    if (busyGate != null) {
                        return@runActorNonCancellable LibraryWriteGateClaim.WaitOn(busyGate)
                    }
                    val session = readStremioSessionInActor()
                    val existing = database.libraryItemDao().getById(itemId)
                    val gate = CompletableDeferred<Unit>()
                    inFlightLibraryWrites[itemId] = gate
                    LibraryWriteGateClaim.Claimed(
                        gateKey = itemId,
                        gate = gate,
                        session = session,
                        existingEntity = existing,
                    )
                }
                when (claim) {
                    is LibraryWriteGateClaim.WaitOn -> claim.deferred.await()
                    is LibraryWriteGateClaim.Claimed -> claimed = claim
                }
            }

            currentCoroutineContext().ensureActive()
            val active = claimed!!
            if (expectedSessionKey != null && active.session.key != expectedSessionKey) {
                return LibraryWriteResult.SessionChanged
            }

            if (beforeRemoteCheckInActor != null) {
                val early = runActor { beforeRemoteCheckInActor(active.session, active.existingEntity) }
                if (early != null) return early
            }

            // On a local cache miss while signed in, fetch the current remote row FIRST so we never
            // overwrite a remote bookmark, watch count, or episode bitfield.
            var fetchedRemote: StremioLibraryItem? = null
            if (active.session.isSignedIn && active.existingEntity == null) {
                fetchedRemote = try {
                    retryBrieflyOnline {
                        accountClient.getLibraryItems(active.session.authKey!!, ids = listOf(itemId), all = false)
                            .firstOrNull { it.id == itemId }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return LibraryWriteResult.Offline
                }
            }

            val planned = runActor {
                val current = readStremioSessionInActor()
                if (current.key != active.session.key) {
                    return@runActor null to true
                }
                val liveExisting = database.libraryItemDao().getById(itemId)
                val baseItem = liveExisting?.toDomain() ?: fetchedRemote
                val now = clockMs()
                val outcome = transform(current, liveExisting, baseItem, now)
                outcome to false
            }
            if (planned.second) return LibraryWriteResult.SessionChanged
            val outcome = planned.first ?: return LibraryWriteResult.Saved

            if (active.session.isSignedIn) {
                val ack = try {
                    retryBrieflyOnline {
                        val ok = accountClient.putLibraryItems(active.session.authKey!!, listOf(outcome.updatedItem))
                        if (!ok) throw StremioAccountException("datastore_put_unacknowledged")
                        true
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Online-only Stremio library: leave local state UNCHANGED on offline/network failure!
                    return LibraryWriteResult.Offline
                }
                if (!ack) return LibraryWriteResult.Offline
            }

            return runActorNonCancellable {
                val current = readStremioSessionInActor()
                if (current.key != active.session.key) {
                    return@runActorNonCancellable LibraryWriteResult.SessionChanged
                }
                database.withTransaction {
                    database.libraryItemDao().upsert(
                        outcome.updatedItem.toEntity(
                            velvetAddedMirror = outcome.mirror.isMirror,
                            mirrorTraktAccountScope = outcome.mirror.traktAccountScope,
                            mirrorMatchedIdsJson = outcome.mirror.matchedIdsJson,
                        ),
                    )
                    outcome.onCommitInActor?.invoke()
                }
                LibraryWriteResult.Saved
            }
        } finally {
            val done = claimed
            if (done != null) {
                runActorNonCancellable {
                    if (inFlightLibraryWrites[done.gateKey] === done.gate) {
                        inFlightLibraryWrites.remove(done.gateKey)
                    }
                }
                done.gate.complete(Unit)
            }
        }
    }

    /**
     * Applies any pending episode watch intents for [itemId] whose `videoId` is in [orderedVideoIds],
     * pushing online if signed in, and deleting ONLY the applied intent keys.
     */
    private suspend fun applyPendingEpisodeIntentsForOrder(
        expectedSession: StremioSessionSnapshot,
        itemId: String,
        orderedVideoIds: List<String>,
    ): LibraryWriteResult {
        if (orderedVideoIds.isEmpty()) return LibraryWriteResult.Saved
        val scope = expectedSession.accountScope ?: LOCAL_ACCOUNT_SCOPE
        val applicable = runActor {
            if (readStremioSessionInActor().key != expectedSession.key) return@runActor emptyList()
            database.pendingEpisodeWatchIntentDao()
                .getForItem(scope, itemId)
                .filter { orderedVideoIds.contains(it.videoId) }
        }
        if (applicable.isEmpty()) return LibraryWriteResult.Saved

        return executeOnlineStremioLibraryWrite(
            itemId = itemId,
            expectedSessionKey = expectedSession.key,
        ) { _, existingEntity, baseItem, now ->
            var item = baseItem ?: StremioLibraryItem(
                id = itemId,
                name = applicable.last().itemName,
                type = applicable.last().itemType,
                removed = true,
                temp = true,
                ctimeEpochMs = now,
                mtimeEpochMs = now,
            )
            for (intent in applicable) {
                val nextState = LibraryProgressCalculator.applyMarkEpisodeWatched(
                    prevState = item.state,
                    videoId = intent.videoId,
                    orderedVideoIds = orderedVideoIds,
                    watched = intent.watched,
                    nowEpochMs = maxOf(now, intent.updatedAtMs),
                )
                item = item.copy(
                    mtimeEpochMs = maxOf(now, item.mtimeEpochMs + 1L),
                    state = nextState,
                )
            }
            OnlineLibraryTransformOutcome(
                updatedItem = item,
                mirror = MirrorMetadata(
                    isMirror = existingEntity?.velvetAddedMirror ?: false,
                    traktAccountScope = existingEntity?.mirrorTraktAccountScope,
                    matchedIdsJson = existingEntity?.mirrorMatchedIdsJson,
                ),
                onCommitInActor = {
                    for (appliedIntent in applicable) {
                        database.pendingEpisodeWatchIntentDao().deleteByKey(appliedIntent.compositeKey)
                    }
                },
            )
        }
    }

    // --- Cancellation-safe Trakt token refresh ---

    private suspend fun requireValidTraktSession(
        expectedKey: TraktSessionKey? = null,
    ): TraktSessionSnapshot? {
        while (true) {
            val plan: TraktRefreshPlan = runActorNonCancellable {
                val current = readTraktSessionInActor()
                if (!current.isConnected) return@runActorNonCancellable TraktRefreshPlan.Unavailable
                if (expectedKey != null && current.key != expectedKey) return@runActorNonCancellable TraktRefreshPlan.Unavailable
                val nowSec = clockMs() / 1000L
                if (!current.token!!.isExpired(nowSec)) {
                    return@runActorNonCancellable TraktRefreshPlan.Ready(current)
                }
                val existing = inFlightTraktRefresh
                if (existing != null && existing.first == current.key) {
                    return@runActorNonCancellable TraktRefreshPlan.WaitOn(existing.second)
                }
                val deferred = CompletableDeferred<TraktRefreshOutcome>()
                inFlightTraktRefresh = current.key to deferred
                TraktRefreshPlan.PerformRefresh(current, deferred)
            }

            when (plan) {
                is TraktRefreshPlan.Ready -> return plan.session
                TraktRefreshPlan.Unavailable -> return null
                is TraktRefreshPlan.WaitOn -> {
                    when (val awaited = plan.deferred.await()) {
                        is TraktRefreshOutcome.Succeeded -> {
                            return if (expectedKey != null && awaited.session.key != expectedKey) null else awaited.session
                        }
                        TraktRefreshOutcome.Cancelled -> continue
                        TraktRefreshOutcome.Failed -> return null
                    }
                }
                is TraktRefreshPlan.PerformRefresh -> {
                    val oldToken = plan.session.token!!
                    val creds = plan.session.credentials!!
                    var outcome: TraktRefreshOutcome = TraktRefreshOutcome.Failed
                    try {
                        currentCoroutineContext().ensureActive()
                        val refreshed = traktClient.refreshToken(creds, oldToken.refreshToken)
                        val committed = runActorNonCancellable {
                            val latest = readTraktSessionInActor()
                            if (latest.key != plan.session.key || latest.token?.refreshToken != oldToken.refreshToken) {
                                return@runActorNonCancellable null
                            }
                            credentialsStore.saveTraktSession(latest.accountSlug!!, refreshed)
                            notifyAccountChangedInActor()
                            latest.copy(token = refreshed)
                        }
                        outcome = if (committed != null) {
                            TraktRefreshOutcome.Succeeded(committed)
                        } else {
                            TraktRefreshOutcome.Failed
                        }
                        return committed
                    } catch (e: CancellationException) {
                        outcome = TraktRefreshOutcome.Cancelled
                        throw e
                    } finally {
                        runActorNonCancellable {
                            if (inFlightTraktRefresh?.second === plan.deferred) {
                                inFlightTraktRefresh = null
                            }
                        }
                        if (!plan.deferred.isCompleted) {
                            plan.deferred.complete(outcome)
                        }
                    }
                }
            }
        }
    }

    // --- Cancellation-safe ordered Trakt watchlist sender (direct toggles + replay) ---

    private fun isTraktMutationUnmatched(add: Boolean, counts: TraktSyncCounts): Boolean =
        if (add) {
            counts.addedMovies == 0 && counts.addedShows == 0 &&
                counts.existingMovies == 0 && counts.existingShows == 0 &&
                counts.totalNotFound > 0
        } else {
            counts.deletedMovies == 0 && counts.deletedShows == 0 && counts.totalNotFound > 0
        }

    private suspend fun handleUnmatchedTraktWatchlistMutationInActor(
        expectedTraktKey: TraktSessionKey,
        mutation: TraktWatchlistMutation,
        rowId: Long,
    ) {
        if (readTraktSessionInActor().key != expectedTraktKey) return
        val liveRow = database.offlineMutationDao().findLatestForDedupeKey(
            accountScope = expectedTraktKey.accountScope!!,
            mutationTypes = OfflineMutationTypes.TRAKT_WATCHLIST_TYPES,
            dedupeKey = mutation.itemId,
        )
        if (liveRow?.id != rowId) return
        database.withTransaction {
            database.offlineMutationDao().deleteById(rowId)
            if (mutation.add) {
                database.watchlistDao().deleteById(mutation.itemId)
            }
            val existing = database.libraryItemDao().getById(mutation.itemId)
            if (existing != null && existing.mirrorTraktAccountScope == expectedTraktKey.accountScope) {
                database.libraryItemDao().setVelvetAddedMirror(
                    id = mutation.itemId,
                    isMirror = false,
                    traktAccountScope = null,
                    matchedIdsJson = null,
                )
            }
        }
    }

    private suspend fun sendTraktWatchlistMutationForItem(
        expectedTraktKey: TraktSessionKey,
        itemId: String,
        expectedRowId: Long?,
    ): TraktMutationSendResult {
        var claimed: TraktWatchlistClaim.Claimed? = null
        try {
            while (claimed == null) {
                val claim = runActorNonCancellable {
                    val current = readTraktSessionInActor()
                    if (!current.isConnected || current.key != expectedTraktKey) {
                        return@runActorNonCancellable TraktWatchlistClaim.SessionMismatch
                    }
                    val activeScope = current.accountScope!!
                    val gateKey = "$activeScope:$itemId"
                    val busyGate = inFlightTraktWatchlistOps[gateKey]
                    if (busyGate != null) {
                        return@runActorNonCancellable TraktWatchlistClaim.WaitOn(busyGate)
                    }
                    val liveRow = database.offlineMutationDao().findLatestForDedupeKey(
                        accountScope = activeScope,
                        mutationTypes = OfflineMutationTypes.TRAKT_WATCHLIST_TYPES,
                        dedupeKey = itemId,
                    ) ?: return@runActorNonCancellable TraktWatchlistClaim.DoneNothingToSend
                    if (expectedRowId != null && liveRow.id != expectedRowId) {
                        return@runActorNonCancellable TraktWatchlistClaim.DoneNothingToSend
                    }
                    val mutation = runCatching {
                        json.decodeFromString(TraktWatchlistMutation.serializer(), liveRow.payloadJson)
                    }.getOrNull()
                    if (mutation == null) {
                        database.offlineMutationDao().deleteById(liveRow.id)
                        return@runActorNonCancellable TraktWatchlistClaim.DoneNothingToSend
                    }
                    val gate = CompletableDeferred<Unit>()
                    inFlightTraktWatchlistOps[gateKey] = gate
                    TraktWatchlistClaim.Claimed(
                        gateKey = gateKey,
                        gate = gate,
                        session = current,
                        row = liveRow,
                        mutation = mutation,
                    )
                }
                when (claim) {
                    TraktWatchlistClaim.DoneNothingToSend -> return TraktMutationSendResult.SKIPPED_STALE
                    TraktWatchlistClaim.SessionMismatch -> return TraktMutationSendResult.SKIPPED_STALE
                    is TraktWatchlistClaim.WaitOn -> claim.deferred.await()
                    is TraktWatchlistClaim.Claimed -> claimed = claim
                }
            }

            currentCoroutineContext().ensureActive()
            val active = claimed!!
            val validTrakt = requireValidTraktSession(expectedKey = active.session.key)
                ?: return TraktMutationSendResult.QUEUED_OFFLINE

            return try {
                val counts = if (active.mutation.add) {
                    traktClient.addToWatchlist(validTrakt.credentials!!, validTrakt.token!!.accessToken, active.mutation)
                } else {
                    traktClient.removeFromWatchlist(validTrakt.credentials!!, validTrakt.token!!.accessToken, active.mutation)
                }
                val unmatched = isTraktMutationUnmatched(active.mutation.add, counts)
                runActorNonCancellable {
                    if (readTraktSessionInActor().key != active.session.key) {
                        return@runActorNonCancellable TraktMutationSendResult.SKIPPED_STALE
                    }
                    val liveRow = database.offlineMutationDao().findLatestForDedupeKey(
                        accountScope = active.session.accountScope!!,
                        mutationTypes = OfflineMutationTypes.TRAKT_WATCHLIST_TYPES,
                        dedupeKey = itemId,
                    )
                    if (liveRow?.id != active.row.id) {
                        return@runActorNonCancellable TraktMutationSendResult.SKIPPED_STALE
                    }
                    if (unmatched) {
                        handleUnmatchedTraktWatchlistMutationInActor(active.session.key, active.mutation, active.row.id)
                        TraktMutationSendResult.UNMATCHED
                    } else {
                        database.offlineMutationDao().deleteById(active.row.id)
                        TraktMutationSendResult.SUCCEEDED
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: TraktApiException) {
                runActorNonCancellable {
                    if (readTraktSessionInActor().key == active.session.key &&
                        database.offlineMutationDao().findById(active.row.id) != null
                    ) {
                        database.offlineMutationDao().recordFailure(active.row.id, e.errorCode)
                    }
                }
                TraktMutationSendResult.QUEUED_OFFLINE
            } catch (_: Exception) {
                runActorNonCancellable {
                    if (readTraktSessionInActor().key == active.session.key &&
                        database.offlineMutationDao().findById(active.row.id) != null
                    ) {
                        database.offlineMutationDao().recordFailure(active.row.id, "trakt_watchlist_error")
                    }
                }
                TraktMutationSendResult.QUEUED_OFFLINE
            }
        } finally {
            val done = claimed
            if (done != null) {
                runActorNonCancellable {
                    if (inFlightTraktWatchlistOps[done.gateKey] === done.gate) {
                        inFlightTraktWatchlistOps.remove(done.gateKey)
                    }
                }
                done.gate.complete(Unit)
            }
        }
    }

    // --- CatalogRepository ---

    private inner class DefaultCatalogRepository : CatalogRepository {
        override fun observeHomeCatalogs(): Flow<List<CatalogRef>> =
            database.installedAddonDao().observeAll()
                .onStart { runActor { } }
                .map { entities ->
                    entities.flatMap { entity ->
                        val addon = runCatching {
                            json.decodeFromString(AddonDescriptor.serializer(), entity.descriptorJson)
                        }.getOrNull() ?: return@flatMap emptyList()
                        addon.manifest.catalogs
                            .filterNot { it.requiresSearch() }
                            .map { catalog ->
                                CatalogRef(
                                    addonId = addon.manifest.id,
                                    addonName = addon.manifest.name,
                                    transportUrl = addon.transportUrl,
                                    type = catalog.type,
                                    catalogId = catalog.id,
                                    name = catalog.name ?: "${addon.manifest.name} (${catalog.type})",
                                    supportsSearch = catalog.supportsSearch(),
                                    genres = catalog.extra.firstOrNull { it.name == "genre" }?.options.orEmpty(),
                                )
                            }
                    }
                }

        override suspend fun loadCatalogPage(
            ref: CatalogRef,
            extra: Map<String, String>,
            forceRefresh: Boolean,
        ): CatalogPage {
            val instanceHash = sha256Hex(ref.transportUrl.trim())
            val extraKey = extra.entries.sortedBy { it.key }.joinToString("&") { "${it.key}=${it.value}" }
            val cacheKey = "$instanceHash|${ref.addonId}|${ref.type}|${ref.catalogId}|$extraKey"

            data class CatalogPlan(
                val startSession: StremioSessionSnapshot,
                val cachedPage: CatalogPage?,
                val cachedEntity: CatalogCacheEntity?,
                val addon: AddonDescriptor?,
                val now: Long,
            )

            val plan = runActor {
                val now = clockMs()
                val session = readStremioSessionInActor()
                // Validate transport URL ownership against the current account's installed addon set!
                val ownedAddon = getInstalledAddonsInActor().firstOrNull {
                    it.transportUrl.trim() == ref.transportUrl.trim()
                }
                if (ownedAddon == null) {
                    return@runActor CatalogPlan(session, null, null, null, now)
                }
                val cached = database.catalogCacheDao().get(cacheKey)
                val freshCachedPage = if (!forceRefresh && cached != null && (now - cached.fetchedAtMs) <= catalogCacheTtlMs) {
                    runCatching {
                        json.decodeFromString(ListSerializer(MetaPreview.serializer()), cached.itemsJson)
                    }.getOrNull()?.let { items ->
                        CatalogPage(
                            ref = ref,
                            items = items,
                            hasMore = items.size >= 20,
                            fromCache = true,
                            fetchedAtEpochMs = cached.fetchedAtMs,
                        )
                    }
                } else {
                    null
                }
                CatalogPlan(session, freshCachedPage, cached, ownedAddon, now)
            }
            if (plan.addon == null) {
                return CatalogPage(
                    ref = ref,
                    items = emptyList(),
                    hasMore = false,
                    fromCache = false,
                    fetchedAtEpochMs = plan.now,
                )
            }
            if (plan.cachedPage != null) return plan.cachedPage

            return try {
                val items = addonClient.fetchCatalog(plan.addon, ref.type, ref.catalogId, extra)
                val stillValid = runActor {
                    if (readStremioSessionInActor().key != plan.startSession.key) {
                        return@runActor false
                    }
                    database.catalogCacheDao().upsert(
                        CatalogCacheEntity(
                            cacheKey = cacheKey,
                            addonId = ref.addonId,
                            type = ref.type,
                            catalogId = ref.catalogId,
                            itemsJson = json.encodeToString(ListSerializer(MetaPreview.serializer()), items),
                            fetchedAtMs = plan.now,
                        ),
                    )
                    true
                }
                if (!stillValid) {
                    return CatalogPage(
                        ref = ref,
                        items = emptyList(),
                        hasMore = false,
                        fromCache = false,
                        fetchedAtEpochMs = plan.now,
                    )
                }
                CatalogPage(
                    ref = ref,
                    items = items,
                    hasMore = items.size >= 20,
                    fromCache = false,
                    fetchedAtEpochMs = plan.now,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val cached = plan.cachedEntity
                val stillValid = runActor { readStremioSessionInActor().key == plan.startSession.key }
                if (stillValid && cached != null) {
                    val staleItems = runCatching {
                        json.decodeFromString(ListSerializer(MetaPreview.serializer()), cached.itemsJson)
                    }.getOrDefault(emptyList())
                    CatalogPage(
                        ref = ref,
                        items = staleItems,
                        hasMore = false,
                        fromCache = true,
                        fetchedAtEpochMs = cached.fetchedAtMs,
                    )
                } else {
                    throw e
                }
            }
        }
    }

    // --- MetaRepository ---

    private inner class DefaultMetaRepository : MetaRepository {
        override suspend fun getMeta(type: String, id: String, forceRefresh: Boolean): MetaItem? {
            val cacheKey = "$type|$id"

            data class MetaPlan(
                val startSession: StremioSessionSnapshot,
                val freshCached: MetaItem?,
                val fallbackCached: MetaItem?,
                val addons: List<AddonDescriptor>,
                val now: Long,
            )

            val plan = runActor {
                val now = clockMs()
                val session = readStremioSessionInActor()
                val cached = database.metaCacheDao().get(cacheKey)
                val parsed = cached?.let {
                    runCatching { json.decodeFromString(MetaItem.serializer(), it.metaJson) }.getOrNull()
                }
                val freshCached = if (!forceRefresh && cached != null && parsed != null && (now - cached.fetchedAtMs) <= metaCacheTtlMs) {
                    parsed
                } else {
                    null
                }
                MetaPlan(session, freshCached, parsed, getInstalledAddonsInActor(), now)
            }
            if (plan.freshCached != null) {
                val ordered = sortVideosToOrderedIds(plan.freshCached.videos)
                if (ordered.isNotEmpty()) {
                    applyPendingEpisodeIntentsForOrder(plan.startSession, id, ordered)
                }
                val stillValid = runActor { readStremioSessionInActor().key == plan.startSession.key }
                return if (stillValid) plan.freshCached else null
            }

            val fresh = addonClient.fetchMetaParallel(plan.addons, type, id)
            if (fresh != null) {
                val ordered = sortVideosToOrderedIds(fresh.videos)
                val cachedOk = runActor {
                    val current = readStremioSessionInActor()
                    if (current.key != plan.startSession.key) {
                        return@runActor false
                    }
                    database.metaCacheDao().upsert(
                        MetaCacheEntity(
                            cacheKey = cacheKey,
                            type = type,
                            id = id,
                            metaJson = json.encodeToString(MetaItem.serializer(), fresh),
                            fetchedAtMs = plan.now,
                        ),
                    )
                    true
                }
                if (!cachedOk) return null
                if (ordered.isNotEmpty()) {
                    applyPendingEpisodeIntentsForOrder(plan.startSession, id, ordered)
                }
                // Re-validate originating session AFTER any pending-episode PUT before returning!
                val stillValidAfterPut = runActor { readStremioSessionInActor().key == plan.startSession.key }
                return if (stillValidAfterPut) fresh else null
            }
            val stillValid = runActor { readStremioSessionInActor().key == plan.startSession.key }
            return if (stillValid) plan.fallbackCached else null
        }
    }

    // --- StreamRepository ---

    private inner class DefaultStreamRepository : StreamRepository {
        override suspend fun getStreams(type: String, id: String): AddonFanOutResult<AddonStream> {
            val (startSession, addons) = runActor { readStremioSessionInActor() to getInstalledAddonsInActor() }
            val result = addonClient.fetchStreamsParallel(addons, type, id)
            val stillValid = runActor { readStremioSessionInActor().key == startSession.key }
            return if (stillValid) result else AddonFanOutResult(emptyList())
        }

        override suspend fun resolveStreamUrl(
            source: StreamSource,
            serverConfig: RemoteServerConfig?,
        ): String = when (source) {
            is StreamSource.DirectHttp -> source.url
            is StreamSource.RemoteTorrent -> {
                val cfg = serverConfig ?: runActor { credentialsStore.getRemoteServerConfig() }
                    ?: throw IllegalStateException("Remote streaming server is not configured")
                remoteServerClient.resolveTorrent(cfg, source).url
            }
        }
    }

    // --- LibraryRepository (Online-only Stremio library writes) ---

    private inner class DefaultLibraryRepository : LibraryRepository {
        override fun observeLibrary(): Flow<List<StremioLibraryItem>> =
            database.libraryItemDao().observeAll()
                .onStart { runActor { } }
                .map { entities ->
                    LibrarySyncMerger.activeLibrary(entities.mapNotNull { it.toDomain() })
                }

        override fun observeContinueWatching(): Flow<List<StremioLibraryItem>> =
            database.libraryItemDao().observeAll()
                .onStart { runActor { } }
                .map { entities ->
                    LibrarySyncMerger.continueWatching(entities.mapNotNull { it.toDomain() })
                }

        override fun observeItem(id: String): Flow<StremioLibraryItem?> =
            database.libraryItemDao().observeAll()
                .onStart { runActor { } }
                .map { entities ->
                    entities.firstOrNull { it.id == id }?.toDomain()
                }

        override suspend fun syncWithRemote(): LibrarySyncOutcome {
            val startSession = runActor { readStremioSessionInActor() }
            if (!startSession.isSignedIn) {
                return LibrarySyncOutcome(syncedRemoteCount = 0, pushedLocalCount = 0, queuedOffline = false)
            }

            val remoteItems = accountClient.getLibraryItems(startSession.authKey!!, all = true)
            val syncedCount = runActor {
                val current = readStremioSessionInActor()
                if (current.key != startSession.key || !current.isSignedIn) {
                    return@runActor 0
                }
                val existingMap = database.libraryItemDao().getAll().associateBy { it.id }
                val entities = remoteItems.map { remote ->
                    val prev = existingMap[remote.id]
                    remote.toEntity(
                        velvetAddedMirror = if (remote.removed) false else (prev?.velvetAddedMirror ?: false),
                        mirrorTraktAccountScope = if (remote.removed) null else prev?.mirrorTraktAccountScope,
                        mirrorMatchedIdsJson = if (remote.removed) null else prev?.mirrorMatchedIdsJson,
                    )
                }
                database.withTransaction {
                    if (entities.isNotEmpty()) {
                        database.libraryItemDao().upsertAll(entities)
                    }
                    database.syncMetadataDao().upsert(
                        SyncMetadataEntity(KEY_LAST_SYNC_MS, clockMs().toString(), clockMs()),
                    )
                }
                notifyAccountChangedInActor()
                remoteItems.size
            }

            return LibrarySyncOutcome(
                syncedRemoteCount = syncedCount,
                pushedLocalCount = 0,
                queuedOffline = false,
            )
        }

        override suspend fun recordPlaybackProgress(
            item: MetaPreview,
            positionMs: Long,
            durationMs: Long,
            videoId: String?,
            isSeek: Boolean,
            isNewPlaySession: Boolean,
        ): LibraryWriteResult = executeOnlineStremioLibraryWrite(
            itemId = item.id,
            beforeRemoteCheckInActor = { session, existingEntity ->
                if (!session.isSignedIn) return@executeOnlineStremioLibraryWrite null
                val now = clockMs()
                val existing = existingEntity?.toDomain()
                val targetVideoId = videoId ?: existing?.state?.videoId ?: item.id
                val posKey = "${item.id}|$targetVideoId"
                val prevPos = if (isNewPlaySession) null else lastPlaybackPositions[posKey]
                val preview = LibraryProgressCalculator.applyProgress(
                    prevState = existing?.state ?: LibraryItemState(),
                    previousPlaybackPositionMs = prevPos,
                    positionMs = positionMs,
                    durationMs = durationMs,
                    videoId = targetVideoId,
                    nowEpochMs = now,
                    orderedVideoIds = emptyList(),
                    isSeek = isSeek,
                    isNewPlaySession = isNewPlaySession,
                )
                val lastAttempt = lastProgressPushAttemptMs[item.id]
                val shouldPushNow = preview.newlyCompleted ||
                    isSeek ||
                    isNewPlaySession ||
                    lastAttempt == null ||
                    (now - lastAttempt) >= progressSyncIntervalMs
                if (!shouldPushNow) {
                    // Throttled tick: keep in-memory playback position updated, skip remote PUT.
                    lastPlaybackPositions[posKey] = preview.lastPlaybackPositionMs
                    LibraryWriteResult.Throttled
                } else {
                    // Throttle on last ATTEMPT so a 503 outage sends at most 1 PUT per 30s interval.
                    lastProgressPushAttemptMs[item.id] = now
                    null
                }
            },
        ) { _, existingEntity, baseItem, now ->
            val targetVideoId = videoId ?: baseItem?.state?.videoId ?: item.id
            val orderedVideoIds = if (item.type == "series") {
                getOrderedVideoIdsFromCacheInActor(item.type, item.id)
            } else {
                emptyList()
            }
            val posKey = "${item.id}|$targetVideoId"
            val switchedVideo = baseItem?.state?.videoId != null && baseItem.state.videoId != targetVideoId
            val prevPos = if (isNewPlaySession) null else lastPlaybackPositions[posKey]

            val progressResult = LibraryProgressCalculator.applyProgress(
                prevState = baseItem?.state ?: LibraryItemState(),
                previousPlaybackPositionMs = prevPos,
                positionMs = positionMs,
                durationMs = durationMs,
                videoId = targetVideoId,
                nowEpochMs = now,
                orderedVideoIds = orderedVideoIds,
                isSeek = isSeek,
                isNewPlaySession = isNewPlaySession,
            )

            val updated = if (baseItem != null) {
                baseItem.copy(
                    name = item.name.ifBlank { baseItem.name },
                    poster = item.poster ?: baseItem.poster,
                    mtimeEpochMs = maxOf(now, baseItem.mtimeEpochMs + 1L),
                    state = progressResult.state,
                )
            } else {
                StremioLibraryItem(
                    id = item.id,
                    name = item.name,
                    type = item.type,
                    poster = item.poster,
                    posterShape = item.posterShape,
                    removed = true,
                    temp = true,
                    ctimeEpochMs = now,
                    mtimeEpochMs = now,
                    state = progressResult.state,
                )
            }

            OnlineLibraryTransformOutcome(
                updatedItem = updated,
                mirror = MirrorMetadata(
                    isMirror = existingEntity?.velvetAddedMirror ?: false,
                    traktAccountScope = existingEntity?.mirrorTraktAccountScope,
                    matchedIdsJson = existingEntity?.mirrorMatchedIdsJson,
                ),
                onCommitInActor = {
                    if (isNewPlaySession || switchedVideo) {
                        explicitlyMarkedWatchedInPlay.remove(posKey)
                    }
                    lastPlaybackPositions[posKey] = progressResult.lastPlaybackPositionMs
                },
            )
        }

        override suspend fun finishPlaybackSession(
            item: MetaPreview,
            positionMs: Long,
            durationMs: Long,
            videoId: String?,
        ): LibraryWriteResult = executeOnlineStremioLibraryWrite(
            itemId = item.id,
            beforeRemoteCheckInActor = { session, _ ->
                if (session.isSignedIn) {
                    lastProgressPushAttemptMs[item.id] = clockMs()
                }
                null
            },
        ) { _, existingEntity, baseItem, now ->
            val targetVideoId = videoId ?: baseItem?.state?.videoId ?: item.id
            val posKey = "${item.id}|$targetVideoId"
            val explicitMark = posKey in explicitlyMarkedWatchedInPlay

            val endedState = LibraryProgressCalculator.applyPlaybackEnded(
                prevState = baseItem?.state ?: LibraryItemState(videoId = targetVideoId),
                positionMs = positionMs,
                durationMs = durationMs,
                nowEpochMs = now,
                explicitlyMarkedWatchedInPlay = explicitMark,
            )

            val updated = if (baseItem != null) {
                baseItem.copy(
                    name = item.name.ifBlank { baseItem.name },
                    poster = item.poster ?: baseItem.poster,
                    mtimeEpochMs = maxOf(now, baseItem.mtimeEpochMs + 1L),
                    state = endedState,
                )
            } else {
                StremioLibraryItem(
                    id = item.id,
                    name = item.name,
                    type = item.type,
                    poster = item.poster,
                    posterShape = item.posterShape,
                    removed = true,
                    temp = true,
                    ctimeEpochMs = now,
                    mtimeEpochMs = now,
                    state = endedState,
                )
            }

            OnlineLibraryTransformOutcome(
                updatedItem = updated,
                mirror = MirrorMetadata(
                    isMirror = existingEntity?.velvetAddedMirror ?: false,
                    traktAccountScope = existingEntity?.mirrorTraktAccountScope,
                    matchedIdsJson = existingEntity?.mirrorMatchedIdsJson,
                ),
                onCommitInActor = {
                    lastPlaybackPositions.remove(posKey)
                    explicitlyMarkedWatchedInPlay.remove(posKey)
                },
            )
        }

        override suspend fun markWatched(
            item: MetaPreview,
            watched: Boolean,
            videoId: String?,
        ): LibraryWriteResult {
            if (videoId != null && videoId != item.id) {
                return markEpisodeWatched(item = item, videoId = videoId, orderedVideoIds = emptyList(), watched = watched)
            }

            return executeOnlineStremioLibraryWrite(itemId = item.id) { _, existingEntity, baseItem, now ->
                val prevState = baseItem?.state ?: LibraryItemState()
                val targetVideoId = videoId ?: prevState.videoId ?: item.id
                val posKey = "${item.id}|$targetVideoId"

                val nextState = if (watched) {
                    prevState.copy(
                        timesWatched = (prevState.timesWatched + 1).coerceAtLeast(1),
                        flaggedWatched = 1,
                        timeOffsetMs = 0L,
                        lastWatchedEpochMs = now,
                        videoId = targetVideoId,
                    )
                } else {
                    prevState.copy(
                        timesWatched = 0,
                        flaggedWatched = 0,
                        videoId = videoId ?: prevState.videoId,
                    )
                }

                val updated = if (baseItem != null) {
                    baseItem.copy(
                        name = item.name.ifBlank { baseItem.name },
                        poster = item.poster ?: baseItem.poster,
                        mtimeEpochMs = maxOf(now, baseItem.mtimeEpochMs + 1L),
                        state = nextState,
                    )
                } else {
                    StremioLibraryItem(
                        id = item.id,
                        name = item.name,
                        type = item.type,
                        poster = item.poster,
                        posterShape = item.posterShape,
                        removed = true,
                        temp = true,
                        ctimeEpochMs = now,
                        mtimeEpochMs = now,
                        state = nextState,
                    )
                }

                OnlineLibraryTransformOutcome(
                    updatedItem = updated,
                    mirror = MirrorMetadata(
                        isMirror = existingEntity?.velvetAddedMirror ?: false,
                        traktAccountScope = existingEntity?.mirrorTraktAccountScope,
                        matchedIdsJson = existingEntity?.mirrorMatchedIdsJson,
                    ),
                    onCommitInActor = {
                        if (watched) {
                            explicitlyMarkedWatchedInPlay.add(posKey)
                        } else {
                            explicitlyMarkedWatchedInPlay.remove(posKey)
                        }
                    },
                )
            }
        }

        override suspend fun markEpisodeWatched(
            item: MetaPreview,
            videoId: String,
            orderedVideoIds: List<String>,
            watched: Boolean,
        ): LibraryWriteResult {
            val (startSession, cachedOrder) = runActor {
                val s = readStremioSessionInActor()
                val order = orderedVideoIds.ifEmpty { getOrderedVideoIdsFromCacheInActor(item.type, item.id) }
                s to order
            }

            val resolvedOrder = if (cachedOrder.isNotEmpty() && cachedOrder.contains(videoId)) {
                cachedOrder
            } else {
                val fetched = try {
                    meta.getMeta(item.type, item.id)?.let { sortVideosToOrderedIds(it.videos) }.orEmpty()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
                fetched.ifEmpty {
                    runActor {
                        if (readStremioSessionInActor().key == startSession.key) {
                            getOrderedVideoIdsFromCacheInActor(item.type, item.id)
                        } else {
                            emptyList()
                        }
                    }
                }
            }

            if (resolvedOrder.isEmpty() || !resolvedOrder.contains(videoId)) {
                val persisted = runActor {
                    val current = readStremioSessionInActor()
                    if (current.key != startSession.key) return@runActor false
                    val scope = current.accountScope ?: LOCAL_ACCOUNT_SCOPE
                    val posKey = "${item.id}|$videoId"
                    if (watched) explicitlyMarkedWatchedInPlay.add(posKey) else explicitlyMarkedWatchedInPlay.remove(posKey)
                    database.pendingEpisodeWatchIntentDao().upsert(
                        PendingEpisodeWatchIntentEntity(
                            compositeKey = "$scope|${item.id}|$videoId",
                            accountScope = scope,
                            itemId = item.id,
                            itemType = item.type,
                            itemName = item.name,
                            videoId = videoId,
                            watched = watched,
                            updatedAtMs = clockMs(),
                        ),
                    )
                    true
                }
                return if (persisted) LibraryWriteResult.MetadataPending else LibraryWriteResult.SessionChanged
            }

            return executeOnlineStremioLibraryWrite(
                itemId = item.id,
                expectedSessionKey = startSession.key,
            ) { session, existingEntity, baseItem, now ->
                val scope = session.accountScope ?: LOCAL_ACCOUNT_SCOPE
                val posKey = "${item.id}|$videoId"
                var currentItem = baseItem ?: StremioLibraryItem(
                    id = item.id,
                    name = item.name,
                    type = item.type,
                    poster = item.poster,
                    posterShape = item.posterShape,
                    removed = true,
                    temp = true,
                    ctimeEpochMs = now,
                    mtimeEpochMs = now,
                )

                val pending = database.pendingEpisodeWatchIntentDao().getForItem(scope, item.id)
                val appliedPendingKeys = mutableListOf<String>()
                for (intent in pending) {
                    if (intent.videoId == videoId) {
                        appliedPendingKeys.add(intent.compositeKey)
                        continue
                    }
                    if (!resolvedOrder.contains(intent.videoId)) {
                        continue
                    }
                    val state = LibraryProgressCalculator.applyMarkEpisodeWatched(
                        prevState = currentItem.state,
                        videoId = intent.videoId,
                        orderedVideoIds = resolvedOrder,
                        watched = intent.watched,
                        nowEpochMs = maxOf(now, intent.updatedAtMs),
                    )
                    currentItem = currentItem.copy(
                        mtimeEpochMs = maxOf(now, currentItem.mtimeEpochMs + 1L),
                        state = state,
                    )
                    appliedPendingKeys.add(intent.compositeKey)
                }

                val nextState = LibraryProgressCalculator.applyMarkEpisodeWatched(
                    prevState = currentItem.state,
                    videoId = videoId,
                    orderedVideoIds = resolvedOrder,
                    watched = watched,
                    nowEpochMs = now,
                )
                val updated = currentItem.copy(
                    name = item.name.ifBlank { currentItem.name },
                    poster = item.poster ?: currentItem.poster,
                    mtimeEpochMs = maxOf(now, currentItem.mtimeEpochMs + 1L),
                    state = nextState,
                )

                OnlineLibraryTransformOutcome(
                    updatedItem = updated,
                    mirror = MirrorMetadata(
                        isMirror = existingEntity?.velvetAddedMirror ?: false,
                        traktAccountScope = existingEntity?.mirrorTraktAccountScope,
                        matchedIdsJson = existingEntity?.mirrorMatchedIdsJson,
                    ),
                    onCommitInActor = {
                        if (watched) explicitlyMarkedWatchedInPlay.add(posKey) else explicitlyMarkedWatchedInPlay.remove(posKey)
                        for (key in appliedPendingKeys) {
                            database.pendingEpisodeWatchIntentDao().deleteByKey(key)
                        }
                    },
                )
            }
        }

        override suspend fun removeFromLibrary(itemId: String): LibraryWriteResult =
            executeOnlineStremioLibraryWrite(itemId = itemId) { _, _, baseItem, now ->
                val existing = baseItem ?: return@executeOnlineStremioLibraryWrite null
                val tombstone = existing.copy(
                    removed = true,
                    temp = false,
                    mtimeEpochMs = maxOf(now, existing.mtimeEpochMs + 1L),
                )
                OnlineLibraryTransformOutcome(
                    updatedItem = tombstone,
                    mirror = MirrorMetadata(isMirror = false, traktAccountScope = null, matchedIdsJson = null),
                )
            }
    }

    // --- WatchlistRepository ---

    private inner class DefaultWatchlistRepository : WatchlistRepository {
        override fun observeWatchlist(): Flow<List<WatchlistItem>> =
            combine(
                accountRevision,
                database.watchlistDao().observeAll(),
                database.libraryItemDao().observeAll(),
            ) { _, _, _ ->
                // Read credentials & rows atomically inside the actor AFTER startup owner validation!
                runActor {
                    if (readTraktSessionInActor().isConnected) {
                        database.watchlistDao().getAll().mapNotNull { it.toDomain() }
                    } else {
                        WatchlistSyncEngine.fallbackWatchlistFromStremioLibrary(
                            database.libraryItemDao().getAll().mapNotNull { it.toDomain() },
                        )
                    }
                }
            }
                .onStart { runActor { } }
                .flowOn(Dispatchers.IO)

        override fun observeIsOnWatchlist(id: String): Flow<Boolean> =
            observeWatchlist().map { list -> list.any { it.id == id } }

        override fun observePersonalLists(): Flow<List<PersonalList>> =
            database.personalListDao().observeLists()
                .onStart { runActor { } }
                .map { list ->
                    list.map {
                        PersonalList(
                            id = it.id,
                            slug = it.slug,
                            name = it.name,
                            description = it.description,
                            itemCount = it.itemCount,
                            updatedAtEpochMs = it.updatedAtEpochMs,
                            enabledOnHome = it.enabledOnHome,
                        )
                    }
                }

        override fun observeHomePersonalLists(): Flow<List<PersonalList>> =
            database.personalListDao().observeHomeLists()
                .onStart { runActor { } }
                .map { list ->
                    list.map {
                        PersonalList(
                            id = it.id,
                            slug = it.slug,
                            name = it.name,
                            description = it.description,
                            itemCount = it.itemCount,
                            updatedAtEpochMs = it.updatedAtEpochMs,
                            enabledOnHome = it.enabledOnHome,
                        )
                    }
                }

        override fun observePersonalListItems(listId: String): Flow<List<PersonalListItem>> =
            database.personalListDao().observeItems(listId)
                .onStart { runActor { } }
                .map { entities ->
                    entities.mapNotNull { entity ->
                        runCatching { json.decodeFromString(PersonalListItem.serializer(), entity.itemJson) }.getOrNull()
                    }
                }

        override suspend fun toggleWatchlist(
            item: MetaPreview,
            add: Boolean,
            explicitIds: TraktMediaIds?,
        ): WatchlistToggleResult {
            data class TraktTogglePlan(
                val unmappedForTrakt: Boolean,
                val stremioSession: StremioSessionSnapshot,
                val traktSession: TraktSessionSnapshot,
                val traktRowId: Long?,
                val traktMutationIds: TraktMediaIds?,
            )

            // 1. Plan & persist Trakt watchlist mutation durably inside the actor (if Trakt connected).
            val plan = runActor {
                val now = clockMs()
                val stremioSession = readStremioSessionInActor()
                val traktSession = readTraktSessionInActor()
                val existingLibrary = database.libraryItemDao().getById(item.id)?.toDomain()

                val togglePlan = WatchlistSyncEngine.buildTogglePlan(
                    item = item,
                    addToWatchlist = add,
                    traktConnected = traktSession.isConnected,
                    existingLibraryItem = existingLibrary,
                    nowEpochMs = now,
                    explicitIds = explicitIds,
                )
                if (togglePlan.unmappedForTrakt) {
                    return@runActor TraktTogglePlan(
                        unmappedForTrakt = true,
                        stremioSession = stremioSession,
                        traktSession = traktSession,
                        traktRowId = null,
                        traktMutationIds = null,
                    )
                }

                watchlistMutationEpoch++
                recentWatchlistMutations[item.id] = watchlistMutationEpoch

                var traktRowId: Long? = null
                val traktMutation = togglePlan.traktMutation
                if (traktMutation != null && traktSession.isConnected) {
                    val traktScope = traktSession.accountScope!!
                    database.withTransaction {
                        if (add) {
                            database.watchlistDao().upsert(
                                WatchlistItem(
                                    id = item.id,
                                    type = item.type,
                                    title = item.name,
                                    poster = item.poster,
                                    ids = traktMutation.ids,
                                    listedAtEpochMs = now,
                                    source = WatchlistSource.TRAKT,
                                ).toEntity(),
                            )
                        } else {
                            database.watchlistDao().deleteById(item.id)
                        }
                        database.offlineMutationDao().deleteByDedupeKey(
                            accountScope = traktScope,
                            mutationType = OfflineMutationTypes.TRAKT_WATCHLIST_ADD,
                            dedupeKey = item.id,
                        )
                        database.offlineMutationDao().deleteByDedupeKey(
                            accountScope = traktScope,
                            mutationType = OfflineMutationTypes.TRAKT_WATCHLIST_REMOVE,
                            dedupeKey = item.id,
                        )
                        traktRowId = database.offlineMutationDao().insert(
                            OfflineMutationEntity(
                                accountScope = traktScope,
                                mutationType = if (add) {
                                    OfflineMutationTypes.TRAKT_WATCHLIST_ADD
                                } else {
                                    OfflineMutationTypes.TRAKT_WATCHLIST_REMOVE
                                },
                                dedupeKey = item.id,
                                payloadJson = json.encodeToString(TraktWatchlistMutation.serializer(), traktMutation),
                                createdAtMs = now,
                            ),
                        )
                    }
                }

                TraktTogglePlan(
                    unmappedForTrakt = false,
                    stremioSession = stremioSession,
                    traktSession = traktSession,
                    traktRowId = traktRowId,
                    traktMutationIds = traktMutation?.ids,
                )
            }

            if (plan.unmappedForTrakt) {
                return WatchlistToggleResult.UnmappedForTrakt(item.id)
            }

            // 2. Online-only Stremio library bookmark/mirror write (fetches remote row on cache miss, PUTs online).
            val stremioResult = executeOnlineStremioLibraryWrite(
                itemId = item.id,
                expectedSessionKey = plan.stremioSession.key,
            ) { _, existingEntity, baseItem, now ->
                val subPlan = WatchlistSyncEngine.buildTogglePlan(
                    item = item,
                    addToWatchlist = add,
                    traktConnected = plan.traktSession.isConnected,
                    existingLibraryItem = baseItem,
                    nowEpochMs = now,
                    explicitIds = explicitIds,
                )
                val mirror = when {
                    subPlan.markAsVelvetAddedMirror && plan.traktSession.isConnected -> MirrorMetadata(
                        isMirror = true,
                        traktAccountScope = plan.traktSession.accountScope,
                        matchedIdsJson = plan.traktMutationIds?.let {
                            json.encodeToString(TraktMediaIds.serializer(), it)
                        },
                    )
                    !add -> MirrorMetadata(isMirror = false, traktAccountScope = null, matchedIdsJson = null)
                    else -> MirrorMetadata(
                        isMirror = existingEntity?.velvetAddedMirror ?: false,
                        traktAccountScope = existingEntity?.mirrorTraktAccountScope,
                        matchedIdsJson = existingEntity?.mirrorMatchedIdsJson,
                    )
                }
                OnlineLibraryTransformOutcome(
                    updatedItem = subPlan.stremioLibraryMutation,
                    mirror = mirror,
                )
            }

            // 3. Send ordered Trakt watchlist mutation (if Trakt connected).
            val traktSendResult = if (plan.traktRowId != null) {
                sendTraktWatchlistMutationForItem(
                    expectedTraktKey = plan.traktSession.key,
                    itemId = item.id,
                    expectedRowId = plan.traktRowId,
                )
            } else {
                TraktMutationSendResult.SUCCEEDED
            }

            return when (traktSendResult) {
                TraktMutationSendResult.UNMATCHED -> WatchlistToggleResult.UnmatchedOnTrakt(item.id)
                TraktMutationSendResult.QUEUED_OFFLINE -> WatchlistToggleResult.QueuedOffline
                TraktMutationSendResult.SUCCEEDED,
                TraktMutationSendResult.SKIPPED_STALE,
                -> {
                    if (stremioResult is LibraryWriteResult.Offline) {
                        WatchlistToggleResult.QueuedOffline
                    } else {
                        WatchlistToggleResult.Synced
                    }
                }
            }
        }

        override suspend fun setPersonalListEnabledOnHome(listId: String, enabled: Boolean) {
            runActor {
                database.personalListDao().setEnabledOnHome(listId, enabled)
            }
        }

        override suspend fun syncWatchlistAndLists(forceRefresh: Boolean): WatchlistSyncOutcome {
            flushTraktWatchlistMutationsForCurrentAccount()

            data class SyncStartSnapshot(
                val traktSession: TraktSessionSnapshot,
                val stremioSession: StremioSessionSnapshot,
                val startWatchlistEpoch: Long,
                val savedFingerprint: String?,
                val ownedMirrorMtimes: Map<String, Long>,
            )

            val startSnap = runActor {
                val trakt = readTraktSessionInActor()
                val stremio = readStremioSessionInActor()
                val mirrors = if (trakt.isConnected) {
                    database.libraryItemDao()
                        .getVelvetAddedMirrorsForAccount(trakt.accountScope!!)
                        .associate { it.id to it.mtimeEpochMs }
                } else {
                    emptyMap()
                }
                SyncStartSnapshot(
                    traktSession = trakt,
                    stremioSession = stremio,
                    startWatchlistEpoch = watchlistMutationEpoch,
                    savedFingerprint = database.syncMetadataDao().get(KEY_TRAKT_ACTIVITIES)?.value,
                    ownedMirrorMtimes = mirrors,
                )
            }

            if (!startSnap.traktSession.isConnected) {
                return WatchlistSyncOutcome(itemCount = 0, personalListsCount = 0)
            }

            val validTrakt = requireValidTraktSession(expectedKey = startSnap.traktSession.key)
                ?: return WatchlistSyncOutcome(itemCount = 0, personalListsCount = 0)

            val creds = validTrakt.credentials!!
            val accessToken = validTrakt.token!!.accessToken

            val activities = try {
                traktClient.getLastActivities(creds, accessToken)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            val fingerprint = activities?.let(::buildActivityFingerprint)
            if (!forceRefresh && fingerprint != null && fingerprint == startSnap.savedFingerprint) {
                return runActor {
                    WatchlistSyncOutcome(
                        itemCount = database.watchlistDao().getAll().size,
                        personalListsCount = database.personalListDao().getLists().size,
                        skippedUnchangedByLastActivities = true,
                    )
                }
            }

            val traktWatchlist = traktClient.getWatchlist(creds, accessToken)
            val remoteLists = traktClient.getPersonalLists(creds, accessToken)
            val remoteListItems = remoteLists.associate { list ->
                list.id to try {
                    traktClient.getPersonalListItems(creds, accessToken, list.id)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
            }

            data class SyncCommitOutcome(
                val itemCount: Int,
                val personalListsCount: Int,
                val stremioSession: StremioSessionSnapshot,
                val mirrorRemovalCandidates: List<Pair<String, Long>>,
            )

            val committed = runActor {
                val currentTrakt = readTraktSessionInActor()
                if (currentTrakt.key != startSnap.traktSession.key || !currentTrakt.isConnected) {
                    return@runActor SyncCommitOutcome(0, 0, startSnap.stremioSession, emptyList())
                }
                val activeTraktScope = currentTrakt.accountScope!!
                val currentStremio = readStremioSessionInActor()
                val now = clockMs()

                val currentPendingTraktAdds = database.offlineMutationDao()
                    .getPendingForAccount(activeTraktScope)
                    .filter { it.mutationType == OfflineMutationTypes.TRAKT_WATCHLIST_ADD }
                    .map { it.dedupeKey }
                    .toSet()

                val concurrentlyToggledIds = recentWatchlistMutations
                    .filterValues { epoch -> epoch > startSnap.startWatchlistEpoch }
                    .keys

                val protectedIds = currentPendingTraktAdds + concurrentlyToggledIds

                val allLibraryEntities = database.libraryItemDao().getAll()
                val localLibraryMap = allLibraryEntities
                    .mapNotNull { entity -> entity.toDomain()?.let { entity.id to it } }
                    .toMap()

                val eligibleMirrorEntities = allLibraryEntities.filter { entity ->
                    entity.velvetAddedMirror &&
                        entity.mirrorTraktAccountScope == activeTraktScope &&
                        startSnap.ownedMirrorMtimes[entity.id] == entity.mtimeEpochMs &&
                        entity.id !in protectedIds
                }

                val mirrorIds = eligibleMirrorEntities.map { it.id }.toSet()
                val mirrorMatchedIds = eligibleMirrorEntities.mapNotNull { entity ->
                    entity.mirrorMatchedIdsJson?.let { raw ->
                        runCatching { json.decodeFromString(TraktMediaIds.serializer(), raw) }.getOrNull()
                    }?.let { entity.id to it }
                }.toMap()

                val reconciliation = WatchlistSyncEngine.reconcileExternalTraktWatchlist(
                    traktWatchlist = traktWatchlist,
                    localLibrary = localLibraryMap,
                    velvetAddedMirrorIds = mirrorIds,
                    nowEpochMs = now,
                    pendingTraktAddIds = protectedIds,
                    velvetMirrorMatchedIds = mirrorMatchedIds,
                )

                val currentLocalWatchlistMap = database.watchlistDao().getAll()
                    .mapNotNull { e -> e.toDomain()?.let { e.id to it } }
                    .toMap()
                val mergedWatchlist = LinkedHashMap<String, WatchlistItem>()
                for (item in reconciliation.authoritativeWatchlist) {
                    if (item.id in concurrentlyToggledIds && item.id !in currentLocalWatchlistMap) {
                        continue
                    }
                    mergedWatchlist[item.id] = item
                }
                for (id in protectedIds) {
                    val localAdded = currentLocalWatchlistMap[id]
                    if (localAdded != null && id !in mergedWatchlist) {
                        mergedWatchlist[id] = localAdded
                    }
                }
                val finalWatchlist = mergedWatchlist.values.toList()

                val existingEnabledMap = database.personalListDao().getLists()
                    .associate { it.id to it.enabledOnHome }
                val listEntities = remoteLists.map { list ->
                    PersonalListEntity(
                        id = list.id,
                        slug = list.slug,
                        name = list.name,
                        description = list.description,
                        itemCount = list.itemCount,
                        updatedAtEpochMs = list.updatedAtEpochMs,
                        enabledOnHome = existingEnabledMap[list.id] ?: false,
                    )
                }

                database.withTransaction {
                    database.watchlistDao().replaceAll(finalWatchlist.map { it.toEntity() })

                    if (listEntities.isEmpty()) {
                        database.personalListDao().deleteAllItems()
                        database.personalListDao().deleteAllLists()
                    } else {
                        database.personalListDao().upsertLists(listEntities)
                        database.personalListDao().deleteListsNotIn(listEntities.map { it.id })
                        for (list in remoteLists) {
                            val items = remoteListItems[list.id].orEmpty().map { pi ->
                                PersonalListItemEntity(
                                    compositeKey = "${list.id}|${pi.id}|${pi.rank}",
                                    listId = list.id,
                                    rank = pi.rank,
                                    id = pi.id,
                                    type = pi.type,
                                    title = pi.title,
                                    itemJson = json.encodeToString(PersonalListItem.serializer(), pi),
                                )
                            }
                            database.personalListDao().replaceItemsForList(list.id, items)
                        }
                    }

                    if (fingerprint != null && concurrentlyToggledIds.isEmpty()) {
                        database.syncMetadataDao().upsert(
                            SyncMetadataEntity(KEY_TRAKT_ACTIVITIES, fingerprint, now),
                        )
                    }
                }

                val mirrorRemovals = if (currentStremio.key == startSnap.stremioSession.key) {
                    reconciliation.stremioMirrorRemovals.mapNotNull { rem ->
                        val expectedMtime = startSnap.ownedMirrorMtimes[rem.id] ?: return@mapNotNull null
                        rem.id to expectedMtime
                    }
                } else {
                    emptyList()
                }

                SyncCommitOutcome(
                    itemCount = finalWatchlist.size,
                    personalListsCount = remoteLists.size,
                    stremioSession = currentStremio,
                    mirrorRemovalCandidates = mirrorRemovals,
                )
            }

            // Apply Stremio mirror removals online-only (re-checking mtime & zero progress inside the write!).
            var removedCount = 0
            for ((mirrorId, expectedMtime) in committed.mirrorRemovalCandidates) {
                var didRemove = false
                val res = executeOnlineStremioLibraryWrite(
                    itemId = mirrorId,
                    expectedSessionKey = committed.stremioSession.key,
                ) { _, existingEntity, baseItem, now ->
                    if (existingEntity == null ||
                        !existingEntity.velvetAddedMirror ||
                        existingEntity.mirrorTraktAccountScope != startSnap.traktSession.accountScope ||
                        existingEntity.mtimeEpochMs != expectedMtime ||
                        baseItem == null ||
                        baseItem.removed ||
                        baseItem.hasWatchProgressOrHistory
                    ) {
                        return@executeOnlineStremioLibraryWrite null
                    }
                    didRemove = true
                    OnlineLibraryTransformOutcome(
                        updatedItem = baseItem.copy(
                            removed = true,
                            temp = false,
                            mtimeEpochMs = maxOf(now, baseItem.mtimeEpochMs + 1L),
                        ),
                        mirror = MirrorMetadata(isMirror = false, traktAccountScope = null, matchedIdsJson = null),
                    )
                }
                if (didRemove && res is LibraryWriteResult.Saved) {
                    removedCount++
                }
            }

            return WatchlistSyncOutcome(
                itemCount = committed.itemCount,
                personalListsCount = committed.personalListsCount,
                skippedUnchangedByLastActivities = false,
                stremioMirrorsRemoved = removedCount,
            )
        }

        private suspend fun flushTraktWatchlistMutationsForCurrentAccount() {
            val plan = runActor {
                val trakt = readTraktSessionInActor()
                if (!trakt.isConnected) return@runActor null
                val pending = database.offlineMutationDao()
                    .getPendingForAccount(trakt.accountScope!!)
                    .filter { it.mutationType in OfflineMutationTypes.TRAKT_WATCHLIST_TYPES }
                trakt to pending
            } ?: return

            val (startTrakt, pending) = plan
            for (entity in pending) {
                sendTraktWatchlistMutationForItem(
                    expectedTraktKey = startTrakt.key,
                    itemId = entity.dedupeKey,
                    expectedRowId = entity.id,
                )
            }
        }

        private fun buildActivityFingerprint(a: TraktLastActivities): String =
            listOf(
                a.moviesWatchlistedAtIso.orEmpty(),
                a.showsWatchlistedAtIso.orEmpty(),
                a.listsUpdatedAtIso.orEmpty(),
            ).joinToString("|")
    }

    // --- SearchRepository ---

    private inner class DefaultSearchRepository : SearchRepository {
        override suspend fun search(query: String, typeFilter: String?): AddonFanOutResult<MetaPreview> {
            val (startSession, addons) = runActor { readStremioSessionInActor() to getInstalledAddonsInActor() }
            val result = addonClient.searchCatalogsParallel(addons, query, typeFilter)
            val stillValid = runActor { readStremioSessionInActor().key == startSession.key }
            return if (stillValid) result else AddonFanOutResult(emptyList())
        }
    }

    // --- SubtitleRepository ---

    private inner class DefaultSubtitleRepository : SubtitleRepository {
        override suspend fun getSubtitles(
            type: String,
            id: String,
            extra: Map<String, String>,
        ): AddonFanOutResult<ExternalSubtitle> {
            val (startSession, addons) = runActor { readStremioSessionInActor() to getInstalledAddonsInActor() }
            val result = addonClient.fetchSubtitlesParallel(addons, type, id, extra)
            val stillValid = runActor { readStremioSessionInActor().key == startSession.key }
            return if (stillValid) result else AddonFanOutResult(emptyList())
        }

        override suspend fun loadExternalSubtitle(subtitle: ExternalSubtitle): SubtitleParseResult =
            addonClient.fetchAndParseSubtitle(subtitle)

        override fun selectSubtitleTrack(
            availableTracks: List<SubtitleTrackDescriptor>,
            subtitlesEnabledByUser: Boolean,
            preferredSubtitleLanguage: String?,
            activeAudioLanguage: String?,
            preferredAudioLanguage: String?,
        ): SubtitleSelectionResult = SubtitleTrackPolicy.selectTrack(
            availableTracks = availableTracks,
            subtitlesEnabledByUser = subtitlesEnabledByUser,
            preferredSubtitleLanguage = preferredSubtitleLanguage,
            activeAudioLanguage = activeAudioLanguage,
            preferredAudioLanguage = preferredAudioLanguage,
        )
    }

    // --- TraktScrobbleRepository ---

    private inner class DefaultTraktScrobbleRepository : TraktScrobbleRepository {
        override suspend fun scrobble(request: TraktScrobbleRequest): ScrobbleExecutionResult =
            executeScrobble(request = request, expectedAccountScope = null, existingDurableRowId = null)

        internal suspend fun executeScrobble(
            request: TraktScrobbleRequest,
            expectedAccountScope: String?,
            existingDurableRowId: Long?,
        ): ScrobbleExecutionResult {
            var claimed: ScrobbleClaim.Claimed? = null
            try {
                while (claimed == null) {
                    val claim = runActorNonCancellable {
                        val current = readTraktSessionInActor()
                        if (!current.isConnected) {
                            if (existingDurableRowId != null && expectedAccountScope != null) {
                                database.offlineMutationDao().deleteById(existingDurableRowId)
                            }
                            return@runActorNonCancellable ScrobbleClaim.SkipNow("trakt_disconnected")
                        }
                        val activeScope = current.accountScope!!
                        if (expectedAccountScope != null && activeScope != expectedAccountScope) {
                            if (existingDurableRowId != null) {
                                database.offlineMutationDao().deleteById(existingDurableRowId)
                            }
                            return@runActorNonCancellable ScrobbleClaim.SkipNow("account_scope_mismatch")
                        }

                        val playId = request.idempotencyKey
                        val gateKey = "$activeScope:$playId"
                        val existingGate = inFlightScrobbles[gateKey]
                        if (existingGate != null) {
                            return@runActorNonCancellable ScrobbleClaim.WaitOn(existingGate)
                        }

                        val scopedCompletionKey = "$activeScope:$playId"
                        val alreadyDone = database.completedScrobbleDao().exists(scopedCompletionKey)
                        val decision = TraktScrobblePolicy.evaluate(
                            traktConnected = true,
                            request = request,
                            completedSessionKeys = if (alreadyDone) setOf(playId) else emptySet(),
                        )
                        if (decision is ScrobbleDecision.Skip) {
                            if (existingDurableRowId != null) {
                                database.offlineMutationDao().deleteById(existingDurableRowId)
                            }
                            return@runActorNonCancellable ScrobbleClaim.SkipNow(decision.reason)
                        }

                        var durableRowId: Long? = null
                        var priorAttemptExists = false
                        var durableAttempt: DurableScrobbleAttempt? = null

                        if (request.completesHistoryEntry) {
                            val existingRow = database.offlineMutationDao().findByDedupeKey(
                                accountScope = activeScope,
                                mutationType = OfflineMutationTypes.TRAKT_SCROBBLE,
                                dedupeKey = playId,
                            )
                            if (existingDurableRowId != null && existingRow?.id != existingDurableRowId) {
                                return@runActorNonCancellable ScrobbleClaim.SkipNow("stale_queued_row")
                            }
                            if (existingRow != null) {
                                durableRowId = existingRow.id
                                priorAttemptExists = true
                                durableAttempt = decodeDurableScrobbleAttempt(existingRow.payloadJson)
                                    ?: DurableScrobbleAttempt(
                                        playId = playId,
                                        request = request,
                                        originalAttemptEpochMs = request.occurredAtEpochMs,
                                        attemptTimestampsEpochMs = listOf(request.occurredAtEpochMs),
                                    )
                            } else {
                                val initialAttempt = DurableScrobbleAttempt(
                                    playId = playId,
                                    request = request,
                                    originalAttemptEpochMs = request.occurredAtEpochMs,
                                    attemptTimestampsEpochMs = listOf(request.occurredAtEpochMs),
                                )
                                durableAttempt = initialAttempt
                                durableRowId = database.offlineMutationDao().enqueueReplacingDedupe(
                                    OfflineMutationEntity(
                                        accountScope = activeScope,
                                        mutationType = OfflineMutationTypes.TRAKT_SCROBBLE,
                                        dedupeKey = playId,
                                        payloadJson = json.encodeToString(DurableScrobbleAttempt.serializer(), initialAttempt),
                                        createdAtMs = clockMs(),
                                        attemptCount = 1,
                                    ),
                                )
                            }
                        }

                        val gate = CompletableDeferred<Unit>()
                        inFlightScrobbles[gateKey] = gate
                        ScrobbleClaim.Claimed(
                            gateKey = gateKey,
                            gate = gate,
                            session = current,
                            playId = playId,
                            durableRowId = durableRowId,
                            priorAttemptExists = priorAttemptExists,
                            attempt = durableAttempt,
                        )
                    }

                    when (claim) {
                        is ScrobbleClaim.SkipNow -> return ScrobbleExecutionResult.Skipped(claim.reason)
                        is ScrobbleClaim.WaitOn -> claim.deferred.await()
                        is ScrobbleClaim.Claimed -> claimed = claim
                    }
                }

                currentCoroutineContext().ensureActive()
                val plan = claimed!!
                val activeScope = plan.session.accountScope!!
                val scopedCompletionKey = "$activeScope:${plan.playId}"

                try {
                    val validSession = requireValidTraktSession(expectedKey = plan.session.key)
                        ?: return if (request.completesHistoryEntry) {
                            ScrobbleExecutionResult.QueuedOffline(plan.playId)
                        } else {
                            ScrobbleExecutionResult.Skipped("trakt_session_changed")
                        }
                    val creds = validSession.credentials!!
                    val accessToken = validSession.token!!.accessToken

                    // 1. Reconcile ALL unresolved prior attempt windows before posting again, falling back
                    //    across all matching candidates sorted by distance if a closer candidate is already consumed!
                    if (request.completesHistoryEntry && plan.priorAttemptExists && plan.attempt != null) {
                        val candidateTimestamps = plan.attempt.allAttemptTimestamps()
                        val candidates = findMatchingHistoryCandidates(
                            creds = creds,
                            accessToken = accessToken,
                            request = request,
                            timestamps = candidateTimestamps,
                        )
                        if (candidates.isNotEmpty()) {
                            val claimedEntry = claimFirstUnconsumedHistoryAndCompletePlay(
                                expectedKey = plan.session.key,
                                activeScope = activeScope,
                                playId = plan.playId,
                                scopedCompletionKey = scopedCompletionKey,
                                candidates = candidates,
                                durableRowId = plan.durableRowId,
                            )
                            if (claimedEntry != null) {
                                return ScrobbleExecutionResult.Sent(
                                    TraktScrobbleResult(
                                        action = "scrobble",
                                        progressPercent = request.progressPercent,
                                        historyEntryRecorded = true,
                                        alreadyRecorded = true,
                                        historyId = claimedEntry.historyId,
                                    ),
                                )
                            }
                        }
                    }

                    // 2. Persist this attempt's send timestamp BEFORE POSTing.
                    val sendTimeMs = clockMs()
                    if (request.completesHistoryEntry && plan.durableRowId != null && plan.attempt != null) {
                        val updatedTimestamps = (plan.attempt.allAttemptTimestamps() + sendTimeMs).distinct().sorted()
                        val updatedAttempt = plan.attempt.copy(attemptTimestampsEpochMs = updatedTimestamps)
                        runActorNonCancellable {
                            if (readTraktSessionInActor().key == plan.session.key) {
                                val existing = database.offlineMutationDao().findById(plan.durableRowId)
                                if (existing != null) {
                                    database.offlineMutationDao().updatePayloadAndAttempt(
                                        id = plan.durableRowId,
                                        payloadJson = json.encodeToString(DurableScrobbleAttempt.serializer(), updatedAttempt),
                                        attemptCount = existing.attemptCount + 1,
                                    )
                                }
                            }
                        }
                    }

                    // 3. Send POST /scrobble/* using ONLY the bound session's credentials!
                    val result = traktClient.scrobble(creds, accessToken, request)

                    if (!request.completesHistoryEntry) {
                        return ScrobbleExecutionResult.Sent(result)
                    }

                    // 4. Strict HTTP 409 Conflict resolution:
                    //    Claim ONLY when there is a UNIQUE history entry matching the conflict's exact
                    //    `watched_at` timestamp AND it is not already owned by another play.
                    //    If missing, ambiguous (>1), or already owned, keep the play pending!
                    if (result.alreadyRecorded && result.historyId == null) {
                        val conflictWatchedAt = result.conflictWatchedAtEpochMs
                        if (conflictWatchedAt != null) {
                            val entries = traktClient.getHistory(
                                credentials = creds,
                                accessToken = accessToken,
                                mediaType = request.mediaType,
                                itemIds = request.ids,
                                startAtEpochMs = conflictWatchedAt - CONFLICT_HISTORY_QUERY_PAD_MS,
                                endAtEpochMs = conflictWatchedAt + CONFLICT_HISTORY_QUERY_PAD_MS,
                                limit = 100,
                            )
                            val exactMatches = entries
                                .distinctBy { it.historyId }
                                .filter { entry ->
                                    matchesHistoryEntry(request, entry) &&
                                        entry.watchedAtEpochMs == conflictWatchedAt
                                }
                            if (exactMatches.size == 1) {
                                val claimedEntry = claimFirstUnconsumedHistoryAndCompletePlay(
                                    expectedKey = plan.session.key,
                                    activeScope = activeScope,
                                    playId = plan.playId,
                                    scopedCompletionKey = scopedCompletionKey,
                                    candidates = exactMatches,
                                    durableRowId = plan.durableRowId,
                                )
                                if (claimedEntry != null) {
                                    return ScrobbleExecutionResult.Sent(result.copy(historyId = claimedEntry.historyId))
                                }
                            }
                        }
                        runActorNonCancellable {
                            if (readTraktSessionInActor().key == plan.session.key && plan.durableRowId != null) {
                                database.offlineMutationDao().recordFailure(
                                    plan.durableRowId,
                                    "scrobble_conflict_unresolved_or_owned",
                                )
                            }
                        }
                        return ScrobbleExecutionResult.QueuedOffline(plan.playId)
                    }

                    // 5. Normal successful POST /scrobble/stop
                    if (result.historyEntryRecorded) {
                        runActorNonCancellable {
                            if (readTraktSessionInActor().key != plan.session.key) return@runActorNonCancellable
                            val now = clockMs()
                            database.withTransaction {
                                result.historyId?.let { hid ->
                                    database.consumedTraktHistoryDao().insert(
                                        ConsumedTraktHistoryEntity(
                                            historyKey = "$activeScope:$hid",
                                            accountScope = activeScope,
                                            playId = plan.playId,
                                            consumedAtMs = now,
                                        ),
                                    )
                                }
                                database.completedScrobbleDao().insert(
                                    CompletedScrobbleEntity(scopedCompletionKey, now),
                                )
                                plan.durableRowId?.let { database.offlineMutationDao().deleteById(it) }
                            }
                        }
                    }
                    return ScrobbleExecutionResult.Sent(result)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: TraktApiException) {
                    if (!request.completesHistoryEntry) {
                        return ScrobbleExecutionResult.Skipped(e.errorCode)
                    }
                    runActorNonCancellable {
                        if (readTraktSessionInActor().key == plan.session.key && plan.durableRowId != null) {
                            database.offlineMutationDao().recordFailure(plan.durableRowId, e.errorCode)
                        }
                    }
                    return ScrobbleExecutionResult.QueuedOffline(plan.playId)
                } catch (_: Exception) {
                    if (!request.completesHistoryEntry) {
                        return ScrobbleExecutionResult.Skipped("trakt_scrobble_network_error")
                    }
                    runActorNonCancellable {
                        if (readTraktSessionInActor().key == plan.session.key && plan.durableRowId != null) {
                            database.offlineMutationDao().recordFailure(plan.durableRowId, "trakt_scrobble_network_error")
                        }
                    }
                    return ScrobbleExecutionResult.QueuedOffline(plan.playId)
                }
            } finally {
                val done = claimed
                if (done != null) {
                    runActorNonCancellable {
                        if (inFlightScrobbles[done.gateKey] === done.gate) {
                            inFlightScrobbles.remove(done.gateKey)
                        }
                    }
                    done.gate.complete(Unit)
                }
            }
        }

        private suspend fun findMatchingHistoryCandidates(
            creds: TraktClientCredentials,
            accessToken: String,
            request: TraktScrobbleRequest,
            timestamps: List<Long>,
        ): List<TraktHistoryEntry> {
            val mergedWindows = mergeAttemptWindows(timestamps, SCROBBLE_HISTORY_RECONCILE_WINDOW_MS)
            val allCandidates = mutableListOf<TraktHistoryEntry>()
            for ((winStart, winEnd) in mergedWindows) {
                val entries = traktClient.getHistory(
                    credentials = creds,
                    accessToken = accessToken,
                    mediaType = request.mediaType,
                    itemIds = request.ids,
                    startAtEpochMs = winStart,
                    endAtEpochMs = winEnd,
                    limit = 100,
                )
                allCandidates.addAll(entries)
            }
            return allCandidates
                .distinctBy { it.historyId }
                .filter { entry ->
                    matchesHistoryEntry(request, entry) &&
                        timestamps.any { ts -> abs(entry.watchedAtEpochMs - ts) <= SCROBBLE_HISTORY_RECONCILE_WINDOW_MS }
                }
                .sortedBy { entry ->
                    timestamps.minOf { ts -> abs(entry.watchedAtEpochMs - ts) }
                }
        }

        private fun mergeAttemptWindows(timestamps: List<Long>, halfWindowMs: Long): List<Pair<Long, Long>> {
            if (timestamps.isEmpty()) return emptyList()
            val sorted = timestamps.sorted()
            val result = mutableListOf<Pair<Long, Long>>()
            var curStart = sorted.first() - halfWindowMs
            var curEnd = sorted.first() + halfWindowMs
            for (i in 1 until sorted.size) {
                val s = sorted[i] - halfWindowMs
                val e = sorted[i] + halfWindowMs
                if (s <= curEnd) {
                    curEnd = maxOf(curEnd, e)
                } else {
                    result.add(curStart to curEnd)
                    curStart = s
                    curEnd = e
                }
            }
            result.add(curStart to curEnd)
            return result
        }

        /**
         * Atomically iterates through [candidates] (sorted closest-first) inside the actor and claims
         * the first unconsumed history ID, falling back to subsequent candidates when a closer one is
         * already owned by another play.
         */
        private suspend fun claimFirstUnconsumedHistoryAndCompletePlay(
            expectedKey: TraktSessionKey,
            activeScope: String,
            playId: String,
            scopedCompletionKey: String,
            candidates: List<TraktHistoryEntry>,
            durableRowId: Long?,
        ): TraktHistoryEntry? = runActorNonCancellable {
            if (readTraktSessionInActor().key != expectedKey) return@runActorNonCancellable null
            for (candidate in candidates) {
                val historyKey = "$activeScope:${candidate.historyId}"
                if (database.consumedTraktHistoryDao().exists(historyKey)) {
                    continue
                }
                val now = clockMs()
                database.withTransaction {
                    database.consumedTraktHistoryDao().insert(
                        ConsumedTraktHistoryEntity(
                            historyKey = historyKey,
                            accountScope = activeScope,
                            playId = playId,
                            consumedAtMs = now,
                        ),
                    )
                    database.completedScrobbleDao().insert(
                        CompletedScrobbleEntity(scopedCompletionKey, now),
                    )
                    durableRowId?.let { database.offlineMutationDao().deleteById(it) }
                }
                return@runActorNonCancellable candidate
            }
            null
        }

        private fun matchesHistoryEntry(request: TraktScrobbleRequest, entry: TraktHistoryEntry): Boolean {
            if (entry.mediaType != request.mediaType) return false
            if (!request.ids.matches(entry.ids)) return false
            if (request.mediaType == TraktMediaType.EPISODE) {
                if (request.season != entry.season || request.episode != entry.episode) return false
            }
            return true
        }
    }

    // --- AccountRepository ---

    private inner class DefaultAccountRepository : AccountRepository {
        override fun observeAccountState(): Flow<AccountState> =
            combine(
                accountRevision,
                database.installedAddonDao().observeAll(),
                database.offlineMutationDao().observePendingCount(),
            ) { _, _, _ ->
                runActor {
                    val stremio = readStremioSessionInActor()
                    val stremioUser = credentialsStore.getStremioUser()
                    val trakt = readTraktSessionInActor()
                    val traktCreds = credentialsStore.getTraktCredentials()
                    val remoteServer = credentialsStore.getRemoteServerConfig()
                    val lastSyncMs = database.syncMetadataDao().get(KEY_LAST_SYNC_MS)?.value?.toLongOrNull()
                    val addonsCount = database.installedAddonDao().getAll().size
                    val pendingCount = database.offlineMutationDao().getPendingCount()
                    AccountState(
                        stremioSignedIn = stremio.isSignedIn,
                        stremioUser = stremioUser,
                        installedAddonsCount = addonsCount,
                        traktConnected = trakt.isConnected,
                        traktCredentialsConfigured = traktCreds != null,
                        stremioTraktLinked = stremioUser?.traktLinked == true,
                        remoteServerConfigured = remoteServer != null,
                        pendingOfflineMutationsCount = pendingCount,
                        lastSyncEpochMs = lastSyncMs,
                    )
                }
            }
                .onStart { runActor { } }
                .flowOn(Dispatchers.IO)

        override fun observeInstalledAddons(): Flow<List<AddonDescriptor>> =
            database.installedAddonDao().observeAll()
                .onStart { runActor { } }
                .map { entities ->
                    entities.mapNotNull { entity ->
                        runCatching { json.decodeFromString(AddonDescriptor.serializer(), entity.descriptorJson) }.getOrNull()
                    }
                }

        override suspend fun startStremioQrLogin(): StremioQrLinkCode =
            accountClient.createQrLink()

        override suspend fun pollStremioQrLogin(code: String): Boolean {
            val startGen = runActor { stremioSessionGen }
            val authKey = accountClient.readQrLink(code) ?: return false
            val user = accountClient.getUser(authKey)
            val committed = completeStremioSignIn(authKey = authKey, user = user, expectedStartGen = startGen)
            if (!committed) {
                bestEffortLogout(authKey)
                return false
            }
            bestEffortRefreshAddons()
            return true
        }

        override suspend fun signInStremioWithPassword(email: String, password: String): StremioUser {
            val startGen = runActor { stremioSessionGen }
            val result = accountClient.loginWithPassword(email, password)
            val committed = completeStremioSignIn(authKey = result.authKey, user = result.user, expectedStartGen = startGen)
            if (!committed) {
                bestEffortLogout(result.authKey)
                throw StremioAccountException("stale_login_rejected")
            }
            bestEffortRefreshAddons()
            return result.user
        }

        private suspend fun bestEffortRefreshAddons() {
            try {
                refreshAddons()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Best-effort initial addon sync after login.
            }
        }

        private suspend fun bestEffortLogout(authKey: String) {
            try {
                accountClient.logout(authKey)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Best-effort revocation of stale/signed-out authKey.
            }
        }

        private suspend fun completeStremioSignIn(
            authKey: String,
            user: StremioUser,
            expectedStartGen: Long,
        ): Boolean = runActor {
            if (stremioSessionGen != expectedStartGen) {
                return@runActor false
            }
            val currentOwner = database.syncMetadataDao().get(KEY_STREMIO_DATA_OWNER)?.value
            val prevUserId = credentialsStore.getStremioUser()?.id

            if (currentOwner != user.id || (prevUserId != null && prevUserId != user.id)) {
                clearStremioLocalDataInActor()
            }

            stremioSessionGen++
            credentialsStore.saveStremioSession(authKey, user)
            database.syncMetadataDao().upsert(
                SyncMetadataEntity(KEY_STREMIO_DATA_OWNER, user.id, clockMs()),
            )
            notifyAccountChangedInActor()
            true
        }

        override suspend fun signOutStremio() {
            val authKeyToRevoke = runActorNonCancellable {
                val key = credentialsStore.getStremioAuthKey()
                stremioSessionGen++
                credentialsStore.clearStremioSession()
                clearStremioLocalDataInActor()
                notifyAccountChangedInActor()
                key
            }
            if (!authKeyToRevoke.isNullOrBlank()) {
                bestEffortLogout(authKeyToRevoke)
            }
        }

        override suspend fun refreshAddons(): List<AddonDescriptor> {
            val startSession = runActor { readStremioSessionInActor() }
            if (!startSession.isSignedIn) {
                return runActor { getInstalledAddonsInActor() }
            }
            val addons = accountClient.getAddonCollection(startSession.authKey!!)
            val now = clockMs()
            val entities = addons.mapIndexed { idx, addon ->
                InstalledAddonEntity(
                    transportUrl = addon.transportUrl,
                    addonId = addon.manifest.id,
                    orderIndex = idx,
                    descriptorJson = json.encodeToString(AddonDescriptor.serializer(), addon),
                    updatedAtMs = now,
                )
            }
            val committed = runActor {
                if (readStremioSessionInActor().key != startSession.key) {
                    return@runActor false
                }
                database.installedAddonDao().replaceAll(entities)
                notifyAccountChangedInActor()
                true
            }
            return if (committed) addons else emptyList()
        }

        override suspend fun configureTraktCredentials(credentials: TraktClientCredentials) {
            runActor {
                credentialsStore.saveTraktCredentials(credentials)
                notifyAccountChangedInActor()
            }
        }

        override suspend fun startTraktDeviceAuth(): TraktDeviceCode {
            val creds = runActor { credentialsStore.getTraktCredentials() }
                ?: throw IllegalStateException("Trakt client credentials are not configured")
            return traktClient.requestDeviceCode(creds)
        }

        override suspend fun pollTraktDeviceAuth(deviceCode: String): TraktDevicePollResult {
            val (startGen, creds) = runActor {
                val c = credentialsStore.getTraktCredentials()
                    ?: throw IllegalStateException("Trakt client credentials are not configured")
                traktSessionGen to c
            }
            val result = traktClient.pollDeviceToken(creds, deviceCode)
            if (result is TraktDevicePollResult.Authorized) {
                val newSlug = traktClient.getAccountSlug(creds, result.token.accessToken)
                val accepted = runActor {
                    if (traktSessionGen != startGen) {
                        return@runActor false
                    }
                    val prevSlug = credentialsStore.getTraktAccountId()
                    val newScope = "trakt:$newSlug"
                    if (prevSlug != newSlug) {
                        clearTraktLocalDataInActor()
                        traktSessionGen++
                    } else {
                        val foreign = database.offlineMutationDao().getAllPending()
                            .filter { it.mutationType in OfflineMutationTypes.TRAKT_TYPES && it.accountScope != newScope }
                        for (row in foreign) {
                            database.offlineMutationDao().deleteById(row.id)
                        }
                    }
                    credentialsStore.saveTraktSession(newSlug, result.token)
                    database.syncMetadataDao().upsert(
                        SyncMetadataEntity(KEY_TRAKT_DATA_OWNER, newSlug, clockMs()),
                    )
                    notifyAccountChangedInActor()
                    true
                }
                if (!accepted) {
                    return TraktDevicePollResult.Expired
                }
            }
            return result
        }

        override suspend fun disconnectTrakt() {
            runActorNonCancellable {
                traktSessionGen++
                credentialsStore.clearTraktToken()
                clearTraktLocalDataInActor()
                notifyAccountChangedInActor()
            }
        }

        override suspend fun getRemoteServerConfig(): RemoteServerConfig? =
            runActor { credentialsStore.getRemoteServerConfig() }

        override suspend fun setRemoteServerConfig(config: RemoteServerConfig) {
            runActor {
                credentialsStore.saveRemoteServerConfig(config)
                notifyAccountChangedInActor()
            }
        }

        override suspend fun probeRemoteServer(config: RemoteServerConfig): ServerHealth =
            remoteServerClient.probeHealth(config)

        override suspend fun flushOfflineQueue(): OfflineQueueFlushResult {
            // 0. Resolve any pending episode watch intents if episode metadata is now reachable.
            val pendingEpisodeItems = runActor {
                val session = readStremioSessionInActor()
                val scope = session.accountScope ?: LOCAL_ACCOUNT_SCOPE
                database.pendingEpisodeWatchIntentDao()
                    .getForAccount(scope)
                    .map { it.itemType to it.itemId }
                    .distinct()
            }
            for ((itemType, itemId) in pendingEpisodeItems) {
                try {
                    meta.getMeta(itemType, itemId, forceRefresh = true)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Metadata still unavailable; keep pending intent intact.
                }
            }

            // 1. Replay durable Trakt STOP scrobbles & Trakt watchlist mutations scoped to active Trakt account.
            data class TraktFlushSnapshot(
                val traktSession: TraktSessionSnapshot,
                val ownedTrakt: List<OfflineMutationEntity>,
                val initialDropped: Int,
            )

            val snap = runActor {
                val trakt = readTraktSessionInActor()
                val allPending = database.offlineMutationDao().getAllPending()
                val ownedTrakt = mutableListOf<OfflineMutationEntity>()
                var dropped = 0

                for (entity in allPending) {
                    if (entity.mutationType !in OfflineMutationTypes.TRAKT_TYPES) {
                        database.offlineMutationDao().deleteById(entity.id)
                        dropped++
                        continue
                    }
                    if (trakt.accountScope == null || entity.accountScope != trakt.accountScope) {
                        database.offlineMutationDao().deleteById(entity.id)
                        dropped++
                        continue
                    }
                    ownedTrakt.add(entity)
                }
                TraktFlushSnapshot(trakt, ownedTrakt, dropped)
            }

            var succeeded = 0
            var failed = 0
            var droppedAsStale = snap.initialDropped
            var skipped = 0

            val scrobbleRepo = scrobble as DefaultTraktScrobbleRepository
            for (entity in snap.ownedTrakt) {
                when (entity.mutationType) {
                    OfflineMutationTypes.TRAKT_SCROBBLE -> {
                        val attempt = decodeDurableScrobbleAttempt(entity.payloadJson)
                        if (attempt == null || !attempt.request.completesHistoryEntry) {
                            runActorNonCancellable { database.offlineMutationDao().deleteById(entity.id) }
                            skipped++
                            continue
                        }
                        when (
                            scrobbleRepo.executeScrobble(
                                request = attempt.request,
                                expectedAccountScope = entity.accountScope,
                                existingDurableRowId = entity.id,
                            )
                        ) {
                            is ScrobbleExecutionResult.Sent -> succeeded++
                            is ScrobbleExecutionResult.Skipped -> skipped++
                            is ScrobbleExecutionResult.QueuedOffline -> failed++
                        }
                    }

                    OfflineMutationTypes.TRAKT_WATCHLIST_ADD,
                    OfflineMutationTypes.TRAKT_WATCHLIST_REMOVE,
                    -> {
                        when (
                            sendTraktWatchlistMutationForItem(
                                expectedTraktKey = snap.traktSession.key,
                                itemId = entity.dedupeKey,
                                expectedRowId = entity.id,
                            )
                        ) {
                            TraktMutationSendResult.SUCCEEDED -> succeeded++
                            TraktMutationSendResult.QUEUED_OFFLINE -> failed++
                            TraktMutationSendResult.UNMATCHED -> skipped++
                            TraktMutationSendResult.SKIPPED_STALE -> droppedAsStale++
                        }
                    }
                }
            }

            runActor { notifyAccountChangedInActor() }
            return OfflineQueueFlushResult(
                succeeded = succeeded,
                failed = failed,
                droppedAsStale = droppedAsStale,
                skippedByGuard = skipped,
            )
        }
    }

    companion object {
        const val DEFAULT_CATALOG_CACHE_TTL_MS = 15L * 60L * 1000L
        const val DEFAULT_META_CACHE_TTL_MS = 6L * 60L * 60L * 1000L
        const val DEFAULT_PROGRESS_SYNC_INTERVAL_MS = 30L * 1000L
        val DEFAULT_WRITE_RETRY_DELAYS_MS: List<Long> = listOf(250L, 750L)
        private const val SCROBBLE_HISTORY_RECONCILE_WINDOW_MS = 10L * 60L * 1000L
        private const val CONFLICT_HISTORY_QUERY_PAD_MS = 60L * 1000L
        private const val KEY_LAST_SYNC_MS = "stremio_last_sync_ms"
        private const val KEY_STREMIO_DATA_OWNER = "stremio_data_owner"
        private const val KEY_TRAKT_DATA_OWNER = "trakt_data_owner"
        private const val KEY_TRAKT_ACTIVITIES = "trakt_last_activities_fp"
        private const val LOCAL_ACCOUNT_SCOPE = "stremio:local"

        private val processInstances = ConcurrentHashMap<String, DefaultVelvetDataClient>()

        /**
         * Returns the process-wide singleton [DefaultVelvetDataClient] owning `velvet_data.db` and
         * `velvet_secure_credentials`. Cold construction performs zero main-thread disk I/O (StrictMode
         * safe): `SharedPreferences` and Room open lazily on the actor's `Dispatchers.IO` thread.
         *
         * Note: TTL and sync-interval arguments are applied ONLY when initializing the singleton on the
         * first call; subsequent calls return the existing instance unchanged and ignore any differing
         * TTL/interval arguments.
         */
        fun create(
            context: Context,
            catalogCacheTtlMs: Long = DEFAULT_CATALOG_CACHE_TTL_MS,
            metaCacheTtlMs: Long = DEFAULT_META_CACHE_TTL_MS,
            progressSyncIntervalMs: Long = DEFAULT_PROGRESS_SYNC_INTERVAL_MS,
        ): DefaultVelvetDataClient = processInstances.computeIfAbsent(VelvetDataDatabase.DB_NAME) {
            val appContext = context.applicationContext
            DefaultVelvetDataClient(
                database = VelvetDataDatabase.create(appContext),
                credentialsStore = SecureCredentialsStore(appContext),
                catalogCacheTtlMs = catalogCacheTtlMs,
                metaCacheTtlMs = metaCacheTtlMs,
                progressSyncIntervalMs = progressSyncIntervalMs,
            )
        }

        internal fun createForTesting(
            database: VelvetDataDatabase,
            credentialsStore: SecureCredentialsStore,
            addonClient: StremioAddonClient = StremioAddonClient(),
            accountClient: StremioAccountClient = StremioAccountClient(),
            traktClient: TraktClient = TraktClient(),
            remoteServerClient: RemoteStreamingServerClient = RemoteStreamingServerClient(),
            clockMs: () -> Long = System::currentTimeMillis,
            catalogCacheTtlMs: Long = DEFAULT_CATALOG_CACHE_TTL_MS,
            metaCacheTtlMs: Long = DEFAULT_META_CACHE_TTL_MS,
            progressSyncIntervalMs: Long = DEFAULT_PROGRESS_SYNC_INTERVAL_MS,
            libraryWriteRetryDelaysMs: List<Long> = emptyList(),
        ): DefaultVelvetDataClient = DefaultVelvetDataClient(
            database = database,
            credentialsStore = credentialsStore,
            addonClient = addonClient,
            accountClient = accountClient,
            traktClient = traktClient,
            remoteServerClient = remoteServerClient,
            clockMs = clockMs,
            catalogCacheTtlMs = catalogCacheTtlMs,
            metaCacheTtlMs = metaCacheTtlMs,
            progressSyncIntervalMs = progressSyncIntervalMs,
            libraryWriteRetryDelaysMs = libraryWriteRetryDelaysMs,
        )

        internal fun clearInstancesForTesting() {
            processInstances.values.forEach { it.closeActor() }
            processInstances.clear()
        }

        private fun sha256Hex(input: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(input.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}
