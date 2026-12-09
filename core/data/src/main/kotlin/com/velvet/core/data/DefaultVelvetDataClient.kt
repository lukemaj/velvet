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
import com.velvet.core.model.StremioWatchedBitfield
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
 * - Online-only Stremio library writes (no offline Stremio library write queue in Velvet v1): every
 *   signed-in Stremio library write fetches the current remote row first (cache hit or miss), applies
 *   the exact operation, performs a single online PUT (no blind PUT-only retries), commits on ack,
 *   or returns an explicit [LibraryWriteResult] leaving local state unchanged.
 * - Three-state credential session reads (`SignedIn`/`Connected`, `SignedOut`/`Disconnected`,
 *   `Unreadable`): transient Keystore read errors preserve Room and Trakt queues untouched, refuse
 *   writes, and withhold account-owned data until ownership validation succeeds.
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
    private val onBeforeDirectTraktWatchlistSend: (suspend () -> Unit)? = null,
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

    /**
     * Explicit per-video play-session state machine:
     * - [NotEstablished]: session opened locally before its first successful fresh GET.
     * - [Established]: baselines captured from the first successful fresh GET (or re-established
     *   from a committed explicit watched/unwatched mark); tracks per-session elapsed time and
     *   per-video [Established.completedInThisSession] without comparing remote counters.
     * - [Closed]: session finalized by a committed [LibraryRepository.finishPlaybackSession] so
     *   duplicate finish calls for the same play are no-ops until new progress re-opens it.
     */
    private sealed interface PlaySession {
        val ownerSessionKey: StremioSessionKey

        data class NotEstablished(
            override val ownerSessionKey: StremioSessionKey,
            val itemId: String,
            val videoId: String,
            val isNewPlay: Boolean,
            var elapsedMs: Long = 0L,
            var lastPositionMs: Long? = null,
            var hasUncommittedSeek: Boolean = false,
        ) : PlaySession

        data class Established(
            override val ownerSessionKey: StremioSessionKey,
            val itemId: String,
            val videoId: String,
            val timeWatchedBaselineMs: Long,
            val overallTimeWatchedBaselineMs: Long,
            var elapsedMs: Long,
            var lastPositionMs: Long?,
            var completedInThisSession: Boolean,
            var explicitlyMarkedWatched: Boolean,
            var resetPendingCommit: Boolean,
            var hasUncommittedSeek: Boolean = false,
        ) : PlaySession

        data class Closed(
            override val ownerSessionKey: StremioSessionKey,
        ) : PlaySession
    }

    // Actor-owned state (accessed EXCLUSIVELY inside `runActor` / `runActorNonCancellable`):
    private var startupValidated: Boolean = false
    private var stremioSessionGen: Long = 0L
    private var traktSessionGen: Long = 0L
    private var watchlistMutationEpoch: Long = 0L
    private val recentWatchlistMutations = mutableMapOf<String, Long>()
    private val playSessions = mutableMapOf<String, PlaySession>()
    private val expiredPlaySessionOwners = mutableMapOf<String, StremioSessionKey>()
    private val lastActiveVideoIdByItem = mutableMapOf<String, String>()
    private val lastProgressPushAttemptMs = mutableMapOf<String, Long>()
    private val lastProgressAttemptFailed = mutableMapOf<String, Boolean>()
    private val activeToggleOutcomeSlots = mutableMapOf<Long, TraktMutationSendResult?>()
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

    private sealed interface StremioSessionState {
        val key: StremioSessionKey?
        val isSignedIn: Boolean get() = this is SignedIn
        val isUnreadable: Boolean get() = this is Unreadable
        val accountScope: String? get() = (this as? SignedIn)?.accountScope

        data class SignedIn(
            override val key: StremioSessionKey,
            val authKey: String,
            val user: StremioUser,
        ) : StremioSessionState {
            val userId: String get() = user.id
            override val accountScope: String get() = "stremio:${user.id}"
        }

        data class SignedOut(
            override val key: StremioSessionKey,
        ) : StremioSessionState

        data object Unreadable : StremioSessionState {
            override val key: StremioSessionKey? = null
        }
    }

    private data class TraktSessionKey(
        val accountSlug: String?,
        val generation: Long,
    ) {
        val accountScope: String? get() = accountSlug?.takeIf { it.isNotBlank() }?.let { "trakt:$it" }
    }

    private sealed interface TraktSessionState {
        val key: TraktSessionKey?
        val isConnected: Boolean get() = this is Connected
        val isUnreadable: Boolean get() = this is Unreadable
        val accountScope: String? get() = (this as? Connected)?.accountScope

        data class Connected(
            override val key: TraktSessionKey,
            val credentials: TraktClientCredentials,
            val token: TraktToken,
            val accountSlug: String,
        ) : TraktSessionState {
            override val accountScope: String get() = "trakt:$accountSlug"
        }

        data class Disconnected(
            override val key: TraktSessionKey,
            val credentials: TraktClientCredentials?,
        ) : TraktSessionState

        data object Unreadable : TraktSessionState {
            override val key: TraktSessionKey? = null
        }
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
    ) {
        fun allAttemptTimestamps(): List<Long> =
            (attemptTimestampsEpochMs + listOf(originalAttemptEpochMs, request.occurredAtEpochMs))
                .distinct()
                .sorted()
    }

    private sealed interface TraktRefreshOutcome {
        data class Succeeded(val session: TraktSessionState.Connected) : TraktRefreshOutcome
        data object Cancelled : TraktRefreshOutcome
        data object Failed : TraktRefreshOutcome
    }

    private sealed interface TraktRefreshPlan {
        data class Ready(val session: TraktSessionState.Connected) : TraktRefreshPlan
        data object Unavailable : TraktRefreshPlan
        data class WaitOn(val deferred: CompletableDeferred<TraktRefreshOutcome>) : TraktRefreshPlan
        data class PerformRefresh(
            val session: TraktSessionState.Connected,
            val deferred: CompletableDeferred<TraktRefreshOutcome>,
        ) : TraktRefreshPlan
    }

    private sealed interface TraktWatchlistClaim {
        data class DoneNothingToSend(val recordedOutcome: TraktMutationSendResult?) : TraktWatchlistClaim
        data object SessionMismatch : TraktWatchlistClaim
        data object CredentialsUnreadable : TraktWatchlistClaim
        data class WaitOn(val deferred: CompletableDeferred<Unit>) : TraktWatchlistClaim
        data class Claimed(
            val gateKey: String,
            val gate: CompletableDeferred<Unit>,
            val session: TraktSessionState.Connected,
            val row: OfflineMutationEntity,
            val mutation: TraktWatchlistMutation,
        ) : TraktWatchlistClaim
    }

    internal enum class TraktMutationSendResult {
        SUCCEEDED,
        QUEUED_OFFLINE,
        UNMATCHED,
        SESSION_CHANGED,
        ALREADY_HANDLED,
    }

    private sealed interface ScrobbleClaim {
        data class SkipNow(val reason: String) : ScrobbleClaim
        data class KeepPending(val playId: String) : ScrobbleClaim
        data class WaitOn(val deferred: CompletableDeferred<Unit>) : ScrobbleClaim
        data class Claimed(
            val gateKey: String,
            val gate: CompletableDeferred<Unit>,
            val session: TraktSessionState.Connected,
            val playId: String,
            val durableRowId: Long?,
            val priorAttemptExists: Boolean,
            val attempt: DurableScrobbleAttempt?,
        ) : ScrobbleClaim
    }

    private sealed interface LibraryWriteGateClaim {
        data class Abort(val result: LibraryWriteResult) : LibraryWriteGateClaim
        data class WaitOn(val deferred: CompletableDeferred<Unit>) : LibraryWriteGateClaim
        data class Claimed(
            val gateKey: String,
            val gate: CompletableDeferred<Unit>,
            val session: StremioSessionState,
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
        val successResult: LibraryWriteResult = LibraryWriteResult.Saved,
    )

    private sealed interface OnlineLibraryTransformResult {
        data class Write(val outcome: OnlineLibraryTransformOutcome) : OnlineLibraryTransformResult
        data class LocalOnlyCommit(val commitInActor: suspend () -> Unit) : OnlineLibraryTransformResult
        data object NoOp : OnlineLibraryTransformResult
        data class Abort(val result: LibraryWriteResult) : OnlineLibraryTransformResult
    }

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
        val traktCredsRes = credentialsStore.readTraktCredentialsResult()
        val traktTokenRes = credentialsStore.readTraktTokenResult()
        val traktAccountRes = credentialsStore.readTraktAccountIdResult()

        if (stremioKeyRes is SecretReadResult.Unreadable ||
            stremioUserRes is SecretReadResult.Unreadable ||
            traktCredsRes is SecretReadResult.Unreadable ||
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

    private fun readStremioSessionInActor(): StremioSessionState {
        if (!startupValidated) return StremioSessionState.Unreadable
        val authKeyRes = credentialsStore.readStremioAuthKeyResult()
        val userRes = credentialsStore.readStremioUserResult()
        if (authKeyRes is SecretReadResult.Unreadable || userRes is SecretReadResult.Unreadable) {
            return StremioSessionState.Unreadable
        }
        val authKey = (authKeyRes as? SecretReadResult.Present)?.value
        val user = (userRes as? SecretReadResult.Present)?.value
        return if (!authKey.isNullOrBlank() && user != null && user.id.isNotBlank()) {
            StremioSessionState.SignedIn(
                key = StremioSessionKey(userId = user.id, generation = stremioSessionGen),
                authKey = authKey,
                user = user,
            )
        } else {
            StremioSessionState.SignedOut(
                key = StremioSessionKey(userId = null, generation = stremioSessionGen),
            )
        }
    }

    private fun readTraktSessionInActor(): TraktSessionState {
        if (!startupValidated) return TraktSessionState.Unreadable
        val credsRes = credentialsStore.readTraktCredentialsResult()
        val tokenRes = credentialsStore.readTraktTokenResult()
        val slugRes = credentialsStore.readTraktAccountIdResult()
        if (credsRes is SecretReadResult.Unreadable ||
            tokenRes is SecretReadResult.Unreadable ||
            slugRes is SecretReadResult.Unreadable
        ) {
            return TraktSessionState.Unreadable
        }
        val creds = (credsRes as? SecretReadResult.Present)?.value
        val token = (tokenRes as? SecretReadResult.Present)?.value
        val slug = (slugRes as? SecretReadResult.Present)?.value?.takeIf { it.isNotBlank() }
        return if (creds != null && token != null && slug != null) {
            TraktSessionState.Connected(
                key = TraktSessionKey(accountSlug = slug, generation = traktSessionGen),
                credentials = creds,
                token = token,
                accountSlug = slug,
            )
        } else {
            TraktSessionState.Disconnected(
                key = TraktSessionKey(accountSlug = null, generation = traktSessionGen),
                credentials = creds,
            )
        }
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

    private fun isExpiredForOtherSessionInActor(
        itemId: String,
        posKey: String,
        videoIdParam: String?,
        currentKey: StremioSessionKey,
    ): Boolean {
        val exactOwner = expiredPlaySessionOwners[sha256Hex(posKey)]
        if (exactOwner != null && exactOwner != currentKey) return true
        if (videoIdParam == null) {
            val itemOwner = expiredPlaySessionOwners[sha256Hex("$itemId|*")]
            if (itemOwner != null && itemOwner != currentKey) return true
        }
        return false
    }

    private fun clearExpiredPlaySessionMarkersInActor(itemId: String, posKey: String) {
        expiredPlaySessionOwners.remove(sha256Hex(posKey))
        expiredPlaySessionOwners.remove(sha256Hex("$itemId|*"))
    }

    private suspend fun clearStremioLocalDataInActor() {
        for ((posKey, session) in playSessions) {
            expiredPlaySessionOwners[sha256Hex(posKey)] = session.ownerSessionKey
            val itemId = posKey.substringBefore('|')
            expiredPlaySessionOwners[sha256Hex("$itemId|*")] = session.ownerSessionKey
        }
        playSessions.clear()
        lastActiveVideoIdByItem.clear()
        lastProgressPushAttemptMs.clear()
        lastProgressAttemptFailed.clear()
        database.withTransaction {
            database.installedAddonDao().deleteAll()
            database.catalogCacheDao().deleteAll()
            database.metaCacheDao().deleteAll()
            database.libraryItemDao().deleteAll()
            database.syncMetadataDao().deleteByKey(KEY_LAST_SYNC_MS)
            database.syncMetadataDao().deleteByKey(KEY_STREMIO_DATA_OWNER)
        }
    }

    private suspend fun clearTraktLocalDataInActor() {
        watchlistMutationEpoch++
        recentWatchlistMutations.clear()
        activeToggleOutcomeSlots.clear()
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

    /**
     * Online-only Stremio library write executor serialized per `itemId` via [inFlightLibraryWrites]:
     * - Pins the originating [StremioSessionKey] on the first actor turn before ever waiting on a
     *   busy gate, rejecting any session change on retry.
     * - Refuses writes with [LibraryWriteResult.NotSaved] when credentials are [StremioSessionState.Unreadable].
     * - Gate claim and cleanup both run under [runActorNonCancellable] so cancellation never strands waiters.
     * - When signed in: ALWAYS fetches the current remote row first (cache hit or miss), computes
     *   the exact updated row via [transform], performs a single online PUT (S-D: no blind PUT-only
     *   retries), and commits to Room ONLY on positive ack after re-verifying the originating
     *   [StremioSessionKey]. On failure returns [LibraryWriteResult.Offline] without mutating Room.
     * - When signed out: updates local Room directly and returns [LibraryWriteResult.Saved].
     */
    private suspend fun executeOnlineStremioLibraryWrite(
        itemId: String,
        expectedSessionKey: StremioSessionKey? = null,
        beforeRemoteCheckInActor: (suspend (StremioSessionState, LibraryItemEntity?) -> LibraryWriteResult?)? = null,
        beforeTransformOutsideActor: (suspend (StremioSessionState, StremioLibraryItem?) -> Unit)? = null,
        transform: suspend (
            session: StremioSessionState,
            existingEntity: LibraryItemEntity?,
            baseItem: StremioLibraryItem?,
            now: Long,
        ) -> OnlineLibraryTransformResult,
    ): LibraryWriteResult {
        var pinnedSessionKey: StremioSessionKey? = expectedSessionKey
        var claimed: LibraryWriteGateClaim.Claimed? = null
        try {
            while (claimed == null) {
                val claim = runActorNonCancellable {
                    val session = readStremioSessionInActor()
                    if (session is StremioSessionState.Unreadable) {
                        return@runActorNonCancellable LibraryWriteGateClaim.Abort(
                            LibraryWriteResult.NotSaved("credentials_unreadable"),
                        )
                    }
                    val currentKey = session.key!!
                    if (pinnedSessionKey == null) {
                        pinnedSessionKey = currentKey
                    } else if (currentKey != pinnedSessionKey) {
                        return@runActorNonCancellable LibraryWriteGateClaim.Abort(LibraryWriteResult.SessionChanged)
                    }
                    val busyGate = inFlightLibraryWrites[itemId]
                    if (busyGate != null) {
                        return@runActorNonCancellable LibraryWriteGateClaim.WaitOn(busyGate)
                    }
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
                    is LibraryWriteGateClaim.Abort -> return claim.result
                    is LibraryWriteGateClaim.WaitOn -> claim.deferred.await()
                    is LibraryWriteGateClaim.Claimed -> claimed = claim
                }
            }

            currentCoroutineContext().ensureActive()
            val active = claimed!!
            val activeKey = active.session.key!!

            if (beforeRemoteCheckInActor != null) {
                val early = runActor {
                    val liveSession = readStremioSessionInActor()
                    if (liveSession is StremioSessionState.Unreadable) {
                        return@runActor LibraryWriteResult.NotSaved("credentials_unreadable")
                    }
                    if (liveSession.key != activeKey) {
                        return@runActor LibraryWriteResult.SessionChanged
                    }
                    beforeRemoteCheckInActor(liveSession, database.libraryItemDao().getById(itemId))
                }
                if (early != null) return early
            }

            // S-A & S-D: Every signed-in Stremio library write performs a fresh single GET then a
            // single PUT (no blind PUT-only retries); a failure returns Offline and the next user
            // action or progress tick starts from a fresh GET.
            var fetchedRemote: StremioLibraryItem? = null
            if (active.session is StremioSessionState.SignedIn) {
                fetchedRemote = try {
                    accountClient.getLibraryItems(active.session.authKey, ids = listOf(itemId), all = false)
                        .firstOrNull { it.id == itemId }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return LibraryWriteResult.Offline
                }
            }

            if (beforeTransformOutsideActor != null) {
                val baseItemForPrepare = if (active.session is StremioSessionState.SignedIn) {
                    fetchedRemote
                } else {
                    active.existingEntity?.toDomain()
                }
                beforeTransformOutsideActor(active.session, baseItemForPrepare)
            }

            val planned = runActor {
                val current = readStremioSessionInActor()
                if (current is StremioSessionState.Unreadable) {
                    return@runActor OnlineLibraryTransformResult.Abort(
                        LibraryWriteResult.NotSaved("credentials_unreadable"),
                    )
                }
                if (current.key != activeKey) {
                    return@runActor OnlineLibraryTransformResult.Abort(LibraryWriteResult.SessionChanged)
                }
                val liveExisting = database.libraryItemDao().getById(itemId)
                val baseItem = if (current is StremioSessionState.SignedIn) {
                    fetchedRemote
                } else {
                    liveExisting?.toDomain()
                }
                val now = clockMs()
                transform(current, liveExisting, baseItem, now)
            }
            val outcome = when (planned) {
                is OnlineLibraryTransformResult.Abort -> return planned.result
                OnlineLibraryTransformResult.NoOp -> return LibraryWriteResult.Saved
                is OnlineLibraryTransformResult.LocalOnlyCommit -> {
                    return runActorNonCancellable {
                        val current = readStremioSessionInActor()
                        if (current is StremioSessionState.Unreadable) {
                            return@runActorNonCancellable LibraryWriteResult.NotSaved("credentials_unreadable")
                        }
                        if (current.key != activeKey) {
                            return@runActorNonCancellable LibraryWriteResult.SessionChanged
                        }
                        database.withTransaction {
                            planned.commitInActor()
                        }
                        LibraryWriteResult.Saved
                    }
                }
                is OnlineLibraryTransformResult.Write -> planned.outcome
            }

            if (active.session is StremioSessionState.SignedIn) {
                val ack = try {
                    accountClient.putLibraryItems(active.session.authKey, listOf(outcome.updatedItem))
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
                if (current is StremioSessionState.Unreadable) {
                    return@runActorNonCancellable LibraryWriteResult.NotSaved("credentials_unreadable")
                }
                if (current.key != activeKey) {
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
                outcome.successResult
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

    // --- Cancellation-safe Trakt token refresh ---

    private suspend fun requireValidTraktSession(
        expectedKey: TraktSessionKey? = null,
    ): TraktSessionState.Connected? {
        var pinnedKey: TraktSessionKey? = expectedKey
        while (true) {
            val plan: TraktRefreshPlan = runActorNonCancellable {
                val current = readTraktSessionInActor()
                if (current !is TraktSessionState.Connected) return@runActorNonCancellable TraktRefreshPlan.Unavailable
                if (pinnedKey == null) {
                    pinnedKey = current.key
                } else if (current.key != pinnedKey) {
                    return@runActorNonCancellable TraktRefreshPlan.Unavailable
                }
                val nowSec = clockMs() / 1000L
                if (!current.token.isExpired(nowSec)) {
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
                            return if (pinnedKey != null && awaited.session.key != pinnedKey) null else awaited.session
                        }
                        TraktRefreshOutcome.Cancelled -> continue
                        TraktRefreshOutcome.Failed -> return null
                    }
                }
                is TraktRefreshPlan.PerformRefresh -> {
                    val oldToken = plan.session.token
                    val creds = plan.session.credentials
                    var outcome: TraktRefreshOutcome = TraktRefreshOutcome.Failed
                    try {
                        currentCoroutineContext().ensureActive()
                        val refreshed = traktClient.refreshToken(creds, oldToken.refreshToken)
                        val committed = runActorNonCancellable {
                            val latest = readTraktSessionInActor()
                            if (latest !is TraktSessionState.Connected ||
                                latest.key != plan.session.key ||
                                latest.token.refreshToken != oldToken.refreshToken
                            ) {
                                return@runActorNonCancellable null
                            }
                            credentialsStore.saveTraktSession(latest.accountSlug, refreshed)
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

    private fun normalizeWatchlistType(raw: String?): String? = when (raw?.trim()?.lowercase()) {
        "movie" -> "movie"
        "series", "show" -> "series"
        else -> null
    }

    private suspend fun deleteMatchingWatchlistItemsInActor(
        itemId: String,
        ids: TraktMediaIds,
        type: String? = null,
    ) {
        val normalizedType = normalizeWatchlistType(type)
        val existing = database.watchlistDao().getAll()
        for (entity in existing) {
            val domain = entity.toDomain()
            val sameType = normalizedType == null || normalizeWatchlistType(entity.type) == normalizedType
            val idMatches = entity.id.equals(itemId, ignoreCase = true) ||
                (domain != null && (
                    domain.matchesContentId(itemId) ||
                        (ids.hasAnyTraktMappableId() && domain.ids.matches(ids))
                    ))
            if (sameType && idMatches) {
                database.watchlistDao().deleteById(entity.id)
            }
        }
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
            deleteMatchingWatchlistItemsInActor(
                itemId = mutation.itemId,
                ids = mutation.ids,
                type = mutation.type,
            )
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

    private fun recordActiveToggleOutcomeInActor(rowId: Long, outcome: TraktMutationSendResult) {
        if (activeToggleOutcomeSlots.containsKey(rowId)) {
            activeToggleOutcomeSlots[rowId] = outcome
        }
    }

    private suspend fun sendTraktWatchlistMutationForItem(
        expectedTraktKey: TraktSessionKey,
        itemId: String,
        expectedRowId: Long?,
        reportActiveToggleOutcome: Boolean = false,
    ): TraktMutationSendResult {
        var claimed: TraktWatchlistClaim.Claimed? = null
        try {
            while (claimed == null) {
                val claim = runActorNonCancellable {
                    val current = readTraktSessionInActor()
                    if (current is TraktSessionState.Unreadable) {
                        return@runActorNonCancellable TraktWatchlistClaim.CredentialsUnreadable
                    }
                    if (current !is TraktSessionState.Connected || current.key != expectedTraktKey) {
                        return@runActorNonCancellable TraktWatchlistClaim.SessionMismatch
                    }
                    val activeScope = current.accountScope
                    val gateKey = "$activeScope:$itemId"
                    val busyGate = inFlightTraktWatchlistOps[gateKey]
                    if (busyGate != null) {
                        return@runActorNonCancellable TraktWatchlistClaim.WaitOn(busyGate)
                    }
                    val liveRow = database.offlineMutationDao().findLatestForDedupeKey(
                        accountScope = activeScope,
                        mutationTypes = OfflineMutationTypes.TRAKT_WATCHLIST_TYPES,
                        dedupeKey = itemId,
                    )
                    if (liveRow == null || (expectedRowId != null && liveRow.id != expectedRowId)) {
                        val recorded = if (reportActiveToggleOutcome && expectedRowId != null) {
                            activeToggleOutcomeSlots[expectedRowId]
                        } else {
                            null
                        }
                        return@runActorNonCancellable TraktWatchlistClaim.DoneNothingToSend(
                            recordedOutcome = recorded,
                        )
                    }
                    val mutation = runCatching {
                        json.decodeFromString(TraktWatchlistMutation.serializer(), liveRow.payloadJson)
                    }.getOrNull()
                    if (mutation == null) {
                        database.offlineMutationDao().deleteById(liveRow.id)
                        return@runActorNonCancellable TraktWatchlistClaim.DoneNothingToSend(null)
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
                    is TraktWatchlistClaim.DoneNothingToSend ->
                        return claim.recordedOutcome ?: TraktMutationSendResult.ALREADY_HANDLED
                    TraktWatchlistClaim.SessionMismatch -> return TraktMutationSendResult.SESSION_CHANGED
                    TraktWatchlistClaim.CredentialsUnreadable -> return TraktMutationSendResult.QUEUED_OFFLINE
                    is TraktWatchlistClaim.WaitOn -> claim.deferred.await()
                    is TraktWatchlistClaim.Claimed -> claimed = claim
                }
            }

            currentCoroutineContext().ensureActive()
            val active = claimed!!
            val validTrakt = requireValidTraktSession(expectedKey = active.session.key)
            if (validTrakt == null) {
                return runActorNonCancellable {
                    val live = readTraktSessionInActor()
                    if (live !is TraktSessionState.Connected || live.key != active.session.key) {
                        TraktMutationSendResult.SESSION_CHANGED
                    } else if (database.offlineMutationDao().findById(active.row.id) != null) {
                        TraktMutationSendResult.QUEUED_OFFLINE
                    } else {
                        (if (reportActiveToggleOutcome) activeToggleOutcomeSlots[active.row.id] else null)
                            ?: TraktMutationSendResult.ALREADY_HANDLED
                    }
                }
            }

            return try {
                val counts = if (active.mutation.add) {
                    traktClient.addToWatchlist(validTrakt.credentials, validTrakt.token.accessToken, active.mutation)
                } else {
                    traktClient.removeFromWatchlist(validTrakt.credentials, validTrakt.token.accessToken, active.mutation)
                }
                val unmatched = isTraktMutationUnmatched(active.mutation.add, counts)
                runActorNonCancellable {
                    if (readTraktSessionInActor().key != active.session.key) {
                        return@runActorNonCancellable TraktMutationSendResult.SESSION_CHANGED
                    }
                    val liveRow = database.offlineMutationDao().findLatestForDedupeKey(
                        accountScope = active.session.accountScope,
                        mutationTypes = OfflineMutationTypes.TRAKT_WATCHLIST_TYPES,
                        dedupeKey = itemId,
                    )
                    if (liveRow?.id != active.row.id) {
                        return@runActorNonCancellable (if (reportActiveToggleOutcome) activeToggleOutcomeSlots[active.row.id] else null)
                            ?: TraktMutationSendResult.ALREADY_HANDLED
                    }
                    if (unmatched) {
                        handleUnmatchedTraktWatchlistMutationInActor(active.session.key, active.mutation, active.row.id)
                        recordActiveToggleOutcomeInActor(active.row.id, TraktMutationSendResult.UNMATCHED)
                        TraktMutationSendResult.UNMATCHED
                    } else {
                        database.withTransaction {
                            database.offlineMutationDao().deleteById(active.row.id)
                            if (!active.mutation.add) {
                                deleteMatchingWatchlistItemsInActor(
                                    itemId = active.mutation.itemId,
                                    ids = active.mutation.ids,
                                    type = active.mutation.type,
                                )
                            }
                        }
                        recordActiveToggleOutcomeInActor(active.row.id, TraktMutationSendResult.SUCCEEDED)
                        TraktMutationSendResult.SUCCEEDED
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: TraktApiException) {
                runActorNonCancellable {
                    val live = readTraktSessionInActor()
                    if (live !is TraktSessionState.Connected || live.key != active.session.key) {
                        return@runActorNonCancellable TraktMutationSendResult.SESSION_CHANGED
                    }
                    if (database.offlineMutationDao().findById(active.row.id) != null) {
                        database.offlineMutationDao().recordFailure(active.row.id, e.errorCode)
                        TraktMutationSendResult.QUEUED_OFFLINE
                    } else {
                        (if (reportActiveToggleOutcome) activeToggleOutcomeSlots[active.row.id] else null)
                            ?: TraktMutationSendResult.ALREADY_HANDLED
                    }
                }
            } catch (_: Exception) {
                runActorNonCancellable {
                    val live = readTraktSessionInActor()
                    if (live !is TraktSessionState.Connected || live.key != active.session.key) {
                        return@runActorNonCancellable TraktMutationSendResult.SESSION_CHANGED
                    }
                    if (database.offlineMutationDao().findById(active.row.id) != null) {
                        database.offlineMutationDao().recordFailure(active.row.id, "trakt_watchlist_error")
                        TraktMutationSendResult.QUEUED_OFFLINE
                    } else {
                        (if (reportActiveToggleOutcome) activeToggleOutcomeSlots[active.row.id] else null)
                            ?: TraktMutationSendResult.ALREADY_HANDLED
                    }
                }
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
            combine(accountRevision, database.installedAddonDao().observeAll()) { _, _ ->
                runActor {
                    if (readStremioSessionInActor().isUnreadable) {
                        return@runActor emptyList()
                    }
                    getInstalledAddonsInActor().flatMap { addon ->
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
            }
                .onStart { runActor { } }
                .flowOn(Dispatchers.IO)

        override suspend fun loadCatalogPage(
            ref: CatalogRef,
            extra: Map<String, String>,
            forceRefresh: Boolean,
        ): CatalogPage {
            val instanceHash = sha256Hex(ref.transportUrl.trim())
            val extraKey = extra.entries.sortedBy { it.key }.joinToString("&") { "${it.key}=${it.value}" }
            val cacheKey = "$instanceHash|${ref.addonId}|${ref.type}|${ref.catalogId}|$extraKey"

            data class CatalogPlan(
                val startSession: StremioSessionState,
                val cachedPage: CatalogPage?,
                val cachedEntity: CatalogCacheEntity?,
                val addon: AddonDescriptor?,
                val now: Long,
            )

            val plan = runActor {
                val now = clockMs()
                val session = readStremioSessionInActor()
                if (session.isUnreadable) {
                    return@runActor CatalogPlan(session, null, null, null, now)
                }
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
                val startSession: StremioSessionState,
                val freshCached: MetaItem?,
                val fallbackCached: MetaItem?,
                val addons: List<AddonDescriptor>,
                val now: Long,
            )

            val plan = runActor {
                val now = clockMs()
                val session = readStremioSessionInActor()
                if (session.isUnreadable) {
                    return@runActor MetaPlan(session, null, null, emptyList(), now)
                }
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
            if (plan.startSession.isUnreadable) return null
            if (plan.freshCached != null) {
                return plan.freshCached
            }

            val fresh = addonClient.fetchMetaParallel(plan.addons, type, id)
            if (fresh != null) {
                val cachedOk = runActor {
                    val current = readStremioSessionInActor()
                    if (current.isUnreadable || current.key != plan.startSession.key) {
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
                return if (cachedOk) fresh else null
            }
            val stillValid = runActor {
                val current = readStremioSessionInActor()
                !current.isUnreadable && current.key == plan.startSession.key
            }
            return if (stillValid) plan.fallbackCached else null
        }
    }

    // --- StreamRepository ---

    private inner class DefaultStreamRepository : StreamRepository {
        override suspend fun getStreams(type: String, id: String): AddonFanOutResult<AddonStream> {
            val (startSession, addons) = runActor {
                val s = readStremioSessionInActor()
                if (s.isUnreadable) s to emptyList() else s to getInstalledAddonsInActor()
            }
            if (startSession.isUnreadable) return AddonFanOutResult(emptyList())
            val result = addonClient.fetchStreamsParallel(addons, type, id)
            val stillValid = runActor {
                val current = readStremioSessionInActor()
                !current.isUnreadable && current.key == startSession.key
            }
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
            combine(accountRevision, database.libraryItemDao().observeAll()) { _, _ ->
                runActor {
                    if (readStremioSessionInActor().isUnreadable) return@runActor emptyList()
                    LibrarySyncMerger.activeLibrary(
                        database.libraryItemDao().getAll().mapNotNull { it.toDomain() },
                    )
                }
            }
                .onStart { runActor { } }
                .flowOn(Dispatchers.IO)

        override fun observeContinueWatching(): Flow<List<StremioLibraryItem>> =
            combine(accountRevision, database.libraryItemDao().observeAll()) { _, _ ->
                runActor {
                    if (readStremioSessionInActor().isUnreadable) return@runActor emptyList()
                    LibrarySyncMerger.continueWatching(
                        database.libraryItemDao().getAll().mapNotNull { it.toDomain() },
                    )
                }
            }
                .onStart { runActor { } }
                .flowOn(Dispatchers.IO)

        override fun observeItem(id: String): Flow<StremioLibraryItem?> =
            combine(accountRevision, database.libraryItemDao().observeAll()) { _, _ ->
                runActor {
                    if (readStremioSessionInActor().isUnreadable) return@runActor null
                    database.libraryItemDao().getById(id)?.toDomain()
                }
            }
                .onStart { runActor { } }
                .flowOn(Dispatchers.IO)

        override suspend fun syncWithRemote(): LibrarySyncOutcome {
            val startSession = runActor { readStremioSessionInActor() }
            if (startSession !is StremioSessionState.SignedIn) {
                return LibrarySyncOutcome(syncedRemoteCount = 0)
            }

            val remoteItems = accountClient.getLibraryItems(startSession.authKey, all = true)
            val syncedCount = runActor {
                val current = readStremioSessionInActor()
                if (current !is StremioSessionState.SignedIn || current.key != startSession.key) {
                    return@runActor 0
                }
                val existingMap = database.libraryItemDao().getAll().associateBy { it.id }
                val entitiesToUpsert = mutableListOf<LibraryItemEntity>()
                for (remote in remoteItems) {
                    // Never overwrite an item that has an active in-flight write gate.
                    if (remote.id in inFlightLibraryWrites) {
                        continue
                    }
                    val prev = existingMap[remote.id]
                    // Never roll back a local row whose mtime is newer than what sync fetched
                    // (and on equal mtime, keep an acknowledged tombstone over an active row).
                    if (prev != null) {
                        if (prev.mtimeEpochMs > remote.mtimeEpochMs) {
                            continue
                        }
                        if (prev.mtimeEpochMs == remote.mtimeEpochMs && prev.removed && !remote.removed) {
                            continue
                        }
                    }
                    entitiesToUpsert.add(
                        remote.toEntity(
                            velvetAddedMirror = if (remote.removed) false else (prev?.velvetAddedMirror ?: false),
                            mirrorTraktAccountScope = if (remote.removed) null else prev?.mirrorTraktAccountScope,
                            mirrorMatchedIdsJson = if (remote.removed) null else prev?.mirrorMatchedIdsJson,
                        ),
                    )
                }
                database.withTransaction {
                    if (entitiesToUpsert.isNotEmpty()) {
                        database.libraryItemDao().upsertAll(entitiesToUpsert)
                    }
                    database.syncMetadataDao().upsert(
                        SyncMetadataEntity(KEY_LAST_SYNC_MS, clockMs().toString(), clockMs()),
                    )
                }
                notifyAccountChangedInActor()
                entitiesToUpsert.size
            }

            return LibrarySyncOutcome(syncedRemoteCount = syncedCount)
        }

        private fun establishSessionFromRemoteInActor(
            ownerSessionKey: StremioSessionKey,
            posKey: String,
            stateKey: String,
            itemId: String,
            videoId: String,
            baseItem: StremioLibraryItem?,
            currentPos: Long,
            current: PlaySession?,
        ): PlaySession.Established {
            val established = when (current) {
                is PlaySession.Established -> current
                is PlaySession.NotEstablished -> {
                    val switchedVideo = baseItem?.state?.videoId != null && baseItem.state.videoId != videoId
                    val resetForNewPlay = current.isNewPlay || switchedVideo
                    PlaySession.Established(
                        ownerSessionKey = current.ownerSessionKey,
                        itemId = itemId,
                        videoId = videoId,
                        timeWatchedBaselineMs = if (resetForNewPlay) 0L else (baseItem?.state?.timeWatchedMs ?: 0L),
                        overallTimeWatchedBaselineMs = baseItem?.state?.overallTimeWatchedMs ?: 0L,
                        elapsedMs = current.elapsedMs,
                        lastPositionMs = current.lastPositionMs,
                        completedInThisSession = if (resetForNewPlay) false else (baseItem?.state?.flaggedWatched == 1),
                        explicitlyMarkedWatched = false,
                        resetPendingCommit = resetForNewPlay,
                        hasUncommittedSeek = current.hasUncommittedSeek,
                    )
                }
                is PlaySession.Closed, null -> {
                    val switchedVideo = baseItem?.state?.videoId != null && baseItem.state.videoId != videoId
                    PlaySession.Established(
                        ownerSessionKey = ownerSessionKey,
                        itemId = itemId,
                        videoId = videoId,
                        timeWatchedBaselineMs = if (switchedVideo) 0L else (baseItem?.state?.timeWatchedMs ?: 0L),
                        overallTimeWatchedBaselineMs = baseItem?.state?.overallTimeWatchedMs ?: 0L,
                        elapsedMs = 0L,
                        lastPositionMs = currentPos,
                        completedInThisSession = if (switchedVideo) false else (baseItem?.state?.flaggedWatched == 1),
                        explicitlyMarkedWatched = false,
                        resetPendingCommit = switchedVideo,
                        hasUncommittedSeek = false,
                    )
                }
            }
            playSessions[posKey] = established
            if (stateKey != posKey) {
                playSessions.remove(stateKey)
            }
            return established
        }

        private fun reestablishOpenSessionAfterExplicitMarkInActor(
            posKey: String,
            committedItem: StremioLibraryItem,
            watched: Boolean,
        ) {
            val existing = playSessions[posKey] ?: return
            // A closed session stays closed; explicit marks never reopen it.
            if (existing is PlaySession.Closed) return
            val prevLastPos = when (existing) {
                is PlaySession.NotEstablished -> existing.lastPositionMs
                is PlaySession.Established -> existing.lastPositionMs
                is PlaySession.Closed -> return
            }
            val videoId = when (existing) {
                is PlaySession.NotEstablished -> existing.videoId
                is PlaySession.Established -> existing.videoId
                is PlaySession.Closed -> return
            }
            val wasUncommittedNewPlay =
                (existing is PlaySession.NotEstablished && existing.isNewPlay) ||
                    (existing is PlaySession.Established && existing.resetPendingCommit)
            val committedForThisVideo = committedItem.state.videoId == videoId
            playSessions[posKey] = if (watched) {
                val baseTimeWatched = if (committedForThisVideo && !wasUncommittedNewPlay) {
                    committedItem.state.timeWatchedMs
                } else {
                    0L
                }
                PlaySession.Established(
                    ownerSessionKey = existing.ownerSessionKey,
                    itemId = committedItem.id,
                    videoId = videoId,
                    timeWatchedBaselineMs = baseTimeWatched,
                    overallTimeWatchedBaselineMs = committedItem.state.overallTimeWatchedMs,
                    elapsedMs = 0L,
                    lastPositionMs = prevLastPos,
                    completedInThisSession = true,
                    explicitlyMarkedWatched = true,
                    resetPendingCommit = !committedForThisVideo || wasUncommittedNewPlay,
                    hasUncommittedSeek = false,
                )
            } else {
                PlaySession.Established(
                    ownerSessionKey = existing.ownerSessionKey,
                    itemId = committedItem.id,
                    videoId = videoId,
                    timeWatchedBaselineMs = 0L,
                    overallTimeWatchedBaselineMs = committedItem.state.overallTimeWatchedMs,
                    elapsedMs = 0L,
                    lastPositionMs = prevLastPos,
                    completedInThisSession = false,
                    explicitlyMarkedWatched = false,
                    resetPendingCommit = true,
                    hasUncommittedSeek = false,
                )
            }
        }

        private fun computeSeriesBitfieldResult(
            prevBitfield: String?,
            targetVideoId: String,
            orderedVideoIds: List<String>,
            metaFetchAttempted: Boolean,
            metaFetchFailed: Boolean,
            fetchedMeta: MetaItem?,
        ): LibraryWriteResult {
            if (orderedVideoIds.isEmpty()) {
                val reason = if (metaFetchAttempted && (metaFetchFailed || fetchedMeta == null)) {
                    "meta_unreachable"
                } else {
                    "episode_order_unavailable"
                }
                return LibraryWriteResult.SavedWithoutEpisodeBitfield(reason)
            }
            if (!orderedVideoIds.contains(targetVideoId)) {
                return LibraryWriteResult.SavedWithoutEpisodeBitfield("episode_order_unavailable")
            }
            val compatible = StremioWatchedBitfield.tryConstructAndResize(prevBitfield, orderedVideoIds)
            if (compatible == null) {
                return LibraryWriteResult.SavedWithoutEpisodeBitfield("episode_order_changed")
            }
            return LibraryWriteResult.Saved
        }

        override suspend fun recordPlaybackProgress(
            item: MetaPreview,
            positionMs: Long,
            durationMs: Long,
            videoId: String?,
            isSeek: Boolean,
            isNewPlaySession: Boolean,
        ): LibraryWriteResult {
            var tickPosKey: String? = null
            var fetchedMetaForCompletion: MetaItem? = null
            var metaFetchAttempted = false
            var metaFetchFailed = false
            val result = executeOnlineStremioLibraryWrite(
                itemId = item.id,
                beforeRemoteCheckInActor = { session, existingEntity ->
                    val currentKey = session.key!!
                    val now = clockMs()
                    val clampedPos = positionMs.coerceAtLeast(0L)
                    val existing = existingEntity?.toDomain()
                    val targetVideoId = videoId ?: existing?.state?.videoId ?: item.id
                    val posKey = "${item.id}|$targetVideoId"
                    tickPosKey = posKey

                    val existingSession = playSessions[posKey]
                    if (isNewPlaySession) {
                        clearExpiredPlaySessionMarkersInActor(item.id, posKey)
                    } else if (
                        isExpiredForOtherSessionInActor(item.id, posKey, videoId, currentKey) ||
                        (existingSession != null && existingSession.ownerSessionKey != currentKey)
                    ) {
                        return@executeOnlineStremioLibraryWrite LibraryWriteResult.SessionChanged
                    }

                    val prevActiveVideo = lastActiveVideoIdByItem[item.id]
                    val switchedLocalVideo = prevActiveVideo != null && prevActiveVideo != targetVideoId
                    if (switchedLocalVideo) {
                        playSessions.remove("${item.id}|$prevActiveVideo")
                    }

                    val activeSession: PlaySession = when {
                        isNewPlaySession -> PlaySession.NotEstablished(
                            ownerSessionKey = currentKey,
                            itemId = item.id,
                            videoId = targetVideoId,
                            isNewPlay = true,
                            elapsedMs = 0L,
                            lastPositionMs = null,
                            hasUncommittedSeek = false,
                        )
                        existingSession == null || existingSession is PlaySession.Closed -> PlaySession.NotEstablished(
                            ownerSessionKey = currentKey,
                            itemId = item.id,
                            videoId = targetVideoId,
                            isNewPlay = false,
                            elapsedMs = 0L,
                            lastPositionMs = null,
                            hasUncommittedSeek = false,
                        )
                        else -> existingSession
                    }

                    val prevPos = when (activeSession) {
                        is PlaySession.NotEstablished -> activeSession.lastPositionMs
                        is PlaySession.Established -> activeSession.lastPositionMs
                        is PlaySession.Closed -> null
                    }
                    val tickDeltaMs = if (isNewPlaySession || switchedLocalVideo || isSeek || prevPos == null) {
                        0L
                    } else {
                        (clampedPos - prevPos).coerceAtLeast(0L)
                    }
                    when (activeSession) {
                        is PlaySession.NotEstablished -> {
                            activeSession.elapsedMs += tickDeltaMs
                            activeSession.lastPositionMs = clampedPos
                            if (isSeek) activeSession.hasUncommittedSeek = true
                        }
                        is PlaySession.Established -> {
                            activeSession.elapsedMs += tickDeltaMs
                            activeSession.lastPositionMs = clampedPos
                            if (isSeek) activeSession.hasUncommittedSeek = true
                        }
                        is PlaySession.Closed -> Unit
                    }
                    playSessions[posKey] = activeSession
                    lastActiveVideoIdByItem[item.id] = targetVideoId

                    if (session !is StremioSessionState.SignedIn) {
                        return@executeOnlineStremioLibraryWrite null
                    }

                    val previewCompleted = (activeSession as? PlaySession.Established)?.completedInThisSession ?: false
                    val previewHasSeek = when (activeSession) {
                        is PlaySession.NotEstablished -> activeSession.hasUncommittedSeek
                        is PlaySession.Established -> activeSession.hasUncommittedSeek
                        is PlaySession.Closed -> false
                    }
                    val previewNewPlay = when (activeSession) {
                        is PlaySession.NotEstablished -> activeSession.isNewPlay || switchedLocalVideo
                        is PlaySession.Established -> activeSession.resetPendingCommit
                        is PlaySession.Closed -> isNewPlaySession || switchedLocalVideo
                    }
                    val previewBaseTw = when (activeSession) {
                        is PlaySession.Established -> activeSession.timeWatchedBaselineMs
                        else -> if (previewNewPlay) 0L else (existing?.state?.timeWatchedMs ?: 0L)
                    }
                    val previewBaseOw = when (activeSession) {
                        is PlaySession.Established -> activeSession.overallTimeWatchedBaselineMs
                        else -> existing?.state?.overallTimeWatchedMs ?: 0L
                    }
                    val previewElapsed = when (activeSession) {
                        is PlaySession.Established -> activeSession.elapsedMs
                        is PlaySession.NotEstablished -> activeSession.elapsedMs
                        is PlaySession.Closed -> 0L
                    }
                    val preview = LibraryProgressCalculator.applyProgress(
                        prevState = existing?.state ?: LibraryItemState(),
                        previousPlaybackPositionMs = prevPos,
                        positionMs = clampedPos,
                        durationMs = durationMs,
                        videoId = targetVideoId,
                        nowEpochMs = now,
                        orderedVideoIds = emptyList(),
                        isSeek = isSeek || previewHasSeek,
                        isNewPlaySession = previewNewPlay,
                        sessionTimeWatchedTargetMs = previewBaseTw + previewElapsed,
                        sessionOverallTimeWatchedTargetMs = previewBaseOw + previewElapsed,
                        alreadyCompletedInSession = previewCompleted,
                    )
                    val lastAttempt = lastProgressPushAttemptMs[item.id]
                    val withinThrottleWindow = lastAttempt != null && (now - lastAttempt) < progressSyncIntervalMs
                    val failingRetryThrottled = lastProgressAttemptFailed[item.id] == true && withinThrottleWindow
                    val shouldPushNow = (preview.newlyCompleted && !failingRetryThrottled) ||
                        isSeek ||
                        isNewPlaySession ||
                        switchedLocalVideo ||
                        !withinThrottleWindow
                    if (!shouldPushNow) {
                        // Throttled transmission only: session elapsed watch time stays in memory.
                        LibraryWriteResult.Throttled
                    } else {
                        // Throttle on last ATTEMPT so a 503 outage sends at most 1 GET+PUT per interval.
                        lastProgressPushAttemptMs[item.id] = now
                        null
                    }
                },
                beforeTransformOutsideActor = { _, baseItem ->
                    if (item.type == "series") {
                        val needMetaFetch = runActor {
                            val targetVideoId = videoId ?: baseItem?.state?.videoId ?: item.id
                            val posKey = "${item.id}|$targetVideoId"
                            val stateKey = if (playSessions.containsKey(posKey)) posKey else (tickPosKey ?: posKey)
                            val cur = playSessions[stateKey]
                            val clampedDur = if (durationMs > 0L) durationMs else (baseItem?.state?.durationMs ?: 0L)
                            val switchedVideo = baseItem?.state?.videoId != null && baseItem.state.videoId != targetVideoId
                            val willReset = when (cur) {
                                is PlaySession.NotEstablished -> cur.isNewPlay || switchedVideo
                                is PlaySession.Established -> cur.resetPendingCommit
                                else -> switchedVideo
                            }
                            val alreadyFlagged = when (cur) {
                                is PlaySession.Established -> cur.completedInThisSession || (!willReset && (baseItem?.state?.flaggedWatched ?: 0) != 0)
                                else -> !willReset && (baseItem?.state?.flaggedWatched ?: 0) != 0
                            }
                            val baseTw = when (cur) {
                                is PlaySession.Established -> cur.timeWatchedBaselineMs
                                else -> if (willReset) 0L else (baseItem?.state?.timeWatchedMs ?: 0L)
                            }
                            val elapsed = when (cur) {
                                is PlaySession.NotEstablished -> cur.elapsedMs
                                is PlaySession.Established -> cur.elapsedMs
                                else -> 0L
                            }
                            val candidateTw = maxOf(
                                if (willReset) 0L else (baseItem?.state?.timeWatchedMs ?: 0L),
                                baseTw + elapsed,
                            )
                            val willComplete = clampedDur > 0L && !alreadyFlagged &&
                                candidateTw.toDouble() > clampedDur.toDouble() * LibraryProgressCalculator.WATCHED_THRESHOLD_COEF
                            if (!willComplete) return@runActor false
                            val cachedIds = getOrderedVideoIdsFromCacheInActor(item.type, item.id)
                            cachedIds.isEmpty() || !cachedIds.contains(targetVideoId)
                        }
                        if (needMetaFetch) {
                            metaFetchAttempted = true
                            fetchedMetaForCompletion = try {
                                meta.getMeta(item.type, item.id)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                metaFetchFailed = true
                                null
                            }
                        }
                    }
                },
            ) { session, existingEntity, baseItem, now ->
                val targetVideoId = videoId ?: baseItem?.state?.videoId ?: item.id
                val orderedVideoIds = if (item.type == "series") {
                    getOrderedVideoIdsFromCacheInActor(item.type, item.id).ifEmpty {
                        fetchedMetaForCompletion?.let { sortVideosToOrderedIds(it.videos) }.orEmpty()
                    }
                } else {
                    emptyList()
                }
                val posKey = "${item.id}|$targetVideoId"
                val stateKey = if (playSessions.containsKey(posKey)) posKey else (tickPosKey ?: posKey)
                val clampedPos = positionMs.coerceAtLeast(0L)

                val established = establishSessionFromRemoteInActor(
                    ownerSessionKey = session.key!!,
                    posKey = posKey,
                    stateKey = stateKey,
                    itemId = item.id,
                    videoId = targetVideoId,
                    baseItem = baseItem,
                    currentPos = clampedPos,
                    current = playSessions[stateKey],
                )
                val targetTimeWatched = established.timeWatchedBaselineMs + established.elapsedMs
                val targetOverallTimeWatched = established.overallTimeWatchedBaselineMs + established.elapsedMs
                val prevPos = if (isNewPlaySession) null else established.lastPositionMs

                val progressResult = LibraryProgressCalculator.applyProgress(
                    prevState = baseItem?.state ?: LibraryItemState(),
                    previousPlaybackPositionMs = prevPos,
                    positionMs = clampedPos,
                    durationMs = durationMs,
                    videoId = targetVideoId,
                    nowEpochMs = now,
                    orderedVideoIds = orderedVideoIds,
                    isSeek = isSeek || established.hasUncommittedSeek,
                    isNewPlaySession = established.resetPendingCommit,
                    sessionTimeWatchedTargetMs = targetTimeWatched,
                    sessionOverallTimeWatchedTargetMs = targetOverallTimeWatched,
                    alreadyCompletedInSession = established.completedInThisSession,
                )

                val successResult = if (item.type == "series" && progressResult.newlyCompleted) {
                    computeSeriesBitfieldResult(
                        prevBitfield = baseItem?.state?.watchedBitfield,
                        targetVideoId = targetVideoId,
                        orderedVideoIds = orderedVideoIds,
                        metaFetchAttempted = metaFetchAttempted,
                        metaFetchFailed = metaFetchFailed,
                        fetchedMeta = fetchedMetaForCompletion,
                    )
                } else {
                    LibraryWriteResult.Saved
                }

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

                OnlineLibraryTransformResult.Write(
                    OnlineLibraryTransformOutcome(
                        updatedItem = updated,
                        mirror = MirrorMetadata(
                            isMirror = existingEntity?.velvetAddedMirror ?: false,
                            traktAccountScope = existingEntity?.mirrorTraktAccountScope,
                            matchedIdsJson = existingEntity?.mirrorMatchedIdsJson,
                        ),
                        onCommitInActor = {
                            established.resetPendingCommit = false
                            established.hasUncommittedSeek = false
                            if (progressResult.newlyCompleted) {
                                established.completedInThisSession = true
                            }
                            established.lastPositionMs = progressResult.lastPlaybackPositionMs
                            playSessions[posKey] = established
                            lastActiveVideoIdByItem[item.id] = targetVideoId
                            lastProgressAttemptFailed.remove(item.id)
                        },
                        successResult = successResult,
                    ),
                )
            }
            if (result == LibraryWriteResult.Offline) {
                runActorNonCancellable { lastProgressAttemptFailed[item.id] = true }
            }
            return result
        }

        override suspend fun finishPlaybackSession(
            item: MetaPreview,
            positionMs: Long,
            durationMs: Long,
            videoId: String?,
        ): LibraryWriteResult {
            var finishPosKey: String? = null
            var fetchedMetaForCompletion: MetaItem? = null
            var metaFetchAttempted = false
            var metaFetchFailed = false
            return executeOnlineStremioLibraryWrite(
                itemId = item.id,
                beforeRemoteCheckInActor = { session, existingEntity ->
                    val currentKey = session.key!!
                    val targetVideoId = videoId ?: existingEntity?.toDomain()?.state?.videoId ?: item.id
                    val posKey = "${item.id}|$targetVideoId"
                    finishPosKey = posKey
                    val current = playSessions[posKey]
                    // Round 14 Fix #2: Reject delayed finishes from an earlier signed-in/signed-out
                    // Stremio session with zero network calls so teardown never writes across accounts.
                    if (isExpiredForOtherSessionInActor(item.id, posKey, videoId, currentKey) ||
                        (current != null && current.ownerSessionKey != currentKey)
                    ) {
                        return@executeOnlineStremioLibraryWrite LibraryWriteResult.SessionChanged
                    }
                    // S-C: finishPlaybackSession is idempotent per play session: the first successful
                    // finish closes the session and later calls for the same session are no-ops.
                    if (current is PlaySession.Closed) {
                        return@executeOnlineStremioLibraryWrite LibraryWriteResult.Saved
                    }
                    val clampedPos = positionMs.coerceAtLeast(0L)
                    val active = current ?: PlaySession.NotEstablished(
                        ownerSessionKey = currentKey,
                        itemId = item.id,
                        videoId = targetVideoId,
                        isNewPlay = false,
                        elapsedMs = 0L,
                        lastPositionMs = null,
                        hasUncommittedSeek = false,
                    )
                    val prevPos = when (active) {
                        is PlaySession.NotEstablished -> active.lastPositionMs
                        is PlaySession.Established -> active.lastPositionMs
                        is PlaySession.Closed -> null
                    }
                    val trailingDeltaMs = if (prevPos != null) (clampedPos - prevPos).coerceAtLeast(0L) else 0L
                    when (active) {
                        is PlaySession.NotEstablished -> {
                            active.elapsedMs += trailingDeltaMs
                            active.lastPositionMs = clampedPos
                        }
                        is PlaySession.Established -> {
                            active.elapsedMs += trailingDeltaMs
                            active.lastPositionMs = clampedPos
                        }
                        is PlaySession.Closed -> Unit
                    }
                    playSessions[posKey] = active
                    if (session is StremioSessionState.SignedIn) {
                        lastProgressPushAttemptMs[item.id] = clockMs()
                    }
                    null
                },
                beforeTransformOutsideActor = { _, baseItem ->
                    if (item.type == "series") {
                        val needMetaFetch = runActor {
                            val targetVideoId = videoId ?: baseItem?.state?.videoId ?: item.id
                            val posKey = "${item.id}|$targetVideoId"
                            val stateKey = if (playSessions.containsKey(posKey)) posKey else (finishPosKey ?: posKey)
                            val cur = playSessions[stateKey]
                            if (cur is PlaySession.Closed) return@runActor false
                            val clampedDur = if (durationMs > 0L) durationMs else (baseItem?.state?.durationMs ?: 0L)
                            val switchedVideo = baseItem?.state?.videoId != null && baseItem.state.videoId != targetVideoId
                            val willReset = when (cur) {
                                is PlaySession.NotEstablished -> cur.isNewPlay || switchedVideo
                                is PlaySession.Established -> cur.resetPendingCommit
                                else -> switchedVideo
                            }
                            val alreadyFlagged = when (cur) {
                                is PlaySession.Established -> cur.completedInThisSession || (!willReset && (baseItem?.state?.flaggedWatched ?: 0) != 0)
                                else -> !willReset && (baseItem?.state?.flaggedWatched ?: 0) != 0
                            }
                            val baseTw = when (cur) {
                                is PlaySession.Established -> cur.timeWatchedBaselineMs
                                else -> if (willReset) 0L else (baseItem?.state?.timeWatchedMs ?: 0L)
                            }
                            val elapsed = when (cur) {
                                is PlaySession.NotEstablished -> cur.elapsedMs
                                is PlaySession.Established -> cur.elapsedMs
                                else -> 0L
                            }
                            val candidateTw = maxOf(
                                if (willReset) 0L else (baseItem?.state?.timeWatchedMs ?: 0L),
                                baseTw + elapsed,
                            )
                            val willComplete = clampedDur > 0L && !alreadyFlagged &&
                                candidateTw.toDouble() > clampedDur.toDouble() * LibraryProgressCalculator.WATCHED_THRESHOLD_COEF
                            if (!willComplete) return@runActor false
                            val cachedIds = getOrderedVideoIdsFromCacheInActor(item.type, item.id)
                            cachedIds.isEmpty() || !cachedIds.contains(targetVideoId)
                        }
                        if (needMetaFetch) {
                            metaFetchAttempted = true
                            fetchedMetaForCompletion = try {
                                meta.getMeta(item.type, item.id)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                metaFetchFailed = true
                                null
                            }
                        }
                    }
                },
            ) { session, existingEntity, baseItem, now ->
                val targetVideoId = videoId ?: baseItem?.state?.videoId ?: item.id
                val posKey = "${item.id}|$targetVideoId"
                if (playSessions[posKey] is PlaySession.Closed) {
                    return@executeOnlineStremioLibraryWrite OnlineLibraryTransformResult.NoOp
                }
                val orderedVideoIds = if (item.type == "series") {
                    getOrderedVideoIdsFromCacheInActor(item.type, item.id).ifEmpty {
                        fetchedMetaForCompletion?.let { sortVideosToOrderedIds(it.videos) }.orEmpty()
                    }
                } else {
                    emptyList()
                }
                val clampedPos = positionMs.coerceAtLeast(0L)
                val stateKey = if (playSessions.containsKey(posKey)) posKey else (finishPosKey ?: posKey)
                val established = establishSessionFromRemoteInActor(
                    ownerSessionKey = session.key!!,
                    posKey = posKey,
                    stateKey = stateKey,
                    itemId = item.id,
                    videoId = targetVideoId,
                    baseItem = baseItem,
                    currentPos = clampedPos,
                    current = playSessions[stateKey],
                )
                val targetTimeWatched = established.timeWatchedBaselineMs + established.elapsedMs
                val targetOverallTimeWatched = established.overallTimeWatchedBaselineMs + established.elapsedMs

                val prevState = baseItem?.state ?: LibraryItemState(videoId = targetVideoId)
                val switchedVideo = prevState.videoId != null && prevState.videoId != targetVideoId
                val resetPlay = switchedVideo || established.resetPendingCommit
                val alreadyFlagged = established.completedInThisSession || (!resetPlay && prevState.flaggedWatched != 0)

                val endedState = LibraryProgressCalculator.applyPlaybackEnded(
                    prevState = prevState,
                    positionMs = clampedPos,
                    durationMs = durationMs,
                    nowEpochMs = now,
                    explicitlyMarkedWatchedInPlay = established.explicitlyMarkedWatched,
                    videoId = targetVideoId,
                    orderedVideoIds = orderedVideoIds,
                    isNewPlaySession = established.resetPendingCommit,
                    sessionTimeWatchedTargetMs = targetTimeWatched,
                    sessionOverallTimeWatchedTargetMs = targetOverallTimeWatched,
                    alreadyCompletedInSession = established.completedInThisSession,
                    hasPendingSeek = established.hasUncommittedSeek,
                )
                val newlyCompleted = !alreadyFlagged && endedState.flaggedWatched == 1
                val successResult = if (item.type == "series" && newlyCompleted) {
                    computeSeriesBitfieldResult(
                        prevBitfield = baseItem?.state?.watchedBitfield,
                        targetVideoId = targetVideoId,
                        orderedVideoIds = orderedVideoIds,
                        metaFetchAttempted = metaFetchAttempted,
                        metaFetchFailed = metaFetchFailed,
                        fetchedMeta = fetchedMetaForCompletion,
                    )
                } else {
                    LibraryWriteResult.Saved
                }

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

                OnlineLibraryTransformResult.Write(
                    OnlineLibraryTransformOutcome(
                        updatedItem = updated,
                        mirror = MirrorMetadata(
                            isMirror = existingEntity?.velvetAddedMirror ?: false,
                            traktAccountScope = existingEntity?.mirrorTraktAccountScope,
                            matchedIdsJson = existingEntity?.mirrorMatchedIdsJson,
                        ),
                        onCommitInActor = {
                            playSessions[posKey] = PlaySession.Closed(ownerSessionKey = session.key!!)
                            if (stateKey != posKey) playSessions.remove(stateKey)
                            if (lastActiveVideoIdByItem[item.id] == targetVideoId) {
                                lastActiveVideoIdByItem.remove(item.id)
                            }
                            lastProgressAttemptFailed.remove(item.id)
                        },
                        successResult = successResult,
                    ),
                )
            }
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
                        // Marking a series unwatched without a videoId clears the whole watched bitfield.
                        watchedBitfield = if (videoId == null) null else prevState.watchedBitfield,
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

                OnlineLibraryTransformResult.Write(
                    OnlineLibraryTransformOutcome(
                        updatedItem = updated,
                        mirror = MirrorMetadata(
                            isMirror = existingEntity?.velvetAddedMirror ?: false,
                            traktAccountScope = existingEntity?.mirrorTraktAccountScope,
                            matchedIdsJson = existingEntity?.mirrorMatchedIdsJson,
                        ),
                        onCommitInActor = {
                            if (videoId == null) {
                                val prefix = "${item.id}|"
                                val matchingKeys = playSessions.keys.filter { it.startsWith(prefix) }
                                for (key in matchingKeys) {
                                    reestablishOpenSessionAfterExplicitMarkInActor(key, updated, watched)
                                }
                            } else {
                                reestablishOpenSessionAfterExplicitMarkInActor(posKey, updated, watched)
                            }
                        },
                    ),
                )
            }
        }

        override suspend fun markEpisodeWatched(
            item: MetaPreview,
            videoId: String,
            orderedVideoIds: List<String>,
            watched: Boolean,
        ): LibraryWriteResult {
            val startSession = runActor { readStremioSessionInActor() }
            if (startSession.isUnreadable) {
                return LibraryWriteResult.NotSaved("credentials_unreadable")
            }
            val startKey = startSession.key!!

            // Resolve complete episode order from metadata (cache-first via MetaRepository).
            // Distinguishes network/addon failure (fetchedMeta == null) from HTTP 200 with videos=[].
            var metaFetchFailed = false
            val fetchedMeta = try {
                meta.getMeta(item.type, item.id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                metaFetchFailed = true
                null
            }
            val metaOrder = fetchedMeta?.let { sortVideosToOrderedIds(it.videos) }.orEmpty()

            val sessionStillValid = runActor {
                val live = readStremioSessionInActor()
                !live.isUnreadable && live.key == startKey
            }
            if (!sessionStillValid) return LibraryWriteResult.SessionChanged

            // S-B & Should Fix #7: When caller omits orderedVideoIds, distinguish network/unreachable
            // (Offline) from HTTP 200 with videos=[] or missing videoId (NotSaved).
            if (orderedVideoIds.isEmpty()) {
                if (metaFetchFailed || fetchedMeta == null) {
                    return LibraryWriteResult.Offline
                }
                if (metaOrder.isEmpty() || !metaOrder.contains(videoId)) {
                    return LibraryWriteResult.NotSaved("episode_order_unavailable")
                }
            } else if (!orderedVideoIds.contains(videoId)) {
                return LibraryWriteResult.NotSaved("episode_order_unavailable")
            }

            val effectiveOrder = if (orderedVideoIds.isNotEmpty()) orderedVideoIds else metaOrder

            return executeOnlineStremioLibraryWrite(
                itemId = item.id,
                expectedSessionKey = startKey,
            ) { _, existingEntity, baseItem, now ->
                val posKey = "${item.id}|$videoId"
                val currentItem = baseItem ?: StremioLibraryItem(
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

                // Round 8 Fix #3 & Note: Before modifying ANY existing watched bitfield:
                // - If metadata could not be reached (meta offline), return Offline (not NotSaved).
                // - If metadata returned 200 with videos=[], return NotSaved("episode_order_unavailable").
                // - If caller supplied a partial/mismatched order vs metadata, return NotSaved("incompatible_episode_order").
                // - If the existing bitfield's anchor/length cannot be mapped onto the current metadata order
                //   with certainty (e.g. missing anchor or shrunk pre-anchor prefix offset > 0), return
                //   NotSaved("episode_order_changed").
                val hasExistingBitfield = !currentItem.state.watchedBitfield.isNullOrBlank()
                if (hasExistingBitfield) {
                    if (metaOrder.isEmpty()) {
                        return@executeOnlineStremioLibraryWrite OnlineLibraryTransformResult.Abort(
                            if (metaFetchFailed || fetchedMeta == null) {
                                LibraryWriteResult.Offline
                            } else {
                                LibraryWriteResult.NotSaved("episode_order_unavailable")
                            },
                        )
                    }
                    if (effectiveOrder != metaOrder) {
                        return@executeOnlineStremioLibraryWrite OnlineLibraryTransformResult.Abort(
                            LibraryWriteResult.NotSaved("incompatible_episode_order"),
                        )
                    }
                } else if (metaOrder.isNotEmpty() && effectiveOrder != metaOrder) {
                    return@executeOnlineStremioLibraryWrite OnlineLibraryTransformResult.Abort(
                        LibraryWriteResult.NotSaved("incompatible_episode_order"),
                    )
                }

                val compatible = StremioWatchedBitfield.tryConstructAndResize(
                    serialized = currentItem.state.watchedBitfield,
                    videoIds = effectiveOrder,
                )
                if (compatible == null) {
                    return@executeOnlineStremioLibraryWrite OnlineLibraryTransformResult.Abort(
                        LibraryWriteResult.NotSaved(
                            if (hasExistingBitfield && effectiveOrder == metaOrder) {
                                "episode_order_changed"
                            } else {
                                "incompatible_episode_order"
                            },
                        ),
                    )
                }

                val nextState = LibraryProgressCalculator.applyMarkEpisodeWatched(
                    prevState = currentItem.state,
                    videoId = videoId,
                    orderedVideoIds = effectiveOrder,
                    watched = watched,
                    nowEpochMs = now,
                )
                val updated = currentItem.copy(
                    name = item.name.ifBlank { currentItem.name },
                    poster = item.poster ?: currentItem.poster,
                    mtimeEpochMs = maxOf(now, currentItem.mtimeEpochMs + 1L),
                    state = nextState,
                )

                OnlineLibraryTransformResult.Write(
                    OnlineLibraryTransformOutcome(
                        updatedItem = updated,
                        mirror = MirrorMetadata(
                            isMirror = existingEntity?.velvetAddedMirror ?: false,
                            traktAccountScope = existingEntity?.mirrorTraktAccountScope,
                            matchedIdsJson = existingEntity?.mirrorMatchedIdsJson,
                        ),
                        onCommitInActor = {
                            // Re-establish ONLY an open session on this exact episode; marks of
                            // other episodes leave the currently playing video's session untouched.
                            reestablishOpenSessionAfterExplicitMarkInActor(posKey, updated, watched)
                        },
                    ),
                )
            }
        }

        override suspend fun removeFromLibrary(itemId: String): LibraryWriteResult =
            executeOnlineStremioLibraryWrite(itemId = itemId) { _, existingEntity, baseItem, now ->
                val clearItemState: () -> Unit = {
                    val prefix = "$itemId|"
                    playSessions.keys.removeAll { it.startsWith(prefix) }
                    lastActiveVideoIdByItem.remove(itemId)
                    lastProgressAttemptFailed.remove(itemId)
                }
                if (baseItem == null) {
                    // Should Fix #5: Confirmed remote row is absent -> delete any stale local row!
                    return@executeOnlineStremioLibraryWrite if (existingEntity != null) {
                        OnlineLibraryTransformResult.LocalOnlyCommit {
                            database.libraryItemDao().deleteById(itemId)
                            clearItemState()
                        }
                    } else {
                        OnlineLibraryTransformResult.NoOp
                    }
                }
                val tombstone = baseItem.copy(
                    removed = true,
                    temp = false,
                    mtimeEpochMs = maxOf(now, baseItem.mtimeEpochMs + 1L),
                )
                OnlineLibraryTransformResult.Write(
                    OnlineLibraryTransformOutcome(
                        updatedItem = tombstone,
                        mirror = MirrorMetadata(isMirror = false, traktAccountScope = null, matchedIdsJson = null),
                        onCommitInActor = { clearItemState() },
                    ),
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
                    val trakt = readTraktSessionInActor()
                    val stremio = readStremioSessionInActor()
                    if (trakt.isUnreadable || stremio.isUnreadable) {
                        return@runActor emptyList()
                    }
                    if (trakt is TraktSessionState.Connected) {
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
            observeWatchlist().map { list -> list.any { it.matchesContentId(id) } }

        override fun observePersonalLists(): Flow<List<PersonalList>> =
            combine(accountRevision, database.personalListDao().observeLists()) { _, _ ->
                runActor {
                    if (readTraktSessionInActor().isUnreadable) return@runActor emptyList()
                    database.personalListDao().getLists().map {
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
            }
                .onStart { runActor { } }
                .flowOn(Dispatchers.IO)

        override fun observeHomePersonalLists(): Flow<List<PersonalList>> =
            combine(accountRevision, database.personalListDao().observeHomeLists()) { _, _ ->
                runActor {
                    if (readTraktSessionInActor().isUnreadable) return@runActor emptyList()
                    database.personalListDao().getLists()
                        .filter { it.enabledOnHome }
                        .map {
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
            }
                .onStart { runActor { } }
                .flowOn(Dispatchers.IO)

        override fun observePersonalListItems(listId: String): Flow<List<PersonalListItem>> =
            combine(accountRevision, database.personalListDao().observeItems(listId)) { _, entities ->
                runActor {
                    if (readTraktSessionInActor().isUnreadable) return@runActor emptyList()
                    entities.mapNotNull { entity ->
                        runCatching { json.decodeFromString(PersonalListItem.serializer(), entity.itemJson) }.getOrNull()
                    }
                }
            }
                .onStart { runActor { } }
                .flowOn(Dispatchers.IO)

        override suspend fun toggleWatchlist(
            item: MetaPreview,
            add: Boolean,
            explicitIds: TraktMediaIds?,
        ): WatchlistToggleResult {
            data class TogglePlan(
                val credentialsUnreadable: Boolean = false,
                val unmappedForTrakt: Boolean = false,
                val stremioSession: StremioSessionState,
                val traktSession: TraktSessionState,
                val traktMutation: TraktWatchlistMutation?,
            )

            // 1. Validate sessions and Trakt mapping inside the actor WITHOUT mutating Room yet
            //    so an offline/failed Stremio write leaves Room 100% unchanged!
            val plan = runActor {
                val now = clockMs()
                val stremioSession = readStremioSessionInActor()
                val traktSession = readTraktSessionInActor()
                if (stremioSession.isUnreadable || traktSession.isUnreadable) {
                    return@runActor TogglePlan(
                        credentialsUnreadable = true,
                        stremioSession = stremioSession,
                        traktSession = traktSession,
                        traktMutation = null,
                    )
                }
                val existingLibrary = database.libraryItemDao().getById(item.id)?.toDomain()
                val togglePlan = WatchlistSyncEngine.buildTogglePlan(
                    item = item,
                    addToWatchlist = add,
                    traktConnected = traktSession is TraktSessionState.Connected,
                    existingLibraryItem = existingLibrary,
                    nowEpochMs = now,
                    explicitIds = explicitIds,
                )
                if (togglePlan.unmappedForTrakt) {
                    return@runActor TogglePlan(
                        unmappedForTrakt = true,
                        stremioSession = stremioSession,
                        traktSession = traktSession,
                        traktMutation = null,
                    )
                }
                TogglePlan(
                    stremioSession = stremioSession,
                    traktSession = traktSession,
                    traktMutation = togglePlan.traktMutation,
                )
            }

            if (plan.credentialsUnreadable) {
                return WatchlistToggleResult.NotSaved("credentials_unreadable")
            }
            if (plan.unmappedForTrakt) {
                return WatchlistToggleResult.UnmappedForTrakt(item.id)
            }

            // 2. Online-only Stremio library bookmark/mirror write FIRST (single fresh GET + PUT).
            //    When Trakt is connected, local watchlist_items + offline_mutations + epoch commit
            //    atomically inside the same Room transaction as library_items ONLY after Stremio saves.
            val traktMutation = plan.traktMutation
            val startTrakt = plan.traktSession as? TraktSessionState.Connected
            var enqueuedRowId: Long? = null
            var traktEnqueueFailure: WatchlistToggleResult? = null

            val stremioResult = executeOnlineStremioLibraryWrite(
                itemId = item.id,
                expectedSessionKey = plan.stremioSession.key,
            ) { _, existingEntity, baseItem, now ->
                val subPlan = WatchlistSyncEngine.buildTogglePlan(
                    item = item,
                    addToWatchlist = add,
                    traktConnected = startTrakt != null,
                    existingLibraryItem = baseItem,
                    nowEpochMs = now,
                    explicitIds = explicitIds,
                )
                val mirror = when {
                    subPlan.markAsVelvetAddedMirror && startTrakt != null -> MirrorMetadata(
                        isMirror = true,
                        traktAccountScope = startTrakt.accountScope,
                        matchedIdsJson = traktMutation?.ids?.let {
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
                OnlineLibraryTransformResult.Write(
                    OnlineLibraryTransformOutcome(
                        updatedItem = subPlan.stremioLibraryMutation,
                        mirror = mirror,
                        onCommitInActor = if (startTrakt != null && traktMutation != null) {
                            {
                                val liveTrakt = readTraktSessionInActor()
                                if (liveTrakt.isUnreadable) {
                                    traktEnqueueFailure = WatchlistToggleResult.NotSaved("credentials_unreadable")
                                    database.libraryItemDao().setVelvetAddedMirror(item.id, false, null, null)
                                } else if (liveTrakt !is TraktSessionState.Connected || liveTrakt.key != startTrakt.key) {
                                    traktEnqueueFailure = WatchlistToggleResult.SessionChanged
                                    database.libraryItemDao().setVelvetAddedMirror(item.id, false, null, null)
                                } else {
                                    val traktNow = clockMs()
                                    val traktScope = liveTrakt.accountScope
                                    watchlistMutationEpoch++
                                    recentWatchlistMutations[item.id] = watchlistMutationEpoch
                                    if (add) {
                                        deleteMatchingWatchlistItemsInActor(
                                            itemId = item.id,
                                            ids = traktMutation.ids,
                                            type = item.type,
                                        )
                                        database.watchlistDao().upsert(
                                            WatchlistItem(
                                                id = item.id,
                                                type = item.type,
                                                title = item.name,
                                                poster = item.poster,
                                                ids = traktMutation.ids,
                                                listedAtEpochMs = traktNow,
                                                source = WatchlistSource.TRAKT,
                                            ).toEntity(),
                                        )
                                    } else {
                                        deleteMatchingWatchlistItemsInActor(
                                            itemId = item.id,
                                            ids = traktMutation.ids,
                                            type = item.type,
                                        )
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
                                    val insertedRowId = database.offlineMutationDao().insert(
                                        OfflineMutationEntity(
                                            accountScope = traktScope,
                                            mutationType = if (add) {
                                                OfflineMutationTypes.TRAKT_WATCHLIST_ADD
                                            } else {
                                                OfflineMutationTypes.TRAKT_WATCHLIST_REMOVE
                                            },
                                            dedupeKey = item.id,
                                            payloadJson = json.encodeToString(TraktWatchlistMutation.serializer(), traktMutation),
                                            createdAtMs = traktNow,
                                        ),
                                    )
                                    enqueuedRowId = insertedRowId
                                    activeToggleOutcomeSlots[insertedRowId] = null
                                }
                            }
                        } else {
                            null
                        },
                    ),
                )
            }

            // If Stremio did NOT save, return the Stremio failure immediately (zero local watchlist
            // or Trakt queue rows left behind!).
            if (stremioResult !is LibraryWriteResult.Saved &&
                stremioResult !is LibraryWriteResult.SavedWithoutEpisodeBitfield &&
                stremioResult !is LibraryWriteResult.Throttled
            ) {
                return mapToggleWatchlistResult(item.id, stremioResult, traktSendResult = null)
            }

            // 3. Stremio succeeded. If Trakt is disconnected or had no mutation, we are done.
            if (startTrakt == null || traktMutation == null) {
                return mapToggleWatchlistResult(item.id, stremioResult, traktSendResult = null)
            }
            traktEnqueueFailure?.let { return it }

            // 4. Send ordered durable Trakt mutation and map through the single result table.
            //    Remove the active outcome slot in finally so it is retained until consumed or cancelled
            //    without any bounded LRU eviction.
            val rowId = enqueuedRowId
            val traktSendResult = try {
                onBeforeDirectTraktWatchlistSend?.invoke()
                sendTraktWatchlistMutationForItem(
                    expectedTraktKey = startTrakt.key,
                    itemId = item.id,
                    expectedRowId = rowId,
                    reportActiveToggleOutcome = true,
                )
            } finally {
                if (rowId != null) {
                    runActorNonCancellable { activeToggleOutcomeSlots.remove(rowId) }
                }
            }
            return mapToggleWatchlistResult(item.id, stremioResult, traktSendResult)
        }

        override suspend fun setPersonalListEnabledOnHome(listId: String, enabled: Boolean) {
            runActor {
                if (readTraktSessionInActor().isUnreadable) return@runActor
                database.personalListDao().setEnabledOnHome(listId, enabled)
            }
        }

        override suspend fun syncWatchlistAndLists(forceRefresh: Boolean): WatchlistSyncOutcome {
            flushTraktWatchlistMutationsForCurrentAccount()

            data class SyncStartSnapshot(
                val traktSession: TraktSessionState,
                val stremioSession: StremioSessionState,
                val startWatchlistEpoch: Long,
                val savedFingerprint: String?,
                val ownedMirrorMtimes: Map<String, Long>,
            )

            val startSnap = runActor {
                val trakt = readTraktSessionInActor()
                val stremio = readStremioSessionInActor()
                val mirrors = if (trakt is TraktSessionState.Connected) {
                    database.libraryItemDao()
                        .getVelvetAddedMirrorsForAccount(trakt.accountScope)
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

            val startTrakt = startSnap.traktSession as? TraktSessionState.Connected
                ?: return WatchlistSyncOutcome(itemCount = 0, personalListsCount = 0)

            val validTrakt = requireValidTraktSession(expectedKey = startTrakt.key)
                ?: return WatchlistSyncOutcome(itemCount = 0, personalListsCount = 0)

            val creds = validTrakt.credentials
            val accessToken = validTrakt.token.accessToken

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
                val stremioSession: StremioSessionState,
                val mirrorRemovalCandidates: List<Pair<String, Long>>,
            )

            val committed = runActor {
                val currentTrakt = readTraktSessionInActor()
                if (currentTrakt !is TraktSessionState.Connected || currentTrakt.key != startTrakt.key) {
                    return@runActor SyncCommitOutcome(0, 0, startSnap.stremioSession, emptyList())
                }
                val activeTraktScope = currentTrakt.accountScope
                val currentStremio = readStremioSessionInActor()
                val now = clockMs()

                val pendingWatchlistRows = database.offlineMutationDao()
                    .getPendingForAccount(activeTraktScope)
                    .filter { it.mutationType in OfflineMutationTypes.TRAKT_WATCHLIST_TYPES }
                val currentPendingTraktAdds = pendingWatchlistRows
                    .filter { it.mutationType == OfflineMutationTypes.TRAKT_WATCHLIST_ADD }
                    .map { it.dedupeKey }
                    .toSet()
                val pendingRemoveRows = pendingWatchlistRows
                    .filter { it.mutationType == OfflineMutationTypes.TRAKT_WATCHLIST_REMOVE }
                val pendingRemoveIds = pendingRemoveRows.map { it.dedupeKey }.toSet()
                val pendingRemoveMutations = pendingRemoveRows.mapNotNull { row ->
                    runCatching { json.decodeFromString(TraktWatchlistMutation.serializer(), row.payloadJson) }.getOrNull()
                }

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

                fun isShadowedByPendingRemove(remoteItem: WatchlistItem): Boolean {
                    if (remoteItem.id in pendingRemoveIds) return true
                    val remoteType = normalizeWatchlistType(remoteItem.type)
                    return pendingRemoveMutations.any { rem ->
                        val sameType = remoteType == null || normalizeWatchlistType(rem.type) == remoteType
                        sameType && (
                            remoteItem.matchesContentId(rem.itemId) ||
                                (rem.ids.hasAnyTraktMappableId() && remoteItem.ids.matches(rem.ids))
                            )
                    }
                }

                val mergedWatchlist = LinkedHashMap<String, WatchlistItem>()
                for (item in reconciliation.authoritativeWatchlist) {
                    if (isShadowedByPendingRemove(item)) {
                        continue
                    }
                    val toggledConcurrently = concurrentlyToggledIds.any { item.matchesContentId(it) }
                    val presentLocally = currentLocalWatchlistMap.values.any { local ->
                        local.matchesContentId(item.id) ||
                            (item.ids.hasAnyTraktMappableId() && local.ids.matches(item.ids))
                    }
                    if (toggledConcurrently && !presentLocally) {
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

                    if (fingerprint != null && concurrentlyToggledIds.isEmpty() && pendingWatchlistRows.isEmpty()) {
                        database.syncMetadataDao().upsert(
                            SyncMetadataEntity(KEY_TRAKT_ACTIVITIES, fingerprint, now),
                        )
                    }
                }

                val mirrorRemovals = if (!currentStremio.isUnreadable && currentStremio.key == startSnap.stremioSession.key) {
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
                        existingEntity.mirrorTraktAccountScope != startTrakt.accountScope ||
                        existingEntity.mtimeEpochMs != expectedMtime ||
                        baseItem == null ||
                        baseItem.removed ||
                        baseItem.hasWatchProgressOrHistory
                    ) {
                        return@executeOnlineStremioLibraryWrite OnlineLibraryTransformResult.NoOp
                    }
                    didRemove = true
                    OnlineLibraryTransformResult.Write(
                        OnlineLibraryTransformOutcome(
                            updatedItem = baseItem.copy(
                                removed = true,
                                temp = false,
                                mtimeEpochMs = maxOf(now, baseItem.mtimeEpochMs + 1L),
                            ),
                            mirror = MirrorMetadata(isMirror = false, traktAccountScope = null, matchedIdsJson = null),
                        ),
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
                if (trakt !is TraktSessionState.Connected) return@runActor null
                val pending = database.offlineMutationDao()
                    .getPendingForAccount(trakt.accountScope)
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
            val (startSession, addons) = runActor {
                val s = readStremioSessionInActor()
                if (s.isUnreadable) s to emptyList() else s to getInstalledAddonsInActor()
            }
            if (startSession.isUnreadable) return AddonFanOutResult(emptyList())
            val result = addonClient.searchCatalogsParallel(addons, query, typeFilter)
            val stillValid = runActor {
                val live = readStremioSessionInActor()
                !live.isUnreadable && live.key == startSession.key
            }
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
            val (startSession, addons) = runActor {
                val s = readStremioSessionInActor()
                if (s.isUnreadable) s to emptyList() else s to getInstalledAddonsInActor()
            }
            if (startSession.isUnreadable) return AddonFanOutResult(emptyList())
            val result = addonClient.fetchSubtitlesParallel(addons, type, id, extra)
            val stillValid = runActor {
                val live = readStremioSessionInActor()
                !live.isUnreadable && live.key == startSession.key
            }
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
            var pinnedTraktKey: TraktSessionKey? = null
            var claimed: ScrobbleClaim.Claimed? = null
            try {
                while (claimed == null) {
                    val claim = runActorNonCancellable {
                        val current = readTraktSessionInActor()
                        if (current is TraktSessionState.Unreadable) {
                            // Never delete durable rows on transient Keystore unavailability!
                            return@runActorNonCancellable if (existingDurableRowId != null) {
                                ScrobbleClaim.KeepPending(request.idempotencyKey)
                            } else {
                                ScrobbleClaim.SkipNow("credentials_unreadable")
                            }
                        }
                        if (current !is TraktSessionState.Connected) {
                            if (existingDurableRowId != null && expectedAccountScope != null) {
                                database.offlineMutationDao().deleteById(existingDurableRowId)
                            }
                            return@runActorNonCancellable ScrobbleClaim.SkipNow("trakt_disconnected")
                        }
                        // Fix #5: Pin the originating Trakt session on the first actor turn before waiting!
                        if (pinnedTraktKey == null) {
                            pinnedTraktKey = current.key
                        } else if (current.key != pinnedTraktKey) {
                            return@runActorNonCancellable ScrobbleClaim.SkipNow("account_scope_mismatch")
                        }
                        val activeScope = current.accountScope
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
                        is ScrobbleClaim.KeepPending -> return ScrobbleExecutionResult.QueuedOffline(claim.playId)
                        is ScrobbleClaim.WaitOn -> claim.deferred.await()
                        is ScrobbleClaim.Claimed -> claimed = claim
                    }
                }

                currentCoroutineContext().ensureActive()
                val plan = claimed!!
                val activeScope = plan.session.accountScope
                val scopedCompletionKey = "$activeScope:${plan.playId}"

                try {
                    val validSession = requireValidTraktSession(expectedKey = plan.session.key)
                        ?: return if (request.completesHistoryEntry) {
                            ScrobbleExecutionResult.QueuedOffline(plan.playId)
                        } else {
                            ScrobbleExecutionResult.Skipped("trakt_session_changed")
                        }
                    val creds = validSession.credentials
                    val accessToken = validSession.token.accessToken

                    // 1. Prior-attempt reconciliation before posting again:
                    //    - If the prior attempt ended in an unresolved HTTP 409 conflict (Fix #4), apply ONLY
                    //      the strict unique-exact-match rule (stay pending on ties, off-timestamp, or missing
                    //      conflict timestamp). Re-POST ONLY if the single exact match is already owned by another
                    //      play AND the conflict window has expired.
                    //    - If the prior attempt had an uncertain transport outcome (timeout/5xx/IO error), use
                    //      multi-window reconciliation with next-unconsumed candidate fallback.
                    if (request.completesHistoryEntry && plan.priorAttemptExists && plan.attempt != null) {
                        if (plan.attempt.unresolvedConflict) {
                            if (plan.attempt.conflictParked) {
                                return ScrobbleExecutionResult.Skipped("scrobble_conflict_parked")
                            }
                            val conflictWatchedAt = plan.attempt.conflictWatchedAtEpochMs
                            val expiresAt = plan.attempt.conflictExpiresAtEpochMs
                                ?: (plan.attempt.originalAttemptEpochMs + DEFAULT_CONFLICT_PARK_DURATION_MS)
                            val expired = clockMs() >= expiresAt
                            if (conflictWatchedAt == null) {
                                if (expired) {
                                    parkUnresolvedConflictInActor(plan.session.key, plan.durableRowId, plan.attempt)
                                    return ScrobbleExecutionResult.Skipped("scrobble_conflict_parked")
                                }
                                return ScrobbleExecutionResult.QueuedOffline(plan.playId)
                            }
                            val exactMatches = findExactConflictMatches(
                                creds = creds,
                                accessToken = accessToken,
                                request = request,
                                conflictWatchedAt = conflictWatchedAt,
                            )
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
                                // Unique exact match is ALREADY owned by another play: stay pending until
                                // conflict window expires, then allow a fresh POST for this distinct play.
                                if (!expired) {
                                    return ScrobbleExecutionResult.QueuedOffline(plan.playId)
                                }
                            } else {
                                // 0 matches (off-timestamp) or >1 matches (ambiguous tie): stay pending
                                // until conflictExpiresAt, then park so flushes stop looping forever!
                                if (expired) {
                                    parkUnresolvedConflictInActor(plan.session.key, plan.durableRowId, plan.attempt)
                                    return ScrobbleExecutionResult.Skipped("scrobble_conflict_parked")
                                }
                                return ScrobbleExecutionResult.QueuedOffline(plan.playId)
                            }
                        } else {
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
                    }

                    // 2. Persist this attempt's send timestamp BEFORE POSTing.
                    val sendTimeMs = clockMs()
                    var currentAttempt = plan.attempt
                    if (request.completesHistoryEntry && plan.durableRowId != null && currentAttempt != null) {
                        val updatedTimestamps = (currentAttempt.allAttemptTimestamps() + sendTimeMs).distinct().sorted()
                        val updatedAttempt = currentAttempt.copy(
                            attemptTimestampsEpochMs = updatedTimestamps,
                            unresolvedConflict = false,
                            conflictWatchedAtEpochMs = null,
                            conflictExpiresAtEpochMs = null,
                            conflictParked = false,
                        )
                        currentAttempt = updatedAttempt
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

                    // 4. Strict HTTP 409 Conflict resolution (Blocker #2):
                    //    Persist `unresolvedConflict = true` + conflict timestamps BEFORE the first
                    //    history lookup so even if history lookup fails (503/timeout), replay STILL
                    //    enforces the unique-exact-match rule and never claims an ambiguous tie!
                    if (result.alreadyRecorded && result.historyId == null) {
                        val conflictWatchedAt = result.conflictWatchedAtEpochMs
                        // Fix #4: Default parking deadline 24h after first conflict when Trakt omits expires_at!
                        val effectiveExpiresAt = result.conflictExpiresAtEpochMs
                            ?: (clockMs() + DEFAULT_CONFLICT_PARK_DURATION_MS)
                        val persistedConflict = (currentAttempt ?: DurableScrobbleAttempt(
                            playId = plan.playId,
                            request = request,
                            originalAttemptEpochMs = request.occurredAtEpochMs,
                            attemptTimestampsEpochMs = listOf(sendTimeMs),
                        )).copy(
                            unresolvedConflict = true,
                            conflictWatchedAtEpochMs = conflictWatchedAt,
                            conflictExpiresAtEpochMs = effectiveExpiresAt,
                            conflictParked = false,
                        )
                        runActorNonCancellable {
                            if (readTraktSessionInActor().key == plan.session.key && plan.durableRowId != null) {
                                val existing = database.offlineMutationDao().findById(plan.durableRowId)
                                if (existing != null) {
                                    database.offlineMutationDao().updatePayloadAndAttempt(
                                        id = plan.durableRowId,
                                        payloadJson = json.encodeToString(DurableScrobbleAttempt.serializer(), persistedConflict),
                                        attemptCount = existing.attemptCount,
                                    )
                                    database.offlineMutationDao().recordFailure(
                                        plan.durableRowId,
                                        "scrobble_conflict_unresolved_or_owned",
                                    )
                                }
                            }
                        }

                        if (conflictWatchedAt != null) {
                            val exactMatches = findExactConflictMatches(
                                creds = creds,
                                accessToken = accessToken,
                                request = request,
                                conflictWatchedAt = conflictWatchedAt,
                            )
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

        private suspend fun parkUnresolvedConflictInActor(
            expectedKey: TraktSessionKey,
            durableRowId: Long?,
            attempt: DurableScrobbleAttempt,
        ) {
            if (durableRowId == null) return
            val parked = attempt.copy(unresolvedConflict = true, conflictParked = true)
            runActorNonCancellable {
                if (readTraktSessionInActor().key == expectedKey) {
                    val existing = database.offlineMutationDao().findById(durableRowId)
                    if (existing != null) {
                        database.offlineMutationDao().updatePayloadAndAttempt(
                            id = durableRowId,
                            payloadJson = json.encodeToString(DurableScrobbleAttempt.serializer(), parked),
                            attemptCount = existing.attemptCount,
                        )
                        database.offlineMutationDao().recordFailure(durableRowId, "scrobble_conflict_parked")
                    }
                }
            }
        }

        private suspend fun findExactConflictMatches(
            creds: TraktClientCredentials,
            accessToken: String,
            request: TraktScrobbleRequest,
            conflictWatchedAt: Long,
        ): List<TraktHistoryEntry> {
            val entries = traktClient.getHistory(
                credentials = creds,
                accessToken = accessToken,
                mediaType = request.mediaType,
                itemIds = request.ids,
                startAtEpochMs = conflictWatchedAt - CONFLICT_HISTORY_QUERY_PAD_MS,
                endAtEpochMs = conflictWatchedAt + CONFLICT_HISTORY_QUERY_PAD_MS,
                limit = 100,
            )
            return entries
                .distinctBy { it.historyId }
                .filter { entry ->
                    matchesHistoryEntry(request, entry) &&
                        entry.watchedAtEpochMs == conflictWatchedAt
                }
        }

        private suspend fun findMatchingHistoryCandidates(
            creds: TraktClientCredentials,
            accessToken: String,
            request: TraktScrobbleRequest,
            timestamps: List<Long>,
        ): List<TraktHistoryEntry> {
            val earliestAttemptMs = timestamps.minOrNull() ?: return emptyList()
            val mergedWindows = mergeAttemptWindows(
                timestamps = timestamps,
                beforePadMs = SCROBBLE_CLOCK_SKEW_MS,
                afterPadMs = SCROBBLE_HISTORY_RECONCILE_WINDOW_MS,
            )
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
                        entry.watchedAtEpochMs >= earliestAttemptMs - SCROBBLE_CLOCK_SKEW_MS &&
                        timestamps.any { ts ->
                            entry.watchedAtEpochMs in (ts - SCROBBLE_CLOCK_SKEW_MS)..(ts + SCROBBLE_HISTORY_RECONCILE_WINDOW_MS)
                        }
                }
                .sortedBy { entry ->
                    timestamps.minOf { ts -> abs(entry.watchedAtEpochMs - ts) }
                }
        }

        private fun mergeAttemptWindows(
            timestamps: List<Long>,
            beforePadMs: Long,
            afterPadMs: Long,
        ): List<Pair<Long, Long>> {
            if (timestamps.isEmpty()) return emptyList()
            val sorted = timestamps.sorted()
            val result = mutableListOf<Pair<Long, Long>>()
            var curStart = sorted.first() - beforePadMs
            var curEnd = sorted.first() + afterPadMs
            for (i in 1 until sorted.size) {
                val s = sorted[i] - beforePadMs
                val e = sorted[i] + afterPadMs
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
                    val trakt = readTraktSessionInActor()
                    val remoteServer = credentialsStore.getRemoteServerConfig()
                    if (stremio.isUnreadable || trakt.isUnreadable) {
                        // Withhold account-owned metadata & counts until ownership validation succeeds!
                        return@runActor AccountState(
                            stremioSignedIn = false,
                            stremioUser = null,
                            installedAddonsCount = 0,
                            traktConnected = false,
                            traktCredentialsConfigured = false,
                            stremioTraktLinked = false,
                            remoteServerConfigured = remoteServer != null,
                            pendingOfflineMutationsCount = 0,
                            lastSyncEpochMs = null,
                        )
                    }
                    val stremioUser = (stremio as? StremioSessionState.SignedIn)?.user
                    val traktCredsConfigured = when (trakt) {
                        is TraktSessionState.Connected -> true
                        is TraktSessionState.Disconnected -> trakt.credentials != null
                        TraktSessionState.Unreadable -> false
                    }
                    val lastSyncMs = database.syncMetadataDao().get(KEY_LAST_SYNC_MS)?.value?.toLongOrNull()
                    val addonsCount = database.installedAddonDao().getAll().size
                    val pendingCount = database.offlineMutationDao().getPendingCount()
                    AccountState(
                        stremioSignedIn = stremio is StremioSessionState.SignedIn,
                        stremioUser = stremioUser,
                        installedAddonsCount = addonsCount,
                        traktConnected = trakt is TraktSessionState.Connected,
                        traktCredentialsConfigured = traktCredsConfigured,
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
            combine(accountRevision, database.installedAddonDao().observeAll()) { _, _ ->
                runActor {
                    if (readStremioSessionInActor().isUnreadable) return@runActor emptyList()
                    getInstalledAddonsInActor()
                }
            }
                .onStart { runActor { } }
                .flowOn(Dispatchers.IO)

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
            if (startSession.isUnreadable) return emptyList()
            if (startSession !is StremioSessionState.SignedIn) {
                return runActor {
                    if (readStremioSessionInActor().isUnreadable) emptyList() else getInstalledAddonsInActor()
                }
            }
            val addons = accountClient.getAddonCollection(startSession.authKey)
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
            // Replay durable Trakt STOP scrobbles & Trakt watchlist mutations scoped to active Trakt account.
            // If credentials are Unreadable, preserve ALL queued rows untouched!
            data class TraktFlushSnapshot(
                val traktSession: TraktSessionState,
                val ownedTrakt: List<OfflineMutationEntity>,
                val initialDropped: Int,
                val initialSkippedUnreadable: Int,
            )

            val snap = runActor {
                val trakt = readTraktSessionInActor()
                val allPending = database.offlineMutationDao().getAllPending()
                if (trakt is TraktSessionState.Unreadable) {
                    return@runActor TraktFlushSnapshot(
                        traktSession = trakt,
                        ownedTrakt = emptyList(),
                        initialDropped = 0,
                        initialSkippedUnreadable = allPending.size,
                    )
                }
                val ownedTrakt = mutableListOf<OfflineMutationEntity>()
                var dropped = 0

                for (entity in allPending) {
                    if (entity.mutationType !in OfflineMutationTypes.TRAKT_TYPES) {
                        database.offlineMutationDao().deleteById(entity.id)
                        dropped++
                        continue
                    }
                    if (trakt !is TraktSessionState.Connected || entity.accountScope != trakt.accountScope) {
                        database.offlineMutationDao().deleteById(entity.id)
                        dropped++
                        continue
                    }
                    ownedTrakt.add(entity)
                }
                TraktFlushSnapshot(trakt, ownedTrakt, dropped, 0)
            }

            if (snap.traktSession is TraktSessionState.Unreadable) {
                return OfflineQueueFlushResult(
                    succeeded = 0,
                    failed = 0,
                    droppedAsStale = 0,
                    skippedByGuard = snap.initialSkippedUnreadable,
                )
            }

            var succeeded = 0
            var failed = 0
            var droppedAsStale = snap.initialDropped
            var skipped = 0
            var alreadyHandled = 0

            val connectedKey = (snap.traktSession as? TraktSessionState.Connected)?.key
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
                        if (attempt.conflictParked) {
                            // Should Fix #8: Parked unresolved 409 stays visible in offline_mutations
                            // without issuing repeated history GETs on every flush.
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
                        if (connectedKey == null) {
                            droppedAsStale++
                            continue
                        }
                        when (
                            sendTraktWatchlistMutationForItem(
                                expectedTraktKey = connectedKey,
                                itemId = entity.dedupeKey,
                                expectedRowId = entity.id,
                                reportActiveToggleOutcome = false,
                            )
                        ) {
                            TraktMutationSendResult.SUCCEEDED -> succeeded++
                            TraktMutationSendResult.QUEUED_OFFLINE -> failed++
                            TraktMutationSendResult.UNMATCHED -> skipped++
                            TraktMutationSendResult.SESSION_CHANGED -> droppedAsStale++
                            TraktMutationSendResult.ALREADY_HANDLED -> alreadyHandled++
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
                alreadyHandled = alreadyHandled,
            )
        }
    }

    companion object {
        const val DEFAULT_CATALOG_CACHE_TTL_MS = 15L * 60L * 1000L
        const val DEFAULT_META_CACHE_TTL_MS = 6L * 60L * 60L * 1000L
        const val DEFAULT_PROGRESS_SYNC_INTERVAL_MS = 30L * 1000L
        private const val SCROBBLE_HISTORY_RECONCILE_WINDOW_MS = 10L * 60L * 1000L
        private const val SCROBBLE_CLOCK_SKEW_MS = 60L * 1000L
        private const val CONFLICT_HISTORY_QUERY_PAD_MS = 60L * 1000L
        private const val DEFAULT_CONFLICT_PARK_DURATION_MS = 24L * 60L * 60L * 1000L
        private const val KEY_LAST_SYNC_MS = "stremio_last_sync_ms"
        private const val KEY_STREMIO_DATA_OWNER = "stremio_data_owner"
        private const val KEY_TRAKT_DATA_OWNER = "trakt_data_owner"
        private const val KEY_TRAKT_ACTIVITIES = "trakt_last_activities_fp"

        /**
         * Single authoritative result mapping table for [WatchlistRepository.toggleWatchlist]:
         * if Stremio did not succeed ([LibraryWriteResult.Saved]/[LibraryWriteResult.Throttled]),
         * return the Stremio failure regardless of Trakt; otherwise map the Trakt send result.
         */
        internal fun mapToggleWatchlistResult(
            itemId: String,
            stremioResult: LibraryWriteResult,
            traktSendResult: TraktMutationSendResult?,
        ): WatchlistToggleResult {
            when (stremioResult) {
                LibraryWriteResult.Saved,
                is LibraryWriteResult.SavedWithoutEpisodeBitfield,
                LibraryWriteResult.Throttled,
                -> Unit
                LibraryWriteResult.Offline -> return WatchlistToggleResult.Offline
                LibraryWriteResult.SessionChanged -> return WatchlistToggleResult.SessionChanged
                is LibraryWriteResult.NotSaved -> return WatchlistToggleResult.NotSaved(stremioResult.reason)
            }
            return when (traktSendResult) {
                null,
                TraktMutationSendResult.SUCCEEDED,
                TraktMutationSendResult.ALREADY_HANDLED,
                -> WatchlistToggleResult.Synced
                TraktMutationSendResult.QUEUED_OFFLINE -> WatchlistToggleResult.QueuedOffline
                TraktMutationSendResult.UNMATCHED -> WatchlistToggleResult.UnmatchedOnTrakt(itemId)
                TraktMutationSendResult.SESSION_CHANGED -> WatchlistToggleResult.SessionChanged
            }
        }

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
            onBeforeDirectTraktWatchlistSend: (suspend () -> Unit)? = null,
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
            onBeforeDirectTraktWatchlistSend = onBeforeDirectTraktWatchlistSend,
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
