package com.velvet.core.data

import android.content.Context
import androidx.room.withTransaction
import com.velvet.core.model.AccountState
import com.velvet.core.model.AddonDescriptor
import com.velvet.core.model.AddonManifest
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
 *   constructor is `internal` so callers always share one serialized state actor.
 * - One single-threaded serialized state actor (`Channel`-fed coroutine on `Dispatchers.IO.limitedParallelism(1)`)
 *   that owns all mutations to credentials, Room tables, offline queues, mirrors, and session generations.
 *   Network calls always execute outside the actor with an immutable session snapshot and re-validate
 *   session/row versions inside the actor before committing; gate claim/release steps run under
 *   [NonCancellable] so caller cancellation (e.g., `viewModelScope`) never strands waiters.
 * - Pure Kotlin [StremioAddonClient], [StremioAccountClient], [TraktClient], and [RemoteStreamingServerClient].
 * - Cache-first Room storage ([VelvetDataDatabase]) and fail-closed AndroidKeyStore credentials ([SecureCredentialsStore]).
 */
class DefaultVelvetDataClient private constructor(
    private val database: VelvetDataDatabase,
    private val credentialsStore: SecureCredentialsStore,
    private val addonClient: StremioAddonClient = StremioAddonClient(),
    private val accountClient: StremioAccountClient = StremioAccountClient(),
    private val traktClient: TraktClient = TraktClient(),
    private val remoteServerClient: RemoteStreamingServerClient = RemoteStreamingServerClient(),
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val catalogCacheTtlMs: Long = DEFAULT_CATALOG_CACHE_TTL_MS,
    private val metaCacheTtlMs: Long = DEFAULT_META_CACHE_TTL_MS,
    private val progressSyncIntervalMs: Long = DEFAULT_PROGRESS_SYNC_INTERVAL_MS,
) : VelvetDataClient {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val actorDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val actorJob = SupervisorJob()
    private val actorScope = CoroutineScope(actorJob + actorDispatcher)
    private val commandChannel = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    // Actor-owned state (accessed EXCLUSIVELY inside `runActor` / `runActorNonCancellable`):
    private var startupValidated: Boolean = false
    private var stremioSessionGen: Long = 0L
    private var traktSessionGen: Long = 0L
    private var watchlistMutationEpoch: Long = 0L
    private val recentWatchlistMutations = mutableMapOf<String, Long>()
    private val lastPlaybackPositions = mutableMapOf<String, Long>()
    private val explicitlyMarkedWatchedInPlay = mutableSetOf<String>()
    private val lastProgressPushAttemptMs = mutableMapOf<String, Long>()
    private val inFlightLibraryPushes = mutableMapOf<String, CompletableDeferred<Unit>>()
    private val inFlightScrobbles = mutableMapOf<String, CompletableDeferred<Unit>>()
    private val inFlightTraktWatchlistOps = mutableMapOf<String, CompletableDeferred<Unit>>()
    private var inFlightTraktRefresh: Pair<TraktSessionKey, CompletableDeferred<TraktRefreshOutcome>>? = null

    private val accountRevision = MutableStateFlow(0L)

    init {
        actorScope.launch {
            for (cmd in commandChannel) {
                cmd()
            }
        }
    }

    internal fun closeActor() {
        actorJob.cancel()
        commandChannel.close()
    }

    private suspend fun <T> runActor(block: suspend () -> T): T {
        val deferred = CompletableDeferred<T>()
        commandChannel.send {
            try {
                ensureStartupValidatedInActor()
                deferred.complete(block())
            } catch (t: Throwable) {
                deferred.completeExceptionally(t)
            }
        }
        return deferred.await()
    }

    /**
     * Runs an actor command without cancellation so gate claims and releases always complete
     * atomically and never strand waiters when a caller coroutine cancels (e.g., `viewModelScope`).
     */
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

    @Serializable
    private data class PendingLibraryMergePayload(
        val localItem: StremioLibraryItem,
        val localWatchIncrements: Int = 0,
        val localElapsedMs: Long = 0L,
    )

    private data class LibraryPushBatchResult(
        val pushedCount: Int,
        val failedCount: Int,
        val acknowledged: Boolean,
    )

    private sealed interface RemoteLibraryLookupResult {
        data object LocalPresentOrSignedOut : RemoteLibraryLookupResult
        data class Fetched(val remoteItem: StremioLibraryItem?) : RemoteLibraryLookupResult
        data object NetworkFailed : RemoteLibraryLookupResult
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
            val consumedHistoryKeys: Set<String>,
        ) : ScrobbleClaim
    }

    /**
     * Validates credential pairs and Room ownership metadata on startup before exposing data or
     * replaying queues so torn credentials or mismatched Room state across restarts are cleaned atomically.
     */
    private suspend fun ensureStartupValidatedInActor() {
        if (startupValidated) return
        startupValidated = true

        // 1. Validate Stremio credentials pair & Room ownership
        val stremioKey = credentialsStore.getStremioAuthKey()
        val stremioUser = credentialsStore.getStremioUser()
        val roomStremioOwner = database.syncMetadataDao().get(KEY_STREMIO_DATA_OWNER)?.value
        if ((stremioKey == null) != (stremioUser == null)) {
            credentialsStore.clearStremioSession()
            clearStremioLocalDataInActor()
        } else if (stremioUser != null) {
            if (roomStremioOwner != null && roomStremioOwner != stremioUser.id) {
                clearStremioLocalDataInActor()
            }
            val activeScope = "stremio:${stremioUser.id}"
            val foreignStremio = database.offlineMutationDao().getAllPending()
                .filter { it.mutationType in OfflineMutationTypes.STREMIO_TYPES && it.accountScope != activeScope }
            for (row in foreignStremio) {
                database.offlineMutationDao().deleteById(row.id)
            }
            database.syncMetadataDao().upsert(
                SyncMetadataEntity(KEY_STREMIO_DATA_OWNER, stremioUser.id, clockMs()),
            )
        } else if (roomStremioOwner != null) {
            clearStremioLocalDataInActor()
        }

        // 2. Validate Trakt credentials pair & Room ownership
        val traktToken = credentialsStore.getTraktToken()
        val traktAccountId = credentialsStore.getTraktAccountId()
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
            database.offlineMutationDao().deleteByMutationTypes(OfflineMutationTypes.STREMIO_TYPES)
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

    private fun mergePendingPlaybackOntoRemote(
        remoteItem: StremioLibraryItem,
        pending: PendingLibraryMergePayload,
        now: Long,
    ): StremioLibraryItem {
        val local = pending.localItem
        val mergedTimesWatched = maxOf(
            remoteItem.state.timesWatched + pending.localWatchIncrements,
            local.state.timesWatched,
        )
        val mergedOverall = maxOf(
            remoteItem.state.overallTimeWatchedMs + pending.localElapsedMs,
            local.state.overallTimeWatchedMs,
        )
        return remoteItem.copy(
            name = remoteItem.name.ifBlank { local.name },
            poster = remoteItem.poster ?: local.poster,
            mtimeEpochMs = maxOf(now, remoteItem.mtimeEpochMs + 1L, local.mtimeEpochMs),
            state = remoteItem.state.copy(
                lastWatchedEpochMs = maxOf(
                    remoteItem.state.lastWatchedEpochMs ?: 0L,
                    local.state.lastWatchedEpochMs ?: 0L,
                ).takeIf { it > 0L },
                timeWatchedMs = maxOf(remoteItem.state.timeWatchedMs, local.state.timeWatchedMs),
                timeOffsetMs = local.state.timeOffsetMs,
                overallTimeWatchedMs = mergedOverall,
                timesWatched = mergedTimesWatched,
                flaggedWatched = maxOf(remoteItem.state.flaggedWatched, local.state.flaggedWatched),
                durationMs = if (local.state.durationMs > 0L) local.state.durationMs else remoteItem.state.durationMs,
                videoId = local.state.videoId ?: remoteItem.state.videoId,
                watchedBitfield = local.state.watchedBitfield ?: remoteItem.state.watchedBitfield,
            ),
        )
    }

    /**
     * Persists a library update in Room and queues either `STREMIO_LIBRARY_PUT` (when remote state
     * is known/seeded) or `STREMIO_LIBRARY_MERGE_PENDING` (when offline on a local cache miss, so
     * we never overwrite a remotely bookmarked title with `removed = true`).
     * Returns `true` when safe to push via `datastorePut` immediately.
     */
    private suspend fun persistLibraryItemInActor(
        session: StremioSessionSnapshot,
        updated: StremioLibraryItem,
        velvetAddedMirror: Boolean,
        mirrorTraktAccountScope: String?,
        mirrorMatchedIdsJson: String?,
        deferUntilRemoteMerge: Boolean = false,
        addedWatchIncrements: Int = 0,
        addedElapsedMs: Long = 0L,
    ): Boolean {
        var canPushPut = false
        database.withTransaction {
            database.libraryItemDao().upsert(
                updated.toEntity(
                    velvetAddedMirror = velvetAddedMirror,
                    mirrorTraktAccountScope = mirrorTraktAccountScope,
                    mirrorMatchedIdsJson = mirrorMatchedIdsJson,
                ),
            )
            if (session.isSignedIn) {
                val scope = session.accountScope!!
                val existingPendingMerge = database.offlineMutationDao().findByDedupeKey(
                    accountScope = scope,
                    mutationType = OfflineMutationTypes.STREMIO_LIBRARY_MERGE_PENDING,
                    dedupeKey = updated.id,
                )
                if (deferUntilRemoteMerge || existingPendingMerge != null) {
                    val prev = existingPendingMerge?.let {
                        runCatching { json.decodeFromString(PendingLibraryMergePayload.serializer(), it.payloadJson) }.getOrNull()
                    }
                    val nextPayload = PendingLibraryMergePayload(
                        localItem = updated,
                        localWatchIncrements = (prev?.localWatchIncrements ?: 0) + addedWatchIncrements,
                        localElapsedMs = (prev?.localElapsedMs ?: 0L) + addedElapsedMs,
                    )
                    database.offlineMutationDao().enqueueReplacingDedupe(
                        OfflineMutationEntity(
                            accountScope = scope,
                            mutationType = OfflineMutationTypes.STREMIO_LIBRARY_MERGE_PENDING,
                            dedupeKey = updated.id,
                            payloadJson = json.encodeToString(PendingLibraryMergePayload.serializer(), nextPayload),
                            createdAtMs = clockMs(),
                        ),
                    )
                    canPushPut = false
                } else {
                    database.offlineMutationDao().enqueueReplacingDedupe(
                        OfflineMutationEntity(
                            accountScope = scope,
                            mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                            dedupeKey = updated.id,
                            payloadJson = json.encodeToString(StremioLibraryItem.serializer(), updated),
                            createdAtMs = clockMs(),
                        ),
                    )
                    canPushPut = true
                }
            }
        }
        return canPushPut
    }

    /**
     * When signed in to Stremio and [itemId] is missing from Room, fetches the remote library row
     * outside the actor so playback never overwrites a remotely bookmarked movie with `removed = true`.
     */
    private suspend fun lookupRemoteLibraryRowIfLocalMiss(
        itemId: String,
    ): Pair<StremioSessionSnapshot, RemoteLibraryLookupResult> {
        val (session, isLocalMiss) = runActor {
            val s = readStremioSessionInActor()
            val missing = s.isSignedIn && database.libraryItemDao().getById(itemId) == null
            s to missing
        }
        if (!isLocalMiss) {
            return session to RemoteLibraryLookupResult.LocalPresentOrSignedOut
        }
        val result = try {
            val remote = accountClient.getLibraryItems(session.authKey!!, ids = listOf(itemId), all = false)
                .firstOrNull { it.id == itemId }
            RemoteLibraryLookupResult.Fetched(remote)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            RemoteLibraryLookupResult.NetworkFailed
        }
        return session to result
    }

    /**
     * Applies only those pending episode intents whose `videoId` is present in [orderedVideoIds],
     * deleting ONLY the applied intent keys and keeping unapplied intents intact until full metadata arrives.
     */
    private suspend fun applyPendingEpisodeIntentsInActor(
        itemId: String,
        orderedVideoIds: List<String>,
    ): Pair<StremioSessionSnapshot, Boolean> {
        val session = readStremioSessionInActor()
        val scope = session.accountScope ?: LOCAL_ACCOUNT_SCOPE
        if (orderedVideoIds.isEmpty()) return session to false
        val intents = database.pendingEpisodeWatchIntentDao().getForItem(scope, itemId)
        val applicable = intents.filter { orderedVideoIds.contains(it.videoId) }
        if (applicable.isEmpty()) return session to false

        val now = clockMs()
        val existingEntity = database.libraryItemDao().getById(itemId)
        var item = existingEntity?.toDomain() ?: StremioLibraryItem(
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
        database.withTransaction {
            database.libraryItemDao().upsert(
                item.toEntity(
                    velvetAddedMirror = existingEntity?.velvetAddedMirror ?: false,
                    mirrorTraktAccountScope = existingEntity?.mirrorTraktAccountScope,
                    mirrorMatchedIdsJson = existingEntity?.mirrorMatchedIdsJson,
                ),
            )
            for (appliedIntent in applicable) {
                database.pendingEpisodeWatchIntentDao().deleteByKey(appliedIntent.compositeKey)
            }
            if (session.isSignedIn) {
                database.offlineMutationDao().enqueueReplacingDedupe(
                    OfflineMutationEntity(
                        accountScope = session.accountScope!!,
                        mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                        dedupeKey = item.id,
                        payloadJson = json.encodeToString(StremioLibraryItem.serializer(), item),
                        createdAtMs = now,
                    ),
                )
            }
        }
        return session to true
    }

    // --- Cancellation-safe Trakt token refresh (plan in actor -> HTTP outside -> validate & save in actor) ---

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
                        TraktRefreshOutcome.Cancelled -> {
                            // Leader was cancelled before finishing; loop to re-check or take over refresh!
                            continue
                        }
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

    // --- Cancellation-safe unified Stremio `datastorePut` pusher (single-item, bulk sync, offline replay) ---

    private suspend fun pushStremioLibraryItems(
        expectedSession: StremioSessionSnapshot,
        targetIds: Set<String>,
        recordFailuresInQueue: Boolean = false,
    ): LibraryPushBatchResult {
        if (targetIds.isEmpty() || !expectedSession.isSignedIn) {
            return LibraryPushBatchResult(0, 0, acknowledged = false)
        }
        val sortedIds = targetIds.sorted()
        val myGate = CompletableDeferred<Unit>()
        var claimedIds: List<String> = emptyList()

        try {
            var toSend: List<Pair<OfflineMutationEntity, StremioLibraryItem>> = emptyList()
            while (true) {
                var waitOn: CompletableDeferred<Unit>? = null
                var batch: List<Pair<OfflineMutationEntity, StremioLibraryItem>>? = null
                runActorNonCancellable {
                    val current = readStremioSessionInActor()
                    if (current.key != expectedSession.key || !current.isSignedIn) {
                        batch = emptyList()
                        return@runActorNonCancellable
                    }
                    val busyId = sortedIds.firstOrNull { it in inFlightLibraryPushes }
                    if (busyId != null) {
                        waitOn = inFlightLibraryPushes[busyId]
                        return@runActorNonCancellable
                    }
                    for (id in sortedIds) {
                        inFlightLibraryPushes[id] = myGate
                    }
                    claimedIds = sortedIds
                    val scope = current.accountScope!!
                    val collected = mutableListOf<Pair<OfflineMutationEntity, StremioLibraryItem>>()
                    for (id in sortedIds) {
                        val row = database.offlineMutationDao().findByDedupeKey(
                            accountScope = scope,
                            mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                            dedupeKey = id,
                        ) ?: continue
                        val decoded = runCatching {
                            json.decodeFromString(StremioLibraryItem.serializer(), row.payloadJson)
                        }.getOrNull() ?: continue
                        collected.add(row to decoded)
                    }
                    batch = collected
                }
                if (waitOn != null) {
                    waitOn!!.await()
                    continue
                }
                toSend = batch.orEmpty()
                break
            }

            currentCoroutineContext().ensureActive()

            if (toSend.isEmpty()) {
                return LibraryPushBatchResult(0, 0, acknowledged = true)
            }

            var errorCode: String? = null
            val ack = try {
                accountClient.putLibraryItems(expectedSession.authKey!!, toSend.map { it.second })
            } catch (e: CancellationException) {
                throw e
            } catch (e: StremioAccountException) {
                errorCode = e.errorCode
                false
            } catch (_: Exception) {
                errorCode = "datastore_put_error"
                false
            }

            return runActorNonCancellable {
                val current = readStremioSessionInActor()
                if (current.key != expectedSession.key) {
                    return@runActorNonCancellable LibraryPushBatchResult(0, 0, acknowledged = false)
                }
                if (ack) {
                    for ((row, _) in toSend) {
                        database.offlineMutationDao().deleteById(row.id)
                    }
                    LibraryPushBatchResult(pushedCount = toSend.size, failedCount = 0, acknowledged = true)
                } else {
                    if (recordFailuresInQueue) {
                        val err = errorCode ?: "datastore_put_unacknowledged"
                        for ((row, _) in toSend) {
                            database.offlineMutationDao().recordFailure(row.id, err)
                        }
                    }
                    LibraryPushBatchResult(pushedCount = 0, failedCount = toSend.size, acknowledged = false)
                }
            }
        } finally {
            if (claimedIds.isNotEmpty()) {
                runActorNonCancellable {
                    for (id in claimedIds) {
                        if (inFlightLibraryPushes[id] === myGate) {
                            inFlightLibraryPushes.remove(id)
                        }
                    }
                }
                myGate.complete(Unit)
            }
        }
    }

    // --- Cancellation-safe unified ordered Trakt watchlist sender (direct toggles + replay) ---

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
        // Do not roll back or delete if a newer toggle already superseded this row!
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

    /**
     * Single ordered per-(account, item) Trakt watchlist mutation sender shared by `toggleWatchlist`,
     * `flushTraktWatchlistMutationsForCurrentAccount`, and `flushOfflineQueue`.
     * Always re-reads the live row inside the actor before sending and validates the row id before
     * applying any response, preventing stale ADDs from overtaking newer REMOVEs.
     */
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
                        // A newer toggle superseded this row while HTTP was in flight; do not touch the newer row.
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
                val addon: AddonDescriptor,
                val now: Long,
            )

            val plan = runActor {
                val now = clockMs()
                val session = readStremioSessionInActor()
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
                val addon = getInstalledAddonsInActor().firstOrNull { it.transportUrl == ref.transportUrl }
                    ?: AddonDescriptor(
                        transportUrl = ref.transportUrl,
                        manifest = AddonManifest(
                            id = ref.addonId,
                            version = "0.0.1",
                            name = ref.addonName,
                        ),
                    )
                CatalogPlan(session, freshCachedPage, cached, addon, now)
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
                // Never return a previous account's catalog items after sign-out or account switch!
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
                    val (session, applied) = runActor {
                        if (readStremioSessionInActor().key == plan.startSession.key) {
                            applyPendingEpisodeIntentsInActor(id, ordered)
                        } else {
                            plan.startSession to false
                        }
                    }
                    if (applied && session.isSignedIn) {
                        pushStremioLibraryItems(session, setOf(id))
                    }
                }
                return plan.freshCached
            }

            val fresh = addonClient.fetchMetaParallel(plan.addons, type, id)
            if (fresh != null) {
                val ordered = sortVideosToOrderedIds(fresh.videos)
                val (valid, session, applied) = runActor {
                    val current = readStremioSessionInActor()
                    if (current.key != plan.startSession.key) {
                        return@runActor Triple(false, current, false)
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
                    val (s, didApply) = applyPendingEpisodeIntentsInActor(id, ordered)
                    Triple(true, s, didApply)
                }
                // Never return previous account's metadata after sign-out or account switch!
                if (!valid) return null
                if (applied && session.isSignedIn) {
                    pushStremioLibraryItems(session, setOf(id))
                }
                return fresh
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

    // --- LibraryRepository ---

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
            val remoteMap = remoteItems.associateBy { it.id }

            data class MergePlan(
                val valid: Boolean,
                val toPushIds: Set<String>,
            )

            val mergePlan = runActor {
                val current = readStremioSessionInActor()
                if (current.key != startSession.key || !current.isSignedIn) {
                    return@runActor MergePlan(valid = false, toPushIds = emptySet())
                }
                val scope = current.accountScope!!
                val now = clockMs()
                val pushIds = LinkedHashSet<String>()

                // First resolve any STREMIO_LIBRARY_MERGE_PENDING rows against remoteMap so bookmarked
                // items with offline playback keep `removed = false` and remote watch counts!
                val pendingMerges = database.offlineMutationDao().getPendingForAccount(scope)
                    .filter { it.mutationType == OfflineMutationTypes.STREMIO_LIBRARY_MERGE_PENDING }
                val resolvedMergeIds = mutableSetOf<String>()

                database.withTransaction {
                    for (mergeRow in pendingMerges) {
                        val payload = runCatching {
                            json.decodeFromString(PendingLibraryMergePayload.serializer(), mergeRow.payloadJson)
                        }.getOrNull()
                        if (payload == null) {
                            database.offlineMutationDao().deleteById(mergeRow.id)
                            continue
                        }
                        val remote = remoteMap[payload.localItem.id]
                        val merged = if (remote != null) {
                            mergePendingPlaybackOntoRemote(remote, payload, now)
                        } else {
                            payload.localItem
                        }
                        val prev = database.libraryItemDao().getById(merged.id)
                        database.libraryItemDao().upsert(
                            merged.toEntity(
                                velvetAddedMirror = if (merged.removed) false else (prev?.velvetAddedMirror ?: false),
                                mirrorTraktAccountScope = if (merged.removed) null else prev?.mirrorTraktAccountScope,
                                mirrorMatchedIdsJson = if (merged.removed) null else prev?.mirrorMatchedIdsJson,
                            ),
                        )
                        database.offlineMutationDao().deleteById(mergeRow.id)
                        database.offlineMutationDao().enqueueReplacingDedupe(
                            OfflineMutationEntity(
                                accountScope = scope,
                                mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                                dedupeKey = merged.id,
                                payloadJson = json.encodeToString(StremioLibraryItem.serializer(), merged),
                                createdAtMs = now,
                            ),
                        )
                        resolvedMergeIds.add(merged.id)
                        pushIds.add(merged.id)
                    }

                    val localEntities = database.libraryItemDao().getAll()
                    val localMap = localEntities
                        .filter { it.id !in resolvedMergeIds }
                        .mapNotNull { e -> e.toDomain()?.let { e.id to it } }
                        .toMap()
                    val localEntityMap = localEntities.associateBy { it.id }

                    val mergeResult = LibrarySyncMerger.merge(
                        localItems = localMap,
                        remoteItems = remoteMap.filterKeys { it !in resolvedMergeIds },
                    )

                    if (mergeResult.updatedLocally.isNotEmpty()) {
                        val toStore = mergeResult.updatedLocally.map { item ->
                            val prev = localEntityMap[item.id]
                            item.toEntity(
                                velvetAddedMirror = if (item.removed) false else (prev?.velvetAddedMirror ?: false),
                                mirrorTraktAccountScope = if (item.removed) null else prev?.mirrorTraktAccountScope,
                                mirrorMatchedIdsJson = if (item.removed) null else prev?.mirrorMatchedIdsJson,
                            )
                        }
                        database.libraryItemDao().upsertAll(toStore)
                        for (wonRemote in mergeResult.updatedLocally) {
                            database.offlineMutationDao().deleteByDedupeKey(
                                accountScope = scope,
                                mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                                dedupeKey = wonRemote.id,
                            )
                        }
                    }

                    for (localWinner in mergeResult.toPushRemote) {
                        val existingRow = database.offlineMutationDao().findByDedupeKey(
                            accountScope = scope,
                            mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                            dedupeKey = localWinner.id,
                        )
                        if (existingRow == null) {
                            database.offlineMutationDao().enqueueReplacingDedupe(
                                OfflineMutationEntity(
                                    accountScope = scope,
                                    mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                                    dedupeKey = localWinner.id,
                                    payloadJson = json.encodeToString(StremioLibraryItem.serializer(), localWinner),
                                    createdAtMs = now,
                                ),
                            )
                        }
                        pushIds.add(localWinner.id)
                    }
                }
                MergePlan(valid = true, toPushIds = pushIds)
            }

            if (!mergePlan.valid) {
                return LibrarySyncOutcome(syncedRemoteCount = 0, pushedLocalCount = 0, queuedOffline = false)
            }

            val pushOutcome = if (mergePlan.toPushIds.isNotEmpty()) {
                pushStremioLibraryItems(startSession, mergePlan.toPushIds)
            } else {
                LibraryPushBatchResult(0, 0, acknowledged = true)
            }

            runActor {
                if (readStremioSessionInActor().key == startSession.key) {
                    database.syncMetadataDao().upsert(
                        SyncMetadataEntity(KEY_LAST_SYNC_MS, clockMs().toString(), clockMs()),
                    )
                    notifyAccountChangedInActor()
                }
            }

            return LibrarySyncOutcome(
                syncedRemoteCount = remoteItems.size,
                pushedLocalCount = pushOutcome.pushedCount,
                queuedOffline = mergePlan.toPushIds.isNotEmpty() && !pushOutcome.acknowledged,
            )
        }

        override suspend fun recordPlaybackProgress(
            item: MetaPreview,
            positionMs: Long,
            durationMs: Long,
            videoId: String?,
            isSeek: Boolean,
            isNewPlaySession: Boolean,
        ) {
            val (startSession, remoteLookup) = lookupRemoteLibraryRowIfLocalMiss(item.id)

            data class ProgressPlan(
                val session: StremioSessionSnapshot,
                val shouldPushNow: Boolean,
            )

            val plan = runActor {
                val now = clockMs()
                val session = readStremioSessionInActor()
                if (remoteLookup != RemoteLibraryLookupResult.LocalPresentOrSignedOut &&
                    session.key != startSession.key
                ) {
                    return@runActor ProgressPlan(session = session, shouldPushNow = false)
                }

                val existingEntity = database.libraryItemDao().getById(item.id)
                val seededRemote = if (existingEntity == null && remoteLookup is RemoteLibraryLookupResult.Fetched) {
                    remoteLookup.remoteItem
                } else {
                    null
                }
                val baseItem = existingEntity?.toDomain() ?: seededRemote
                val deferUntilRemoteMerge = existingEntity == null &&
                    remoteLookup == RemoteLibraryLookupResult.NetworkFailed

                val targetVideoId = videoId ?: baseItem?.state?.videoId ?: item.id
                val orderedVideoIds = if (item.type == "series") {
                    getOrderedVideoIdsFromCacheInActor(item.type, item.id)
                } else {
                    emptyList()
                }

                val posKey = "${item.id}|$targetVideoId"
                val switchedVideo = baseItem?.state?.videoId != null && baseItem.state.videoId != targetVideoId
                if (isNewPlaySession || switchedVideo) {
                    explicitlyMarkedWatchedInPlay.remove(posKey)
                }
                val prevPos = if (isNewPlaySession) null else lastPlaybackPositions[posKey]
                val prevState = baseItem?.state ?: LibraryItemState()

                val progressResult = LibraryProgressCalculator.applyProgress(
                    prevState = prevState,
                    previousPlaybackPositionMs = prevPos,
                    positionMs = positionMs,
                    durationMs = durationMs,
                    videoId = targetVideoId,
                    nowEpochMs = now,
                    orderedVideoIds = orderedVideoIds,
                    isSeek = isSeek,
                    isNewPlaySession = isNewPlaySession,
                )
                lastPlaybackPositions[posKey] = progressResult.lastPlaybackPositionMs

                val addedElapsed = (progressResult.state.overallTimeWatchedMs - prevState.overallTimeWatchedMs).coerceAtLeast(0L)
                val addedWatches = (progressResult.state.timesWatched - prevState.timesWatched).coerceAtLeast(0)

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

                val canPushPut = persistLibraryItemInActor(
                    session = session,
                    updated = updated,
                    velvetAddedMirror = existingEntity?.velvetAddedMirror ?: false,
                    mirrorTraktAccountScope = existingEntity?.mirrorTraktAccountScope,
                    mirrorMatchedIdsJson = existingEntity?.mirrorMatchedIdsJson,
                    deferUntilRemoteMerge = deferUntilRemoteMerge,
                    addedWatchIncrements = addedWatches,
                    addedElapsedMs = addedElapsed,
                )

                val lastAttempt = lastProgressPushAttemptMs[item.id]
                val shouldPushNow = canPushPut && (
                    progressResult.newlyCompleted ||
                        isSeek ||
                        isNewPlaySession ||
                        lastAttempt == null ||
                        (now - lastAttempt) >= progressSyncIntervalMs
                    )

                if (shouldPushNow && session.isSignedIn) {
                    lastProgressPushAttemptMs[item.id] = now
                }
                ProgressPlan(session = session, shouldPushNow = shouldPushNow)
            }

            if (plan.shouldPushNow && plan.session.isSignedIn) {
                pushStremioLibraryItems(plan.session, setOf(item.id))
            }
        }

        override suspend fun finishPlaybackSession(
            item: MetaPreview,
            positionMs: Long,
            durationMs: Long,
            videoId: String?,
        ) {
            val (startSession, remoteLookup) = lookupRemoteLibraryRowIfLocalMiss(item.id)

            val (session, canPushPut) = runActor {
                val now = clockMs()
                val currentSession = readStremioSessionInActor()
                if (remoteLookup != RemoteLibraryLookupResult.LocalPresentOrSignedOut &&
                    currentSession.key != startSession.key
                ) {
                    return@runActor currentSession to false
                }
                val existingEntity = database.libraryItemDao().getById(item.id)
                val seededRemote = if (existingEntity == null && remoteLookup is RemoteLibraryLookupResult.Fetched) {
                    remoteLookup.remoteItem
                } else {
                    null
                }
                val baseItem = existingEntity?.toDomain() ?: seededRemote
                val deferUntilRemoteMerge = existingEntity == null &&
                    remoteLookup == RemoteLibraryLookupResult.NetworkFailed

                val targetVideoId = videoId ?: baseItem?.state?.videoId ?: item.id
                val posKey = "${item.id}|$targetVideoId"

                lastPlaybackPositions.remove(posKey)
                val explicitMark = explicitlyMarkedWatchedInPlay.remove(posKey)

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

                val pushable = persistLibraryItemInActor(
                    session = currentSession,
                    updated = updated,
                    velvetAddedMirror = existingEntity?.velvetAddedMirror ?: false,
                    mirrorTraktAccountScope = existingEntity?.mirrorTraktAccountScope,
                    mirrorMatchedIdsJson = existingEntity?.mirrorMatchedIdsJson,
                    deferUntilRemoteMerge = deferUntilRemoteMerge,
                )
                if (pushable && currentSession.isSignedIn) {
                    lastProgressPushAttemptMs[item.id] = now
                }
                currentSession to pushable
            }

            if (canPushPut && session.isSignedIn) {
                pushStremioLibraryItems(session, setOf(item.id))
            }
        }

        override suspend fun markWatched(item: MetaPreview, watched: Boolean, videoId: String?) {
            if (videoId != null && videoId != item.id) {
                markEpisodeWatched(item = item, videoId = videoId, orderedVideoIds = emptyList(), watched = watched)
                return
            }

            val (startSession, remoteLookup) = lookupRemoteLibraryRowIfLocalMiss(item.id)

            val (session, canPushPut) = runActor {
                val now = clockMs()
                val currentSession = readStremioSessionInActor()
                if (remoteLookup != RemoteLibraryLookupResult.LocalPresentOrSignedOut &&
                    currentSession.key != startSession.key
                ) {
                    return@runActor currentSession to false
                }
                val existingEntity = database.libraryItemDao().getById(item.id)
                val seededRemote = if (existingEntity == null && remoteLookup is RemoteLibraryLookupResult.Fetched) {
                    remoteLookup.remoteItem
                } else {
                    null
                }
                val baseItem = existingEntity?.toDomain() ?: seededRemote
                val deferUntilRemoteMerge = existingEntity == null &&
                    remoteLookup == RemoteLibraryLookupResult.NetworkFailed

                val prevState = baseItem?.state ?: LibraryItemState()
                val targetVideoId = videoId ?: prevState.videoId ?: item.id
                val posKey = "${item.id}|$targetVideoId"

                if (watched) {
                    explicitlyMarkedWatchedInPlay.add(posKey)
                } else {
                    explicitlyMarkedWatchedInPlay.remove(posKey)
                }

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

                val pushable = persistLibraryItemInActor(
                    session = currentSession,
                    updated = updated,
                    velvetAddedMirror = existingEntity?.velvetAddedMirror ?: false,
                    mirrorTraktAccountScope = existingEntity?.mirrorTraktAccountScope,
                    mirrorMatchedIdsJson = existingEntity?.mirrorMatchedIdsJson,
                    deferUntilRemoteMerge = deferUntilRemoteMerge,
                    addedWatchIncrements = if (watched) 1 else 0,
                )
                currentSession to pushable
            }

            if (canPushPut && session.isSignedIn) {
                pushStremioLibraryItems(session, setOf(item.id))
            }
        }

        override suspend fun markEpisodeWatched(
            item: MetaPreview,
            videoId: String,
            orderedVideoIds: List<String>,
            watched: Boolean,
        ) {
            data class EpisodePlan(
                val startSession: StremioSessionSnapshot,
                val appliedImmediately: Boolean,
                val canPushPut: Boolean,
            )

            val (lookupSession, remoteLookup) = lookupRemoteLibraryRowIfLocalMiss(item.id)

            val initialPlan = runActor {
                val session = readStremioSessionInActor()
                if (remoteLookup != RemoteLibraryLookupResult.LocalPresentOrSignedOut &&
                    session.key != lookupSession.key
                ) {
                    return@runActor EpisodePlan(session, appliedImmediately = true, canPushPut = false)
                }
                val resolvedOrder = orderedVideoIds.ifEmpty {
                    getOrderedVideoIdsFromCacheInActor(item.type, item.id)
                }
                if (resolvedOrder.isNotEmpty() && resolvedOrder.contains(videoId)) {
                    val pushable = applyEpisodeToggleInActor(session, item, videoId, resolvedOrder, watched, remoteLookup)
                    EpisodePlan(startSession = session, appliedImmediately = true, canPushPut = pushable)
                } else {
                    EpisodePlan(startSession = session, appliedImmediately = false, canPushPut = false)
                }
            }

            if (initialPlan.appliedImmediately) {
                if (initialPlan.canPushPut && initialPlan.startSession.isSignedIn) {
                    pushStremioLibraryItems(initialPlan.startSession, setOf(item.id))
                }
                return
            }

            val fetchedOrder = try {
                meta.getMeta(item.type, item.id)?.let { sortVideosToOrderedIds(it.videos) }.orEmpty()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }

            val shouldPush = runActor {
                val current = readStremioSessionInActor()
                if (current.key != initialPlan.startSession.key) {
                    return@runActor false
                }
                val finalOrder = fetchedOrder.ifEmpty { getOrderedVideoIdsFromCacheInActor(item.type, item.id) }
                if (finalOrder.isNotEmpty() && finalOrder.contains(videoId)) {
                    applyEpisodeToggleInActor(current, item, videoId, finalOrder, watched, remoteLookup)
                } else {
                    val now = clockMs()
                    val scope = current.accountScope ?: LOCAL_ACCOUNT_SCOPE
                    val posKey = "${item.id}|$videoId"
                    if (watched) {
                        explicitlyMarkedWatchedInPlay.add(posKey)
                    } else {
                        explicitlyMarkedWatchedInPlay.remove(posKey)
                    }
                    database.pendingEpisodeWatchIntentDao().upsert(
                        PendingEpisodeWatchIntentEntity(
                            compositeKey = "$scope|${item.id}|$videoId",
                            accountScope = scope,
                            itemId = item.id,
                            itemType = item.type,
                            itemName = item.name,
                            videoId = videoId,
                            watched = watched,
                            updatedAtMs = now,
                        ),
                    )
                    false
                }
            }

            if (shouldPush && initialPlan.startSession.isSignedIn) {
                pushStremioLibraryItems(initialPlan.startSession, setOf(item.id))
            }
        }

        private suspend fun applyEpisodeToggleInActor(
            session: StremioSessionSnapshot,
            item: MetaPreview,
            videoId: String,
            orderedVideoIds: List<String>,
            watched: Boolean,
            remoteLookup: RemoteLibraryLookupResult,
        ): Boolean {
            val now = clockMs()
            val posKey = "${item.id}|$videoId"
            if (watched) {
                explicitlyMarkedWatchedInPlay.add(posKey)
            } else {
                explicitlyMarkedWatchedInPlay.remove(posKey)
            }

            val scope = session.accountScope ?: LOCAL_ACCOUNT_SCOPE
            val existingEntity = database.libraryItemDao().getById(item.id)
            val seededRemote = if (existingEntity == null && remoteLookup is RemoteLibraryLookupResult.Fetched) {
                remoteLookup.remoteItem
            } else {
                null
            }
            val deferUntilRemoteMerge = existingEntity == null &&
                remoteLookup == RemoteLibraryLookupResult.NetworkFailed

            var currentItem = existingEntity?.toDomain() ?: seededRemote ?: StremioLibraryItem(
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

            // Apply ONLY pending intents whose videoId is present in `orderedVideoIds`; keep the rest!
            val pending = database.pendingEpisodeWatchIntentDao().getForItem(scope, item.id)
            val appliedPendingKeys = mutableListOf<String>()
            for (intent in pending) {
                if (intent.videoId == videoId) {
                    appliedPendingKeys.add(intent.compositeKey)
                    continue
                }
                if (!orderedVideoIds.contains(intent.videoId)) {
                    // Partial episode list does not contain this episode: preserve its pending intent!
                    continue
                }
                val state = LibraryProgressCalculator.applyMarkEpisodeWatched(
                    prevState = currentItem.state,
                    videoId = intent.videoId,
                    orderedVideoIds = orderedVideoIds,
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
                orderedVideoIds = orderedVideoIds,
                watched = watched,
                nowEpochMs = now,
            )
            val updated = currentItem.copy(
                name = item.name.ifBlank { currentItem.name },
                poster = item.poster ?: currentItem.poster,
                mtimeEpochMs = maxOf(now, currentItem.mtimeEpochMs + 1L),
                state = nextState,
            )

            var pushable = false
            database.withTransaction {
                for (key in appliedPendingKeys) {
                    database.pendingEpisodeWatchIntentDao().deleteByKey(key)
                }
                pushable = persistLibraryItemInActor(
                    session = session,
                    updated = updated,
                    velvetAddedMirror = existingEntity?.velvetAddedMirror ?: false,
                    mirrorTraktAccountScope = existingEntity?.mirrorTraktAccountScope,
                    mirrorMatchedIdsJson = existingEntity?.mirrorMatchedIdsJson,
                    deferUntilRemoteMerge = deferUntilRemoteMerge,
                    addedWatchIncrements = if (watched) 1 else 0,
                )
            }
            return pushable
        }

        override suspend fun removeFromLibrary(itemId: String) {
            val session = runActor {
                val now = clockMs()
                val currentSession = readStremioSessionInActor()
                val existingEntity = database.libraryItemDao().getById(itemId)
                val existing = existingEntity?.toDomain() ?: return@runActor null
                val tombstone = existing.copy(
                    removed = true,
                    temp = false,
                    mtimeEpochMs = maxOf(now, existing.mtimeEpochMs + 1L),
                )
                persistLibraryItemInActor(
                    session = currentSession,
                    updated = tombstone,
                    velvetAddedMirror = false,
                    mirrorTraktAccountScope = null,
                    mirrorMatchedIdsJson = null,
                )
                currentSession
            } ?: return

            if (session.isSignedIn) {
                pushStremioLibraryItems(session, setOf(itemId))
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
            ) { _, traktEntities, libraryEntities ->
                val traktConnected = runActor { readTraktSessionInActor().isConnected }
                if (traktConnected) {
                    traktEntities.mapNotNull { it.toDomain() }
                } else {
                    WatchlistSyncEngine.fallbackWatchlistFromStremioLibrary(
                        libraryEntities.mapNotNull { it.toDomain() },
                    )
                }
            }.flowOn(Dispatchers.IO)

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
            data class TogglePlan(
                val unmappedForTrakt: Boolean,
                val stremioSession: StremioSessionSnapshot,
                val traktSession: TraktSessionSnapshot,
                val traktRowId: Long?,
            )

            val plan = runActor {
                val now = clockMs()
                val stremioSession = readStremioSessionInActor()
                val traktSession = readTraktSessionInActor()
                val existingEntity = database.libraryItemDao().getById(item.id)
                val existingLibrary = existingEntity?.toDomain()

                val togglePlan = WatchlistSyncEngine.buildTogglePlan(
                    item = item,
                    addToWatchlist = add,
                    traktConnected = traktSession.isConnected,
                    existingLibraryItem = existingLibrary,
                    nowEpochMs = now,
                    explicitIds = explicitIds,
                )
                if (togglePlan.unmappedForTrakt) {
                    return@runActor TogglePlan(
                        unmappedForTrakt = true,
                        stremioSession = stremioSession,
                        traktSession = traktSession,
                        traktRowId = null,
                    )
                }

                watchlistMutationEpoch++
                recentWatchlistMutations[item.id] = watchlistMutationEpoch

                val (isMirror, mirrorOwner, mirrorIdsJson) = when {
                    togglePlan.markAsVelvetAddedMirror && traktSession.isConnected -> Triple(
                        true,
                        traktSession.accountScope,
                        togglePlan.traktMutation?.ids?.let {
                            json.encodeToString(TraktMediaIds.serializer(), it)
                        },
                    )
                    !add -> Triple(false, null, null)
                    else -> Triple(
                        existingEntity?.velvetAddedMirror ?: false,
                        existingEntity?.mirrorTraktAccountScope,
                        existingEntity?.mirrorMatchedIdsJson,
                    )
                }

                var traktRowId: Long? = null
                database.withTransaction {
                    database.libraryItemDao().upsert(
                        togglePlan.stremioLibraryMutation.toEntity(
                            velvetAddedMirror = isMirror,
                            mirrorTraktAccountScope = mirrorOwner,
                            mirrorMatchedIdsJson = mirrorIdsJson,
                        ),
                    )
                    if (stremioSession.isSignedIn) {
                        // Explicit bookmark toggle sets `removed` intentionally, superseding any merge-pending row.
                        database.offlineMutationDao().deleteByDedupeKey(
                            accountScope = stremioSession.accountScope!!,
                            mutationType = OfflineMutationTypes.STREMIO_LIBRARY_MERGE_PENDING,
                            dedupeKey = item.id,
                        )
                        database.offlineMutationDao().enqueueReplacingDedupe(
                            OfflineMutationEntity(
                                accountScope = stremioSession.accountScope!!,
                                mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                                dedupeKey = item.id,
                                payloadJson = json.encodeToString(
                                    StremioLibraryItem.serializer(),
                                    togglePlan.stremioLibraryMutation,
                                ),
                                createdAtMs = now,
                            ),
                        )
                    }

                    val traktMutation = togglePlan.traktMutation
                    if (traktMutation != null && traktSession.isConnected) {
                        val traktScope = traktSession.accountScope!!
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

                TogglePlan(
                    unmappedForTrakt = false,
                    stremioSession = stremioSession,
                    traktSession = traktSession,
                    traktRowId = traktRowId,
                )
            }

            if (plan.unmappedForTrakt) {
                return WatchlistToggleResult.UnmappedForTrakt(item.id)
            }

            val traktSendResult = if (plan.traktRowId != null) {
                sendTraktWatchlistMutationForItem(
                    expectedTraktKey = plan.traktSession.key,
                    itemId = item.id,
                    expectedRowId = plan.traktRowId,
                )
            } else {
                TraktMutationSendResult.SUCCEEDED
            }

            val stremioPushed = if (plan.stremioSession.isSignedIn) {
                pushStremioLibraryItems(plan.stremioSession, setOf(item.id)).acknowledged
            } else {
                true
            }

            return when (traktSendResult) {
                TraktMutationSendResult.UNMATCHED -> WatchlistToggleResult.UnmatchedOnTrakt(item.id)
                TraktMutationSendResult.QUEUED_OFFLINE -> WatchlistToggleResult.QueuedOffline
                TraktMutationSendResult.SUCCEEDED,
                TraktMutationSendResult.SKIPPED_STALE,
                -> if (stremioPushed) WatchlistToggleResult.Synced else WatchlistToggleResult.QueuedOffline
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
                val outcome: WatchlistSyncOutcome,
                val stremioSession: StremioSessionSnapshot,
                val mirrorRemovalIds: Set<String>,
            )

            val committed = runActor {
                val currentTrakt = readTraktSessionInActor()
                if (currentTrakt.key != startSnap.traktSession.key || !currentTrakt.isConnected) {
                    return@runActor SyncCommitOutcome(
                        outcome = WatchlistSyncOutcome(0, 0),
                        stremioSession = startSnap.stremioSession,
                        mirrorRemovalIds = emptySet(),
                    )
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

                val mirrorRemovalsToApply = if (currentStremio.key == startSnap.stremioSession.key) {
                    reconciliation.stremioMirrorRemovals
                } else {
                    emptyList()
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

                    for (removal in mirrorRemovalsToApply) {
                        database.libraryItemDao().upsert(
                            removal.toEntity(
                                velvetAddedMirror = false,
                                mirrorTraktAccountScope = null,
                                mirrorMatchedIdsJson = null,
                            ),
                        )
                        if (currentStremio.isSignedIn) {
                            database.offlineMutationDao().enqueueReplacingDedupe(
                                OfflineMutationEntity(
                                    accountScope = currentStremio.accountScope!!,
                                    mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                                    dedupeKey = removal.id,
                                    payloadJson = json.encodeToString(StremioLibraryItem.serializer(), removal),
                                    createdAtMs = now,
                                ),
                            )
                        }
                    }

                    if (fingerprint != null && concurrentlyToggledIds.isEmpty()) {
                        database.syncMetadataDao().upsert(
                            SyncMetadataEntity(KEY_TRAKT_ACTIVITIES, fingerprint, now),
                        )
                    }
                }

                SyncCommitOutcome(
                    outcome = WatchlistSyncOutcome(
                        itemCount = finalWatchlist.size,
                        personalListsCount = remoteLists.size,
                        skippedUnchangedByLastActivities = false,
                        stremioMirrorsRemoved = mirrorRemovalsToApply.size,
                    ),
                    stremioSession = currentStremio,
                    mirrorRemovalIds = mirrorRemovalsToApply.map { it.id }.toSet(),
                )
            }

            if (committed.mirrorRemovalIds.isNotEmpty() && committed.stremioSession.isSignedIn) {
                pushStremioLibraryItems(committed.stremioSession, committed.mirrorRemovalIds)
            }

            return committed.outcome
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

                        val consumed = database.consumedTraktHistoryDao()
                            .getKeysForAccount(activeScope)
                            .toSet()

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
                            consumedHistoryKeys = consumed,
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

                    // 1. Reconcile ALL unresolved prior attempt windows before posting again!
                    if (request.completesHistoryEntry && plan.priorAttemptExists && plan.attempt != null) {
                        val candidateTimestamps = plan.attempt.allAttemptTimestamps()
                        val matchedEntry = findMatchingUnconsumedHistory(
                            creds = creds,
                            accessToken = accessToken,
                            request = request,
                            timestamps = candidateTimestamps,
                            activeScope = activeScope,
                            consumedHistoryKeys = plan.consumedHistoryKeys,
                        )
                        if (matchedEntry != null) {
                            val consumedNow = consumeHistoryAndCompletePlay(
                                expectedKey = plan.session.key,
                                activeScope = activeScope,
                                playId = plan.playId,
                                scopedCompletionKey = scopedCompletionKey,
                                historyId = matchedEntry.historyId,
                                durableRowId = plan.durableRowId,
                            )
                            if (consumedNow) {
                                return ScrobbleExecutionResult.Sent(
                                    TraktScrobbleResult(
                                        action = "scrobble",
                                        progressPercent = request.progressPercent,
                                        historyEntryRecorded = true,
                                        alreadyRecorded = true,
                                        historyId = matchedEntry.historyId,
                                    ),
                                )
                            }
                        }
                    }

                    // 2. Persist this attempt's send timestamp BEFORE POSTing so a lost response on a
                    //    delayed retry is always covered by future reconciliation windows!
                    val sendTimeMs = clockMs()
                    val allTimestampsWithCurrent = if (request.completesHistoryEntry && plan.durableRowId != null && plan.attempt != null) {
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
                        updatedTimestamps
                    } else {
                        listOf(request.occurredAtEpochMs, sendTimeMs).distinct().sorted()
                    }

                    // 3. Send POST /scrobble/* using ONLY the bound session's credentials!
                    val result = traktClient.scrobble(creds, accessToken, request)

                    if (!request.completesHistoryEntry) {
                        return ScrobbleExecutionResult.Sent(result)
                    }

                    // 4. Handle HTTP 409 Conflict strictly: resolve to a concrete unconsumed history ID!
                    //    If another play already owns that history entry, keep THIS play pending!
                    if (result.alreadyRecorded && result.historyId == null) {
                        val conflictWatchedAt = result.conflictWatchedAtEpochMs
                        val conflictAnchors = if (conflictWatchedAt != null) {
                            listOf(conflictWatchedAt)
                        } else {
                            allTimestampsWithCurrent
                        }
                        val latestConsumed = runActorNonCancellable {
                            database.consumedTraktHistoryDao().getKeysForAccount(activeScope).toSet()
                        }
                        val resolvedEntry = findMatchingUnconsumedHistory(
                            creds = creds,
                            accessToken = accessToken,
                            request = request,
                            timestamps = conflictAnchors,
                            activeScope = activeScope,
                            consumedHistoryKeys = latestConsumed,
                        )
                        if (resolvedEntry != null) {
                            val consumedNow = consumeHistoryAndCompletePlay(
                                expectedKey = plan.session.key,
                                activeScope = activeScope,
                                playId = plan.playId,
                                scopedCompletionKey = scopedCompletionKey,
                                historyId = resolvedEntry.historyId,
                                durableRowId = plan.durableRowId,
                            )
                            if (consumedNow) {
                                return ScrobbleExecutionResult.Sent(result.copy(historyId = resolvedEntry.historyId))
                            }
                        }
                        // Unresolved 409 or entry owned by another play -> keep this play pending!
                        runActorNonCancellable {
                            if (readTraktSessionInActor().key == plan.session.key && plan.durableRowId != null) {
                                database.offlineMutationDao().recordFailure(
                                    plan.durableRowId,
                                    "scrobble_conflict_owned_by_other_play",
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

        private suspend fun findMatchingUnconsumedHistory(
            creds: TraktClientCredentials,
            accessToken: String,
            request: TraktScrobbleRequest,
            timestamps: List<Long>,
            activeScope: String,
            consumedHistoryKeys: Set<String>,
        ): TraktHistoryEntry? {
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
                .asSequence()
                .filter { entry ->
                    matchesHistoryEntry(request, entry) &&
                        timestamps.any { ts -> abs(entry.watchedAtEpochMs - ts) <= SCROBBLE_HISTORY_RECONCILE_WINDOW_MS } &&
                        "$activeScope:${entry.historyId}" !in consumedHistoryKeys
                }
                .minByOrNull { entry ->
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

        private suspend fun consumeHistoryAndCompletePlay(
            expectedKey: TraktSessionKey,
            activeScope: String,
            playId: String,
            scopedCompletionKey: String,
            historyId: Long,
            durableRowId: Long?,
        ): Boolean = runActorNonCancellable {
            if (readTraktSessionInActor().key != expectedKey) return@runActorNonCancellable false
            val historyKey = "$activeScope:$historyId"
            if (database.consumedTraktHistoryDao().exists(historyKey)) return@runActorNonCancellable false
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
            true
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
            ) { _, addons, pendingCount ->
                runActor {
                    val stremio = readStremioSessionInActor()
                    val stremioUser = credentialsStore.getStremioUser()
                    val trakt = readTraktSessionInActor()
                    val traktCreds = credentialsStore.getTraktCredentials()
                    val remoteServer = credentialsStore.getRemoteServerConfig()
                    val lastSyncMs = database.syncMetadataDao().get(KEY_LAST_SYNC_MS)?.value?.toLongOrNull()
                    AccountState(
                        stremioSignedIn = stremio.isSignedIn,
                        stremioUser = stremioUser,
                        installedAddonsCount = addons.size,
                        traktConnected = trakt.isConnected,
                        traktCredentialsConfigured = traktCreds != null,
                        stremioTraktLinked = stremioUser?.traktLinked == true,
                        remoteServerConfigured = remoteServer != null,
                        pendingOfflineMutationsCount = pendingCount,
                        lastSyncEpochMs = lastSyncMs,
                    )
                }
            }.flowOn(Dispatchers.IO)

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
            if (committed) {
                runCatching { refreshAddons() }
            }
            return committed
        }

        override suspend fun signInStremioWithPassword(email: String, password: String): StremioUser {
            val startGen = runActor { stremioSessionGen }
            val result = accountClient.loginWithPassword(email, password)
            val committed = completeStremioSignIn(authKey = result.authKey, user = result.user, expectedStartGen = startGen)
            if (!committed) {
                throw StremioAccountException("stale_login_rejected")
            }
            runCatching { refreshAddons() }
            return result.user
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
            val newScope = "stremio:${user.id}"

            if (currentOwner != user.id || (prevUserId != null && prevUserId != user.id)) {
                clearStremioLocalDataInActor()
            } else {
                val pendingStremio = database.offlineMutationDao().getAllPending()
                    .filter { it.mutationType in OfflineMutationTypes.STREMIO_TYPES && it.accountScope != newScope }
                for (foreign in pendingStremio) {
                    database.offlineMutationDao().deleteById(foreign.id)
                }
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
                try {
                    accountClient.logout(authKeyToRevoke)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Best-effort remote revocation; local session is already cleared atomically.
                }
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
            // Never return a previous account's addon descriptors / transport URLs after sign-out or switch!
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
            // 0. Resolve any pending offline episode watch intents if metadata is now reachable.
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
                    // Metadata still offline; keep pending intent intact.
                }
            }

            data class FlushSnapshot(
                val stremioSession: StremioSessionSnapshot,
                val traktSession: TraktSessionSnapshot,
                val ownedStremioPuts: List<Pair<OfflineMutationEntity, StremioLibraryItem>>,
                val ownedStremioMerges: List<Pair<OfflineMutationEntity, PendingLibraryMergePayload>>,
                val ownedTrakt: List<OfflineMutationEntity>,
                val initialDropped: Int,
                val initialSkipped: Int,
            )

            val snap = runActor {
                val stremio = readStremioSessionInActor()
                val trakt = readTraktSessionInActor()
                val allPending = database.offlineMutationDao().getAllPending()
                val ownedPuts = mutableListOf<Pair<OfflineMutationEntity, StremioLibraryItem>>()
                val ownedMerges = mutableListOf<Pair<OfflineMutationEntity, PendingLibraryMergePayload>>()
                val ownedTrakt = mutableListOf<OfflineMutationEntity>()
                var dropped = 0
                var skipped = 0

                for (entity in allPending) {
                    when (entity.mutationType) {
                        OfflineMutationTypes.STREMIO_LIBRARY_PUT -> {
                            if (stremio.accountScope == null || entity.accountScope != stremio.accountScope) {
                                database.offlineMutationDao().deleteById(entity.id)
                                dropped++
                                continue
                            }
                            val item = runCatching {
                                json.decodeFromString(StremioLibraryItem.serializer(), entity.payloadJson)
                            }.getOrNull()
                            if (item == null) {
                                database.offlineMutationDao().deleteById(entity.id)
                                skipped++
                                continue
                            }
                            ownedPuts.add(entity to item)
                        }
                        OfflineMutationTypes.STREMIO_LIBRARY_MERGE_PENDING -> {
                            if (stremio.accountScope == null || entity.accountScope != stremio.accountScope) {
                                database.offlineMutationDao().deleteById(entity.id)
                                dropped++
                                continue
                            }
                            val payload = runCatching {
                                json.decodeFromString(PendingLibraryMergePayload.serializer(), entity.payloadJson)
                            }.getOrNull()
                            if (payload == null) {
                                database.offlineMutationDao().deleteById(entity.id)
                                skipped++
                                continue
                            }
                            ownedMerges.add(entity to payload)
                        }
                        in OfflineMutationTypes.TRAKT_TYPES -> {
                            if (trakt.accountScope == null || entity.accountScope != trakt.accountScope) {
                                database.offlineMutationDao().deleteById(entity.id)
                                dropped++
                                continue
                            }
                            ownedTrakt.add(entity)
                        }
                    }
                }
                FlushSnapshot(stremio, trakt, ownedPuts, ownedMerges, ownedTrakt, dropped, skipped)
            }

            var succeeded = 0
            var failed = 0
            var droppedAsStale = snap.initialDropped
            var skipped = snap.initialSkipped

            // 1. Reconcile queued Stremio library mutations (both PUT and MERGE_PENDING) against remote `_mtime`.
            val allStremioIds = (snap.ownedStremioPuts.map { it.second.id } + snap.ownedStremioMerges.map { it.second.localItem.id }).distinct()
            if (allStremioIds.isNotEmpty()) {
                if (!snap.stremioSession.isSignedIn) {
                    failed += snap.ownedStremioPuts.size + snap.ownedStremioMerges.size
                } else {
                    val remoteMap = try {
                        accountClient.getLibraryItems(snap.stremioSession.authKey!!, ids = allStremioIds, all = false)
                            .associateBy { it.id }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: StremioAccountException) {
                        runActorNonCancellable {
                            if (readStremioSessionInActor().key == snap.stremioSession.key) {
                                for ((entity, _) in snap.ownedStremioPuts) {
                                    database.offlineMutationDao().recordFailure(entity.id, e.errorCode)
                                }
                                for ((entity, _) in snap.ownedStremioMerges) {
                                    database.offlineMutationDao().recordFailure(entity.id, e.errorCode)
                                }
                            }
                        }
                        failed += snap.ownedStremioPuts.size + snap.ownedStremioMerges.size
                        null
                    } catch (_: Exception) {
                        runActorNonCancellable {
                            if (readStremioSessionInActor().key == snap.stremioSession.key) {
                                for ((entity, _) in snap.ownedStremioPuts) {
                                    database.offlineMutationDao().recordFailure(entity.id, "reconcile_fetch_error")
                                }
                                for ((entity, _) in snap.ownedStremioMerges) {
                                    database.offlineMutationDao().recordFailure(entity.id, "reconcile_fetch_error")
                                }
                            }
                        }
                        failed += snap.ownedStremioPuts.size + snap.ownedStremioMerges.size
                        null
                    }

                    if (remoteMap != null) {
                        val (winnerIds, remoteWonCount) = runActor {
                            val current = readStremioSessionInActor()
                            if (current.key != snap.stremioSession.key || !current.isSignedIn) {
                                return@runActor emptySet<String>() to 0
                            }
                            val scope = current.accountScope!!
                            val now = clockMs()
                            val toPush = LinkedHashSet<String>()
                            var droppedLocal = 0

                            // 1a. Resolve MERGE_PENDING rows onto remote rows (preserving remote bookmarks & watch counts!)
                            for ((entity, _) in snap.ownedStremioMerges) {
                                val liveRow = database.offlineMutationDao().findByDedupeKey(
                                    accountScope = scope,
                                    mutationType = OfflineMutationTypes.STREMIO_LIBRARY_MERGE_PENDING,
                                    dedupeKey = entity.dedupeKey,
                                ) ?: continue
                                val livePayload = runCatching {
                                    json.decodeFromString(PendingLibraryMergePayload.serializer(), liveRow.payloadJson)
                                }.getOrNull() ?: continue
                                val remoteItem = remoteMap[livePayload.localItem.id]
                                val merged = if (remoteItem != null) {
                                    mergePendingPlaybackOntoRemote(remoteItem, livePayload, now)
                                } else {
                                    livePayload.localItem
                                }
                                val prev = database.libraryItemDao().getById(merged.id)
                                database.withTransaction {
                                    database.libraryItemDao().upsert(
                                        merged.toEntity(
                                            velvetAddedMirror = if (merged.removed) false else (prev?.velvetAddedMirror ?: false),
                                            mirrorTraktAccountScope = if (merged.removed) null else prev?.mirrorTraktAccountScope,
                                            mirrorMatchedIdsJson = if (merged.removed) null else prev?.mirrorMatchedIdsJson,
                                        ),
                                    )
                                    database.offlineMutationDao().deleteById(liveRow.id)
                                    database.offlineMutationDao().enqueueReplacingDedupe(
                                        OfflineMutationEntity(
                                            accountScope = scope,
                                            mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                                            dedupeKey = merged.id,
                                            payloadJson = json.encodeToString(StremioLibraryItem.serializer(), merged),
                                            createdAtMs = now,
                                        ),
                                    )
                                }
                                toPush.add(merged.id)
                            }

                            // 1b. Reconcile PUT rows against remote `_mtime`
                            for ((entity, _) in snap.ownedStremioPuts) {
                                val liveRow = database.offlineMutationDao().findByDedupeKey(
                                    accountScope = scope,
                                    mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                                    dedupeKey = entity.dedupeKey,
                                ) ?: continue
                                val liveItem = runCatching {
                                    json.decodeFromString(StremioLibraryItem.serializer(), liveRow.payloadJson)
                                }.getOrNull() ?: continue

                                val remoteItem = remoteMap[liveItem.id]
                                if (remoteItem != null) {
                                    val winner = LibrarySyncMerger.resolveConflict(local = liveItem, remote = remoteItem)
                                    if (winner == remoteItem && remoteItem != liveItem) {
                                        val prev = database.libraryItemDao().getById(remoteItem.id)
                                        database.withTransaction {
                                            database.libraryItemDao().upsert(
                                                remoteItem.toEntity(
                                                    velvetAddedMirror = if (remoteItem.removed) false else (prev?.velvetAddedMirror ?: false),
                                                    mirrorTraktAccountScope = if (remoteItem.removed) null else prev?.mirrorTraktAccountScope,
                                                    mirrorMatchedIdsJson = if (remoteItem.removed) null else prev?.mirrorMatchedIdsJson,
                                                ),
                                            )
                                            database.offlineMutationDao().deleteById(liveRow.id)
                                        }
                                        droppedLocal++
                                        continue
                                    }
                                }
                                toPush.add(liveItem.id)
                            }
                            toPush to droppedLocal
                        }
                        droppedAsStale += remoteWonCount

                        if (winnerIds.isNotEmpty()) {
                            val pushRes = pushStremioLibraryItems(
                                expectedSession = snap.stremioSession,
                                targetIds = winnerIds,
                                recordFailuresInQueue = true,
                            )
                            succeeded += pushRes.pushedCount
                            failed += pushRes.failedCount
                        }
                    }
                }
            }

            // 2. Replay Trakt mutations strictly bound to their owning account scope!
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
        private const val SCROBBLE_HISTORY_RECONCILE_WINDOW_MS = 10L * 60L * 1000L
        private const val KEY_LAST_SYNC_MS = "stremio_last_sync_ms"
        private const val KEY_STREMIO_DATA_OWNER = "stremio_data_owner"
        private const val KEY_TRAKT_DATA_OWNER = "trakt_data_owner"
        private const val KEY_TRAKT_ACTIVITIES = "trakt_last_activities_fp"
        private const val LOCAL_ACCOUNT_SCOPE = "stremio:local"

        // One process-wide singleton owner per database (`velvet_data.db`).
        private val processInstances = ConcurrentHashMap<String, DefaultVelvetDataClient>()

        /**
         * Returns the process-wide singleton [DefaultVelvetDataClient] owning `velvet_data.db` and
         * `velvet_secure_credentials`. Cold construction performs zero main-thread disk I/O (StrictMode
         * safe): `SharedPreferences` and Room open lazily on the actor's `Dispatchers.IO` thread.
         * Milestone 3 ViewModels and workers must obtain their client through this factory.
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
