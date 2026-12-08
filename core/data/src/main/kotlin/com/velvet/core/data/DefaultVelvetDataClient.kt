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
import com.velvet.core.model.TraktScrobbleAction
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * Production Milestone 2 [VelvetDataClient] backed by:
 * - One process-wide singleton owner per credential store ([DefaultVelvetDataClient.create]).
 * - One single-threaded serialized state actor (`Channel`-fed coroutine on `Dispatchers.IO.limitedParallelism(1)`)
 *   that owns all mutations to credentials, Room tables, offline queues, mirrors, and session generations.
 *   Network calls always execute outside the actor with an immutable session snapshot and re-validate
 *   session/row versions inside the actor before committing, eliminating lock ordering deadlocks and
 *   read-outside/write-inside races by construction.
 * - Pure Kotlin [StremioAddonClient], [StremioAccountClient], [TraktClient], and [RemoteStreamingServerClient].
 * - Cache-first Room storage ([VelvetDataDatabase]) and fail-closed AndroidKeyStore credentials ([SecureCredentialsStore]).
 */
class DefaultVelvetDataClient(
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

    // Single serialized state actor: ALL reads/writes of credentials, Room state, queues, mirrors,
    // session generations, and in-flight coordination maps happen sequentially on this actor.
    @OptIn(ExperimentalCoroutinesApi::class)
    private val actorDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val actorJob = SupervisorJob()
    private val actorScope = CoroutineScope(actorJob + actorDispatcher)
    private val commandChannel = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    // Actor-owned state (accessed EXCLUSIVELY inside `runActor`):
    private var stremioSessionGen: Long = 0L
    private var traktSessionGen: Long = 0L
    private var watchlistMutationEpoch: Long = 0L
    private val recentWatchlistMutations = mutableMapOf<String, Long>()
    private val lastPlaybackPositions = mutableMapOf<String, Long>()
    private val explicitlyMarkedWatchedInPlay = mutableSetOf<String>()
    private val lastProgressPushAttemptMs = mutableMapOf<String, Long>()
    private val inFlightLibraryPushes = mutableMapOf<String, CompletableDeferred<Unit>>()
    private val inFlightScrobbles = mutableMapOf<String, CompletableDeferred<Unit>>()
    private var inFlightTraktRefresh: Pair<TraktSessionKey, CompletableDeferred<TraktSessionSnapshot?>>? = null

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
                deferred.complete(block())
            } catch (t: Throwable) {
                deferred.completeExceptionally(t)
            }
        }
        return deferred.await()
    }

    override val catalogs: CatalogRepository = DefaultCatalogRepository()
    override val meta: MetaRepository = DefaultMetaRepository()
    override val streams: StreamRepository = DefaultStreamRepository()
    override val library: LibraryRepository = DefaultLibraryRepository()
    override val watchlist: WatchlistRepository = DefaultWatchlistRepository()
    override val search: SearchRepository = DefaultSearchRepository()
    override val subtitles: SubtitleRepository = DefaultSubtitleRepository()
    override val scrobble: TraktScrobbleRepository = DefaultTraktScrobbleRepository()
    override val account: AccountRepository = DefaultAccountRepository()

    // --- Actor-only session & serialization helpers (NEVER call `runActor` inside `*InActor`) ---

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
    )

    private data class LibraryPushBatchResult(
        val pushedCount: Int,
        val failedCount: Int,
        val acknowledged: Boolean,
    )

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
            credentialsStore.getTraktAccountId()?.takeIf { it.isNotBlank() } ?: DEFAULT_TRAKT_SLUG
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
                )
            }.getOrNull()

    private suspend fun persistLibraryItemInActor(
        session: StremioSessionSnapshot,
        updated: StremioLibraryItem,
        velvetAddedMirror: Boolean,
        mirrorTraktAccountScope: String?,
        mirrorMatchedIdsJson: String?,
    ) {
        database.withTransaction {
            database.libraryItemDao().upsert(
                updated.toEntity(
                    velvetAddedMirror = velvetAddedMirror,
                    mirrorTraktAccountScope = mirrorTraktAccountScope,
                    mirrorMatchedIdsJson = mirrorMatchedIdsJson,
                ),
            )
            if (session.isSignedIn) {
                database.offlineMutationDao().enqueueReplacingDedupe(
                    OfflineMutationEntity(
                        accountScope = session.accountScope!!,
                        mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                        dedupeKey = updated.id,
                        payloadJson = json.encodeToString(StremioLibraryItem.serializer(), updated),
                        createdAtMs = clockMs(),
                    ),
                )
            }
        }
    }

    private suspend fun applyPendingEpisodeIntentsInActor(
        itemId: String,
        orderedVideoIds: List<String>,
    ): Pair<StremioSessionSnapshot, Boolean> {
        val session = readStremioSessionInActor()
        val scope = session.accountScope ?: LOCAL_ACCOUNT_SCOPE
        if (orderedVideoIds.isEmpty()) return session to false
        val intents = database.pendingEpisodeWatchIntentDao().getForItem(scope, itemId)
        if (intents.isEmpty()) return session to false

        val now = clockMs()
        val existingEntity = database.libraryItemDao().getById(itemId)
        var item = existingEntity?.toDomain() ?: StremioLibraryItem(
            id = itemId,
            name = intents.last().itemName,
            type = intents.last().itemType,
            removed = true,
            temp = true,
            ctimeEpochMs = now,
            mtimeEpochMs = now,
        )
        for (intent in intents) {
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
            database.pendingEpisodeWatchIntentDao().deleteForItem(scope, itemId)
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

    // --- Serialized Trakt refresh (plan in actor -> HTTP outside -> validate & save in actor) ---

    private sealed interface TraktRefreshPlan {
        data class Ready(val session: TraktSessionSnapshot) : TraktRefreshPlan
        data object Unavailable : TraktRefreshPlan
        data class WaitOn(val deferred: CompletableDeferred<TraktSessionSnapshot?>) : TraktRefreshPlan
        data class PerformRefresh(
            val session: TraktSessionSnapshot,
            val deferred: CompletableDeferred<TraktSessionSnapshot?>,
        ) : TraktRefreshPlan
    }

    private suspend fun requireValidTraktSession(
        expectedKey: TraktSessionKey? = null,
    ): TraktSessionSnapshot? {
        while (true) {
            val plan: TraktRefreshPlan = runActor {
                val current = readTraktSessionInActor()
                if (!current.isConnected) return@runActor TraktRefreshPlan.Unavailable
                if (expectedKey != null && current.key != expectedKey) return@runActor TraktRefreshPlan.Unavailable
                val nowSec = clockMs() / 1000L
                if (!current.token!!.isExpired(nowSec)) {
                    return@runActor TraktRefreshPlan.Ready(current)
                }
                val existing = inFlightTraktRefresh
                if (existing != null && existing.first == current.key) {
                    return@runActor TraktRefreshPlan.WaitOn(existing.second)
                }
                val deferred = CompletableDeferred<TraktSessionSnapshot?>()
                inFlightTraktRefresh = current.key to deferred
                TraktRefreshPlan.PerformRefresh(current, deferred)
            }

            when (plan) {
                is TraktRefreshPlan.Ready -> return plan.session
                TraktRefreshPlan.Unavailable -> return null
                is TraktRefreshPlan.WaitOn -> {
                    val awaited = plan.deferred.await()
                    if (expectedKey != null && awaited?.key != expectedKey) return null
                    if (awaited != null) return awaited
                    // Re-check actor state in case session is still valid or needs retry
                    return null
                }
                is TraktRefreshPlan.PerformRefresh -> {
                    val oldToken = plan.session.token!!
                    val creds = plan.session.credentials!!
                    val refreshedResult = runCatching {
                        traktClient.refreshToken(creds, oldToken.refreshToken)
                    }
                    val committed: TraktSessionSnapshot? = runActor {
                        if (inFlightTraktRefresh?.second === plan.deferred) {
                            inFlightTraktRefresh = null
                        }
                        val refreshed = refreshedResult.getOrNull() ?: return@runActor null
                        val latest = readTraktSessionInActor()
                        if (latest.key != plan.session.key || latest.token?.refreshToken != oldToken.refreshToken) {
                            return@runActor null
                        }
                        credentialsStore.saveTraktToken(refreshed)
                        notifyAccountChangedInActor()
                        latest.copy(token = refreshed)
                    }
                    if (refreshedResult.isFailure) {
                        plan.deferred.complete(null)
                        throw refreshedResult.exceptionOrNull()!!
                    }
                    plan.deferred.complete(committed)
                    return committed
                }
            }
        }
    }

    // --- Unified serialized Stremio `datastorePut` pusher (single-item, bulk sync, and offline replay) ---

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
                runActor {
                    val current = readStremioSessionInActor()
                    if (current.key != expectedSession.key || !current.isSignedIn) {
                        batch = emptyList()
                        return@runActor
                    }
                    val busyId = sortedIds.firstOrNull { it in inFlightLibraryPushes }
                    if (busyId != null) {
                        waitOn = inFlightLibraryPushes[busyId]
                        return@runActor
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

            if (toSend.isEmpty()) {
                return LibraryPushBatchResult(0, 0, acknowledged = true)
            }

            var errorCode: String? = null
            val ack = try {
                accountClient.putLibraryItems(expectedSession.authKey!!, toSend.map { it.second })
            } catch (e: StremioAccountException) {
                errorCode = e.errorCode
                false
            } catch (_: Exception) {
                errorCode = "datastore_put_error"
                false
            }

            return runActor {
                val current = readStremioSessionInActor()
                if (current.key != expectedSession.key) {
                    return@runActor LibraryPushBatchResult(0, 0, acknowledged = false)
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
                runActor {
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

    // --- CatalogRepository ---

    private inner class DefaultCatalogRepository : CatalogRepository {
        override fun observeHomeCatalogs(): Flow<List<CatalogRef>> =
            database.installedAddonDao().observeAll().map { entities ->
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
                runActor {
                    if (readStremioSessionInActor().key == plan.startSession.key) {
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
                    }
                }
                CatalogPage(
                    ref = ref,
                    items = items,
                    hasMore = items.size >= 20,
                    fromCache = false,
                    fetchedAtEpochMs = plan.now,
                )
            } catch (e: Exception) {
                val cached = plan.cachedEntity
                if (cached != null) {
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
                val (session, applied) = runActor {
                    val current = readStremioSessionInActor()
                    if (current.key != plan.startSession.key) {
                        return@runActor current to false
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
                    applyPendingEpisodeIntentsInActor(id, ordered)
                }
                if (applied && session.isSignedIn) {
                    pushStremioLibraryItems(session, setOf(id))
                }
                return fresh
            }
            return plan.fallbackCached
        }
    }

    // --- StreamRepository ---

    private inner class DefaultStreamRepository : StreamRepository {
        override suspend fun getStreams(type: String, id: String): AddonFanOutResult<AddonStream> {
            val addons = runActor { getInstalledAddonsInActor() }
            return addonClient.fetchStreamsParallel(addons, type, id)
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
            database.libraryItemDao().observeAll().map { entities ->
                LibrarySyncMerger.activeLibrary(entities.mapNotNull { it.toDomain() })
            }

        override fun observeContinueWatching(): Flow<List<StremioLibraryItem>> =
            database.libraryItemDao().observeAll().map { entities ->
                LibrarySyncMerger.continueWatching(entities.mapNotNull { it.toDomain() })
            }

        override fun observeItem(id: String): Flow<StremioLibraryItem?> =
            database.libraryItemDao().observeAll().map { entities ->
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
                val localEntities = database.libraryItemDao().getAll()
                val localMap = localEntities.mapNotNull { e -> e.toDomain()?.let { e.id to it } }.toMap()
                val localEntityMap = localEntities.associateBy { it.id }

                val mergeResult = LibrarySyncMerger.merge(localItems = localMap, remoteItems = remoteMap)
                val pushIds = LinkedHashSet<String>()

                database.withTransaction {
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
                                    createdAtMs = clockMs(),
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
            data class ProgressPlan(
                val session: StremioSessionSnapshot,
                val shouldPushNow: Boolean,
            )

            val plan = runActor {
                val now = clockMs()
                val session = readStremioSessionInActor()
                val existingEntity = database.libraryItemDao().getById(item.id)
                val existing = existingEntity?.toDomain()
                val targetVideoId = videoId ?: existing?.state?.videoId ?: item.id
                val orderedVideoIds = if (item.type == "series") {
                    getOrderedVideoIdsFromCacheInActor(item.type, item.id)
                } else {
                    emptyList()
                }

                val posKey = "${item.id}|$targetVideoId"
                val switchedVideo = existing?.state?.videoId != null && existing.state.videoId != targetVideoId
                if (isNewPlaySession || switchedVideo) {
                    explicitlyMarkedWatchedInPlay.remove(posKey)
                }
                val prevPos = if (isNewPlaySession) null else lastPlaybackPositions[posKey]

                val progressResult = LibraryProgressCalculator.applyProgress(
                    prevState = existing?.state ?: LibraryItemState(),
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

                val updated = if (existing != null) {
                    existing.copy(
                        name = item.name.ifBlank { existing.name },
                        poster = item.poster ?: existing.poster,
                        mtimeEpochMs = maxOf(now, existing.mtimeEpochMs + 1L),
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

                persistLibraryItemInActor(
                    session = session,
                    updated = updated,
                    velvetAddedMirror = existingEntity?.velvetAddedMirror ?: false,
                    mirrorTraktAccountScope = existingEntity?.mirrorTraktAccountScope,
                    mirrorMatchedIdsJson = existingEntity?.mirrorMatchedIdsJson,
                )

                val lastAttempt = lastProgressPushAttemptMs[item.id]
                val shouldPushNow = progressResult.newlyCompleted ||
                    isSeek ||
                    isNewPlaySession ||
                    lastAttempt == null ||
                    (now - lastAttempt) >= progressSyncIntervalMs

                // Throttle on last ATTEMPT, not last success, so a 503 outage does not send a PUT every tick.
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
            val session = runActor {
                val now = clockMs()
                val currentSession = readStremioSessionInActor()
                val existingEntity = database.libraryItemDao().getById(item.id)
                val existing = existingEntity?.toDomain()
                val targetVideoId = videoId ?: existing?.state?.videoId ?: item.id
                val posKey = "${item.id}|$targetVideoId"

                lastPlaybackPositions.remove(posKey)
                val explicitMark = explicitlyMarkedWatchedInPlay.remove(posKey)

                val endedState = LibraryProgressCalculator.applyPlaybackEnded(
                    prevState = existing?.state ?: LibraryItemState(videoId = targetVideoId),
                    positionMs = positionMs,
                    durationMs = durationMs,
                    nowEpochMs = now,
                    explicitlyMarkedWatchedInPlay = explicitMark,
                )

                val updated = if (existing != null) {
                    existing.copy(
                        name = item.name.ifBlank { existing.name },
                        poster = item.poster ?: existing.poster,
                        mtimeEpochMs = maxOf(now, existing.mtimeEpochMs + 1L),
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

                persistLibraryItemInActor(
                    session = currentSession,
                    updated = updated,
                    velvetAddedMirror = existingEntity?.velvetAddedMirror ?: false,
                    mirrorTraktAccountScope = existingEntity?.mirrorTraktAccountScope,
                    mirrorMatchedIdsJson = existingEntity?.mirrorMatchedIdsJson,
                )
                if (currentSession.isSignedIn) {
                    lastProgressPushAttemptMs[item.id] = now
                }
                currentSession
            }

            if (session.isSignedIn) {
                pushStremioLibraryItems(session, setOf(item.id))
            }
        }

        override suspend fun markWatched(item: MetaPreview, watched: Boolean, videoId: String?) {
            if (videoId != null && videoId != item.id) {
                markEpisodeWatched(item = item, videoId = videoId, orderedVideoIds = emptyList(), watched = watched)
                return
            }

            val session = runActor {
                val now = clockMs()
                val currentSession = readStremioSessionInActor()
                val existingEntity = database.libraryItemDao().getById(item.id)
                val existing = existingEntity?.toDomain()
                val prevState = existing?.state ?: LibraryItemState()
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

                val updated = if (existing != null) {
                    existing.copy(
                        name = item.name.ifBlank { existing.name },
                        poster = item.poster ?: existing.poster,
                        mtimeEpochMs = maxOf(now, existing.mtimeEpochMs + 1L),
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

                persistLibraryItemInActor(
                    session = currentSession,
                    updated = updated,
                    velvetAddedMirror = existingEntity?.velvetAddedMirror ?: false,
                    mirrorTraktAccountScope = existingEntity?.mirrorTraktAccountScope,
                    mirrorMatchedIdsJson = existingEntity?.mirrorMatchedIdsJson,
                )
                currentSession
            }

            if (session.isSignedIn) {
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
                val needsLiveMeta: Boolean,
            )

            val initialPlan = runActor {
                val session = readStremioSessionInActor()
                val resolvedOrder = orderedVideoIds.ifEmpty {
                    getOrderedVideoIdsFromCacheInActor(item.type, item.id)
                }
                if (resolvedOrder.isNotEmpty() && resolvedOrder.contains(videoId)) {
                    applyEpisodeToggleInActor(session, item, videoId, resolvedOrder, watched)
                    EpisodePlan(startSession = session, appliedImmediately = true, needsLiveMeta = false)
                } else {
                    EpisodePlan(startSession = session, appliedImmediately = false, needsLiveMeta = true)
                }
            }

            if (initialPlan.appliedImmediately) {
                if (initialPlan.startSession.isSignedIn) {
                    pushStremioLibraryItems(initialPlan.startSession, setOf(item.id))
                }
                return
            }

            // Network fetch OUTSIDE the actor.
            val fetchedOrder = runCatching { meta.getMeta(item.type, item.id) }
                .getOrNull()
                ?.let { sortVideosToOrderedIds(it.videos) }
                .orEmpty()

            // Re-validate session inside the actor: if user signed out or switched accounts while getMeta
            // was in flight, discard so Account A's episode write NEVER reaches Account B!
            val shouldPush = runActor {
                val current = readStremioSessionInActor()
                if (current.key != initialPlan.startSession.key) {
                    return@runActor false
                }
                val finalOrder = fetchedOrder.ifEmpty { getOrderedVideoIdsFromCacheInActor(item.type, item.id) }
                if (finalOrder.isNotEmpty() && finalOrder.contains(videoId)) {
                    applyEpisodeToggleInActor(current, item, videoId, finalOrder, watched)
                    true
                } else {
                    // Metadata unavailable (offline/503): persist the durable episode intent without
                    // corrupting any existing `watchedBitfield`, and apply automatically once order arrives.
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
        ) {
            val now = clockMs()
            val posKey = "${item.id}|$videoId"
            if (watched) {
                explicitlyMarkedWatchedInPlay.add(posKey)
            } else {
                explicitlyMarkedWatchedInPlay.remove(posKey)
            }

            val scope = session.accountScope ?: LOCAL_ACCOUNT_SCOPE
            // First apply any older pending intents for this show in timestamp order, then this toggle.
            val existingEntity = database.libraryItemDao().getById(item.id)
            var currentItem = existingEntity?.toDomain() ?: StremioLibraryItem(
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
            for (intent in pending) {
                if (intent.videoId == videoId) continue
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

            database.withTransaction {
                database.libraryItemDao().upsert(
                    updated.toEntity(
                        velvetAddedMirror = existingEntity?.velvetAddedMirror ?: false,
                        mirrorTraktAccountScope = existingEntity?.mirrorTraktAccountScope,
                        mirrorMatchedIdsJson = existingEntity?.mirrorMatchedIdsJson,
                    ),
                )
                database.pendingEpisodeWatchIntentDao().deleteForItem(scope, item.id)
                if (session.isSignedIn) {
                    database.offlineMutationDao().enqueueReplacingDedupe(
                        OfflineMutationEntity(
                            accountScope = session.accountScope!!,
                            mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                            dedupeKey = updated.id,
                            payloadJson = json.encodeToString(StremioLibraryItem.serializer(), updated),
                            createdAtMs = now,
                        ),
                    )
                }
            }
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
            database.personalListDao().observeLists().map { list ->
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
            database.personalListDao().observeHomeLists().map { list ->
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
            database.personalListDao().observeItems(listId).map { entities ->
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
                val traktMutation: TraktWatchlistMutation?,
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
                        traktMutation = null,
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
                    traktMutation = togglePlan.traktMutation,
                    traktRowId = traktRowId,
                )
            }

            if (plan.unmappedForTrakt) {
                return WatchlistToggleResult.UnmappedForTrakt(item.id)
            }

            var traktSendResult = TraktMutationSendResult.SUCCEEDED
            if (plan.traktMutation != null && plan.traktRowId != null) {
                traktSendResult = try {
                    val validTrakt = requireValidTraktSession(expectedKey = plan.traktSession.key)
                    if (validTrakt == null) {
                        TraktMutationSendResult.QUEUED_OFFLINE
                    } else {
                        val counts = if (plan.traktMutation.add) {
                            traktClient.addToWatchlist(
                                validTrakt.credentials!!,
                                validTrakt.token!!.accessToken,
                                plan.traktMutation,
                            )
                        } else {
                            traktClient.removeFromWatchlist(
                                validTrakt.credentials!!,
                                validTrakt.token!!.accessToken,
                                plan.traktMutation,
                            )
                        }
                        if (isTraktMutationUnmatched(plan.traktMutation.add, counts)) {
                            runActor {
                                handleUnmatchedTraktWatchlistMutationInActor(
                                    expectedTraktKey = plan.traktSession.key,
                                    mutation = plan.traktMutation,
                                    rowId = plan.traktRowId,
                                )
                            }
                            TraktMutationSendResult.UNMATCHED
                        } else {
                            runActor {
                                if (readTraktSessionInActor().key == plan.traktSession.key) {
                                    database.offlineMutationDao().deleteById(plan.traktRowId)
                                }
                            }
                            TraktMutationSendResult.SUCCEEDED
                        }
                    }
                } catch (e: TraktApiException) {
                    runActor {
                        if (readTraktSessionInActor().key == plan.traktSession.key) {
                            database.offlineMutationDao().recordFailure(plan.traktRowId, e.errorCode)
                        }
                    }
                    TraktMutationSendResult.QUEUED_OFFLINE
                } catch (_: Exception) {
                    runActor {
                        if (readTraktSessionInActor().key == plan.traktSession.key) {
                            database.offlineMutationDao().recordFailure(plan.traktRowId, "trakt_watchlist_error")
                        }
                    }
                    TraktMutationSendResult.QUEUED_OFFLINE
                }
            }

            val stremioPushed = if (plan.stremioSession.isSignedIn) {
                pushStremioLibraryItems(plan.stremioSession, setOf(item.id)).acknowledged
            } else {
                true
            }

            return when (traktSendResult) {
                TraktMutationSendResult.UNMATCHED -> WatchlistToggleResult.UnmatchedOnTrakt(item.id)
                TraktMutationSendResult.QUEUED_OFFLINE -> WatchlistToggleResult.QueuedOffline
                TraktMutationSendResult.SUCCEEDED -> {
                    if (stremioPushed) WatchlistToggleResult.Synced else WatchlistToggleResult.QueuedOffline
                }
            }
        }

        override suspend fun setPersonalListEnabledOnHome(listId: String, enabled: Boolean) {
            runActor {
                database.personalListDao().setEnabledOnHome(listId, enabled)
            }
        }

        override suspend fun syncWatchlistAndLists(forceRefresh: Boolean): WatchlistSyncOutcome {
            // Replay any pending Trakt watchlist mutations for the active account first.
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

            val activities = runCatching { traktClient.getLastActivities(creds, accessToken) }.getOrNull()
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
                list.id to runCatching {
                    traktClient.getPersonalListItems(creds, accessToken, list.id)
                }.getOrDefault(emptyList())
            }

            data class SyncCommitOutcome(
                val outcome: WatchlistSyncOutcome,
                val stremioSession: StremioSessionSnapshot,
                val mirrorRemovalIds: Set<String>,
            )

            // Commit atomically inside the single actor, re-checking session, pending adds,
            // concurrent toggles, mirror ownership, mirror mtime, and progress!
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

                // Only consider mirrors that:
                // 1) Were created by THIS Trakt account,
                // 2) Existed at snapshot time and still have the EXACT same mtime (no concurrent progress/toggle),
                // 3) Have no pending Trakt add and were not concurrently toggled since snapshot.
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

                // Preserve any local watchlist mutations that occurred concurrently during network sync.
                val currentLocalWatchlistMap = database.watchlistDao().getAll()
                    .mapNotNull { e -> e.toDomain()?.let { e.id to it } }
                    .toMap()
                val mergedWatchlist = LinkedHashMap<String, WatchlistItem>()
                for (item in reconciliation.authoritativeWatchlist) {
                    if (item.id in concurrentlyToggledIds && item.id !in currentLocalWatchlistMap) {
                        // Concurrently removed locally while GET was in flight -> do not resurrect.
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
                    .filter {
                        it.mutationType == OfflineMutationTypes.TRAKT_WATCHLIST_ADD ||
                            it.mutationType == OfflineMutationTypes.TRAKT_WATCHLIST_REMOVE
                    }
                trakt to pending
            } ?: return

            val (startTrakt, pending) = plan
            if (pending.isEmpty()) return

            for (entity in pending) {
                val validTrakt = requireValidTraktSession(expectedKey = startTrakt.key) ?: return
                val mutation = runCatching {
                    json.decodeFromString(TraktWatchlistMutation.serializer(), entity.payloadJson)
                }.getOrNull()
                if (mutation == null) {
                    runActor {
                        if (readTraktSessionInActor().key == startTrakt.key) {
                            database.offlineMutationDao().deleteById(entity.id)
                        }
                    }
                    continue
                }
                try {
                    val counts = if (entity.mutationType == OfflineMutationTypes.TRAKT_WATCHLIST_ADD) {
                        traktClient.addToWatchlist(validTrakt.credentials!!, validTrakt.token!!.accessToken, mutation)
                    } else {
                        traktClient.removeFromWatchlist(validTrakt.credentials!!, validTrakt.token!!.accessToken, mutation)
                    }
                    runActor {
                        if (readTraktSessionInActor().key == startTrakt.key) {
                            if (isTraktMutationUnmatched(mutation.add, counts)) {
                                handleUnmatchedTraktWatchlistMutationInActor(startTrakt.key, mutation, entity.id)
                            } else {
                                database.offlineMutationDao().deleteById(entity.id)
                            }
                        }
                    }
                } catch (e: TraktApiException) {
                    runActor {
                        if (readTraktSessionInActor().key == startTrakt.key) {
                            database.offlineMutationDao().recordFailure(entity.id, e.errorCode)
                        }
                    }
                } catch (_: Exception) {
                    runActor {
                        if (readTraktSessionInActor().key == startTrakt.key) {
                            database.offlineMutationDao().recordFailure(entity.id, "trakt_watchlist_error")
                        }
                    }
                }
            }
        }

        private fun buildActivityFingerprint(a: TraktLastActivities): String =
            listOf(
                a.moviesWatchlistedAtIso.orEmpty(),
                a.showsWatchlistedAtIso.orEmpty(),
                a.listsUpdatedAtIso.orEmpty(),
            ).joinToString("|")
    }

    private enum class TraktMutationSendResult {
        SUCCEEDED,
        QUEUED_OFFLINE,
        UNMATCHED,
    }

    // --- SearchRepository ---

    private inner class DefaultSearchRepository : SearchRepository {
        override suspend fun search(query: String, typeFilter: String?): AddonFanOutResult<MetaPreview> {
            val addons = runActor { getInstalledAddonsInActor() }
            return addonClient.searchCatalogsParallel(addons, query, typeFilter)
        }
    }

    // --- SubtitleRepository ---

    private inner class DefaultSubtitleRepository : SubtitleRepository {
        override suspend fun getSubtitles(
            type: String,
            id: String,
            extra: Map<String, String>,
        ): AddonFanOutResult<ExternalSubtitle> {
            val addons = runActor { getInstalledAddonsInActor() }
            return addonClient.fetchSubtitlesParallel(addons, type, id, extra)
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
            val originalAttemptEpochMs: Long,
            val consumedHistoryKeys: Set<String>,
        ) : ScrobbleClaim
    }

    private inner class DefaultTraktScrobbleRepository : TraktScrobbleRepository {
        override suspend fun scrobble(request: TraktScrobbleRequest): ScrobbleExecutionResult =
            executeScrobble(request = request, expectedAccountScope = null, existingDurableRowId = null)

        /**
         * Single durable per-play scrobble flow shared by direct `scrobble()` and offline replay:
         * - Claims a per-play gate inside the single state actor (waiting outside on any in-flight play).
         * - Binds the attempt to one immutable [TraktSessionSnapshot]; never re-reads another account's token.
         * - Preserves the play's [originalAttemptEpochMs] across retries and reconciles against a tight
         *   window around that original timestamp, marking matched Trakt history IDs as consumed so one
         *   history entry can never satisfy two plays.
         */
        internal suspend fun executeScrobble(
            request: TraktScrobbleRequest,
            expectedAccountScope: String?,
            existingDurableRowId: Long?,
        ): ScrobbleExecutionResult {
            var claimed: ScrobbleClaim.Claimed? = null
            try {
                while (claimed == null) {
                    val claim = runActor {
                        val current = readTraktSessionInActor()
                        if (!current.isConnected) {
                            if (existingDurableRowId != null && expectedAccountScope != null) {
                                database.offlineMutationDao().deleteById(existingDurableRowId)
                            }
                            return@runActor ScrobbleClaim.SkipNow("trakt_disconnected")
                        }
                        val activeScope = current.accountScope!!
                        if (expectedAccountScope != null && activeScope != expectedAccountScope) {
                            if (existingDurableRowId != null) {
                                database.offlineMutationDao().deleteById(existingDurableRowId)
                            }
                            return@runActor ScrobbleClaim.SkipNow("account_scope_mismatch")
                        }

                        val playId = request.idempotencyKey
                        val gateKey = "$activeScope:$playId"
                        val existingGate = inFlightScrobbles[gateKey]
                        if (existingGate != null) {
                            return@runActor ScrobbleClaim.WaitOn(existingGate)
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
                            return@runActor ScrobbleClaim.SkipNow(decision.reason)
                        }

                        var durableRowId: Long? = null
                        var priorAttemptExists = false
                        var originalAttemptEpochMs = request.occurredAtEpochMs

                        if (request.completesHistoryEntry) {
                            val existingRow = database.offlineMutationDao().findByDedupeKey(
                                accountScope = activeScope,
                                mutationType = OfflineMutationTypes.TRAKT_SCROBBLE,
                                dedupeKey = playId,
                            )
                            if (existingDurableRowId != null && existingRow?.id != existingDurableRowId) {
                                return@runActor ScrobbleClaim.SkipNow("stale_queued_row")
                            }
                            if (existingRow != null) {
                                durableRowId = existingRow.id
                                priorAttemptExists = true
                                val decoded = decodeDurableScrobbleAttempt(existingRow.payloadJson)
                                originalAttemptEpochMs = decoded?.originalAttemptEpochMs ?: request.occurredAtEpochMs
                            } else {
                                val attempt = DurableScrobbleAttempt(
                                    playId = playId,
                                    request = request,
                                    originalAttemptEpochMs = request.occurredAtEpochMs,
                                )
                                durableRowId = database.offlineMutationDao().enqueueReplacingDedupe(
                                    OfflineMutationEntity(
                                        accountScope = activeScope,
                                        mutationType = OfflineMutationTypes.TRAKT_SCROBBLE,
                                        dedupeKey = playId,
                                        payloadJson = json.encodeToString(DurableScrobbleAttempt.serializer(), attempt),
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
                            originalAttemptEpochMs = originalAttemptEpochMs,
                            consumedHistoryKeys = consumed,
                        )
                    }

                    when (claim) {
                        is ScrobbleClaim.SkipNow -> return ScrobbleExecutionResult.Skipped(claim.reason)
                        is ScrobbleClaim.WaitOn -> claim.deferred.await()
                        is ScrobbleClaim.Claimed -> claimed = claim
                    }
                }

                val plan = claimed!!
                val activeScope = plan.session.accountScope!!
                val scopedCompletionKey = "$activeScope:${plan.playId}"

                try {
                    // Refresh ONLY if the bound session key is still active; NEVER pick up another account's token.
                    val validSession = requireValidTraktSession(expectedKey = plan.session.key)
                        ?: return if (request.completesHistoryEntry) {
                            ScrobbleExecutionResult.QueuedOffline(plan.playId)
                        } else {
                            ScrobbleExecutionResult.Skipped("trakt_session_changed")
                        }
                    val creds = validSession.credentials!!
                    val accessToken = validSession.token!!.accessToken

                    // Reconcile against targeted Trakt history around the ORIGINAL attempt timestamp
                    // whenever a prior STOP attempt already existed.
                    if (request.completesHistoryEntry && plan.priorAttemptExists) {
                        val windowStart = plan.originalAttemptEpochMs - SCROBBLE_HISTORY_RECONCILE_WINDOW_MS
                        val windowEnd = plan.originalAttemptEpochMs + SCROBBLE_HISTORY_RECONCILE_WINDOW_MS
                        val history = traktClient.getHistory(
                            credentials = creds,
                            accessToken = accessToken,
                            mediaType = request.mediaType,
                            itemIds = request.ids,
                            startAtEpochMs = windowStart,
                            endAtEpochMs = windowEnd,
                            limit = 100,
                        )
                        val matchedEntry = history
                            .asSequence()
                            .filter { entry ->
                                matchesHistoryEntry(request, entry) &&
                                    abs(entry.watchedAtEpochMs - plan.originalAttemptEpochMs) <= SCROBBLE_HISTORY_RECONCILE_WINDOW_MS &&
                                    "$activeScope:${entry.historyId}" !in plan.consumedHistoryKeys
                            }
                            .minByOrNull { entry -> abs(entry.watchedAtEpochMs - plan.originalAttemptEpochMs) }

                        if (matchedEntry != null) {
                            val historyKey = "$activeScope:${matchedEntry.historyId}"
                            val consumedNow = runActor {
                                if (readTraktSessionInActor().key != plan.session.key) return@runActor false
                                if (database.consumedTraktHistoryDao().exists(historyKey)) return@runActor false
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
                                true
                            }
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

                    val result = traktClient.scrobble(creds, accessToken, request)
                    if (request.completesHistoryEntry && (result.historyEntryRecorded || result.alreadyRecorded)) {
                        runActor {
                            if (readTraktSessionInActor().key != plan.session.key) return@runActor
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
                } catch (e: TraktApiException) {
                    if (!request.completesHistoryEntry) {
                        return ScrobbleExecutionResult.Skipped(e.errorCode)
                    }
                    runActor {
                        if (readTraktSessionInActor().key == plan.session.key && plan.durableRowId != null) {
                            database.offlineMutationDao().recordFailure(plan.durableRowId, e.errorCode)
                        }
                    }
                    return ScrobbleExecutionResult.QueuedOffline(plan.playId)
                } catch (_: Exception) {
                    if (!request.completesHistoryEntry) {
                        return ScrobbleExecutionResult.Skipped("trakt_scrobble_network_error")
                    }
                    runActor {
                        if (readTraktSessionInActor().key == plan.session.key && plan.durableRowId != null) {
                            database.offlineMutationDao().recordFailure(plan.durableRowId, "trakt_scrobble_network_error")
                        }
                    }
                    return ScrobbleExecutionResult.QueuedOffline(plan.playId)
                }
            } finally {
                val done = claimed
                if (done != null) {
                    runActor {
                        if (inFlightScrobbles[done.gateKey] === done.gate) {
                            inFlightScrobbles.remove(done.gateKey)
                        }
                    }
                    done.gate.complete(Unit)
                }
            }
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
                    val traktCreds = credentialsStore.getTraktCredentials()
                    val traktToken = credentialsStore.getTraktToken()
                    val remoteServer = credentialsStore.getRemoteServerConfig()
                    val lastSyncMs = database.syncMetadataDao().get(KEY_LAST_SYNC_MS)?.value?.toLongOrNull()
                    AccountState(
                        stremioSignedIn = stremio.isSignedIn,
                        stremioUser = stremioUser,
                        installedAddonsCount = addons.size,
                        traktConnected = traktCreds != null && traktToken != null,
                        traktCredentialsConfigured = traktCreds != null,
                        stremioTraktLinked = stremioUser?.traktLinked == true,
                        remoteServerConfigured = remoteServer != null,
                        pendingOfflineMutationsCount = pendingCount,
                        lastSyncEpochMs = lastSyncMs,
                    )
                }
            }.flowOn(Dispatchers.IO)

        override fun observeInstalledAddons(): Flow<List<AddonDescriptor>> =
            database.installedAddonDao().observeAll().map { entities ->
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
            val result = accountClient.loginWithPassword(email, password)
            completeStremioSignIn(authKey = result.authKey, user = result.user, expectedStartGen = null)
            runCatching { refreshAddons() }
            return result.user
        }

        /**
         * Atomically transitions the local Stremio session inside the single actor:
         * - Drops ALL local Stremio data not owned by [user.id] (anonymous data or a prior user's data).
         * - Preserves data & queued writes owned by [user.id] on same-user reauth.
         * - Saves credentials, owner metadata, and increments [stremioSessionGen] in one atomic step.
         */
        private suspend fun completeStremioSignIn(
            authKey: String,
            user: StremioUser,
            expectedStartGen: Long?,
        ): Boolean = runActor {
            if (expectedStartGen != null && stremioSessionGen != expectedStartGen) {
                return@runActor false
            }
            val currentOwner = database.syncMetadataDao().get(KEY_STREMIO_DATA_OWNER)?.value
            val prevUserId = credentialsStore.getStremioUser()?.id
            val newScope = "stremio:${user.id}"

            if (currentOwner != user.id || (prevUserId != null && prevUserId != user.id)) {
                clearStremioLocalDataInActor()
            } else {
                // Same user re-authenticating: still prune any foreign-scoped Stremio mutations.
                val pendingStremio = database.offlineMutationDao().getAllPending()
                    .filter { it.mutationType in OfflineMutationTypes.STREMIO_TYPES && it.accountScope != newScope }
                for (foreign in pendingStremio) {
                    database.offlineMutationDao().deleteById(foreign.id)
                }
            }

            stremioSessionGen++
            credentialsStore.saveStremioAuthKey(authKey)
            credentialsStore.saveStremioUser(user)
            database.syncMetadataDao().upsert(
                SyncMetadataEntity(KEY_STREMIO_DATA_OWNER, user.id, clockMs()),
            )
            notifyAccountChangedInActor()
            true
        }

        override suspend fun signOutStremio() {
            // Atomically clear credentials AND all Stremio DB/queue/cache state in ONE actor step
            // so no concurrent writer or observer can ever see a half-cleared state.
            val authKeyToRevoke = runActor {
                val key = credentialsStore.getStremioAuthKey()
                stremioSessionGen++
                credentialsStore.clearStremioSession()
                clearStremioLocalDataInActor()
                notifyAccountChangedInActor()
                key
            }
            if (!authKeyToRevoke.isNullOrBlank()) {
                runCatching { accountClient.logout(authKeyToRevoke) }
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
            runActor {
                if (readStremioSessionInActor().key == startSession.key) {
                    database.installedAddonDao().replaceAll(entities)
                    notifyAccountChangedInActor()
                }
            }
            return addons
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
                // Confirm authorized Trakt account identity BEFORE mutating any prior session or queue!
                // If `/users/settings` fails (e.g., 503), propagate the error and keep the prior session & queue intact.
                val newSlug = traktClient.getAccountSlug(creds, result.token.accessToken)
                val accepted = runActor {
                    if (traktSessionGen != startGen) {
                        return@runActor false
                    }
                    val prevSlug = credentialsStore.getTraktAccountId()
                    val newScope = "trakt:$newSlug"
                    if (prevSlug != newSlug) {
                        // Different Trakt account (or first confirmed identity over unowned local Trakt state):
                        // clear prior account's Trakt tables, queues, and completion keys atomically.
                        clearTraktLocalDataInActor()
                        traktSessionGen++
                    } else {
                        // Same Trakt account re-authorizing: preserve its queues & tables, drop any foreign rows.
                        val foreign = database.offlineMutationDao().getAllPending()
                            .filter { it.mutationType in OfflineMutationTypes.TRAKT_TYPES && it.accountScope != newScope }
                        for (row in foreign) {
                            database.offlineMutationDao().deleteById(row.id)
                        }
                    }
                    credentialsStore.saveTraktAccountId(newSlug)
                    credentialsStore.saveTraktToken(result.token)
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
            runActor {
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
                runCatching { meta.getMeta(itemType, itemId, forceRefresh = true) }
            }

            data class FlushSnapshot(
                val stremioSession: StremioSessionSnapshot,
                val traktSession: TraktSessionSnapshot,
                val ownedStremio: List<Pair<OfflineMutationEntity, StremioLibraryItem>>,
                val ownedTrakt: List<OfflineMutationEntity>,
                val initialDropped: Int,
                val initialSkipped: Int,
            )

            // Snapshot & drop foreign-scoped or corrupt rows atomically inside the actor.
            val snap = runActor {
                val stremio = readStremioSessionInActor()
                val trakt = readTraktSessionInActor()
                val allPending = database.offlineMutationDao().getAllPending()
                val ownedStremio = mutableListOf<Pair<OfflineMutationEntity, StremioLibraryItem>>()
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
                            ownedStremio.add(entity to item)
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
                FlushSnapshot(stremio, trakt, ownedStremio, ownedTrakt, dropped, skipped)
            }

            var succeeded = 0
            var failed = 0
            var droppedAsStale = snap.initialDropped
            var skipped = snap.initialSkipped

            // 1. Reconcile queued Stremio library mutations against current remote `_mtime`,
            //    then push winners through the unified per-item serialized pusher!
            if (snap.ownedStremio.isNotEmpty()) {
                if (!snap.stremioSession.isSignedIn) {
                    failed += snap.ownedStremio.size
                } else {
                    val queuedIds = snap.ownedStremio.map { it.second.id }.distinct()
                    val remoteMap = try {
                        accountClient.getLibraryItems(snap.stremioSession.authKey!!, ids = queuedIds, all = false)
                            .associateBy { it.id }
                    } catch (e: StremioAccountException) {
                        runActor {
                            if (readStremioSessionInActor().key == snap.stremioSession.key) {
                                for ((entity, _) in snap.ownedStremio) {
                                    database.offlineMutationDao().recordFailure(entity.id, e.errorCode)
                                }
                            }
                        }
                        failed += snap.ownedStremio.size
                        null
                    } catch (_: Exception) {
                        runActor {
                            if (readStremioSessionInActor().key == snap.stremioSession.key) {
                                for ((entity, _) in snap.ownedStremio) {
                                    database.offlineMutationDao().recordFailure(entity.id, "reconcile_fetch_error")
                                }
                            }
                        }
                        failed += snap.ownedStremio.size
                        null
                    }

                    if (remoteMap != null) {
                        val (winnerIds, remoteWonCount) = runActor {
                            val current = readStremioSessionInActor()
                            if (current.key != snap.stremioSession.key || !current.isSignedIn) {
                                return@runActor emptySet<String>() to 0
                            }
                            val scope = current.accountScope!!
                            val toPush = LinkedHashSet<String>()
                            var droppedLocal = 0

                            for ((entity, _) in snap.ownedStremio) {
                                // Re-read CURRENT pending row inside actor so a concurrent newer seek is never undone!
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

            // 2. Replay Trakt mutations strictly bound to the owning account scope (`entity.accountScope`)!
            val scrobbleRepo = scrobble as DefaultTraktScrobbleRepository
            for (entity in snap.ownedTrakt) {
                when (entity.mutationType) {
                    OfflineMutationTypes.TRAKT_SCROBBLE -> {
                        val attempt = decodeDurableScrobbleAttempt(entity.payloadJson)
                        if (attempt == null || !attempt.request.completesHistoryEntry) {
                            runActor { database.offlineMutationDao().deleteById(entity.id) }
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
                        val mutation = runCatching {
                            json.decodeFromString(TraktWatchlistMutation.serializer(), entity.payloadJson)
                        }.getOrNull()
                        if (mutation == null) {
                            runActor { database.offlineMutationDao().deleteById(entity.id) }
                            skipped++
                            continue
                        }
                        val validTrakt = runCatching {
                            requireValidTraktSession(expectedKey = snap.traktSession.key)
                        }.getOrNull()
                        if (validTrakt == null || validTrakt.accountScope != entity.accountScope) {
                            runActor {
                                if (readTraktSessionInActor().accountScope != entity.accountScope) {
                                    database.offlineMutationDao().deleteById(entity.id)
                                }
                            }
                            droppedAsStale++
                            continue
                        }
                        try {
                            val counts = if (entity.mutationType == OfflineMutationTypes.TRAKT_WATCHLIST_ADD) {
                                traktClient.addToWatchlist(validTrakt.credentials!!, validTrakt.token!!.accessToken, mutation)
                            } else {
                                traktClient.removeFromWatchlist(validTrakt.credentials!!, validTrakt.token!!.accessToken, mutation)
                            }
                            val unmatched = isTraktMutationUnmatched(mutation.add, counts)
                            runActor {
                                if (readTraktSessionInActor().key == snap.traktSession.key) {
                                    if (unmatched) {
                                        handleUnmatchedTraktWatchlistMutationInActor(snap.traktSession.key, mutation, entity.id)
                                    } else {
                                        database.offlineMutationDao().deleteById(entity.id)
                                    }
                                }
                            }
                            if (unmatched) skipped++ else succeeded++
                        } catch (e: TraktApiException) {
                            runActor {
                                if (readTraktSessionInActor().key == snap.traktSession.key) {
                                    database.offlineMutationDao().recordFailure(entity.id, e.errorCode)
                                }
                            }
                            failed++
                        } catch (_: Exception) {
                            runActor {
                                if (readTraktSessionInActor().key == snap.traktSession.key) {
                                    database.offlineMutationDao().recordFailure(entity.id, "trakt_watchlist_error")
                                }
                            }
                            failed++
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
        private const val KEY_TRAKT_ACTIVITIES = "trakt_last_activities_fp"
        private const val LOCAL_ACCOUNT_SCOPE = "stremio:local"
        private const val DEFAULT_TRAKT_SLUG = "default"

        private val processInstances = ConcurrentHashMap<String, DefaultVelvetDataClient>()

        /**
         * Returns the process-wide singleton [DefaultVelvetDataClient] for the given credential store
         * (`prefsName`, default [SecureCredentialsStore.DEFAULT_PREFS_NAME]). Milestone 3 UI ViewModels
         * and background workers should obtain their client through this factory so all writes share
         * one serialized state actor.
         */
        fun create(
            context: Context,
            prefsName: String = SecureCredentialsStore.DEFAULT_PREFS_NAME,
            catalogCacheTtlMs: Long = DEFAULT_CATALOG_CACHE_TTL_MS,
            metaCacheTtlMs: Long = DEFAULT_META_CACHE_TTL_MS,
            progressSyncIntervalMs: Long = DEFAULT_PROGRESS_SYNC_INTERVAL_MS,
        ): DefaultVelvetDataClient = processInstances.computeIfAbsent(prefsName) {
            val appContext = context.applicationContext
            DefaultVelvetDataClient(
                database = VelvetDataDatabase.create(appContext),
                credentialsStore = SecureCredentialsStore(appContext, prefsName = prefsName),
                catalogCacheTtlMs = catalogCacheTtlMs,
                metaCacheTtlMs = metaCacheTtlMs,
                progressSyncIntervalMs = progressSyncIntervalMs,
            )
        }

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
