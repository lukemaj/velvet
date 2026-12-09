package com.velvet.core.data

import android.content.Context
import androidx.room.withTransaction
import com.velvet.core.model.AccountState
import com.velvet.core.model.AddonDescriptor
import com.velvet.core.model.AddonStream
import com.velvet.core.model.CatalogPage
import com.velvet.core.model.CatalogRef
import com.velvet.core.model.ExternalSubtitle
import com.velvet.core.model.MdbListRatings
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
import com.velvet.core.model.TraktRating
import com.velvet.core.model.TraktScrobblePolicy
import com.velvet.core.model.TraktScrobbleRequest
import com.velvet.core.model.TraktScrobbleResult
import com.velvet.core.model.TraktToken
import com.velvet.core.model.TraktWatchlistMutation
import com.velvet.core.model.VideoEpisode
import com.velvet.core.model.WatchlistItem
import com.velvet.core.model.WatchlistKey
import com.velvet.core.model.WatchlistSource
import com.velvet.core.model.WatchlistSyncEngine
import com.velvet.core.storage.data.CatalogCacheEntity
import com.velvet.core.storage.data.CompletedScrobbleEntity
import com.velvet.core.storage.data.ConsumedTraktHistoryEntity
import com.velvet.core.storage.data.InstalledAddonEntity
import com.velvet.core.storage.data.KitsuMalCacheStore
import com.velvet.core.storage.data.LibraryItemEntity
import com.velvet.core.storage.data.MetaCacheEntity
import com.velvet.core.storage.data.OfflineMutationEntity
import com.velvet.core.storage.data.OfflineMutationTypes
import com.velvet.core.storage.data.PersonalListEntity
import com.velvet.core.storage.data.PersonalListItemEntity
import com.velvet.core.storage.data.SecretReadResult
import com.velvet.core.storage.data.SecureCredentialsStore
import com.velvet.core.storage.data.SubtitleOffsetStore
import com.velvet.core.storage.data.SyncMetadataEntity
import com.velvet.core.storage.data.TitleTrackMemoryStore
import com.velvet.core.storage.data.VelvetDataDatabase
import com.velvet.core.storage.data.WatchlistItemEntity
import com.velvet.core.stremio.AddonFanOutResult
import com.velvet.core.stremio.MdbListClient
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
    private val mdbListClient: MdbListClient = MdbListClient(),
    private val remoteServerClient: RemoteStreamingServerClient = RemoteStreamingServerClient(),
    private val defaultTraktClientId: String = "",
    private val mdbListApiKey: String = "",
    private val clockMs: () -> Long = System::currentTimeMillis,
    internal val catalogCacheTtlMs: Long = DEFAULT_CATALOG_CACHE_TTL_MS,
    internal val metaCacheTtlMs: Long = DEFAULT_META_CACHE_TTL_MS,
    internal val ratingsCacheTtlMs: Long = DEFAULT_RATINGS_CACHE_TTL_MS,
    internal val progressSyncIntervalMs: Long = DEFAULT_PROGRESS_SYNC_INTERVAL_MS,
    private val onBeforeDirectTraktWatchlistSend: (suspend () -> Unit)? = null,
    /** Test hook: runs between deferred-toggle claim and execution to test interleaved sign-in. */
    private val onBeforeDeferredToggleExecution: (suspend () -> Unit)? = null,
    /** Test hook: runs after a write decided it needs episode metadata, before the addon is chosen. */
    private val onEpisodeOrderFetchDecidedForTesting: (suspend () -> Unit)? = null,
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
     * Explicit per-play state machine, one per [PlaySessionHandle]:
     * - [NotEstablished]: play opened locally before its first successful fresh GET.
     * - [Established]: baselines captured from the first successful fresh GET (or re-established
     *   from a committed explicit watched/unwatched mark); tracks per-play elapsed time and
     *   [Established.completedInThisSession] without comparing remote counters.
     * - [Closed]: play finalized by a committed [LibraryRepository.finishPlaybackSession]; later
     *   finishes are no-ops and progress is refused.
     */
    private sealed interface PlaySession {
        data class NotEstablished(
            val isNewPlay: Boolean,
            var elapsedMs: Long = 0L,
            var lastPositionMs: Long? = null,
            var hasUncommittedSeek: Boolean = false,
        ) : PlaySession

        data class Established(
            val timeWatchedBaselineMs: Long,
            val overallTimeWatchedBaselineMs: Long,
            var elapsedMs: Long,
            var lastPositionMs: Long?,
            var completedInThisSession: Boolean,
            var explicitlyMarkedWatched: Boolean,
            var resetPendingCommit: Boolean,
            var hasUncommittedSeek: Boolean = false,
        ) : PlaySession

        data object Closed : PlaySession
    }

    /**
     * Actor-owned slot behind one [PlaySessionHandle]. Slots live only for the account session
     * generation that opened them: sign-out or account switch drops every slot.
     */
    private class PlaySessionSlot(
        val itemId: String,
        val videoId: String,
        /** This play already got its one fresh episode-order metadata answer. */
        var episodeOrderFetched: Boolean = false,
        /** Device time of this play's last failed episode-order metadata attempt. */
        var lastEpisodeOrderFailureMs: Long? = null,
        var state: PlaySession,
        var lastPushAttemptMs: Long? = null,
        var lastAttemptFailed: Boolean = false,
    )

    // Actor-owned state (accessed EXCLUSIVELY inside `runActor` / `runActorNonCancellable`):
    private var stremioStartupValidated: Boolean = false
    private var traktStartupValidated: Boolean = false
    private var stremioSessionGen: Long = 0L
    private var traktSessionGen: Long = 0L
    private var watchlistMutationEpoch: Long = 0L
    /** Latest Velvet watchlist intent per key (toggle commit or Trakt acknowledgement). */
    private val recentWatchlistIntents = mutableMapOf<WatchlistKey, WatchlistIntent>()
    private val playSessions = mutableMapOf<Long, PlaySessionSlot>()

    /**
     * D-6: user id of the signed-in Stremio session from the last readable credential read (null
     * while signed out). A failed credential read keeps it; it is never reset to null by one.
     */
    private var stremioOwnerInMemory: String? = null
    private var stremioOwnerKnown: Boolean = false
    private var nextPlaySessionId: Long = 0L
    private data class ActiveToggleOutcomeSlot(
        var callers: Int = 0,
        var outcome: TraktMutationSendResult? = null,
    )

    private val activeToggleOutcomeSlots = mutableMapOf<Long, ActiveToggleOutcomeSlot>()
    private val inFlightLibraryWrites = mutableMapOf<String, CompletableDeferred<Unit>>()
    private val inFlightScrobbles = mutableMapOf<String, CompletableDeferred<Unit>>()
    private val inFlightTraktWatchlistOps = mutableMapOf<String, CompletableDeferred<Unit>>()
    private var inFlightTraktRefresh: Pair<TraktSessionKey, CompletableDeferred<TraktRefreshOutcome>>? = null

    private val accountRevision = MutableStateFlow(0L)

    /** Per-title manual audio/subtitle memory backed by the shared [VelvetDataDatabase]. */
    val titleTrackMemoryStore: TitleTrackMemoryStore by lazy {
        TitleTrackMemoryStore(database.titleTrackMemoryDao(), clockMs)
    }

    /** Per-stream, per-track subtitle timing offsets backed by the shared [VelvetDataDatabase]. */
    val subtitleOffsetStore: SubtitleOffsetStore by lazy {
        SubtitleOffsetStore(database.subtitleOffsetDao(), clockMs)
    }

    /** Cached Kitsu-to-MyAnimeList id mappings backed by the shared [VelvetDataDatabase]. */
    val kitsuMalCacheStore: KitsuMalCacheStore by lazy {
        KitsuMalCacheStore(database.kitsuMalCacheDao())
    }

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
        /** Device clock when the first POST was handed to the network. */
        val firstSendDeviceMs: Long? = null,
        /** Trakt `Date` header of the first POST's response (any status); null without a response. */
        val firstResponseServerDateMs: Long? = null,
        /** The first POST's outcome was recorded, so later attempts never move the bound. */
        val firstResponseRecorded: Boolean = false,
        /** D-6: Stremio user the play happened under; a flush under another account drops it. */
        val stremioUserId: String? = null,
        /** False when created before Stremio credentials were readable in this process (resolved on flush). */
        val stremioOwnerKnown: Boolean = true,
    ) {
        /**
         * History entries older than this cannot belong to this play: the first response's Trakt
         * `Date`, else the device send time, floored to the second (Trakt reports `watched_at` in
         * whole seconds). Null if nothing was ever sent.
         */
        fun historyLowerBoundMs(): Long? =
            (firstResponseServerDateMs ?: firstSendDeviceMs)?.let { Math.floorDiv(it, 1000L) * 1000L }

        /** Trakt server clock minus device clock from the first response (0 without a `Date`). */
        fun serverClockOffsetMs(): Long {
            val date = firstResponseServerDateMs ?: return 0L
            val send = firstSendDeviceMs ?: return 0L
            return Math.floorDiv(date, 1000L) * 1000L - send
        }

        fun allAttemptTimestamps(): List<Long> =
            (attemptTimestampsEpochMs + listOf(originalAttemptEpochMs, request.occurredAtEpochMs))
                .distinct()
                .sorted()
    }

    /**
     * Whole watchlist toggle operation deferred while Stremio credentials are unreadable at process
     * start and Trakt is connected (Issue #16). Holds the public toggle intent without touching
     * Room library/watchlist rows or the network until Stremio credentials recover for the same
     * account, then replays Stremio-first.
     */
    @Serializable
    private data class DeferredWatchlistToggle(
        val item: MetaPreview,
        val add: Boolean,
        val explicitIds: TraktMediaIds? = null,
        val stremioUserId: String? = null,
        val stremioOwnerKnown: Boolean = false,
        val createdAtEpochMs: Long,
    )

    private sealed interface DeferredWatchlistClaim {
        data object QueuedOffline : DeferredWatchlistClaim
        data object SessionMismatch : DeferredWatchlistClaim
        data object AlreadyHandled : DeferredWatchlistClaim
        data object DroppedOtherAccount : DeferredWatchlistClaim
        data class Promoted(val dedupeKey: String, val rowId: Long) : DeferredWatchlistClaim
        data class Ready(
            val deferred: DeferredWatchlistToggle,
            val stremioKey: StremioSessionKey,
        ) : DeferredWatchlistClaim
    }

    private data class WatchlistToggleExecutionOutcome(
        val toggleResult: WatchlistToggleResult,
        val deferredSendResult: TraktMutationSendResult? = null,
    )

    private sealed interface TogglePlanStep<out T> {
        data class WaitOn(val deferred: CompletableDeferred<Unit>) : TogglePlanStep<Nothing>
        data class Ready<T>(val plan: T) : TogglePlanStep<T>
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
        data object DroppedOtherAccount : TraktWatchlistClaim
        data class WaitOn(val deferred: CompletableDeferred<Unit>) : TraktWatchlistClaim
        data class Claimed(
            val gateKey: String,
            val gate: CompletableDeferred<Unit>,
            val session: TraktSessionState.Connected,
            val row: OfflineMutationEntity,
            val mutation: TraktWatchlistMutation,
        ) : TraktWatchlistClaim
    }

    internal sealed interface TraktMutationSendResult {
        data object SUCCEEDED : TraktMutationSendResult
        data object QUEUED_OFFLINE : TraktMutationSendResult
        data object UNMATCHED : TraktMutationSendResult
        data object SESSION_CHANGED : TraktMutationSendResult
        data object ALREADY_HANDLED : TraktMutationSendResult

        /** D-6: created under another Stremio account; dropped without sending. */
        data object DROPPED_OTHER_ACCOUNT : TraktMutationSendResult

        /** Trakt refused the intent for good (HTTP 420 account limit or another non-retryable 4xx). */
        data class Rejected(val reason: String) : TraktMutationSendResult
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
            val stremioUserId: String?,
        ) : ScrobbleClaim
    }

    private sealed interface HistoryReconcileClaim {
        data class Claimed(val entry: TraktHistoryEntry) : HistoryReconcileClaim
        data object AlreadyOwned : HistoryReconcileClaim
        data class Abort(val result: ScrobbleExecutionResult) : HistoryReconcileClaim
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

    private enum class EpisodeOrderNeed { NONE, FETCH, REFRESH }

    private data class WatchlistIntent(
        val epoch: Long,
        val add: Boolean,
        /** Trakt ids the intent was sent with; lets sync name the Trakt row with this key. */
        val ids: TraktMediaIds,
    )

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
     * Validates Stremio and Trakt credential pairs and Room ownership metadata on startup before
     * exposing data or replaying Trakt queues. Each credential store validates independently so
     * a Stremio-only Keystore fault preserves Stremio data and leaves Stremio owner unknown while
     * readable Trakt credentials can still enqueue owner-unknown intents (Issue #16).
     */
    private suspend fun ensureStartupValidatedInActor() {
        if (!stremioStartupValidated) {
            val stremioKeyRes = credentialsStore.readStremioAuthKeyResult()
            val stremioUserRes = credentialsStore.readStremioUserResult()
            if (stremioKeyRes !is SecretReadResult.Unreadable && stremioUserRes !is SecretReadResult.Unreadable) {
                val stremioKey = (stremioKeyRes as? SecretReadResult.Present)?.value
                val stremioUser = (stremioUserRes as? SecretReadResult.Present)?.value
                val roomStremioOwner = database.syncMetadataDao().get(KEY_STREMIO_DATA_OWNER)?.value
                if ((stremioKey == null) != (stremioUser == null)) {
                    // A torn pair reads as signed out either way, so a clear that does not persist is harmless.
                    stampUnknownOwnerIntentsInActor(roomStremioOwner ?: "")
                    stremioSessionGen++
                    credentialsStore.clearStremioSession()
                    clearStremioLocalDataInActor()
                } else if (stremioUser != null) {
                    if (roomStremioOwner != null && roomStremioOwner != stremioUser.id) {
                        stampUnknownOwnerIntentsInActor(roomStremioOwner)
                        stremioSessionGen++
                        clearStremioLocalDataInActor()
                    }
                    database.syncMetadataDao().upsert(
                        SyncMetadataEntity(KEY_STREMIO_DATA_OWNER, stremioUser.id, clockMs()),
                    )
                } else if (roomStremioOwner != null) {
                    stampUnknownOwnerIntentsInActor(roomStremioOwner)
                    stremioSessionGen++
                    clearStremioLocalDataInActor()
                }
                stremioStartupValidated = true
            }
        }

        if (!traktStartupValidated) {
            val traktCredsRes = credentialsStore.readTraktCredentialsResult()
            val traktTokenRes = credentialsStore.readTraktTokenResult()
            val traktAccountRes = credentialsStore.readTraktAccountIdResult()
            if (traktCredsRes !is SecretReadResult.Unreadable &&
                traktTokenRes !is SecretReadResult.Unreadable &&
                traktAccountRes !is SecretReadResult.Unreadable
            ) {
                val traktToken = (traktTokenRes as? SecretReadResult.Present)?.value
                val traktAccountId = (traktAccountRes as? SecretReadResult.Present)?.value
                val roomTraktOwner = database.syncMetadataDao().get(KEY_TRAKT_DATA_OWNER)?.value
                if ((traktToken == null) != (traktAccountId == null)) {
                    // A torn pair reads as disconnected either way, so a clear that does not persist is harmless.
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
                traktStartupValidated = true
            }
        }
    }

    /**
     * Stamps any queued owner-unknown Trakt intents with [previousOwner] before a confirmed
     * Stremio account switch/sign-out clears [KEY_STREMIO_DATA_OWNER], so a new account drops them.
     * When [invalidateDeferredWatchlist] is true (explicit sign-out), any pending deferred
     * watchlist toggle is stamped with an unmatchable owner so neither signed-out state nor a
     * later re-sign-in can apply a pre-sign-out deferred intent.
     */
    private suspend fun stampUnknownOwnerIntentsInActor(
        previousOwner: String?,
        invalidateDeferredWatchlist: Boolean = false,
    ) {
        val pending = database.offlineMutationDao().getAllPending()
        for (row in pending) {
            when (row.mutationType) {
                OfflineMutationTypes.TRAKT_SCROBBLE -> {
                    val attempt = decodeDurableScrobbleAttempt(row.payloadJson) ?: continue
                    if (!attempt.stremioOwnerKnown) {
                        val stamped = attempt.copy(stremioUserId = previousOwner, stremioOwnerKnown = true)
                        database.offlineMutationDao().updatePayloadAndAttempt(
                            id = row.id,
                            payloadJson = json.encodeToString(DurableScrobbleAttempt.serializer(), stamped),
                            attemptCount = row.attemptCount,
                        )
                    }
                }
                OfflineMutationTypes.TRAKT_WATCHLIST_ADD,
                OfflineMutationTypes.TRAKT_WATCHLIST_REMOVE,
                -> {
                    val mutation = row.decodeWatchlistMutation() ?: continue
                    if (!mutation.stremioOwnerKnown) {
                        val stamped = mutation.copy(stremioUserId = previousOwner, stremioOwnerKnown = true)
                        database.offlineMutationDao().updatePayloadAndAttempt(
                            id = row.id,
                            payloadJson = json.encodeToString(TraktWatchlistMutation.serializer(), stamped),
                            attemptCount = row.attemptCount,
                        )
                    }
                }
                OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE -> {
                    val deferred = row.decodeDeferredWatchlistToggle() ?: continue
                    if (invalidateDeferredWatchlist) {
                        val stamped = deferred.copy(stremioUserId = "", stremioOwnerKnown = true)
                        database.offlineMutationDao().updatePayloadAndAttempt(
                            id = row.id,
                            payloadJson = json.encodeToString(DeferredWatchlistToggle.serializer(), stamped),
                            attemptCount = row.attemptCount,
                        )
                    } else if (!deferred.stremioOwnerKnown) {
                        val stamped = deferred.copy(stremioUserId = previousOwner, stremioOwnerKnown = true)
                        database.offlineMutationDao().updatePayloadAndAttempt(
                            id = row.id,
                            payloadJson = json.encodeToString(DeferredWatchlistToggle.serializer(), stamped),
                            attemptCount = row.attemptCount,
                        )
                    }
                }
            }
        }
    }

    private fun readStremioSessionInActor(): StremioSessionState {
        if (!stremioStartupValidated) return StremioSessionState.Unreadable
        val authKeyRes = credentialsStore.readStremioAuthKeyResult()
        val userRes = credentialsStore.readStremioUserResult()
        if (authKeyRes is SecretReadResult.Unreadable || userRes is SecretReadResult.Unreadable) {
            return StremioSessionState.Unreadable
        }
        val authKey = (authKeyRes as? SecretReadResult.Present)?.value
        val user = (userRes as? SecretReadResult.Present)?.value
        val state = if (!authKey.isNullOrBlank() && user != null && user.id.isNotBlank()) {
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
        stremioOwnerInMemory = (state as? StremioSessionState.SignedIn)?.userId
        stremioOwnerKnown = true
        return state
    }

    private fun readTraktSessionInActor(): TraktSessionState {
        if (!traktStartupValidated) return TraktSessionState.Unreadable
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
        episodeWatchedOrder(videos)

    private suspend fun getOrderedVideoIdsFromCacheInActor(type: String, id: String): List<String> {
        val cached = database.metaCacheDao().get("$type|$id") ?: return emptyList()
        val metaItem = runCatching { json.decodeFromString(MetaItem.serializer(), cached.metaJson) }.getOrNull()
            ?: return emptyList()
        return sortVideosToOrderedIds(metaItem.videos)
    }

    private suspend fun clearStremioLocalDataInActor() {
        // Handles carry the session generation that opened them, so dropping every slot is enough:
        // a handle from an earlier generation is refused before any network call.
        playSessions.clear()
        traktRatingsMemoryCache.clear()
        mdbListRatingsMemoryCache.clear()
        database.withTransaction {
            database.installedAddonDao().deleteAll()
            database.catalogCacheDao().deleteAll()
            database.metaCacheDao().deleteAll()
            database.libraryItemDao().deleteAll()
            database.titleTrackMemoryDao().deleteAll()
            database.subtitleOffsetDao().deleteAll()
            database.syncMetadataDao().deleteByKey(KEY_LAST_SYNC_MS)
            database.syncMetadataDao().deleteByKey(KEY_STREMIO_DATA_OWNER)
        }
    }

    private suspend fun clearTraktLocalDataInActor() {
        watchlistMutationEpoch++
        recentWatchlistIntents.clear()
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

    /** Room rows are keyed by [WatchlistKey.storageKey] so a movie and a show never share a row. */
    private fun WatchlistItem.toEntity(): WatchlistItemEntity = WatchlistItemEntity(
        id = key.storageKey,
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
     *   busy gate, rejecting any session change on retry. With [expectedSessionGeneration] (a play
     *   handle's generation) a write from an earlier account session aborts before any network call.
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
        expectedSessionGeneration: Long? = null,
        expectedType: String? = null,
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
                    if (expectedSessionGeneration != null && stremioSessionGen != expectedSessionGeneration) {
                        // A play handle from an earlier account session: refuse before any network call.
                        return@runActorNonCancellable LibraryWriteGateClaim.Abort(LibraryWriteResult.SessionChanged)
                    }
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

            val baseItemForPrepare = if (active.session is StremioSessionState.SignedIn) {
                fetchedRemote
            } else {
                active.existingEntity?.toDomain()
            }
            // D-3: Stremio keys library rows by id alone. A row with this id but another type is
            // another title: refuse the write and touch nothing.
            if (isTypeConflict(expectedType, baseItemForPrepare)) return LibraryWriteResult.NotSaved(TYPE_CONFLICT)
            if (beforeTransformOutsideActor != null) {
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
                if (isTypeConflict(expectedType, baseItem)) {
                    return@runActor OnlineLibraryTransformResult.Abort(LibraryWriteResult.NotSaved(TYPE_CONFLICT))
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

    private data class IntentOwnerSnapshot(val userId: String?, val known: Boolean)

    private sealed interface TraktDispatchOwnership {
        data object Ready : TraktDispatchOwnership
        data object TraktSessionChanged : TraktDispatchOwnership
        data object CredentialsUnreadable : TraktDispatchOwnership
        data object DroppedOtherAccount : TraktDispatchOwnership
    }

    /** D-6 / Issue #16: current Stremio owner and whether any readable Stremio check has occurred. */
    private fun currentIntentOwnerSnapshotInActor(): IntentOwnerSnapshot {
        readStremioSessionInActor()
        return IntentOwnerSnapshot(userId = stremioOwnerInMemory, known = stremioOwnerKnown)
    }

    /**
     * Single shared actor-confined ownership check before any Trakt mutation network step
     * (watchlist add/remove, scrobble history reconciliation, and scrobble POST). Re-checks
     * both the bound Trakt session and the live Stremio viewer so a viewer switch or sign-out
     * while token refresh or history lookup was suspended never sends the previous viewer's intent.
     */
    private fun verifyTraktMutationOwnershipInActor(
        expectedTraktKey: TraktSessionKey,
        expectedStremioUserId: String?,
    ): TraktDispatchOwnership {
        val liveTrakt = readTraktSessionInActor()
        if (liveTrakt is TraktSessionState.Unreadable) return TraktDispatchOwnership.CredentialsUnreadable
        if (liveTrakt !is TraktSessionState.Connected || liveTrakt.key != expectedTraktKey) {
            return TraktDispatchOwnership.TraktSessionChanged
        }
        val ownerSnapshot = currentIntentOwnerSnapshotInActor()
        if (!ownerSnapshot.known) return TraktDispatchOwnership.CredentialsUnreadable
        if (ownerSnapshot.userId != expectedStremioUserId) return TraktDispatchOwnership.DroppedOtherAccount
        return TraktDispatchOwnership.Ready
    }

    /**
     * The Velvet ownership/mirror flag a write keeps: the local row's, but only for the same title.
     * A row whose type changed is another title (D-3) and loses the flag.
     */
    private fun inheritedMirror(existingEntity: LibraryItemEntity?, writtenType: String): MirrorMetadata =
        if (existingEntity != null && existingEntity.velvetAddedMirror &&
            WatchlistKey.normalizeType(existingEntity.type) == WatchlistKey.normalizeType(writtenType)
        ) {
            MirrorMetadata(true, existingEntity.mirrorTraktAccountScope, existingEntity.mirrorMatchedIdsJson)
        } else {
            MirrorMetadata(isMirror = false, traktAccountScope = null, matchedIdsJson = null)
        }

    private fun isSeries(item: MetaPreview): Boolean = WatchlistKey.normalizeType(item.type) == "series"

    private fun isTypeConflict(expectedType: String?, row: StremioLibraryItem?): Boolean =
        expectedType != null && row != null &&
            WatchlistKey.normalizeType(row.type) != WatchlistKey.normalizeType(expectedType)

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

    private fun TraktWatchlistMutation.watchlistKey(): WatchlistKey = WatchlistKey.of(type, itemId)

    private fun OfflineMutationEntity.decodeWatchlistMutation(): TraktWatchlistMutation? =
        runCatching { json.decodeFromString(TraktWatchlistMutation.serializer(), payloadJson) }.getOrNull()

    private fun OfflineMutationEntity.decodeDeferredWatchlistToggle(): DeferredWatchlistToggle? =
        runCatching { json.decodeFromString(DeferredWatchlistToggle.serializer(), payloadJson) }.getOrNull()

    /** Records the newest Velvet intent for [key] so a running sync can honor it at commit. */
    private fun recordWatchlistIntentInActor(key: WatchlistKey, add: Boolean, ids: TraktMediaIds) {
        watchlistMutationEpoch++
        recentWatchlistIntents[key] = WatchlistIntent(epoch = watchlistMutationEpoch, add = add, ids = ids)
    }

    /**
     * A Trakt refusal that retrying cannot fix: HTTP 420 (account limit) and any 4xx except 401
     * (token, refreshed and retried), 408 and 429 (transient). Returns the reason, or null when the
     * intent should stay queued.
     */
    private fun terminalTraktRejectionReason(e: TraktApiException): String? {
        val status = e.httpStatus ?: return null
        return when {
            status == 420 -> "account_limit"
            status in 400..499 && status != 401 && status != 408 && status != 429 -> "http_$status"
            else -> null
        }
    }

    /**
     * Drops an intent Trakt will never apply (unmatched or terminally rejected) and rolls back its
     * local effects: the Velvet watchlist row and the Velvet-added mirror flag, so later intents
     * are not blocked behind it.
     */
    private suspend fun handleUnmatchedTraktWatchlistMutationInActor(
        expectedTraktKey: TraktSessionKey,
        mutation: TraktWatchlistMutation,
        rowId: Long,
    ) {
        if (readTraktSessionInActor().key != expectedTraktKey) return
        val key = mutation.watchlistKey()
        val liveRow = database.offlineMutationDao().findLatestForDedupeKey(
            accountScope = expectedTraktKey.accountScope!!,
            mutationTypes = OfflineMutationTypes.TRAKT_WATCHLIST_TYPES,
            dedupeKey = key.storageKey,
        )
        if (liveRow?.id != rowId) return
        database.withTransaction {
            database.offlineMutationDao().deleteById(rowId)
            database.watchlistDao().deleteById(key.storageKey)
            val existing = database.libraryItemDao().getById(mutation.itemId)
            if (existing != null &&
                existing.mirrorTraktAccountScope == expectedTraktKey.accountScope &&
                // D-3: a same-id row of another type is another title; never touch it.
                WatchlistKey.normalizeType(existing.type) == key.type
            ) {
                database.libraryItemDao().setVelvetAddedMirror(
                    id = mutation.itemId,
                    isMirror = false,
                    traktAccountScope = null,
                    matchedIdsJson = null,
                )
            }
        }
    }

    /**
     * D-5: Trakt refused a removal for good, so the title is still on the Trakt watchlist. Only
     * Velvet's local Trakt-membership row comes back (and running syncs see the title as listed);
     * a rollback never writes Stremio.
     */
    private suspend fun restoreWatchlistRowAfterRejectedRemovalInActor(mutation: TraktWatchlistMutation, rowId: Long) {
        val key = mutation.watchlistKey()
        database.withTransaction {
            database.offlineMutationDao().deleteById(rowId)
            database.watchlistDao().upsert(
                WatchlistItem(
                    id = key.contentId,
                    type = key.type,
                    title = mutation.title ?: key.contentId,
                    poster = mutation.poster,
                    ids = mutation.ids,
                    listedAtEpochMs = clockMs(),
                    source = WatchlistSource.TRAKT,
                ).toEntity(),
            )
        }
        recordWatchlistIntentInActor(key, add = true, ids = mutation.ids)
    }

    private fun retainActiveToggleOutcomeSlotInActor(rowId: Long) {
        val slot = activeToggleOutcomeSlots.getOrPut(rowId) { ActiveToggleOutcomeSlot() }
        slot.callers += 1
    }

    private fun releaseActiveToggleOutcomeSlotInActor(rowId: Long) {
        val slot = activeToggleOutcomeSlots[rowId] ?: return
        slot.callers -= 1
        if (slot.callers <= 0) {
            activeToggleOutcomeSlots.remove(rowId)
        }
    }

    private fun recordActiveToggleOutcomeInActor(rowId: Long, outcome: TraktMutationSendResult) {
        activeToggleOutcomeSlots[rowId]?.outcome = outcome
    }

    private suspend fun dropForeignTraktWatchlistMutationInActor(
        expectedTraktKey: TraktSessionKey,
        mutation: TraktWatchlistMutation,
        rowId: Long,
    ) {
        if (mutation.add) {
            handleUnmatchedTraktWatchlistMutationInActor(expectedTraktKey, mutation, rowId)
        } else {
            restoreWatchlistRowAfterRejectedRemovalInActor(mutation, rowId)
        }
        database.offlineMutationDao().deleteById(rowId)
        recordActiveToggleOutcomeInActor(rowId, TraktMutationSendResult.DROPPED_OTHER_ACCOUNT)
    }

    /** Sends the newest queued intent for one watchlist key ([dedupeKey] = [WatchlistKey.storageKey]). */
    private suspend fun sendTraktWatchlistMutationForItem(
        expectedTraktKey: TraktSessionKey,
        dedupeKey: String,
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
                    val gateKey = "$activeScope:$dedupeKey"
                    val busyGate = inFlightTraktWatchlistOps[gateKey]
                    if (busyGate != null) {
                        return@runActorNonCancellable TraktWatchlistClaim.WaitOn(busyGate)
                    }
                    val liveRow = database.offlineMutationDao().findLatestForDedupeKey(
                        accountScope = activeScope,
                        mutationTypes = OfflineMutationTypes.TRAKT_WATCHLIST_TYPES,
                        dedupeKey = dedupeKey,
                    )
                    if (liveRow == null || (expectedRowId != null && liveRow.id != expectedRowId)) {
                        val recorded = if (reportActiveToggleOutcome && expectedRowId != null) {
                            activeToggleOutcomeSlots[expectedRowId]?.outcome
                        } else {
                            null
                        }
                        return@runActorNonCancellable TraktWatchlistClaim.DoneNothingToSend(
                            recordedOutcome = recorded,
                        )
                    }
                    val mutation = liveRow.decodeWatchlistMutation()
                    if (mutation == null) {
                        database.offlineMutationDao().deleteById(liveRow.id)
                        return@runActorNonCancellable TraktWatchlistClaim.DoneNothingToSend(null)
                    }
                    val ownerSnapshot = currentIntentOwnerSnapshotInActor()
                    if (!ownerSnapshot.known) return@runActorNonCancellable TraktWatchlistClaim.CredentialsUnreadable
                    val resolvedMutation = if (!mutation.stremioOwnerKnown) {
                        val updated = mutation.copy(stremioUserId = ownerSnapshot.userId, stremioOwnerKnown = true)
                        database.offlineMutationDao().updatePayloadAndAttempt(
                            id = liveRow.id,
                            payloadJson = json.encodeToString(TraktWatchlistMutation.serializer(), updated),
                            attemptCount = liveRow.attemptCount,
                        )
                        updated
                    } else {
                        mutation
                    }
                    if (resolvedMutation.stremioUserId != ownerSnapshot.userId) {
                        // D-6: an intent made under another Stremio account is never sent; its local
                        // effect is undone like a refusal (add: unmatched path; removal: D-5).
                        dropForeignTraktWatchlistMutationInActor(current.key, resolvedMutation, liveRow.id)
                        return@runActorNonCancellable TraktWatchlistClaim.DroppedOtherAccount
                    }
                    val gate = CompletableDeferred<Unit>()
                    inFlightTraktWatchlistOps[gateKey] = gate
                    TraktWatchlistClaim.Claimed(
                        gateKey = gateKey,
                        gate = gate,
                        session = current,
                        row = liveRow,
                        mutation = resolvedMutation,
                    )
                }
                when (claim) {
                    is TraktWatchlistClaim.DoneNothingToSend ->
                        return claim.recordedOutcome ?: TraktMutationSendResult.ALREADY_HANDLED
                    TraktWatchlistClaim.SessionMismatch -> return TraktMutationSendResult.SESSION_CHANGED
                    TraktWatchlistClaim.CredentialsUnreadable -> return TraktMutationSendResult.QUEUED_OFFLINE
                    TraktWatchlistClaim.DroppedOtherAccount -> return TraktMutationSendResult.DROPPED_OTHER_ACCOUNT
                    is TraktWatchlistClaim.WaitOn -> claim.deferred.await()
                    is TraktWatchlistClaim.Claimed -> claimed = claim
                }
            }

            currentCoroutineContext().ensureActive()
            val active = claimed!!
            val validTrakt = requireValidTraktSession(expectedKey = active.session.key)
            val preSendAbort: TraktMutationSendResult? = runActorNonCancellable {
                when (
                    verifyTraktMutationOwnershipInActor(
                        expectedTraktKey = active.session.key,
                        expectedStremioUserId = active.mutation.stremioUserId,
                    )
                ) {
                    TraktDispatchOwnership.TraktSessionChanged -> TraktMutationSendResult.SESSION_CHANGED
                    TraktDispatchOwnership.CredentialsUnreadable -> TraktMutationSendResult.QUEUED_OFFLINE
                    TraktDispatchOwnership.DroppedOtherAccount -> {
                        val liveRow = database.offlineMutationDao().findLatestForDedupeKey(
                            accountScope = active.session.accountScope,
                            mutationTypes = OfflineMutationTypes.TRAKT_WATCHLIST_TYPES,
                            dedupeKey = dedupeKey,
                        )
                        if (liveRow?.id == active.row.id) {
                            dropForeignTraktWatchlistMutationInActor(active.session.key, active.mutation, active.row.id)
                            TraktMutationSendResult.DROPPED_OTHER_ACCOUNT
                        } else {
                            (if (reportActiveToggleOutcome) activeToggleOutcomeSlots[active.row.id]?.outcome else null)
                                ?: TraktMutationSendResult.ALREADY_HANDLED
                        }
                    }
                    TraktDispatchOwnership.Ready -> {
                        val liveRow = database.offlineMutationDao().findLatestForDedupeKey(
                            accountScope = active.session.accountScope,
                            mutationTypes = OfflineMutationTypes.TRAKT_WATCHLIST_TYPES,
                            dedupeKey = dedupeKey,
                        )
                        if (liveRow?.id != active.row.id) {
                            (if (reportActiveToggleOutcome) activeToggleOutcomeSlots[active.row.id]?.outcome else null)
                                ?: TraktMutationSendResult.ALREADY_HANDLED
                        } else if (validTrakt == null) {
                            TraktMutationSendResult.QUEUED_OFFLINE
                        } else {
                            null
                        }
                    }
                }
            }
            if (preSendAbort != null) return preSendAbort
            val readyTrakt = validTrakt!!

            return try {
                val counts = if (active.mutation.add) {
                    traktClient.addToWatchlist(readyTrakt.credentials, readyTrakt.token.accessToken, active.mutation)
                } else {
                    traktClient.removeFromWatchlist(readyTrakt.credentials, readyTrakt.token.accessToken, active.mutation)
                }
                val unmatched = isTraktMutationUnmatched(active.mutation.add, counts)
                runActorNonCancellable {
                    if (readTraktSessionInActor().key != active.session.key) {
                        return@runActorNonCancellable TraktMutationSendResult.SESSION_CHANGED
                    }
                    val liveRow = database.offlineMutationDao().findLatestForDedupeKey(
                        accountScope = active.session.accountScope,
                        mutationTypes = OfflineMutationTypes.TRAKT_WATCHLIST_TYPES,
                        dedupeKey = dedupeKey,
                    )
                    if (liveRow?.id != active.row.id) {
                        return@runActorNonCancellable (if (reportActiveToggleOutcome) activeToggleOutcomeSlots[active.row.id]?.outcome else null)
                            ?: TraktMutationSendResult.ALREADY_HANDLED
                    }
                    if (unmatched) {
                        handleUnmatchedTraktWatchlistMutationInActor(active.session.key, active.mutation, active.row.id)
                        recordActiveToggleOutcomeInActor(active.row.id, TraktMutationSendResult.UNMATCHED)
                        TraktMutationSendResult.UNMATCHED
                    } else {
                        val key = active.mutation.watchlistKey()
                        database.withTransaction {
                            database.offlineMutationDao().deleteById(active.row.id)
                            if (!active.mutation.add) {
                                database.watchlistDao().deleteById(key.storageKey)
                            }
                        }
                        // A sync that fetched Trakt before this ack must not undo it at commit.
                        recordWatchlistIntentInActor(key, active.mutation.add, active.mutation.ids)
                        recordActiveToggleOutcomeInActor(active.row.id, TraktMutationSendResult.SUCCEEDED)
                        TraktMutationSendResult.SUCCEEDED
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: TraktApiException) {
                val rejection = terminalTraktRejectionReason(e)
                val outcome = runActorNonCancellable {
                    val live = readTraktSessionInActor()
                    if (live !is TraktSessionState.Connected || live.key != active.session.key) {
                        return@runActorNonCancellable TraktMutationSendResult.SESSION_CHANGED
                    }
                    val stillLive = database.offlineMutationDao().findLatestForDedupeKey(
                        accountScope = live.accountScope,
                        mutationTypes = OfflineMutationTypes.TRAKT_WATCHLIST_TYPES,
                        dedupeKey = dedupeKey,
                    )?.id == active.row.id
                    if (rejection != null && stillLive) {
                        if (active.mutation.add) {
                            handleUnmatchedTraktWatchlistMutationInActor(active.session.key, active.mutation, active.row.id)
                        } else {
                            restoreWatchlistRowAfterRejectedRemovalInActor(active.mutation, active.row.id)
                        }
                        val rejected = TraktMutationSendResult.Rejected(rejection)
                        recordActiveToggleOutcomeInActor(active.row.id, rejected)
                        return@runActorNonCancellable rejected
                    }
                    if (database.offlineMutationDao().findById(active.row.id) != null) {
                        database.offlineMutationDao().recordFailure(active.row.id, e.errorCode)
                        TraktMutationSendResult.QUEUED_OFFLINE
                    } else {
                        (if (reportActiveToggleOutcome) activeToggleOutcomeSlots[active.row.id]?.outcome else null)
                            ?: TraktMutationSendResult.ALREADY_HANDLED
                    }
                }
                outcome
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
                        (if (reportActiveToggleOutcome) activeToggleOutcomeSlots[active.row.id]?.outcome else null)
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

    private suspend fun replayDeferredWatchlistToggle(
        expectedTraktKey: TraktSessionKey,
        entity: OfflineMutationEntity,
    ): TraktMutationSendResult {
        val claim = runActorNonCancellable {
            val trakt = readTraktSessionInActor()
            if (trakt is TraktSessionState.Unreadable) return@runActorNonCancellable DeferredWatchlistClaim.QueuedOffline
            if (trakt !is TraktSessionState.Connected || trakt.key != expectedTraktKey) {
                return@runActorNonCancellable DeferredWatchlistClaim.SessionMismatch
            }
            val liveRow = database.offlineMutationDao().findById(entity.id)
                ?: return@runActorNonCancellable DeferredWatchlistClaim.AlreadyHandled
            if (liveRow.mutationType != OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE) {
                // Another flush already promoted this row in-place to TRAKT_WATCHLIST_ADD/REMOVE:
                // never decode it as DeferredWatchlistToggle or delete the promoted retry row.
                return@runActorNonCancellable if (liveRow.mutationType in OfflineMutationTypes.TRAKT_WATCHLIST_TYPES) {
                    DeferredWatchlistClaim.Promoted(dedupeKey = liveRow.dedupeKey, rowId = liveRow.id)
                } else {
                    DeferredWatchlistClaim.AlreadyHandled
                }
            }
            val deferred = liveRow.decodeDeferredWatchlistToggle()
            if (deferred == null) {
                database.offlineMutationDao().deleteByIdAndType(
                    liveRow.id,
                    OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE,
                )
                return@runActorNonCancellable DeferredWatchlistClaim.AlreadyHandled
            }
            val stremio = readStremioSessionInActor()
            val ownerSnapshot = currentIntentOwnerSnapshotInActor()
            if (stremio.isUnreadable || !ownerSnapshot.known) {
                return@runActorNonCancellable DeferredWatchlistClaim.QueuedOffline
            }
            val resolved = if (!deferred.stremioOwnerKnown) {
                if (ownerSnapshot.userId == null) {
                    // Deferred during an unreadable Stremio session; never apply to a signed-out state.
                    database.offlineMutationDao().deleteByIdAndType(
                        liveRow.id,
                        OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE,
                    )
                    return@runActorNonCancellable DeferredWatchlistClaim.DroppedOtherAccount
                }
                val stamped = deferred.copy(stremioUserId = ownerSnapshot.userId, stremioOwnerKnown = true)
                database.offlineMutationDao().updatePayloadAndAttempt(
                    id = liveRow.id,
                    payloadJson = json.encodeToString(DeferredWatchlistToggle.serializer(), stamped),
                    attemptCount = liveRow.attemptCount,
                )
                stamped
            } else {
                deferred
            }
            if (resolved.stremioUserId != ownerSnapshot.userId) {
                database.offlineMutationDao().deleteByIdAndType(
                    liveRow.id,
                    OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE,
                )
                return@runActorNonCancellable DeferredWatchlistClaim.DroppedOtherAccount
            }
            val pinnedStremioKey = stremio.key
                ?: return@runActorNonCancellable DeferredWatchlistClaim.QueuedOffline
            DeferredWatchlistClaim.Ready(deferred = resolved, stremioKey = pinnedStremioKey)
        }

        val ready = when (claim) {
            DeferredWatchlistClaim.QueuedOffline -> return TraktMutationSendResult.QUEUED_OFFLINE
            DeferredWatchlistClaim.SessionMismatch -> return TraktMutationSendResult.SESSION_CHANGED
            DeferredWatchlistClaim.AlreadyHandled -> return TraktMutationSendResult.ALREADY_HANDLED
            DeferredWatchlistClaim.DroppedOtherAccount -> return TraktMutationSendResult.DROPPED_OTHER_ACCOUNT
            is DeferredWatchlistClaim.Promoted -> return sendTraktWatchlistMutationForItem(
                expectedTraktKey = expectedTraktKey,
                dedupeKey = claim.dedupeKey,
                expectedRowId = claim.rowId,
                reportActiveToggleOutcome = false,
            )
            is DeferredWatchlistClaim.Ready -> claim
        }

        onBeforeDeferredToggleExecution?.invoke()
        val watchlistRepo = watchlist as DefaultWatchlistRepository
        return watchlistRepo.replayDeferredToggle(
            deferred = ready.deferred,
            deferredRowId = entity.id,
            expectedTraktKey = expectedTraktKey,
            expectedStremioKey = ready.stremioKey,
        )
    }

    /**
     * Single authoritative resolver whenever a caller holding [deferredRowId] discovers the row
     * is no longer [OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE]: if another flush promoted it
     * in-place to a Trakt watchlist row, delegate to [sendTraktWatchlistMutationForItem] (which
     * sends it, awaits an in-flight send, or returns [TraktMutationSendResult.QUEUED_OFFLINE] to
     * keep later queue items blocked); only return [TraktMutationSendResult.ALREADY_HANDLED] once
     * the row is genuinely gone.
     */
    private suspend fun resolveNonDeferredRowOutcome(
        expectedTraktKey: TraktSessionKey,
        deferredRowId: Long,
    ): TraktMutationSendResult {
        val promoted = runActorNonCancellable {
            val liveRow = database.offlineMutationDao().findById(deferredRowId)
            if (liveRow != null && liveRow.mutationType in OfflineMutationTypes.TRAKT_WATCHLIST_TYPES) {
                liveRow.dedupeKey to liveRow.id
            } else {
                null
            }
        }
        return if (promoted != null) {
            sendTraktWatchlistMutationForItem(
                expectedTraktKey = expectedTraktKey,
                dedupeKey = promoted.first,
                expectedRowId = promoted.second,
                reportActiveToggleOutcome = false,
            )
        } else {
            TraktMutationSendResult.ALREADY_HANDLED
        }
    }

    /**
     * Sends queued Trakt watchlist intents of the bound account strictly in queue order and stops
     * at the first one that stays queued, so a newer intent never reaches Trakt before an older
     * one. Trakt names a title by any of its ids, so intents under two Velvet keys can target one
     * title; with the newest intent per key kept and order preserved, Trakt ends in the state of
     * the user's last intent. With [olderThanRowId] only rows queued before that row are sent.
     * Returns `true` when no older intent is left queued.
     */
    private suspend fun sendQueuedWatchlistIntentsInOrder(
        expectedTraktKey: TraktSessionKey,
        olderThanRowId: Long? = null,
    ): Boolean {
        val rows = runActor {
            val trakt = readTraktSessionInActor()
            if (trakt !is TraktSessionState.Connected || trakt.key != expectedTraktKey) return@runActor null
            database.offlineMutationDao()
                .getPendingForAccount(trakt.accountScope)
                .filter {
                    it.mutationType in OfflineMutationTypes.TRAKT_WATCHLIST_TYPES ||
                        it.mutationType == OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE
                }
                .filter { olderThanRowId == null || it.id < olderThanRowId }
        } ?: return false
        for (row in rows) {
            val result = if (row.mutationType == OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE) {
                replayDeferredWatchlistToggle(expectedTraktKey = expectedTraktKey, entity = row)
            } else {
                sendTraktWatchlistMutationForItem(
                    expectedTraktKey = expectedTraktKey,
                    dedupeKey = row.dedupeKey,
                    expectedRowId = row.id,
                )
            }
            if (result == TraktMutationSendResult.QUEUED_OFFLINE || result == TraktMutationSendResult.SESSION_CHANGED) {
                return false
            }
        }
        return true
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
        override suspend fun getMeta(type: String, id: String, forceRefresh: Boolean): MetaItem? =
            fetchMetaForSession(type = type, id = id, forceRefresh = forceRefresh, expectedKey = null)

        override suspend fun getTraktRating(type: String, id: String): TraktRating? =
            fetchTraktRatingForSession(type = type, id = id)

        override suspend fun getMdbListRatings(type: String, id: String): MdbListRatings? =
            fetchMdbListRatingsForSession(type = type, id = id)
    }

    /** Session-scoped caches for ratings fetched before a [MetaCacheEntity] row exists. */
    private val traktRatingsMemoryCache = LinkedHashMap<String, Pair<Long, TraktRating>>()
    private val mdbListRatingsMemoryCache = LinkedHashMap<String, Pair<Long, MdbListRatings>>()

    /**
     * Returns the cached Trakt rating from the title's Room [MetaCacheEntity] row (or session
     * memory cache, ~24 h TTL), or fetches it from Trakt ONLY when a Trakt client ID is configured
     * (either via user credentials or build-time config) and persists it onto the cached [MetaItem].
     * Returns null with zero network calls when Trakt is unconfigured or the ID is not an IMDb ID.
     */
    private suspend fun fetchTraktRatingForSession(type: String, id: String): TraktRating? {
        val cleanId = id.trim()
        if (!TRAKT_RATING_IMDB_ID.matches(cleanId)) return null
        val normalizedType = WatchlistKey.normalizeType(type)
        val cacheKey = "$type|$cleanId"
        val memKey = "$normalizedType|$cleanId"

        data class RatingPlan(
            val startSession: StremioSessionState,
            val cached: TraktRating?,
            val clientId: String?,
            val now: Long,
        )

        val plan = runActor {
            val now = clockMs()
            val session = readStremioSessionInActor()
            if (session.isUnreadable) {
                return@runActor RatingPlan(StremioSessionState.Unreadable, null, null, now)
            }
            val mem = traktRatingsMemoryCache[memKey]
            if (mem != null && (now - mem.first) <= ratingsCacheTtlMs) {
                return@runActor RatingPlan(session, mem.second.copy(fetchedAtMs = mem.first), null, now)
            }
            val row = database.metaCacheDao().get(cacheKey)
                ?: if (normalizedType != type) database.metaCacheDao().get("$normalizedType|$cleanId") else null
            val parsed = row?.let {
                runCatching { json.decodeFromString(MetaItem.serializer(), it.metaJson) }.getOrNull()
            }
            val traktRatingVal = parsed?.traktRating
            val traktVotesVal = parsed?.traktVotes
            val cachedAt = parsed?.traktRatingFetchedAtMs ?: row?.fetchedAtMs
            val freshCached = if (
                cachedAt != null &&
                (now - cachedAt) <= ratingsCacheTtlMs &&
                traktRatingVal != null &&
                traktVotesVal != null &&
                traktVotesVal > 0
            ) {
                TraktRating(traktRatingVal, traktVotesVal, fetchedAtMs = cachedAt)
            } else {
                null
            }
            if (freshCached != null) {
                traktRatingsMemoryCache[memKey] = cachedAt!! to freshCached
                return@runActor RatingPlan(session, freshCached, null, now)
            }
            val creds = (credentialsStore.readTraktCredentialsResult() as? SecretReadResult.Present)?.value
            val clientId = creds?.clientId?.trim()?.takeIf { it.isNotEmpty() }
                ?: defaultTraktClientId.trim().takeIf { it.isNotEmpty() }
            RatingPlan(session, null, clientId, now)
        }
        if (plan.startSession.isUnreadable) return null
        if (plan.cached != null) return plan.cached
        val clientId = plan.clientId ?: return null

        val fetched = try {
            traktClient.fetchRatings(clientId, normalizedType, cleanId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return null

        val stamped = fetched.copy(fetchedAtMs = plan.now)
        val persisted = runActor {
            val current = readStremioSessionInActor()
            if (current.isUnreadable || current.key != plan.startSession.key) {
                return@runActor false
            }
            traktRatingsMemoryCache[memKey] = plan.now to stamped
            val existing = database.metaCacheDao().get(cacheKey)
                ?: if (normalizedType != type) database.metaCacheDao().get("$normalizedType|$cleanId") else null
            val parsed = existing?.let {
                runCatching { json.decodeFromString(MetaItem.serializer(), it.metaJson) }.getOrNull()
            }
            if (existing != null && parsed != null) {
                val updated = parsed.copy(
                    traktRating = stamped.rating,
                    traktVotes = stamped.votes,
                    traktRatingFetchedAtMs = plan.now,
                )
                database.metaCacheDao().upsert(
                    existing.copy(metaJson = json.encodeToString(MetaItem.serializer(), updated)),
                )
            }
            true
        }
        return if (persisted) stamped else null
    }

    /**
     * Returns cached MDBList ratings (RT Tomatometer, RT Popcornmeter, IMDb, Metacritic) from the
     * title's Room [MetaCacheEntity] row (or session cache, ~24 h TTL), or fetches them from
     * MDBList ONLY when [mdbListApiKey] is configured. Zero HTTP calls when unconfigured.
     */
    private suspend fun fetchMdbListRatingsForSession(type: String, id: String): MdbListRatings? {
        val cleanId = id.trim()
        if (!TRAKT_RATING_IMDB_ID.matches(cleanId)) return null
        val normalizedType = WatchlistKey.normalizeType(type)
        val cacheKey = "$type|$cleanId"
        val memKey = "$normalizedType|$cleanId"

        data class MdbPlan(
            val startSession: StremioSessionState,
            val cached: MdbListRatings?,
            val apiKey: String?,
            val now: Long,
        )

        val plan = runActor {
            val now = clockMs()
            val session = readStremioSessionInActor()
            if (session.isUnreadable) {
                return@runActor MdbPlan(StremioSessionState.Unreadable, null, null, now)
            }
            val mem = mdbListRatingsMemoryCache[memKey]
            if (mem != null && (now - mem.first) <= ratingsCacheTtlMs) {
                return@runActor MdbPlan(session, mem.second.copy(fetchedAtMs = mem.first), null, now)
            }
            val row = database.metaCacheDao().get(cacheKey)
                ?: if (normalizedType != type) database.metaCacheDao().get("$normalizedType|$cleanId") else null
            val parsed = row?.let {
                runCatching { json.decodeFromString(MetaItem.serializer(), it.metaJson) }.getOrNull()
            }
            val ratingsVal = parsed?.mdbListRatings
            val cachedAt = parsed?.mdbListFetchedAtMs ?: row?.fetchedAtMs
            val freshCached = if (
                cachedAt != null &&
                (now - cachedAt) <= ratingsCacheTtlMs &&
                ratingsVal != null &&
                !ratingsVal.isEmpty
            ) {
                ratingsVal.copy(fetchedAtMs = cachedAt)
            } else {
                null
            }
            if (freshCached != null) {
                mdbListRatingsMemoryCache[memKey] = cachedAt!! to freshCached
                return@runActor MdbPlan(session, freshCached, null, now)
            }
            val key = mdbListApiKey.trim().takeIf { it.isNotEmpty() }
            MdbPlan(session, null, key, now)
        }
        if (plan.startSession.isUnreadable) return null
        if (plan.cached != null) return plan.cached
        val apiKey = plan.apiKey ?: return null

        val fetched = try {
            mdbListClient.fetchRatings(apiKey, normalizedType, cleanId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return null

        val stamped = fetched.copy(fetchedAtMs = plan.now)
        val persisted = runActor {
            val current = readStremioSessionInActor()
            if (current.isUnreadable || current.key != plan.startSession.key) {
                return@runActor false
            }
            mdbListRatingsMemoryCache[memKey] = plan.now to stamped
            val existing = database.metaCacheDao().get(cacheKey)
                ?: if (normalizedType != type) database.metaCacheDao().get("$normalizedType|$cleanId") else null
            val parsed = existing?.let {
                runCatching { json.decodeFromString(MetaItem.serializer(), it.metaJson) }.getOrNull()
            }
            if (existing != null && parsed != null) {
                val updated = parsed.copy(
                    mdbListRatings = stamped,
                    mdbListFetchedAtMs = plan.now,
                )
                database.metaCacheDao().upsert(
                    existing.copy(metaJson = json.encodeToString(MetaItem.serializer(), updated)),
                )
            }
            true
        }
        return if (persisted) stamped else null
    }

    /**
     * Cache-first metadata fetch. With [expectedKey] (a write pinned to one account session) the
     * fetch is refused before any addon request when the current session differs, so one account's
     * title never reaches another account's addons, and the result is cached only while the
     * session is still that one.
     */
    private suspend fun fetchMetaForSession(
        type: String,
        id: String,
        forceRefresh: Boolean,
        expectedKey: StremioSessionKey?,
        reportFresh: (Boolean) -> Unit = {},
    ): MetaItem? {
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
            if (session.isUnreadable || (expectedKey != null && session.key != expectedKey)) {
                return@runActor MetaPlan(StremioSessionState.Unreadable, null, null, emptyList(), now)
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
            reportFresh(true)
            return plan.freshCached
        }

        val fresh = addonClient.fetchMetaParallel(plan.addons, type, id)
        if (fresh != null) {
            val normalizedKey = "${WatchlistKey.normalizeType(type)}|${id.trim()}"
            var stored: MetaItem = fresh
            val cachedOk = runActor {
                val current = readStremioSessionInActor()
                if (current.isUnreadable || current.key != plan.startSession.key) {
                    return@runActor false
                }
                val memRating = traktRatingsMemoryCache[normalizedKey]
                    ?.takeIf { (plan.now - it.first) <= ratingsCacheTtlMs }
                val prevTraktAt = plan.fallbackCached?.traktRatingFetchedAtMs
                if (stored.traktRating == null && memRating != null) {
                    stored = stored.copy(
                        traktRating = memRating.second.rating,
                        traktVotes = memRating.second.votes,
                        traktRatingFetchedAtMs = memRating.first,
                    )
                } else if (
                    stored.traktRating == null &&
                    prevTraktAt != null &&
                    (plan.now - prevTraktAt) <= ratingsCacheTtlMs &&
                    plan.fallbackCached.traktRating != null
                ) {
                    stored = stored.copy(
                        traktRating = plan.fallbackCached.traktRating,
                        traktVotes = plan.fallbackCached.traktVotes,
                        traktRatingFetchedAtMs = prevTraktAt,
                    )
                }
                val memMdb = mdbListRatingsMemoryCache[normalizedKey]
                    ?.takeIf { (plan.now - it.first) <= ratingsCacheTtlMs }
                val prevMdbAt = plan.fallbackCached?.mdbListFetchedAtMs
                if (stored.mdbListRatings == null && memMdb != null) {
                    stored = stored.copy(
                        mdbListRatings = memMdb.second,
                        mdbListFetchedAtMs = memMdb.first,
                    )
                } else if (
                    stored.mdbListRatings == null &&
                    prevMdbAt != null &&
                    (plan.now - prevMdbAt) <= ratingsCacheTtlMs &&
                    plan.fallbackCached.mdbListRatings != null
                ) {
                    stored = stored.copy(
                        mdbListRatings = plan.fallbackCached.mdbListRatings,
                        mdbListFetchedAtMs = prevMdbAt,
                    )
                }
                database.metaCacheDao().upsert(
                    MetaCacheEntity(
                        cacheKey = cacheKey,
                        type = type,
                        id = id,
                        metaJson = json.encodeToString(MetaItem.serializer(), stored),
                        fetchedAtMs = plan.now,
                    ),
                )
                true
            }
            reportFresh(cachedOk)
            return if (cachedOk) stored else null
        }
        val stillValid = runActor {
            val current = readStremioSessionInActor()
            !current.isUnreadable && current.key == plan.startSession.key
        }
        return if (stillValid) plan.fallbackCached else null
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
                    // Velvet ownership belongs to the title it was set on: a same-id row of another
                    // type (D-3) never inherits the mirror flag.
                    val keepMirror = !remote.removed && prev != null &&
                        WatchlistKey.normalizeType(prev.type) == WatchlistKey.normalizeType(remote.type)
                    entitiesToUpsert.add(
                        remote.toEntity(
                            velvetAddedMirror = keepMirror && prev!!.velvetAddedMirror,
                            mirrorTraktAccountScope = if (keepMirror) prev!!.mirrorTraktAccountScope else null,
                            mirrorMatchedIdsJson = if (keepMirror) prev!!.mirrorMatchedIdsJson else null,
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

        override suspend fun openPlaySession(
            item: MetaPreview,
            videoId: String,
            isNewPlay: Boolean,
        ): PlaySessionHandle {
            // D-4: every play names its video (movie: its id; series: the episode).
            require(videoId.isNotBlank()) { "videoId is required" }
            when (WatchlistKey.normalizeType(item.type)) {
                "series" -> require(videoId != item.id) { "a series play must name the episode" }
                "movie" -> require(videoId == item.id) { "a movie play's videoId is the movie id" }
            }
            return runActorNonCancellable { openPlaySessionInActor(item, videoId, isNewPlay) }
        }

        private fun openPlaySessionInActor(item: MetaPreview, videoId: String, isNewPlay: Boolean): PlaySessionHandle {
            // One active play per item: a new handle supersedes every earlier handle for this item.
            playSessions.entries.removeAll { it.value.itemId == item.id }
            val id = ++nextPlaySessionId
            playSessions[id] = PlaySessionSlot(
                itemId = item.id,
                videoId = videoId,
                state = PlaySession.NotEstablished(isNewPlay = isNewPlay),
            )
            return PlaySessionHandle(
                id = id,
                accountSessionGeneration = stremioSessionGen,
                item = item,
                videoId = videoId,
                isNewPlay = isNewPlay,
            )
        }

        private fun establishSessionFromRemoteInActor(
            slot: PlaySessionSlot,
            targetVideoId: String,
            baseItem: StremioLibraryItem?,
            currentPos: Long,
        ): PlaySession.Established {
            val switchedVideo = baseItem?.state?.videoId != null && baseItem.state.videoId != targetVideoId
            val established = when (val current = slot.state) {
                is PlaySession.Established -> current
                is PlaySession.NotEstablished -> {
                    val resetForNewPlay = current.isNewPlay || switchedVideo
                    PlaySession.Established(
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
                PlaySession.Closed -> PlaySession.Established(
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
            slot.state = established
            return established
        }

        private fun reestablishOpenSessionAfterExplicitMarkInActor(
            slot: PlaySessionSlot,
            committedItem: StremioLibraryItem,
            watched: Boolean,
        ) {
            val existing = slot.state
            // A closed play stays closed; explicit marks never reopen it.
            val prevLastPos = when (existing) {
                is PlaySession.NotEstablished -> existing.lastPositionMs
                is PlaySession.Established -> existing.lastPositionMs
                PlaySession.Closed -> return
            }
            val wasUncommittedNewPlay =
                (existing is PlaySession.NotEstablished && existing.isNewPlay) ||
                    (existing is PlaySession.Established && existing.resetPendingCommit)
            val committedForThisVideo = committedItem.state.videoId == slot.videoId
            slot.state = if (watched) {
                val baseTimeWatched = if (committedForThisVideo && !wasUncommittedNewPlay) {
                    committedItem.state.timeWatchedMs
                } else {
                    0L
                }
                PlaySession.Established(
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

        private fun openSlotsForInActor(itemId: String, videoId: String?): List<PlaySessionSlot> =
            playSessions.values.filter { it.itemId == itemId && (videoId == null || it.videoId == videoId) }

        /**
         * Series only: decides outside the transform whether this write will leave the playing
         * episode flagged watched (newly completed, or already flagged by an earlier, possibly
         * unacknowledged, write) while the cached episode order cannot place its bit, so the
         * metadata must be fetched first.
         */
        private suspend fun episodeOrderNeedInActor(
            handleId: Long,
            item: MetaPreview,
            baseItem: StremioLibraryItem?,
            durationMs: Long,
        ): EpisodeOrderNeed {
            val slot = playSessions[handleId] ?: return EpisodeOrderNeed.NONE
            val cur = slot.state
            if (cur is PlaySession.Closed) return EpisodeOrderNeed.NONE
            val targetVideoId = slot.videoId
            val clampedDur = if (durationMs > 0L) durationMs else (baseItem?.state?.durationMs ?: 0L)
            val switchedVideo = baseItem?.state?.videoId != null && baseItem.state.videoId != targetVideoId
            val willReset = when (cur) {
                is PlaySession.NotEstablished -> cur.isNewPlay || switchedVideo
                is PlaySession.Established -> cur.resetPendingCommit
                PlaySession.Closed -> false
            }
            val remoteFlagged = !willReset && (baseItem?.state?.flaggedWatched ?: 0) != 0
            val alreadyFlagged = remoteFlagged || (cur is PlaySession.Established && cur.completedInThisSession)
            val baseTw = when (cur) {
                is PlaySession.Established -> cur.timeWatchedBaselineMs
                else -> if (willReset) 0L else (baseItem?.state?.timeWatchedMs ?: 0L)
            }
            val elapsed = when (cur) {
                is PlaySession.NotEstablished -> cur.elapsedMs
                is PlaySession.Established -> cur.elapsedMs
                PlaySession.Closed -> 0L
            }
            val candidateTw = maxOf(
                if (willReset) 0L else (baseItem?.state?.timeWatchedMs ?: 0L),
                baseTw + elapsed,
            )
            val willComplete = clampedDur > 0L && !alreadyFlagged &&
                LibraryProgressCalculator.crossesWatchedThresholdInThisPlay(baseTw, candidateTw, clampedDur)
            if (!willComplete && !alreadyFlagged) return EpisodeOrderNeed.NONE
            val hasCacheRow = database.metaCacheDao().get("${item.type}|${item.id}") != null
            val cachedIds = getOrderedVideoIdsFromCacheInActor(item.type, item.id)
            if (cachedIds.contains(targetVideoId)) return EpisodeOrderNeed.NONE
            // At most one successful metadata fetch per play (a play has one video); after a failed
            // attempt, at most one retry per EPISODE_ORDER_RETRY_SPACING_MS, so an unreachable addon
            // is not asked on every tick but the bit is still repaired within the play.
            if (slot.episodeOrderFetched) return EpisodeOrderNeed.NONE
            val lastFailure = slot.lastEpisodeOrderFailureMs
            if (lastFailure != null && clockMs() - lastFailure < EPISODE_ORDER_RETRY_SPACING_MS) return EpisodeOrderNeed.NONE
            // No cache row: a normal fetch. A cached order that is empty or lacks this episode is
            // known to be incomplete: bypass the cache.
            return if (!hasCacheRow) EpisodeOrderNeed.FETCH else EpisodeOrderNeed.REFRESH
        }

        /**
         * Episode order for [targetVideoId]: the freshly fetched order when it places the episode,
         * else the cached order, else whatever was fetched.
         */
        private suspend fun episodeOrderInActor(item: MetaPreview, targetVideoId: String, fetched: MetaItem?): List<String> {
            if (!isSeries(item)) return emptyList()
            val fetchedOrder = fetched?.let { sortVideosToOrderedIds(it.videos) }.orEmpty()
            if (fetchedOrder.contains(targetVideoId)) return fetchedOrder
            return getOrderedVideoIdsFromCacheInActor(item.type, item.id).ifEmpty { fetchedOrder }
        }

        /**
         * Series only: whenever a write leaves [targetVideoId] flagged watched, ensures that
         * episode's watched bit is set when the episode order allows it (including a completion
         * whose earlier write was acknowledged without the bit), and otherwise reports the missing
         * bit through [LibraryWriteResult.SavedWithoutEpisodeBitfield].
         */
        private fun ensureWatchedEpisodeBit(
            state: LibraryItemState,
            targetVideoId: String,
            orderedVideoIds: List<String>,
            metaFetchAttempted: Boolean,
            metaFetchFailed: Boolean,
            fetchedMeta: MetaItem?,
        ): Pair<LibraryItemState, LibraryWriteResult> {
            if (state.flaggedWatched != 1 || state.videoId != targetVideoId) {
                return state to LibraryWriteResult.Saved
            }
            if (orderedVideoIds.isEmpty()) {
                val reason = if (metaFetchAttempted && (metaFetchFailed || fetchedMeta == null)) {
                    "meta_unreachable"
                } else {
                    "episode_order_unavailable"
                }
                return state to LibraryWriteResult.SavedWithoutEpisodeBitfield(reason)
            }
            if (!orderedVideoIds.contains(targetVideoId)) {
                return state to LibraryWriteResult.SavedWithoutEpisodeBitfield("episode_order_unavailable")
            }
            val bitfield = StremioWatchedBitfield.tryConstructAndResize(state.watchedBitfield, orderedVideoIds)
                ?: return state to LibraryWriteResult.SavedWithoutEpisodeBitfield("episode_order_changed")
            if (bitfield.getVideo(targetVideoId)) {
                return state to LibraryWriteResult.Saved
            }
            bitfield.setVideo(targetVideoId, true)
            return state.copy(watchedBitfield = bitfield.serialize()) to LibraryWriteResult.Saved
        }

        /**
         * Fetches the episode order for a play and records the outcome on its slot: a fresh answer
         * (network or fresh cache) uses up the play's one fetch; anything else starts the retry
         * spacing. Returns the metadata (possibly a stale fallback) and whether the fetch failed.
         */
        private suspend fun fetchEpisodeOrderMeta(
            handleId: Long,
            item: MetaPreview,
            sessionKey: StremioSessionKey?,
            forceRefresh: Boolean,
        ): Pair<MetaItem?, Boolean> {
            var fresh = false
            val result = try {
                fetchMetaForSession(item.type, item.id, forceRefresh = forceRefresh, expectedKey = sessionKey) { fresh = it } to false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null to true
            }
            runActorNonCancellable {
                playSessions[handleId]?.let { slot ->
                    if (fresh) slot.episodeOrderFetched = true else slot.lastEpisodeOrderFailureMs = clockMs()
                }
            }
            return result
        }

        override suspend fun recordPlaybackProgress(
            handle: PlaySessionHandle,
            positionMs: Long,
            durationMs: Long,
            isSeek: Boolean,
        ): LibraryWriteResult {
            val item = handle.item
            var fetchedMetaForCompletion: MetaItem? = null
            var metaFetchAttempted = false
            var metaFetchFailed = false
            val result = executeOnlineStremioLibraryWrite(
                itemId = item.id,
                expectedSessionGeneration = handle.accountSessionGeneration,
                expectedType = item.type,
                beforeRemoteCheckInActor = { session, existingEntity ->
                    val slot = playSessions[handle.id]
                    if (slot == null || slot.state is PlaySession.Closed) {
                        return@executeOnlineStremioLibraryWrite LibraryWriteResult.PlaySessionClosed
                    }
                    val now = clockMs()
                    val clampedPos = positionMs.coerceAtLeast(0L)
                    val existing = existingEntity?.toDomain()
                    val targetVideoId = slot.videoId
                    val activeSession = slot.state
                    val prevPos = when (activeSession) {
                        is PlaySession.NotEstablished -> activeSession.lastPositionMs
                        is PlaySession.Established -> activeSession.lastPositionMs
                        PlaySession.Closed -> null
                    }
                    val tickDeltaMs = if (isSeek || prevPos == null) 0L else (clampedPos - prevPos).coerceAtLeast(0L)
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
                        PlaySession.Closed -> Unit
                    }

                    if (session !is StremioSessionState.SignedIn) {
                        return@executeOnlineStremioLibraryWrite null
                    }

                    val localSwitchedVideo = existing?.state?.videoId != null && existing.state.videoId != targetVideoId
                    val previewCompleted = (activeSession as? PlaySession.Established)?.completedInThisSession ?: false
                    val previewHasSeek = when (activeSession) {
                        is PlaySession.NotEstablished -> activeSession.hasUncommittedSeek
                        is PlaySession.Established -> activeSession.hasUncommittedSeek
                        PlaySession.Closed -> false
                    }
                    val previewNewPlay = when (activeSession) {
                        is PlaySession.NotEstablished -> activeSession.isNewPlay || localSwitchedVideo
                        is PlaySession.Established -> activeSession.resetPendingCommit
                        PlaySession.Closed -> false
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
                        PlaySession.Closed -> 0L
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
                        playStartTimeWatchedMs = previewBaseTw,
                    )
                    val lastAttempt = slot.lastPushAttemptMs
                    val withinThrottleWindow = lastAttempt != null && (now - lastAttempt) < progressSyncIntervalMs
                    val failingRetryThrottled = slot.lastAttemptFailed && withinThrottleWindow
                    val shouldPushNow = (preview.newlyCompleted && !failingRetryThrottled) ||
                        isSeek ||
                        !withinThrottleWindow
                    if (!shouldPushNow) {
                        // Throttled transmission only: elapsed watch time stays in the play's slot.
                        LibraryWriteResult.Throttled
                    } else {
                        // Throttle on last ATTEMPT so a 503 outage sends at most 1 GET+PUT per interval.
                        slot.lastPushAttemptMs = now
                        null
                    }
                },
                beforeTransformOutsideActor = { session, baseItem ->
                    if (isSeries(item)) {
                        val need = runActor { episodeOrderNeedInActor(handle.id, item, baseItem, durationMs) }
                        if (need != EpisodeOrderNeed.NONE) {
                            onEpisodeOrderFetchDecidedForTesting?.invoke()
                            metaFetchAttempted = true
                            val (fetched, failed) = fetchEpisodeOrderMeta(
                                handleId = handle.id,
                                item = item,
                                sessionKey = session.key,
                                forceRefresh = need == EpisodeOrderNeed.REFRESH,
                            )
                            fetchedMetaForCompletion = fetched
                            metaFetchFailed = failed
                        }
                    }
                },
            ) { _, existingEntity, baseItem, now ->
                val slot = playSessions[handle.id]
                if (slot == null || slot.state is PlaySession.Closed) {
                    return@executeOnlineStremioLibraryWrite OnlineLibraryTransformResult.Abort(
                        LibraryWriteResult.PlaySessionClosed,
                    )
                }
                val targetVideoId = slot.videoId
                val orderedVideoIds = episodeOrderInActor(item, targetVideoId, fetchedMetaForCompletion)
                val clampedPos = positionMs.coerceAtLeast(0L)
                val established = establishSessionFromRemoteInActor(slot, targetVideoId, baseItem, clampedPos)
                val targetTimeWatched = established.timeWatchedBaselineMs + established.elapsedMs
                val targetOverallTimeWatched = established.overallTimeWatchedBaselineMs + established.elapsedMs

                val progressResult = LibraryProgressCalculator.applyProgress(
                    prevState = baseItem?.state ?: LibraryItemState(),
                    previousPlaybackPositionMs = established.lastPositionMs,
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
                    playStartTimeWatchedMs = established.timeWatchedBaselineMs,
                )

                val (finalState, successResult) = if (isSeries(item)) {
                    ensureWatchedEpisodeBit(
                        state = progressResult.state,
                        targetVideoId = targetVideoId,
                        orderedVideoIds = orderedVideoIds,
                        metaFetchAttempted = metaFetchAttempted,
                        metaFetchFailed = metaFetchFailed,
                        fetchedMeta = fetchedMetaForCompletion,
                    )
                } else {
                    progressResult.state to LibraryWriteResult.Saved
                }

                val updated = if (baseItem != null) {
                    baseItem.copy(
                        name = item.name.ifBlank { baseItem.name },
                        poster = item.poster ?: baseItem.poster,
                        mtimeEpochMs = maxOf(now, baseItem.mtimeEpochMs + 1L),
                        // As in Stremio: playing a title outside the library with a resume point makes
                        // it a temp row, so it shows in Continue Watching.
                        temp = baseItem.temp || (baseItem.removed && finalState.timeOffsetMs > 0L),
                        state = finalState,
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
                        state = finalState,
                    )
                }

                OnlineLibraryTransformResult.Write(
                    OnlineLibraryTransformOutcome(
                        updatedItem = updated,
                        mirror = inheritedMirror(existingEntity, updated.type),
                        onCommitInActor = {
                            established.resetPendingCommit = false
                            established.hasUncommittedSeek = false
                            if (finalState.flaggedWatched == 1) {
                                established.completedInThisSession = true
                            }
                            established.lastPositionMs = progressResult.lastPlaybackPositionMs
                            slot.lastAttemptFailed = false
                        },
                        successResult = successResult,
                    ),
                )
            }
            if (result == LibraryWriteResult.Offline) {
                runActorNonCancellable { playSessions[handle.id]?.lastAttemptFailed = true }
            }
            return result
        }

        override suspend fun finishPlaybackSession(
            handle: PlaySessionHandle,
            positionMs: Long,
            durationMs: Long,
        ): LibraryWriteResult {
            val item = handle.item
            var fetchedMetaForCompletion: MetaItem? = null
            var metaFetchAttempted = false
            var metaFetchFailed = false
            return executeOnlineStremioLibraryWrite(
                itemId = item.id,
                expectedSessionGeneration = handle.accountSessionGeneration,
                expectedType = item.type,
                beforeRemoteCheckInActor = { session, _ ->
                    val slot = playSessions[handle.id]
                        ?: return@executeOnlineStremioLibraryWrite LibraryWriteResult.PlaySessionClosed
                    // Idempotent per play: the first committed finish closes the play.
                    val active = slot.state
                    if (active is PlaySession.Closed) {
                        return@executeOnlineStremioLibraryWrite LibraryWriteResult.Saved
                    }
                    val clampedPos = positionMs.coerceAtLeast(0L)
                    val prevPos = when (active) {
                        is PlaySession.NotEstablished -> active.lastPositionMs
                        is PlaySession.Established -> active.lastPositionMs
                        PlaySession.Closed -> null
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
                        PlaySession.Closed -> Unit
                    }
                    if (session is StremioSessionState.SignedIn) {
                        slot.lastPushAttemptMs = clockMs()
                    }
                    null
                },
                beforeTransformOutsideActor = { session, baseItem ->
                    if (isSeries(item)) {
                        val need = runActor { episodeOrderNeedInActor(handle.id, item, baseItem, durationMs) }
                        if (need != EpisodeOrderNeed.NONE) {
                            onEpisodeOrderFetchDecidedForTesting?.invoke()
                            metaFetchAttempted = true
                            val (fetched, failed) = fetchEpisodeOrderMeta(
                                handleId = handle.id,
                                item = item,
                                sessionKey = session.key,
                                forceRefresh = need == EpisodeOrderNeed.REFRESH,
                            )
                            fetchedMetaForCompletion = fetched
                            metaFetchFailed = failed
                        }
                    }
                },
            ) { _, existingEntity, baseItem, now ->
                val slot = playSessions[handle.id]
                    ?: return@executeOnlineStremioLibraryWrite OnlineLibraryTransformResult.Abort(
                        LibraryWriteResult.PlaySessionClosed,
                    )
                if (slot.state is PlaySession.Closed) {
                    return@executeOnlineStremioLibraryWrite OnlineLibraryTransformResult.NoOp
                }
                val targetVideoId = slot.videoId
                val orderedVideoIds = episodeOrderInActor(item, targetVideoId, fetchedMetaForCompletion)
                val clampedPos = positionMs.coerceAtLeast(0L)
                val established = establishSessionFromRemoteInActor(slot, targetVideoId, baseItem, clampedPos)
                val targetTimeWatched = established.timeWatchedBaselineMs + established.elapsedMs
                val targetOverallTimeWatched = established.overallTimeWatchedBaselineMs + established.elapsedMs

                val prevState = baseItem?.state ?: LibraryItemState(videoId = targetVideoId)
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
                    playStartTimeWatchedMs = established.timeWatchedBaselineMs,
                )
                val (finalState, successResult) = if (isSeries(item)) {
                    ensureWatchedEpisodeBit(
                        state = endedState,
                        targetVideoId = targetVideoId,
                        orderedVideoIds = orderedVideoIds,
                        metaFetchAttempted = metaFetchAttempted,
                        metaFetchFailed = metaFetchFailed,
                        fetchedMeta = fetchedMetaForCompletion,
                    )
                } else {
                    endedState to LibraryWriteResult.Saved
                }

                val updated = if (baseItem != null) {
                    baseItem.copy(
                        name = item.name.ifBlank { baseItem.name },
                        poster = item.poster ?: baseItem.poster,
                        mtimeEpochMs = maxOf(now, baseItem.mtimeEpochMs + 1L),
                        // As in Stremio: playing a title outside the library with a resume point makes
                        // it a temp row, so it shows in Continue Watching.
                        temp = baseItem.temp || (baseItem.removed && finalState.timeOffsetMs > 0L),
                        state = finalState,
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
                        state = finalState,
                    )
                }

                OnlineLibraryTransformResult.Write(
                    OnlineLibraryTransformOutcome(
                        updatedItem = updated,
                        mirror = inheritedMirror(existingEntity, updated.type),
                        onCommitInActor = {
                            slot.state = PlaySession.Closed
                            slot.lastAttemptFailed = false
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

            return executeOnlineStremioLibraryWrite(itemId = item.id, expectedType = item.type) { _, existingEntity, baseItem, now ->
                val prevState = baseItem?.state ?: LibraryItemState()
                val targetVideoId = videoId ?: prevState.videoId ?: item.id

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
                        mirror = inheritedMirror(existingEntity, updated.type),
                        onCommitInActor = {
                            // Without a videoId the mark applies to every open play of the item.
                            for (slot in openSlotsForInActor(item.id, videoId?.let { targetVideoId })) {
                                reestablishOpenSessionAfterExplicitMarkInActor(slot, updated, watched)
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
            suspend fun fetchOrder(forceRefresh: Boolean): MetaItem? = try {
                fetchMetaForSession(item.type, item.id, forceRefresh = forceRefresh, expectedKey = startKey)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                metaFetchFailed = true
                null
            }
            var fetchedMeta = fetchOrder(forceRefresh = false)
            // A cached episode list that is empty or lacks this episode is refetched once from the
            // addons before the mark is refused.
            if (fetchedMeta != null && !sortVideosToOrderedIds(fetchedMeta.videos).contains(videoId)) {
                fetchOrder(forceRefresh = true)?.let { fetchedMeta = it }
            }
            val metaOrder = fetchedMeta?.let { sortVideosToOrderedIds(it.videos) }.orEmpty()

            val sessionStillValid = runActor {
                val live = readStremioSessionInActor()
                !live.isUnreadable && live.key == startKey
            }
            if (!sessionStillValid) return LibraryWriteResult.SessionChanged

            // S-B & Should Fix #7: When caller omits orderedVideoIds, distinguish network/unreachable
            // (Offline) from HTTP 200 with videos=[] or missing videoId (NotSaved).
            // Order problems are reported only after the Stremio row's type was checked (D-3): with
            // Stremio online a type conflict wins over Offline and over episode_order_unavailable.
            val refusalAfterTypeCheck: LibraryWriteResult? = when {
                orderedVideoIds.isEmpty() && (metaFetchFailed || fetchedMeta == null) -> LibraryWriteResult.Offline
                orderedVideoIds.isEmpty() && (metaOrder.isEmpty() || !metaOrder.contains(videoId)) ->
                    LibraryWriteResult.NotSaved("episode_order_unavailable")
                orderedVideoIds.isNotEmpty() && !orderedVideoIds.contains(videoId) ->
                    LibraryWriteResult.NotSaved("episode_order_unavailable")
                else -> null
            }

            val effectiveOrder = if (orderedVideoIds.isNotEmpty()) orderedVideoIds else metaOrder

            return executeOnlineStremioLibraryWrite(
                itemId = item.id,
                expectedSessionKey = startKey,
                expectedType = item.type,
            ) { _, existingEntity, baseItem, now ->
                if (refusalAfterTypeCheck != null) {
                    return@executeOnlineStremioLibraryWrite OnlineLibraryTransformResult.Abort(refusalAfterTypeCheck)
                }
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
                        mirror = inheritedMirror(existingEntity, updated.type),
                        onCommitInActor = {
                            // Re-establish ONLY an open session on this exact episode; marks of
                            // other episodes leave the currently playing video's session untouched.
                            for (slot in openSlotsForInActor(item.id, videoId)) {
                                reestablishOpenSessionAfterExplicitMarkInActor(slot, updated, watched)
                            }
                        },
                    ),
                )
            }
        }

        override suspend fun removeFromLibrary(type: String, itemId: String): LibraryWriteResult {
            // D-3: the caller's type names the title; a same-id row of another type is another title
            // and is not removed.
            return executeOnlineStremioLibraryWrite(itemId = itemId, expectedType = type) { _, existingEntity, baseItem, now ->
                val clearItemState: () -> Unit = {
                    // Open plays of a removed item restart from a fresh GET; closed plays stay closed.
                    for (slot in openSlotsForInActor(itemId, null)) {
                        if (slot.state !is PlaySession.Closed) {
                            slot.state = PlaySession.NotEstablished(isNewPlay = false)
                            slot.lastPushAttemptMs = null
                            slot.lastAttemptFailed = false
                        }
                    }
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

        override fun observeIsOnWatchlist(type: String, id: String): Flow<Boolean> {
            val key = WatchlistKey.of(type, id)
            return observeWatchlist().map { list -> list.any { it.key == key } }
        }

        override fun observePersonalLists(): Flow<List<PersonalList>> =
            combine(accountRevision, database.personalListDao().observeLists()) { _, _ ->
                runActor {
                    if (readTraktSessionInActor() !is TraktSessionState.Connected) return@runActor emptyList()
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
                    if (readTraktSessionInActor() !is TraktSessionState.Connected) return@runActor emptyList()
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
                    if (readTraktSessionInActor() !is TraktSessionState.Connected) return@runActor emptyList()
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
        ): WatchlistToggleResult = executeWatchlistToggle(
            item = item,
            add = add,
            explicitIds = explicitIds,
            deferredRowId = null,
            requiredTraktKey = null,
            requiredStremioKey = null,
        ).toggleResult

        suspend fun replayDeferredToggle(
            deferred: DeferredWatchlistToggle,
            deferredRowId: Long,
            expectedTraktKey: TraktSessionKey,
            expectedStremioKey: StremioSessionKey,
        ): TraktMutationSendResult {
            val outcome = executeWatchlistToggle(
                item = deferred.item,
                add = deferred.add,
                explicitIds = deferred.explicitIds,
                deferredRowId = deferredRowId,
                requiredTraktKey = expectedTraktKey,
                requiredStremioKey = expectedStremioKey,
            )
            return outcome.deferredSendResult ?: TraktMutationSendResult.QUEUED_OFFLINE
        }

        private suspend fun executeWatchlistToggle(
            item: MetaPreview,
            add: Boolean,
            explicitIds: TraktMediaIds?,
            deferredRowId: Long?,
            requiredTraktKey: TraktSessionKey?,
            requiredStremioKey: StremioSessionKey?,
        ): WatchlistToggleExecutionOutcome {
            data class TogglePlan(
                val credentialsUnreadable: Boolean = false,
                val deferredWholeOperation: Boolean = false,
                val deferredAlreadyHandled: Boolean = false,
                val droppedOtherAccount: Boolean = false,
                val sessionChanged: Boolean = false,
                val unmappedForTrakt: Boolean = false,
                val stremioSession: StremioSessionState,
                val traktSession: TraktSessionState,
                val traktMutation: TraktWatchlistMutation?,
                val maxSupersededId: Long = 0L,
            )

            // The exact watchlist identity: the id the UI and addon use, with its type.
            val key = WatchlistKey.of(item.type, item.id)

            // 1. Validate sessions and Trakt mapping inside the actor WITHOUT mutating Room yet
            //    so an offline/failed Stremio write leaves Room 100% unchanged!
            //    Direct toggles pin their originating Stremio/Trakt ownership BEFORE waiting on any
            //    in-flight Stremio write for this item so an account switch during the wait returns
            //    SessionChanged with zero writes under the new account, while preserving unreadable-
            //    credential and signed-out semantics when no session change occurred.
            var directOriginCaptured = false
            var pinnedDirectStremioKey: StremioSessionKey? = null
            var pinnedDirectStremioGen = 0L
            var pinnedDirectStremioOwner: IntentOwnerSnapshot? = null
            var pinnedDirectTraktKey: TraktSessionKey? = null
            var pinnedDirectTraktGen = 0L

            var resolvedPlan: TogglePlan? = null
            while (resolvedPlan == null) {
                val step = runActor {
                    val now = clockMs()
                    val stremioSession = readStremioSessionInActor()
                    val traktSession = readTraktSessionInActor()
                    if (deferredRowId == null) {
                        if (!directOriginCaptured) {
                            directOriginCaptured = true
                            pinnedDirectStremioKey = stremioSession.key
                            pinnedDirectStremioGen = stremioSessionGen
                            pinnedDirectStremioOwner = currentIntentOwnerSnapshotInActor()
                            pinnedDirectTraktKey = traktSession.key
                            pinnedDirectTraktGen = traktSessionGen
                        } else {
                            val stremioChanged = stremioSessionGen != pinnedDirectStremioGen ||
                                (
                                    !stremioSession.isUnreadable && (
                                        (pinnedDirectStremioKey != null && stremioSession.key != pinnedDirectStremioKey) ||
                                            (
                                                pinnedDirectStremioOwner?.known == true &&
                                                    (stremioSession as? StremioSessionState.SignedIn)?.userId != pinnedDirectStremioOwner.userId
                                                )
                                        )
                                    )
                            val traktChanged = traktSessionGen != pinnedDirectTraktGen ||
                                (
                                    !traktSession.isUnreadable &&
                                        pinnedDirectTraktKey != null &&
                                        traktSession.key != pinnedDirectTraktKey
                                    )
                            if (stremioChanged || traktChanged) {
                                return@runActor TogglePlanStep.Ready(
                                    TogglePlan(
                                        sessionChanged = true,
                                        stremioSession = stremioSession,
                                        traktSession = traktSession,
                                        traktMutation = null,
                                    ),
                                )
                            }
                        }
                        val busyGate = inFlightLibraryWrites[item.id]
                        if (busyGate != null) {
                            return@runActor TogglePlanStep.WaitOn(busyGate)
                        }
                    }
                    if (traktSession.isUnreadable) {
                        return@runActor TogglePlanStep.Ready(
                            TogglePlan(
                                credentialsUnreadable = true,
                                stremioSession = stremioSession,
                                traktSession = traktSession,
                                traktMutation = null,
                            ),
                        )
                    }
                    if (requiredTraktKey != null &&
                        (traktSession !is TraktSessionState.Connected || traktSession.key != requiredTraktKey)
                    ) {
                        return@runActor TogglePlanStep.Ready(
                            TogglePlan(
                                sessionChanged = true,
                                stremioSession = stremioSession,
                                traktSession = traktSession,
                                traktMutation = null,
                            ),
                        )
                    }
                    if (deferredRowId != null &&
                        database.offlineMutationDao().findById(deferredRowId)?.mutationType != OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE
                    ) {
                        return@runActor TogglePlanStep.Ready(
                            TogglePlan(
                                deferredAlreadyHandled = true,
                                stremioSession = stremioSession,
                                traktSession = traktSession,
                                traktMutation = null,
                            ),
                        )
                    }
                    if (requiredStremioKey != null && stremioSession.key != requiredStremioKey) {
                        if (deferredRowId != null) {
                            val liveRow = database.offlineMutationDao().findById(deferredRowId)
                            val decoded = if (liveRow?.mutationType == OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE) {
                                liveRow.decodeDeferredWatchlistToggle()
                            } else {
                                null
                            }
                            val ownerSnap = currentIntentOwnerSnapshotInActor()
                            if (liveRow != null && decoded != null && ownerSnap.known && decoded.stremioOwnerKnown && decoded.stremioUserId != ownerSnap.userId) {
                                database.offlineMutationDao().deleteByIdAndType(
                                    deferredRowId,
                                    OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE,
                                )
                                return@runActor TogglePlanStep.Ready(
                                    TogglePlan(
                                        droppedOtherAccount = true,
                                        stremioSession = stremioSession,
                                        traktSession = traktSession,
                                        traktMutation = null,
                                    ),
                                )
                            }
                        }
                        return@runActor TogglePlanStep.Ready(
                            TogglePlan(
                                credentialsUnreadable = true,
                                stremioSession = stremioSession,
                                traktSession = traktSession,
                                traktMutation = null,
                            ),
                        )
                    }
                    if (stremioSession.isUnreadable) {
                        if (deferredRowId == null && traktSession is TraktSessionState.Connected) {
                            val ownerSnapshot = currentIntentOwnerSnapshotInActor()
                            val deferred = DeferredWatchlistToggle(
                                item = item,
                                add = add,
                                explicitIds = explicitIds,
                                stremioUserId = ownerSnapshot.userId,
                                stremioOwnerKnown = ownerSnapshot.known,
                                createdAtEpochMs = now,
                            )
                            database.withTransaction {
                                database.offlineMutationDao().deleteByDedupeKey(
                                    accountScope = traktSession.accountScope,
                                    mutationType = OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE,
                                    dedupeKey = key.storageKey,
                                )
                                database.offlineMutationDao().insert(
                                    OfflineMutationEntity(
                                        accountScope = traktSession.accountScope,
                                        mutationType = OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE,
                                        dedupeKey = key.storageKey,
                                        payloadJson = json.encodeToString(DeferredWatchlistToggle.serializer(), deferred),
                                        createdAtMs = now,
                                    ),
                                )
                            }
                            notifyAccountChangedInActor()
                            return@runActor TogglePlanStep.Ready(
                                TogglePlan(
                                    deferredWholeOperation = true,
                                    stremioSession = stremioSession,
                                    traktSession = traktSession,
                                    traktMutation = null,
                                ),
                            )
                        }
                        return@runActor TogglePlanStep.Ready(
                            TogglePlan(
                                credentialsUnreadable = true,
                                stremioSession = stremioSession,
                                traktSession = traktSession,
                                traktMutation = null,
                            ),
                        )
                    }
                    val maxSupersededId = deferredRowId ?: if (traktSession is TraktSessionState.Connected) {
                        database.offlineMutationDao().findByDedupeKey(
                            accountScope = traktSession.accountScope,
                            mutationType = OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE,
                            dedupeKey = key.storageKey,
                        )?.id ?: 0L
                    } else {
                        0L
                    }
                    val existingLibrary = database.libraryItemDao().getById(item.id)?.toDomain()
                    // A removal sends the Trakt ids stored for this exact key (full ids from the last
                    // sync); ids are send data only and never select which row is removed.
                    val storedRow = database.watchlistDao().getById(key.storageKey)?.toDomain()
                    val storedIds = storedRow?.ids?.takeIf { it.hasAnyTraktMappableId() }
                    val sendIds = if (!add && storedIds != null) storedIds else explicitIds
                    val togglePlan = WatchlistSyncEngine.buildTogglePlan(
                        item = item,
                        addToWatchlist = add,
                        traktConnected = traktSession is TraktSessionState.Connected,
                        existingLibraryItem = existingLibrary,
                        nowEpochMs = now,
                        explicitIds = sendIds,
                    )
                    if (togglePlan.unmappedForTrakt && add) {
                        return@runActor TogglePlanStep.Ready(
                            TogglePlan(
                                unmappedForTrakt = true,
                                stremioSession = stremioSession,
                                traktSession = traktSession,
                                traktMutation = null,
                                maxSupersededId = maxSupersededId,
                            ),
                        )
                    }
                    if (togglePlan.unmappedForTrakt) {
                        // A removal takes its Trakt ids from the bookmark row, which an add still in
                        // flight may be about to write: decide inside the write gate, not here.
                        return@runActor TogglePlanStep.Ready(
                            TogglePlan(
                                stremioSession = stremioSession,
                                traktSession = traktSession,
                                traktMutation = TraktWatchlistMutation(
                                    add = false,
                                    itemId = key.contentId,
                                    type = key.type,
                                    ids = TraktMediaIds(),
                                    createdAtEpochMs = now,
                                ),
                                maxSupersededId = maxSupersededId,
                            ),
                        )
                    }
                    TogglePlanStep.Ready(
                        TogglePlan(
                            stremioSession = stremioSession,
                            traktSession = traktSession,
                            traktMutation = togglePlan.traktMutation?.copy(itemId = key.contentId, type = key.type),
                            maxSupersededId = maxSupersededId,
                        ),
                    )
                }
                when (step) {
                    is TogglePlanStep.WaitOn -> step.deferred.await()
                    is TogglePlanStep.Ready -> resolvedPlan = step.plan
                }
            }
            val plan = resolvedPlan!!

            if (plan.deferredWholeOperation) {
                return WatchlistToggleExecutionOutcome(WatchlistToggleResult.QueuedOffline)
            }
            if (plan.deferredAlreadyHandled) {
                val resolved = if (deferredRowId != null && requiredTraktKey != null) {
                    resolveNonDeferredRowOutcome(requiredTraktKey, deferredRowId)
                } else {
                    TraktMutationSendResult.ALREADY_HANDLED
                }
                return WatchlistToggleExecutionOutcome(
                    mapToggleWatchlistResult(item.id, LibraryWriteResult.Saved, resolved),
                    resolved,
                )
            }
            if (plan.droppedOtherAccount) {
                return WatchlistToggleExecutionOutcome(
                    WatchlistToggleResult.SessionChanged,
                    TraktMutationSendResult.DROPPED_OTHER_ACCOUNT,
                )
            }
            if (plan.sessionChanged) {
                return WatchlistToggleExecutionOutcome(WatchlistToggleResult.SessionChanged, TraktMutationSendResult.SESSION_CHANGED)
            }
            if (plan.credentialsUnreadable) {
                return WatchlistToggleExecutionOutcome(
                    WatchlistToggleResult.NotSaved("credentials_unreadable"),
                    TraktMutationSendResult.QUEUED_OFFLINE,
                )
            }
            // 2. Online-only Stremio library bookmark/mirror write FIRST (single fresh GET + PUT).
            //    When Trakt is connected, local watchlist_items + offline_mutations + epoch commit
            //    atomically inside the same Room transaction as library_items ONLY after Stremio saves.
            var traktMutation = plan.traktMutation
            val startTrakt = plan.traktSession as? TraktSessionState.Connected
            val maxSupersededId = plan.maxSupersededId
            var enqueuedRowId: Long? = null
            var pendingTraktRemoveRowId: Long? = null
            var trackedOutcomeRowId: Long? = null
            var traktEnqueueFailure: WatchlistToggleResult? = null
            var noLocalTraktRow = false
            var deferredAlreadyHandled = false
            // Unmapped-for-Trakt is reported only after the Stremio row's type was checked (D-3).
            var unmappedInGate = plan.unmappedForTrakt
            fun attachOutcomeSlotInActor(rowId: Long) {
                if (deferredRowId != null || trackedOutcomeRowId == rowId) return
                trackedOutcomeRowId?.let { previousId -> releaseActiveToggleOutcomeSlotInActor(previousId) }
                retainActiveToggleOutcomeSlotInActor(rowId)
                trackedOutcomeRowId = rowId
            }

            try {
            val stremioResult = executeOnlineStremioLibraryWrite(
                itemId = item.id,
                expectedSessionKey = requiredStremioKey ?: pinnedDirectStremioKey ?: plan.stremioSession.key,
                expectedType = item.type,
                beforeRemoteCheckInActor = { _, _ ->
                    if (deferredRowId != null &&
                        database.offlineMutationDao().findById(deferredRowId)?.mutationType != OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE
                    ) {
                        deferredAlreadyHandled = true
                        return@executeOnlineStremioLibraryWrite LibraryWriteResult.Saved
                    }
                    // If a newer deferred toggle was enqueued after this toggle started, do not
                    // overwrite Stremio or delete the newer deferred toggle.
                    if (deferredRowId == null && startTrakt != null) {
                        val newerDeferred = database.offlineMutationDao().findByDedupeKey(
                            accountScope = startTrakt.accountScope,
                            mutationType = OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE,
                            dedupeKey = key.storageKey,
                        )
                        if (newerDeferred != null && newerDeferred.id > maxSupersededId) {
                            deferredAlreadyHandled = true
                            return@executeOnlineStremioLibraryWrite LibraryWriteResult.Saved
                        }
                    }
                    // Decided inside this item's write gate, after any earlier toggle of it settled:
                    // with no local Trakt row under this exact key we must NEVER send a Trakt
                    // remove (which could remove another key matching the same ids), yet we still
                    // inspect Stremio remote so an orphaned remote Stremio bookmark (e.g. accepted
                    // by Stremio right before a credential fault prevented Room commit) is removed.
                    if (!add && startTrakt != null) {
                        val stored = database.watchlistDao().getById(key.storageKey)?.toDomain()
                        if (stored == null) {
                            noLocalTraktRow = true
                            traktMutation = null
                            unmappedInGate = false
                            val pendingId = database.offlineMutationDao().findByDedupeKey(
                                accountScope = startTrakt.accountScope,
                                mutationType = OfflineMutationTypes.TRAKT_WATCHLIST_REMOVE,
                                dedupeKey = key.storageKey,
                            )?.id
                            if (pendingId != null) {
                                pendingTraktRemoveRowId = pendingId
                                attachOutcomeSlotInActor(pendingId)
                            }
                        } else {
                            stored.ids.takeIf { it.hasAnyTraktMappableId() }?.let { storedIds ->
                                traktMutation = traktMutation?.copy(ids = storedIds)
                            }
                            if (traktMutation?.ids?.hasAnyTraktMappableId() != true) {
                                unmappedInGate = true
                            }
                        }
                    }
                    null
                },
            ) { _, existingEntity, baseItem, now ->
                if (unmappedInGate) {
                    return@executeOnlineStremioLibraryWrite OnlineLibraryTransformResult.Abort(
                        LibraryWriteResult.NotSaved(UNMAPPED_FOR_TRAKT),
                    )
                }
                if (noLocalTraktRow && startTrakt != null) {
                    val cancelDeferred: suspend () -> Unit = {
                        val liveTrakt = readTraktSessionInActor()
                        if (liveTrakt.isUnreadable) {
                            traktEnqueueFailure = WatchlistToggleResult.NotSaved("credentials_unreadable")
                        } else if (liveTrakt !is TraktSessionState.Connected || liveTrakt.key != startTrakt.key) {
                            traktEnqueueFailure = WatchlistToggleResult.SessionChanged
                        } else {
                            if (deferredRowId != null) {
                                database.offlineMutationDao().deleteByIdAndType(
                                    deferredRowId,
                                    OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE,
                                )
                            } else if (maxSupersededId > 0L) {
                                database.offlineMutationDao().deleteByDedupeKeyUpToId(
                                    accountScope = liveTrakt.accountScope,
                                    mutationType = OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE,
                                    dedupeKey = key.storageKey,
                                    maxId = maxSupersededId,
                                )
                            }
                            // Preserve any already-queued Trakt removal for this key in place so
                            // repeating remove after local watchlist_items deletion (e.g. promoted
                            // deferred removal hitting Trakt 503 or in-flight HTTP 423) never
                            // bypasses the pending row or reorders it behind newer intents.
                            if (pendingTraktRemoveRowId == null) {
                                val foundPendingId = database.offlineMutationDao().findByDedupeKey(
                                    accountScope = liveTrakt.accountScope,
                                    mutationType = OfflineMutationTypes.TRAKT_WATCHLIST_REMOVE,
                                    dedupeKey = key.storageKey,
                                )?.id
                                if (foundPendingId != null) {
                                    pendingTraktRemoveRowId = foundPendingId
                                    attachOutcomeSlotInActor(foundPendingId)
                                }
                            }
                            notifyAccountChangedInActor()
                        }
                    }
                    val hasActiveRemoteBookmark = baseItem != null && !baseItem.removed
                    if (!hasActiveRemoteBookmark) {
                        return@executeOnlineStremioLibraryWrite OnlineLibraryTransformResult.LocalOnlyCommit(cancelDeferred)
                    }
                    val subPlan = WatchlistSyncEngine.buildTogglePlan(
                        item = item,
                        addToWatchlist = false,
                        traktConnected = true,
                        existingLibraryItem = baseItem,
                        nowEpochMs = now,
                        explicitIds = explicitIds,
                    )
                    return@executeOnlineStremioLibraryWrite OnlineLibraryTransformResult.Write(
                        OnlineLibraryTransformOutcome(
                            updatedItem = subPlan.stremioLibraryMutation,
                            mirror = MirrorMetadata(isMirror = false, traktAccountScope = null, matchedIdsJson = null),
                            onCommitInActor = cancelDeferred,
                        ),
                    )
                }
                val sendMutation = traktMutation?.copy(title = item.name, poster = item.poster)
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
                        matchedIdsJson = sendMutation?.ids?.let {
                            json.encodeToString(TraktMediaIds.serializer(), it)
                        },
                    )
                    !add -> MirrorMetadata(isMirror = false, traktAccountScope = null, matchedIdsJson = null)
                    else -> inheritedMirror(existingEntity, item.type)
                }
                val libraryMutation = subPlan.stremioLibraryMutation
                val traktCommit: (suspend () -> Unit)? = if (startTrakt != null && sendMutation != null) {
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
                                    val ownerSnapshot = currentIntentOwnerSnapshotInActor()
                                    val targetMutationType = if (add) {
                                        OfflineMutationTypes.TRAKT_WATCHLIST_ADD
                                    } else {
                                        OfflineMutationTypes.TRAKT_WATCHLIST_REMOVE
                                    }
                                    val targetPayloadJson = json.encodeToString(
                                        TraktWatchlistMutation.serializer(),
                                        sendMutation.copy(
                                            stremioUserId = ownerSnapshot.userId,
                                            stremioOwnerKnown = ownerSnapshot.known,
                                        ),
                                    )
                                    recordWatchlistIntentInActor(key, add, sendMutation.ids)
                                    if (add) {
                                        database.watchlistDao().upsert(
                                            WatchlistItem(
                                                id = key.contentId,
                                                type = key.type,
                                                title = item.name,
                                                poster = item.poster,
                                                ids = sendMutation.ids,
                                                listedAtEpochMs = traktNow,
                                                source = WatchlistSource.TRAKT,
                                            ).toEntity(),
                                        )
                                    } else {
                                        database.watchlistDao().deleteById(key.storageKey)
                                    }
                                    if (deferredRowId != null) {
                                        // Preserve original queue id in place so this promoted intent
                                        // never reorders behind a later queued intent for the same
                                        // Trakt title under another Velvet key.
                                        if (deferredRowId > 1L) {
                                            val olderBound = deferredRowId - 1L
                                            database.offlineMutationDao().deleteByDedupeKeyUpToId(
                                                accountScope = traktScope,
                                                mutationType = OfflineMutationTypes.TRAKT_WATCHLIST_ADD,
                                                dedupeKey = key.storageKey,
                                                maxId = olderBound,
                                            )
                                            database.offlineMutationDao().deleteByDedupeKeyUpToId(
                                                accountScope = traktScope,
                                                mutationType = OfflineMutationTypes.TRAKT_WATCHLIST_REMOVE,
                                                dedupeKey = key.storageKey,
                                                maxId = olderBound,
                                            )
                                            database.offlineMutationDao().deleteByDedupeKeyUpToId(
                                                accountScope = traktScope,
                                                mutationType = OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE,
                                                dedupeKey = key.storageKey,
                                                maxId = olderBound,
                                            )
                                        }
                                        val promoted = database.offlineMutationDao().promoteInPlace(
                                            id = deferredRowId,
                                            expectedMutationType = OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE,
                                            mutationType = targetMutationType,
                                            payloadJson = targetPayloadJson,
                                            createdAtMs = traktNow,
                                        )
                                        if (promoted > 0) {
                                            enqueuedRowId = deferredRowId
                                        } else {
                                            deferredAlreadyHandled = true
                                        }
                                    } else {
                                        // Newest intent per key wins: drop older queued rows and only
                                        // deferred toggles up to maxSupersededId so a newer opposite
                                        // deferred toggle is never deleted by an older PUT.
                                        database.offlineMutationDao().deleteByDedupeKey(
                                            accountScope = traktScope,
                                            mutationType = OfflineMutationTypes.TRAKT_WATCHLIST_ADD,
                                            dedupeKey = key.storageKey,
                                        )
                                        database.offlineMutationDao().deleteByDedupeKey(
                                            accountScope = traktScope,
                                            mutationType = OfflineMutationTypes.TRAKT_WATCHLIST_REMOVE,
                                            dedupeKey = key.storageKey,
                                        )
                                        if (maxSupersededId > 0L) {
                                            database.offlineMutationDao().deleteByDedupeKeyUpToId(
                                                accountScope = traktScope,
                                                mutationType = OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE,
                                                dedupeKey = key.storageKey,
                                                maxId = maxSupersededId,
                                            )
                                        }
                                        val newerDeferred = database.offlineMutationDao().findByDedupeKey(
                                            accountScope = traktScope,
                                            mutationType = OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE,
                                            dedupeKey = key.storageKey,
                                        )?.takeIf { it.id > maxSupersededId }
                                        if (newerDeferred == null) {
                                            val insertedRowId = database.offlineMutationDao().insert(
                                                OfflineMutationEntity(
                                                    accountScope = traktScope,
                                                    mutationType = targetMutationType,
                                                    dedupeKey = key.storageKey,
                                                    payloadJson = targetPayloadJson,
                                                    createdAtMs = traktNow,
                                                ),
                                            )
                                            enqueuedRowId = insertedRowId
                                            attachOutcomeSlotInActor(insertedRowId)
                                        }
                                    }
                                }
                            }
                        } else {
                            null
                        }
                OnlineLibraryTransformResult.Write(
                    OnlineLibraryTransformOutcome(
                        updatedItem = libraryMutation,
                        mirror = mirror,
                        onCommitInActor = traktCommit,
                    ),
                )
            }

            if (deferredAlreadyHandled) {
                val resolved = if (deferredRowId != null && startTrakt != null) {
                    resolveNonDeferredRowOutcome(startTrakt.key, deferredRowId)
                } else {
                    TraktMutationSendResult.ALREADY_HANDLED
                }
                return WatchlistToggleExecutionOutcome(
                    mapToggleWatchlistResult(item.id, LibraryWriteResult.Saved, resolved),
                    resolved,
                )
            }
            if (unmappedInGate && stremioResult == LibraryWriteResult.NotSaved(UNMAPPED_FOR_TRAKT)) {
                if (deferredRowId != null) {
                    runActorNonCancellable {
                        database.offlineMutationDao().deleteByIdAndType(
                            deferredRowId,
                            OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE,
                        )
                    }
                }
                return WatchlistToggleExecutionOutcome(
                    WatchlistToggleResult.UnmappedForTrakt(item.id),
                    TraktMutationSendResult.UNMATCHED,
                )
            }

            // If Stremio (or LocalOnlyCommit) did NOT succeed, return the failure immediately —
            // never mask failed persistence or cancellation as Synced!
            if (stremioResult !is LibraryWriteResult.Saved &&
                stremioResult !is LibraryWriteResult.SavedWithoutEpisodeBitfield &&
                stremioResult !is LibraryWriteResult.Throttled
            ) {
                val mapped = mapToggleWatchlistResult(item.id, stremioResult, traktSendResult = null)
                val deferredOutcome = if (deferredRowId != null) {
                    when (stremioResult) {
                        LibraryWriteResult.Offline -> {
                            runActorNonCancellable {
                                if (database.offlineMutationDao().findById(deferredRowId)?.mutationType == OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE) {
                                    database.offlineMutationDao().recordFailure(deferredRowId, "stremio_offline")
                                }
                            }
                            TraktMutationSendResult.QUEUED_OFFLINE
                        }
                        LibraryWriteResult.SessionChanged -> runActorNonCancellable {
                            val liveRow = database.offlineMutationDao().findById(deferredRowId)
                            val decoded = if (liveRow?.mutationType == OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE) {
                                liveRow.decodeDeferredWatchlistToggle()
                            } else {
                                null
                            }
                            val ownerSnap = currentIntentOwnerSnapshotInActor()
                            if (liveRow != null && decoded != null && ownerSnap.known && decoded.stremioOwnerKnown && decoded.stremioUserId != ownerSnap.userId) {
                                database.offlineMutationDao().deleteByIdAndType(
                                    deferredRowId,
                                    OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE,
                                )
                                TraktMutationSendResult.DROPPED_OTHER_ACCOUNT
                            } else {
                                TraktMutationSendResult.QUEUED_OFFLINE
                            }
                        }
                        is LibraryWriteResult.NotSaved -> {
                            if (stremioResult.reason == "credentials_unreadable") {
                                TraktMutationSendResult.QUEUED_OFFLINE
                            } else {
                                runActorNonCancellable {
                                    database.offlineMutationDao().deleteByIdAndType(
                                        deferredRowId,
                                        OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE,
                                    )
                                }
                                TraktMutationSendResult.Rejected(stremioResult.reason)
                            }
                        }
                        LibraryWriteResult.PlaySessionClosed -> {
                            runActorNonCancellable {
                                database.offlineMutationDao().deleteByIdAndType(
                                    deferredRowId,
                                    OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE,
                                )
                            }
                            TraktMutationSendResult.Rejected("play_session_closed")
                        }
                        else -> TraktMutationSendResult.QUEUED_OFFLINE
                    }
                } else {
                    null
                }
                return WatchlistToggleExecutionOutcome(mapped, deferredOutcome)
            }

            // 3. Surface any Trakt commit / deferred-cancellation failure BEFORE treating a
            //    no-Trakt-mutation write or LocalOnlyCommit as Synced!
            traktEnqueueFailure?.let { failure ->
                val deferredOutcome = when (failure) {
                    WatchlistToggleResult.SessionChanged -> {
                        if (deferredRowId != null) {
                            runActorNonCancellable {
                                database.offlineMutationDao().deleteByIdAndType(
                                    deferredRowId,
                                    OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE,
                                )
                            }
                        }
                        TraktMutationSendResult.SESSION_CHANGED
                    }
                    else -> TraktMutationSendResult.QUEUED_OFFLINE
                }
                return WatchlistToggleExecutionOutcome(failure, deferredOutcome)
            }

            // 4. Stremio and local commit/cancellation succeeded. If Trakt has no mutation and no
            //    already-queued Trakt removal is still pending for this key, done.
            if (startTrakt == null || (traktMutation == null && pendingTraktRemoveRowId == null)) {
                if (deferredRowId != null) {
                    runActorNonCancellable {
                        database.offlineMutationDao().deleteByIdAndType(
                            deferredRowId,
                            OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE,
                        )
                    }
                }
                return WatchlistToggleExecutionOutcome(
                    mapToggleWatchlistResult(item.id, stremioResult, traktSendResult = null),
                    TraktMutationSendResult.SUCCEEDED,
                )
            }

            // 5. Send ordered durable Trakt mutation and map through the single result table.
            //    The ref-counted active outcome slot is released in the outer finally so every
            //    attached caller (inserter or waiting repeat-remove) observes the exact outcome
            //    without premature deletion or bounded LRU eviction.
            val rowId = enqueuedRowId ?: pendingTraktRemoveRowId
            val reportOutcome = trackedOutcomeRowId != null
            if (enqueuedRowId != null && deferredRowId == null) {
                onBeforeDirectTraktWatchlistSend?.invoke()
            }
            // Older queued intents go first; when replaying from flush/in-order queue, earlier
            // rows were already processed before this one.
            val olderSent = deferredRowId != null ||
                rowId == null ||
                sendQueuedWatchlistIntentsInOrder(expectedTraktKey = startTrakt.key, olderThanRowId = rowId)
            val traktSendResult = if (olderSent) {
                sendTraktWatchlistMutationForItem(
                    expectedTraktKey = startTrakt.key,
                    dedupeKey = key.storageKey,
                    expectedRowId = rowId,
                    reportActiveToggleOutcome = reportOutcome,
                )
            } else {
                runActorNonCancellable {
                    val live = readTraktSessionInActor()
                    when {
                        live !is TraktSessionState.Connected || live.key != startTrakt.key ->
                            TraktMutationSendResult.SESSION_CHANGED
                        database.offlineMutationDao().findById(rowId) != null ->
                            TraktMutationSendResult.QUEUED_OFFLINE
                        else -> (if (reportOutcome) activeToggleOutcomeSlots[rowId]?.outcome else null)
                            ?: TraktMutationSendResult.ALREADY_HANDLED
                    }
                }
            }
            return WatchlistToggleExecutionOutcome(
                mapToggleWatchlistResult(item.id, stremioResult, traktSendResult),
                traktSendResult,
            )
            } finally {
                trackedOutcomeRowId?.let { trackedId ->
                    runActorNonCancellable { releaseActiveToggleOutcomeSlotInActor(trackedId) }
                }
            }
        }

        override suspend fun setPersonalListEnabledOnHome(listId: String, enabled: Boolean) {
            runActor {
                if (readTraktSessionInActor() !is TraktSessionState.Connected) return@runActor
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
                val mirrorRemovalCandidates: List<Triple<String, Long, String>>,
            )

            val committed = runActor {
                val currentTrakt = readTraktSessionInActor()
                if (currentTrakt !is TraktSessionState.Connected || currentTrakt.key != startTrakt.key) {
                    return@runActor SyncCommitOutcome(0, 0, startSnap.stremioSession, emptyList())
                }
                val activeTraktScope = currentTrakt.accountScope
                val currentStremio = readStremioSessionInActor()
                val now = clockMs()

                // Velvet intents the fetched Trakt list may not reflect yet, rechecked here inside the
                // actor by exact key: queued rows (the newest per key, since a toggle replaces older
                // rows), and intents committed or acknowledged after this sync started.
                val pendingWatchlistRows = database.offlineMutationDao()
                    .getPendingForAccount(activeTraktScope)
                    .filter { it.mutationType in OfflineMutationTypes.TRAKT_WATCHLIST_TYPES }
                val intentAddByKey = LinkedHashMap<WatchlistKey, Boolean>()
                val intentIdsByKey = LinkedHashMap<WatchlistKey, TraktMediaIds>()
                for ((key, intent) in recentWatchlistIntents) {
                    if (intent.epoch > startSnap.startWatchlistEpoch) {
                        intentAddByKey[key] = intent.add
                        intentIdsByKey[key] = intent.ids
                    }
                }
                for (row in pendingWatchlistRows.sortedBy { it.id }) {
                    val mutation = row.decodeWatchlistMutation() ?: continue
                    intentAddByKey[mutation.watchlistKey()] = mutation.add
                    intentIdsByKey[mutation.watchlistKey()] = mutation.ids
                }

                val currentLocalWatchlist = database.watchlistDao().getAll().mapNotNull { it.toDomain() }
                val allLibraryEntitiesForKeys = database.libraryItemDao().getAll()
                val currentLocalByKey = currentLocalWatchlist.associateBy { it.key }
                // Keys Velvet knows: local rows plus intents whose local row is gone (a removal), so
                // a stale Trakt row of a just-removed `tmdb:<n>` bookmark maps to that key and stays out.
                val intentOnlyKnown = intentIdsByKey
                    .filterKeys { it !in currentLocalByKey }
                    .map { (key, ids) -> WatchlistItem(id = key.contentId, type = key.type, title = key.contentId, ids = ids) }
                val velvetBookmarkedKeys = allLibraryEntitiesForKeys
                    .filter { it.velvetAddedMirror && it.mirrorTraktAccountScope == activeTraktScope }
                    .map { WatchlistKey.of(it.type, it.id) }
                    .toSet() + intentAddByKey.keys
                val canonicalTrakt = WatchlistSyncEngine.canonicalizeTraktWatchlist(
                    traktRows = traktWatchlist,
                    knownLocal = currentLocalWatchlist + intentOnlyKnown,
                    velvetBookmarkedKeys = velvetBookmarkedKeys,
                )

                val allLibraryEntities = database.libraryItemDao().getAll()
                val localLibraryMap = allLibraryEntities
                    .mapNotNull { entity -> entity.toDomain()?.let { entity.id to it } }
                    .toMap()
                val eligibleMirrorEntities = allLibraryEntities.filter { entity ->
                    entity.velvetAddedMirror &&
                        entity.mirrorTraktAccountScope == activeTraktScope &&
                        startSnap.ownedMirrorMtimes[entity.id] == entity.mtimeEpochMs
                }
                val mirrorMatchedIds = eligibleMirrorEntities.mapNotNull { entity ->
                    entity.mirrorMatchedIdsJson?.let { raw ->
                        runCatching { json.decodeFromString(TraktMediaIds.serializer(), raw) }.getOrNull()
                    }?.let { entity.id to it }
                }.toMap()
                val reconciliation = WatchlistSyncEngine.reconcileExternalTraktWatchlist(
                    traktWatchlist = canonicalTrakt,
                    localLibrary = localLibraryMap,
                    velvetAddedMirrorIds = eligibleMirrorEntities.map { it.id }.toSet(),
                    nowEpochMs = now,
                    protectedKeys = intentAddByKey.keys,
                    velvetMirrorMatchedIds = mirrorMatchedIds,
                )

                val mergedWatchlist = LinkedHashMap<WatchlistKey, WatchlistItem>()
                for (remote in reconciliation.authoritativeWatchlist) {
                    when (intentAddByKey[remote.key]) {
                        false -> continue
                        true, null -> mergedWatchlist[remote.key] = remote
                    }
                }
                for ((key, add) in intentAddByKey) {
                    if (!add || key in mergedWatchlist) continue
                    currentLocalByKey[key]?.let { mergedWatchlist[key] = it }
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

                    if (fingerprint != null && intentAddByKey.isEmpty()) {
                        database.syncMetadataDao().upsert(
                            SyncMetadataEntity(KEY_TRAKT_ACTIVITIES, fingerprint, now),
                        )
                    }
                }

                val mirrorRemovals = if (!currentStremio.isUnreadable && currentStremio.key == startSnap.stremioSession.key) {
                    reconciliation.stremioMirrorRemovals.mapNotNull { rem ->
                        val expectedMtime = startSnap.ownedMirrorMtimes[rem.id] ?: return@mapNotNull null
                        Triple(rem.id, expectedMtime, rem.type)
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
            for ((mirrorId, expectedMtime, mirrorType) in committed.mirrorRemovalCandidates) {
                var didRemove = false
                val res = executeOnlineStremioLibraryWrite(
                    itemId = mirrorId,
                    expectedSessionKey = committed.stremioSession.key,
                    // A row now holding another type's title at this id is left alone (D-3).
                    expectedType = mirrorType,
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
            val trakt = runActor { readTraktSessionInActor() as? TraktSessionState.Connected } ?: return
            sendQueuedWatchlistIntentsInOrder(expectedTraktKey = trakt.key)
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

        override fun observeSubtitles(
            type: String,
            id: String,
            extra: Map<String, String>,
            perAddonTimeoutMs: Long?,
        ): Flow<List<ExternalSubtitle>> = kotlinx.coroutines.flow.flow {
            val (startSession, addons) = runActor {
                val s = readStremioSessionInActor()
                if (s.isUnreadable) s to emptyList() else s to getInstalledAddonsInActor()
            }
            if (startSession.isUnreadable) return@flow
            val upstream = if (perAddonTimeoutMs != null) {
                addonClient.fetchSubtitlesIncremental(addons, type, id, extra, perAddonTimeoutMs)
            } else {
                addonClient.fetchSubtitlesIncremental(addons, type, id, extra)
            }
            upstream.collect { batch ->
                val stillValid = runActor {
                    val live = readStremioSessionInActor()
                    !live.isUnreadable && live.key == startSession.key
                }
                if (stillValid && batch.isNotEmpty()) emit(batch)
            }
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
            var pinnedStremioGen: Long? = null
            var pinnedStremioOwner: IntentOwnerSnapshot? = null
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
                        // Fix #5 / Issue #16: Pin originating Trakt session AND Stremio viewer on
                        // the first actor turn before waiting so a duplicate call cannot adopt the
                        // next viewer's identity after an account switch or sign-out.
                        if (pinnedTraktKey == null) {
                            pinnedTraktKey = current.key
                            if (existingDurableRowId == null) {
                                pinnedStremioOwner = currentIntentOwnerSnapshotInActor()
                                pinnedStremioGen = stremioSessionGen
                            }
                        } else {
                            if (current.key != pinnedTraktKey) {
                                return@runActorNonCancellable ScrobbleClaim.SkipNow("account_scope_mismatch")
                            }
                            if (existingDurableRowId == null) {
                                val liveOwner = currentIntentOwnerSnapshotInActor()
                                val stremioChanged = stremioSessionGen != pinnedStremioGen ||
                                    (pinnedStremioOwner?.known == true && liveOwner.known && liveOwner.userId != pinnedStremioOwner.userId)
                                if (stremioChanged) {
                                    return@runActorNonCancellable ScrobbleClaim.SkipNow(DROPPED_OTHER_ACCOUNT_REASON)
                                }
                            }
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
                        val claimedStremioUserId: String?

                        if (request.completesHistoryEntry) {
                            val existingRow = database.offlineMutationDao().findByDedupeKey(
                                accountScope = activeScope,
                                mutationType = OfflineMutationTypes.TRAKT_SCROBBLE,
                                dedupeKey = playId,
                            )
                            if (existingDurableRowId != null && existingRow?.id != existingDurableRowId) {
                                return@runActorNonCancellable ScrobbleClaim.SkipNow("stale_queued_row")
                            }
                            var reusableRow = existingRow
                            var resolvedExistingAttempt: DurableScrobbleAttempt? = null
                            if (existingRow != null) {
                                val ownerSnapshot = currentIntentOwnerSnapshotInActor()
                                if (!ownerSnapshot.known) return@runActorNonCancellable ScrobbleClaim.KeepPending(playId)
                                val decoded = decodeDurableScrobbleAttempt(existingRow.payloadJson)
                                val resolved = if (decoded != null && !decoded.stremioOwnerKnown) {
                                    val updated = decoded.copy(
                                        stremioUserId = ownerSnapshot.userId,
                                        stremioOwnerKnown = true,
                                    )
                                    database.offlineMutationDao().updatePayloadAndAttempt(
                                        id = existingRow.id,
                                        payloadJson = json.encodeToString(DurableScrobbleAttempt.serializer(), updated),
                                        attemptCount = existingRow.attemptCount,
                                    )
                                    updated
                                } else {
                                    decoded
                                }
                                if (resolved?.stremioUserId != ownerSnapshot.userId) {
                                    // D-6: a play queued under another Stremio account is never sent. A
                                    // replay of it is dropped; a live STOP starts its own row instead.
                                    database.offlineMutationDao().deleteById(existingRow.id)
                                    if (existingDurableRowId != null) {
                                        return@runActorNonCancellable ScrobbleClaim.SkipNow(DROPPED_OTHER_ACCOUNT_REASON)
                                    }
                                    reusableRow = null
                                } else {
                                    resolvedExistingAttempt = resolved
                                }
                            }
                            if (reusableRow != null) {
                                durableRowId = reusableRow.id
                                priorAttemptExists = true
                                val attempt = resolvedExistingAttempt
                                    ?: decodeDurableScrobbleAttempt(reusableRow.payloadJson)
                                    ?: DurableScrobbleAttempt(
                                        playId = playId,
                                        request = request,
                                        originalAttemptEpochMs = request.occurredAtEpochMs,
                                        attemptTimestampsEpochMs = listOf(request.occurredAtEpochMs),
                                    )
                                durableAttempt = attempt
                                claimedStremioUserId = attempt.stremioUserId
                            } else {
                                val ownerSnapshot = currentIntentOwnerSnapshotInActor()
                                val initialAttempt = DurableScrobbleAttempt(
                                    playId = playId,
                                    request = request,
                                    originalAttemptEpochMs = request.occurredAtEpochMs,
                                    attemptTimestampsEpochMs = listOf(request.occurredAtEpochMs),
                                    stremioUserId = ownerSnapshot.userId,
                                    stremioOwnerKnown = ownerSnapshot.known,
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
                                if (!ownerSnapshot.known) {
                                    return@runActorNonCancellable ScrobbleClaim.KeepPending(playId)
                                }
                                claimedStremioUserId = ownerSnapshot.userId
                            }
                        } else {
                            val ownerSnapshot = currentIntentOwnerSnapshotInActor()
                            if (!ownerSnapshot.known) {
                                return@runActorNonCancellable ScrobbleClaim.SkipNow("credentials_unreadable")
                            }
                            claimedStremioUserId = ownerSnapshot.userId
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
                            stremioUserId = claimedStremioUserId,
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

                // Device time of this attempt's POST; null until the POST is handed to the network.
                var postSentAtMs: Long? = null
                try {
                    val validSession = requireValidTraktSession(expectedKey = plan.session.key)
                    checkScrobbleDispatchOwnershipInActor(
                        plan = plan,
                        completesHistoryEntry = request.completesHistoryEntry,
                    )?.let { return it }
                    if (validSession == null) {
                        return if (request.completesHistoryEntry) {
                            ScrobbleExecutionResult.QueuedOffline(plan.playId)
                        } else {
                            ScrobbleExecutionResult.Skipped("trakt_session_changed")
                        }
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
                                when (
                                    val claimedEntry = claimFirstUnconsumedHistoryAndCompletePlay(
                                        plan = plan,
                                        activeScope = activeScope,
                                        scopedCompletionKey = scopedCompletionKey,
                                        candidates = exactMatches,
                                    )
                                ) {
                                    is HistoryReconcileClaim.Claimed -> {
                                        return ScrobbleExecutionResult.Sent(
                                            TraktScrobbleResult(
                                                action = "scrobble",
                                                progressPercent = request.progressPercent,
                                                historyEntryRecorded = true,
                                                alreadyRecorded = true,
                                                historyId = claimedEntry.entry.historyId,
                                            ),
                                        )
                                    }
                                    is HistoryReconcileClaim.Abort -> return claimedEntry.result
                                    HistoryReconcileClaim.AlreadyOwned -> Unit
                                }
                                // Unique exact match is ALREADY owned by another play: stay pending until
                                // conflict window expires, then allow a fresh POST for this distinct play.
                                if (!expired) {
                                    return ScrobbleExecutionResult.QueuedOffline(plan.playId)
                                }
                            } else {
                                checkScrobbleDispatchOwnershipInActor(
                                    plan = plan,
                                    completesHistoryEntry = true,
                                )?.let { return it }
                                // 0 matches (off-timestamp) or >1 matches (ambiguous tie): stay pending
                                // until conflictExpiresAt, then park so flushes stop looping forever!
                                if (expired) {
                                    parkUnresolvedConflictInActor(plan.session.key, plan.durableRowId, plan.attempt)
                                    return ScrobbleExecutionResult.Skipped("scrobble_conflict_parked")
                                }
                                return ScrobbleExecutionResult.QueuedOffline(plan.playId)
                            }
                        } else {
                            val lowerBoundMs = plan.attempt.historyLowerBoundMs()
                            val candidates = if (lowerBoundMs == null) {
                                // No POST was ever handed to the network, so no entry can be ours.
                                emptyList()
                            } else {
                                // Attempt times move to Trakt server time so windows and bound agree.
                                val offsetMs = plan.attempt.serverClockOffsetMs()
                                findMatchingHistoryCandidates(
                                    creds = creds,
                                    accessToken = accessToken,
                                    request = request,
                                    timestamps = plan.attempt.allAttemptTimestamps().map { it + offsetMs },
                                    lowerBoundMs = lowerBoundMs,
                                )
                            }
                            if (candidates.isNotEmpty()) {
                                when (
                                    val claimedEntry = claimFirstUnconsumedHistoryAndCompletePlay(
                                        plan = plan,
                                        activeScope = activeScope,
                                        scopedCompletionKey = scopedCompletionKey,
                                        candidates = candidates,
                                    )
                                ) {
                                    is HistoryReconcileClaim.Claimed -> {
                                        return ScrobbleExecutionResult.Sent(
                                            TraktScrobbleResult(
                                                action = "scrobble",
                                                progressPercent = request.progressPercent,
                                                historyEntryRecorded = true,
                                                alreadyRecorded = true,
                                                historyId = claimedEntry.entry.historyId,
                                            ),
                                        )
                                    }
                                    is HistoryReconcileClaim.Abort -> return claimedEntry.result
                                    HistoryReconcileClaim.AlreadyOwned -> Unit
                                }
                            }
                        }
                    }

                    // 2. Re-verify dispatch ownership and persist this attempt's send timestamp BEFORE POSTing.
                    val sendTimeMs = clockMs()
                    var currentAttempt = plan.attempt
                    val updatedAttemptForPersist = if (request.completesHistoryEntry && plan.durableRowId != null && currentAttempt != null) {
                        val updatedTimestamps = (currentAttempt.allAttemptTimestamps() + sendTimeMs).distinct().sorted()
                        currentAttempt.copy(
                            attemptTimestampsEpochMs = updatedTimestamps,
                            firstSendDeviceMs = currentAttempt.firstSendDeviceMs ?: sendTimeMs,
                            unresolvedConflict = false,
                            conflictWatchedAtEpochMs = null,
                            conflictExpiresAtEpochMs = null,
                            conflictParked = false,
                        ).also { currentAttempt = it }
                    } else {
                        null
                    }
                    checkScrobbleDispatchOwnershipInActor(
                        plan = plan,
                        completesHistoryEntry = request.completesHistoryEntry,
                        persistSendAttempt = updatedAttemptForPersist,
                    )?.let { return it }

                    // 3. Send POST /scrobble/* using ONLY the bound session's credentials!
                    postSentAtMs = sendTimeMs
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
                                when (
                                    val claimedEntry = claimFirstUnconsumedHistoryAndCompletePlay(
                                        plan = plan,
                                        activeScope = activeScope,
                                        scopedCompletionKey = scopedCompletionKey,
                                        candidates = exactMatches,
                                    )
                                ) {
                                    is HistoryReconcileClaim.Claimed ->
                                        return ScrobbleExecutionResult.Sent(result.copy(historyId = claimedEntry.entry.historyId))
                                    is HistoryReconcileClaim.Abort -> return claimedEntry.result
                                    HistoryReconcileClaim.AlreadyOwned -> Unit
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
                } catch (e: Exception) {
                    val errorCode = (e as? TraktApiException)?.errorCode ?: "trakt_scrobble_network_error"
                    if (!request.completesHistoryEntry) {
                        return ScrobbleExecutionResult.Skipped(errorCode)
                    }
                    runActorNonCancellable {
                        if (readTraktSessionInActor().key == plan.session.key && plan.durableRowId != null) {
                            postSentAtMs?.let { sentAt ->
                                recordFirstResponseInActor(
                                    durableRowId = plan.durableRowId,
                                    sendTimeMs = sentAt,
                                    serverDateEpochMs = (e as? TraktApiException)?.serverDateEpochMs,
                                )
                            }
                            database.offlineMutationDao().recordFailure(plan.durableRowId, errorCode)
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

        /**
         * Re-checks bound Trakt + Stremio ownership in the actor before history lookup or
         * scrobble POST, dropping a foreign viewer's durable row without sending and
         * atomically persisting [persistSendAttempt] when ready to POST.
         */
        private suspend fun checkScrobbleDispatchOwnershipInActor(
            plan: ScrobbleClaim.Claimed,
            completesHistoryEntry: Boolean,
            persistSendAttempt: DurableScrobbleAttempt? = null,
        ): ScrobbleExecutionResult? = runActorNonCancellable {
            when (
                verifyTraktMutationOwnershipInActor(
                    expectedTraktKey = plan.session.key,
                    expectedStremioUserId = plan.stremioUserId,
                )
            ) {
                TraktDispatchOwnership.TraktSessionChanged -> {
                    if (completesHistoryEntry) {
                        ScrobbleExecutionResult.QueuedOffline(plan.playId)
                    } else {
                        ScrobbleExecutionResult.Skipped("trakt_session_changed")
                    }
                }
                TraktDispatchOwnership.CredentialsUnreadable -> {
                    if (completesHistoryEntry) {
                        ScrobbleExecutionResult.QueuedOffline(plan.playId)
                    } else {
                        ScrobbleExecutionResult.Skipped("credentials_unreadable")
                    }
                }
                TraktDispatchOwnership.DroppedOtherAccount -> {
                    if (plan.durableRowId != null) {
                        database.offlineMutationDao().deleteById(plan.durableRowId)
                    }
                    ScrobbleExecutionResult.Skipped(DROPPED_OTHER_ACCOUNT_REASON)
                }
                TraktDispatchOwnership.Ready -> {
                    if (completesHistoryEntry && plan.durableRowId != null) {
                        val existing = database.offlineMutationDao().findById(plan.durableRowId)
                            ?: return@runActorNonCancellable ScrobbleExecutionResult.Skipped("stale_queued_row")
                        if (persistSendAttempt != null) {
                            database.offlineMutationDao().updatePayloadAndAttempt(
                                id = plan.durableRowId,
                                payloadJson = json.encodeToString(DurableScrobbleAttempt.serializer(), persistSendAttempt),
                                attemptCount = existing.attemptCount + 1,
                            )
                        }
                    }
                    null
                }
            }
        }

        /**
         * After the first POST of a STOP fails, records that response's Trakt `Date` header (null
         * when no response arrived). Only the first attempt's response counts; later attempts never
         * move the history lower bound.
         */
        private suspend fun recordFirstResponseInActor(
            durableRowId: Long,
            sendTimeMs: Long,
            serverDateEpochMs: Long?,
        ) {
            val row = database.offlineMutationDao().findById(durableRowId) ?: return
            val attempt = decodeDurableScrobbleAttempt(row.payloadJson) ?: return
            if (attempt.firstResponseRecorded || attempt.firstSendDeviceMs != sendTimeMs) return
            database.offlineMutationDao().updatePayloadAndAttempt(
                id = durableRowId,
                payloadJson = json.encodeToString(
                    DurableScrobbleAttempt.serializer(),
                    attempt.copy(firstResponseServerDateMs = serverDateEpochMs, firstResponseRecorded = true),
                ),
                attemptCount = row.attemptCount,
            )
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
            lowerBoundMs: Long,
        ): List<TraktHistoryEntry> {
            if (timestamps.isEmpty()) return emptyList()
            val mergedWindows = mergeAttemptWindows(
                timestamps = timestamps,
                beforePadMs = SCROBBLE_CLOCK_SKEW_MS,
                afterPadMs = SCROBBLE_HISTORY_RECONCILE_WINDOW_MS,
            )
            val allCandidates = mutableListOf<TraktHistoryEntry>()
            for ((winStart, winEnd) in mergedWindows) {
                if (winEnd < lowerBoundMs) continue
                val entries = traktClient.getHistory(
                    credentials = creds,
                    accessToken = accessToken,
                    mediaType = request.mediaType,
                    itemIds = request.ids,
                    startAtEpochMs = maxOf(winStart, lowerBoundMs),
                    endAtEpochMs = winEnd,
                    limit = 100,
                )
                allCandidates.addAll(entries)
            }
            return allCandidates
                .distinctBy { it.historyId }
                .filter { entry ->
                    matchesHistoryEntry(request, entry) &&
                        entry.watchedAtEpochMs >= lowerBoundMs &&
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
         * Atomically re-verifies bound Trakt + Stremio ownership inside the actor before claiming
         * the first unconsumed history ID from [candidates] (sorted closest-first). A viewer switch
         * during history lookup drops the foreign durable row with zero history claim or completion.
         */
        private suspend fun claimFirstUnconsumedHistoryAndCompletePlay(
            plan: ScrobbleClaim.Claimed,
            activeScope: String,
            scopedCompletionKey: String,
            candidates: List<TraktHistoryEntry>,
        ): HistoryReconcileClaim = runActorNonCancellable {
            when (
                verifyTraktMutationOwnershipInActor(
                    expectedTraktKey = plan.session.key,
                    expectedStremioUserId = plan.stremioUserId,
                )
            ) {
                TraktDispatchOwnership.TraktSessionChanged,
                TraktDispatchOwnership.CredentialsUnreadable,
                -> return@runActorNonCancellable HistoryReconcileClaim.Abort(
                    ScrobbleExecutionResult.QueuedOffline(plan.playId),
                )
                TraktDispatchOwnership.DroppedOtherAccount -> {
                    plan.durableRowId?.let { database.offlineMutationDao().deleteById(it) }
                    return@runActorNonCancellable HistoryReconcileClaim.Abort(
                        ScrobbleExecutionResult.Skipped(DROPPED_OTHER_ACCOUNT_REASON),
                    )
                }
                TraktDispatchOwnership.Ready -> Unit
            }
            if (plan.durableRowId != null && database.offlineMutationDao().findById(plan.durableRowId) == null) {
                return@runActorNonCancellable HistoryReconcileClaim.Abort(
                    ScrobbleExecutionResult.Skipped("stale_queued_row"),
                )
            }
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
                            playId = plan.playId,
                            consumedAtMs = now,
                        ),
                    )
                    database.completedScrobbleDao().insert(
                        CompletedScrobbleEntity(scopedCompletionKey, now),
                    )
                    plan.durableRowId?.let { database.offlineMutationDao().deleteById(it) }
                }
                return@runActorNonCancellable HistoryReconcileClaim.Claimed(candidate)
            }
            HistoryReconcileClaim.AlreadyOwned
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
                stampUnknownOwnerIntentsInActor(currentOwner ?: prevUserId ?: "")
                clearStremioLocalDataInActor()
            }

            stremioSessionGen++
            credentialsStore.saveStremioSession(authKey, user)
            stremioStartupValidated = true
            stremioOwnerInMemory = user.id
            stremioOwnerKnown = true
            database.syncMetadataDao().upsert(
                SyncMetadataEntity(KEY_STREMIO_DATA_OWNER, user.id, clockMs()),
            )
            notifyAccountChangedInActor()
            true
        }

        override suspend fun signOutStremio() {
            val (persisted, authKeyToRevoke) = runActorNonCancellable {
                val key = credentialsStore.getStremioAuthKey()
                // Clear the stored session first: if that does not persist, change nothing.
                val currentOwner = database.syncMetadataDao().get(KEY_STREMIO_DATA_OWNER)?.value
                if (!credentialsStore.clearStremioSession()) return@runActorNonCancellable false to null
                stampUnknownOwnerIntentsInActor(currentOwner ?: "", invalidateDeferredWatchlist = true)
                stremioSessionGen++
                stremioStartupValidated = true
                stremioOwnerInMemory = null
                stremioOwnerKnown = true
                clearStremioLocalDataInActor()
                notifyAccountChangedInActor()
                true to key
            }
            if (!persisted) throw CredentialsNotPersistedException("stremio_sign_out")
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
            val persisted = runActorNonCancellable {
                // Clear the stored token first: if that does not persist, change nothing.
                if (!credentialsStore.clearTraktToken()) return@runActorNonCancellable false
                traktSessionGen++
                clearTraktLocalDataInActor()
                notifyAccountChangedInActor()
                true
            }
            if (!persisted) throw CredentialsNotPersistedException("trakt_disconnect")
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
            var rejected = 0

            val connectedKey = (snap.traktSession as? TraktSessionState.Connected)?.key
            val scrobbleRepo = scrobble as DefaultTraktScrobbleRepository
            // Watchlist intents go to Trakt strictly in queue order: once one stays queued, later
            // ones stay queued behind it (counted as failed) instead of overtaking it.
            var watchlistQueueBlocked = false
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
                            // D-6: a parked row of another Stremio account is dropped, not kept.
                            val dropped = runActorNonCancellable {
                                val ownerSnap = currentIntentOwnerSnapshotInActor()
                                if (ownerSnap.known && attempt.stremioOwnerKnown && attempt.stremioUserId != ownerSnap.userId) {
                                    database.offlineMutationDao().deleteById(entity.id)
                                    true
                                } else {
                                    false
                                }
                            }
                            if (dropped) {
                                droppedAsStale++
                                continue
                            }
                            // Should Fix #8: Parked unresolved 409 stays visible in offline_mutations
                            // without issuing repeated history GETs on every flush.
                            skipped++
                            continue
                        }
                        when (
                            val replay = scrobbleRepo.executeScrobble(
                                request = attempt.request,
                                expectedAccountScope = entity.accountScope,
                                existingDurableRowId = entity.id,
                            )
                        ) {
                            is ScrobbleExecutionResult.Sent -> succeeded++
                            is ScrobbleExecutionResult.Skipped ->
                                if (replay.reason == DROPPED_OTHER_ACCOUNT_REASON) droppedAsStale++ else skipped++
                            is ScrobbleExecutionResult.QueuedOffline -> failed++
                        }
                    }

                    OfflineMutationTypes.TRAKT_WATCHLIST_ADD,
                    OfflineMutationTypes.TRAKT_WATCHLIST_REMOVE,
                    OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE,
                    -> {
                        if (connectedKey == null) {
                            droppedAsStale++
                            continue
                        }
                        if (watchlistQueueBlocked) {
                            failed++
                            continue
                        }
                        val sendResult = if (entity.mutationType == OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE) {
                            replayDeferredWatchlistToggle(
                                expectedTraktKey = connectedKey,
                                entity = entity,
                            )
                        } else {
                            sendTraktWatchlistMutationForItem(
                                expectedTraktKey = connectedKey,
                                dedupeKey = entity.dedupeKey,
                                expectedRowId = entity.id,
                                reportActiveToggleOutcome = false,
                            )
                        }
                        when (sendResult) {
                            TraktMutationSendResult.SUCCEEDED -> succeeded++
                            TraktMutationSendResult.QUEUED_OFFLINE -> {
                                failed++
                                watchlistQueueBlocked = true
                            }
                            TraktMutationSendResult.UNMATCHED -> skipped++
                            is TraktMutationSendResult.Rejected -> rejected++
                            TraktMutationSendResult.SESSION_CHANGED -> {
                                droppedAsStale++
                                watchlistQueueBlocked = true
                            }
                            TraktMutationSendResult.ALREADY_HANDLED -> alreadyHandled++
                            TraktMutationSendResult.DROPPED_OTHER_ACCOUNT -> droppedAsStale++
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
                rejected = rejected,
            )
        }
    }

    companion object {
        const val DEFAULT_CATALOG_CACHE_TTL_MS = 15L * 60L * 1000L
        const val DEFAULT_META_CACHE_TTL_MS = 6L * 60L * 60L * 1000L
        const val DEFAULT_RATINGS_CACHE_TTL_MS = 24L * 60L * 60L * 1000L
        const val DEFAULT_PROGRESS_SYNC_INTERVAL_MS = 30L * 1000L
        private const val SCROBBLE_HISTORY_RECONCILE_WINDOW_MS = 10L * 60L * 1000L
        private const val SCROBBLE_CLOCK_SKEW_MS = 60L * 1000L
        private const val CONFLICT_HISTORY_QUERY_PAD_MS = 60L * 1000L
        private const val DEFAULT_CONFLICT_PARK_DURATION_MS = 24L * 60L * 60L * 1000L
        private const val TYPE_CONFLICT = "type_conflict"
        private const val UNMAPPED_FOR_TRAKT = "unmapped_for_trakt"
        private const val EPISODE_ORDER_RETRY_SPACING_MS = 60_000L
        private const val DROPPED_OTHER_ACCOUNT_REASON = "stremio_account_changed"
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
                LibraryWriteResult.PlaySessionClosed -> return WatchlistToggleResult.NotSaved("play_session_closed")
                is LibraryWriteResult.NotSaved -> return WatchlistToggleResult.NotSaved(stremioResult.reason)
            }
            return when (traktSendResult) {
                null,
                TraktMutationSendResult.SUCCEEDED,
                TraktMutationSendResult.ALREADY_HANDLED,
                -> WatchlistToggleResult.Synced
                TraktMutationSendResult.QUEUED_OFFLINE -> WatchlistToggleResult.QueuedOffline
                TraktMutationSendResult.UNMATCHED -> WatchlistToggleResult.UnmatchedOnTrakt(itemId)
                is TraktMutationSendResult.Rejected -> WatchlistToggleResult.RejectedByTrakt(itemId, traktSendResult.reason)
                TraktMutationSendResult.SESSION_CHANGED,
                TraktMutationSendResult.DROPPED_OTHER_ACCOUNT,
                -> WatchlistToggleResult.SessionChanged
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
            defaultTraktClientId: String = "",
            mdbListApiKey: String = "",
        ): DefaultVelvetDataClient = processInstances.computeIfAbsent(VelvetDataDatabase.DB_NAME) {
            val appContext = context.applicationContext
            DefaultVelvetDataClient(
                database = VelvetDataDatabase.create(appContext),
                credentialsStore = SecureCredentialsStore(appContext),
                defaultTraktClientId = defaultTraktClientId,
                mdbListApiKey = mdbListApiKey,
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
            mdbListClient: MdbListClient = MdbListClient(),
            remoteServerClient: RemoteStreamingServerClient = RemoteStreamingServerClient(),
            defaultTraktClientId: String = "",
            mdbListApiKey: String = "",
            clockMs: () -> Long = System::currentTimeMillis,
            catalogCacheTtlMs: Long = DEFAULT_CATALOG_CACHE_TTL_MS,
            metaCacheTtlMs: Long = DEFAULT_META_CACHE_TTL_MS,
            ratingsCacheTtlMs: Long = DEFAULT_RATINGS_CACHE_TTL_MS,
            progressSyncIntervalMs: Long = DEFAULT_PROGRESS_SYNC_INTERVAL_MS,
            onBeforeDirectTraktWatchlistSend: (suspend () -> Unit)? = null,
            onBeforeDeferredToggleExecution: (suspend () -> Unit)? = null,
            onEpisodeOrderFetchDecidedForTesting: (suspend () -> Unit)? = null,
        ): DefaultVelvetDataClient = DefaultVelvetDataClient(
            database = database,
            credentialsStore = credentialsStore,
            addonClient = addonClient,
            accountClient = accountClient,
            traktClient = traktClient,
            mdbListClient = mdbListClient,
            remoteServerClient = remoteServerClient,
            defaultTraktClientId = defaultTraktClientId,
            mdbListApiKey = mdbListApiKey,
            clockMs = clockMs,
            catalogCacheTtlMs = catalogCacheTtlMs,
            metaCacheTtlMs = metaCacheTtlMs,
            ratingsCacheTtlMs = ratingsCacheTtlMs,
            progressSyncIntervalMs = progressSyncIntervalMs,
            onBeforeDirectTraktWatchlistSend = onBeforeDirectTraktWatchlistSend,
            onBeforeDeferredToggleExecution = onBeforeDeferredToggleExecution,
            onEpisodeOrderFetchDecidedForTesting = onEpisodeOrderFetchDecidedForTesting,
        )

        internal fun clearInstancesForTesting() {
            processInstances.values.forEach { it.closeActor() }
            processInstances.clear()
        }

        private val TRAKT_RATING_IMDB_ID = Regex("^tt[0-9]{7,}$")

        private fun sha256Hex(input: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(input.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}
