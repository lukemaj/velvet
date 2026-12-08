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
import com.velvet.core.model.TraktScrobblePolicy
import com.velvet.core.model.TraktScrobbleRequest
import com.velvet.core.model.TraktToken
import com.velvet.core.model.TraktWatchlistMutation
import com.velvet.core.model.VideoEpisode
import com.velvet.core.model.WatchlistItem
import com.velvet.core.model.WatchlistSource
import com.velvet.core.model.WatchlistSyncEngine
import com.velvet.core.storage.data.CatalogCacheEntity
import com.velvet.core.storage.data.CompletedScrobbleEntity
import com.velvet.core.storage.data.InstalledAddonEntity
import com.velvet.core.storage.data.LibraryItemEntity
import com.velvet.core.storage.data.MetaCacheEntity
import com.velvet.core.storage.data.OfflineMutationEntity
import com.velvet.core.storage.data.OfflineMutationTypes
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
import com.velvet.core.stremio.TraktSyncCounts
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * Process-wide mutex registry keyed by credential store identity so multiple
 * [DefaultVelvetDataClient] instances sharing one [SecureCredentialsStore] serialize
 * single-use Trakt refresh token rotations on the same lock.
 */
private object TraktRefreshLockRegistry {
    private val locks = ConcurrentHashMap<String, Mutex>()
    fun lockFor(storeIdentity: String): Mutex = locks.computeIfAbsent(storeIdentity) { Mutex() }
}

class DefaultVelvetDataClient(
    private val database: VelvetDataDatabase,
    private val credentialsStore: SecureCredentialsStore,
    private val addonClient: StremioAddonClient = StremioAddonClient(),
    private val accountClient: StremioAccountClient = StremioAccountClient(),
    private val traktClient: TraktClient = TraktClient(),
    private val remoteServerClient: RemoteStreamingServerClient = RemoteStreamingServerClient(),
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val catalogCacheTtlMs: Long = DEFAULT_CATALOG_CACHE_TTL_MS,
    private val metaCacheTtlMs: Long = DEFAULT_META_CACHE_TTL_MS,
    private val progressSyncIntervalMs: Long = DEFAULT_PROGRESS_SYNC_INTERVAL_MS,
) : VelvetDataClient {

    private val accountRevision = MutableStateFlow(0L)
    private val stremioSessionGen = AtomicLong(0L)
    private val traktSessionGen = AtomicLong(0L)

    // Shared state mutexes prevent sign-out / account-switch TOCTOU races with in-flight writes.
    private val stremioStateMutex = Mutex()
    private val traktStateMutex = Mutex()
    private val scrobbleMutex = Mutex()
    private val itemPushMutexes = ConcurrentHashMap<String, Mutex>()

    // Per-session playback position & progress-push throttle trackers (in-memory, cleared on sign-out).
    private val lastPlaybackPositions = ConcurrentHashMap<String, Long>()
    private val lastProgressPushMs = ConcurrentHashMap<String, Long>()

    override val catalogs: CatalogRepository = DefaultCatalogRepository()
    override val meta: MetaRepository = DefaultMetaRepository()
    override val streams: StreamRepository = DefaultStreamRepository()
    override val library: LibraryRepository = DefaultLibraryRepository()
    override val watchlist: WatchlistRepository = DefaultWatchlistRepository()
    override val search: SearchRepository = DefaultSearchRepository()
    override val subtitles: SubtitleRepository = DefaultSubtitleRepository()
    override val scrobble: TraktScrobbleRepository = DefaultTraktScrobbleRepository()
    override val account: AccountRepository = DefaultAccountRepository()

    private fun notifyAccountChanged() {
        accountRevision.value = accountRevision.value + 1L
    }

    private fun itemPushLock(itemId: String): Mutex =
        itemPushMutexes.computeIfAbsent(itemId) { Mutex() }

    private suspend inline fun <T> withCreds(crossinline block: SecureCredentialsStore.() -> T): T =
        withContext(Dispatchers.IO) { credentialsStore.block() }

    private suspend fun currentStremioAccountScope(): String? =
        withCreds { getStremioUser()?.id?.takeIf { it.isNotBlank() }?.let { "stremio:$it" } }

    private suspend fun currentTraktAccountScope(): String? = withCreds {
        val token = getTraktToken() ?: return@withCreds null
        val slug = getTraktAccountId()?.takeIf { it.isNotBlank() }
            ?: "tok_${sha256Hex(token.refreshToken).take(16)}"
        "trakt:$slug"
    }

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private suspend fun getInstalledAddons(): List<AddonDescriptor> =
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

    private suspend fun getOrderedVideoIdsFromCache(type: String, id: String): List<String> {
        val cached = database.metaCacheDao().get("$type|$id") ?: return emptyList()
        val metaItem = runCatching { json.decodeFromString(MetaItem.serializer(), cached.metaJson) }.getOrNull()
            ?: return emptyList()
        return sortVideosToOrderedIds(metaItem.videos)
    }

    /**
     * Serializes single-use Trakt refresh token rotation on a process-wide mutex keyed by
     * [SecureCredentialsStore.storeIdentity] so even multiple client instances sharing one
     * credential store never double-spend a refresh token.
     */
    private suspend fun requireValidTraktSession(): Pair<TraktClientCredentials, TraktToken>? {
        val initial = withCreds {
            val c = getTraktCredentials() ?: return@withCreds null
            val t = getTraktToken() ?: return@withCreds null
            c to t
        } ?: return null
        val nowSec = clockMs() / 1000L
        if (!initial.second.isExpired(nowSec)) {
            return initial
        }
        val refreshLock = TraktRefreshLockRegistry.lockFor(credentialsStore.storeIdentity)
        return refreshLock.withLock {
            val latest = withCreds {
                val c = getTraktCredentials() ?: return@withCreds null
                val t = getTraktToken() ?: return@withCreds null
                c to t
            } ?: return@withLock null
            val checkSec = clockMs() / 1000L
            if (!latest.second.isExpired(checkSec)) {
                return@withLock latest
            }
            val startGen = traktSessionGen.get()
            val refreshed = traktClient.refreshToken(latest.first, latest.second.refreshToken)
            if (traktSessionGen.get() != startGen) {
                return@withLock null
            }
            withCreds { saveTraktToken(refreshed) }
            notifyAccountChanged()
            latest.first to refreshed
        }
    }

    private fun LibraryItemEntity.toDomain(): StremioLibraryItem? =
        runCatching { json.decodeFromString(StremioLibraryItem.serializer(), itemJson) }.getOrNull()

    private fun StremioLibraryItem.toEntity(velvetAddedMirror: Boolean): LibraryItemEntity =
        LibraryItemEntity(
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
        )

    private fun WatchlistItem.toEntity(): WatchlistItemEntity =
        WatchlistItemEntity(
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

    private suspend fun clearStremioLocalStateLocked() {
        stremioStateMutex.withLock {
            stremioSessionGen.incrementAndGet()
            lastPlaybackPositions.clear()
            lastProgressPushMs.clear()
            database.withTransaction {
                database.installedAddonDao().deleteAll()
                database.catalogCacheDao().deleteAll()
                database.metaCacheDao().deleteAll()
                database.libraryItemDao().deleteAll()
                database.offlineMutationDao().deleteByMutationTypes(OfflineMutationTypes.STREMIO_TYPES)
                database.syncMetadataDao().deleteByKey(KEY_LAST_SYNC_MS)
            }
        }
    }

    private suspend fun clearTraktLocalStateLocked() {
        traktStateMutex.withLock {
            traktSessionGen.incrementAndGet()
            database.withTransaction {
                database.watchlistDao().deleteAll()
                database.personalListDao().deleteAllItems()
                database.personalListDao().deleteAllLists()
                database.offlineMutationDao().deleteByMutationTypes(OfflineMutationTypes.TRAKT_TYPES)
                database.completedScrobbleDao().deleteAll()
                database.syncMetadataDao().deleteByKey(KEY_TRAKT_ACTIVITIES)
            }
        }
    }

    /**
     * Pushes a single item to `datastorePut` serialized per item and acknowledges ONLY the exact
     * [queuedRowId] that was sent so a newer concurrent write is never deleted by an older ack.
     */
    private suspend fun pushOrKeepQueuedLibraryItem(
        item: StremioLibraryItem,
        queuedRowId: Long,
        sessionGen: Long,
    ): Boolean = itemPushLock(item.id).withLock {
        val authKey = withCreds { getStremioAuthKey() }
        if (authKey.isNullOrBlank() || stremioSessionGen.get() != sessionGen) {
            return@withLock false
        }
        try {
            val ack = accountClient.putLibraryItems(authKey, listOf(item))
            if (ack) {
                stremioStateMutex.withLock {
                    if (stremioSessionGen.get() == sessionGen) {
                        database.offlineMutationDao().deleteById(queuedRowId)
                    }
                }
            }
            ack
        } catch (_: StremioAccountException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun persistLibraryChangeAndMaybeSync(
        updated: StremioLibraryItem,
        velvetAddedMirror: Boolean,
        pushNow: Boolean,
    ): Boolean {
        val enqueued: Pair<Long, Long>? = stremioStateMutex.withLock {
            val sessionGen = stremioSessionGen.get()
            val accountScope = currentStremioAccountScope()
            var rowId: Long? = null
            database.withTransaction {
                database.libraryItemDao().upsert(updated.toEntity(velvetAddedMirror = velvetAddedMirror))
                if (accountScope != null) {
                    rowId = database.offlineMutationDao().enqueueReplacingDedupe(
                        OfflineMutationEntity(
                            accountScope = accountScope,
                            mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                            dedupeKey = updated.id,
                            payloadJson = json.encodeToString(StremioLibraryItem.serializer(), updated),
                            createdAtMs = clockMs(),
                        ),
                    )
                }
            }
            rowId?.let { it to sessionGen }
        }
        if (pushNow && enqueued != null) {
            val ok = pushOrKeepQueuedLibraryItem(updated, enqueued.first, enqueued.second)
            if (ok) {
                lastProgressPushMs[updated.id] = clockMs()
            }
            return ok
        }
        return false
    }

    private fun isTraktMutationUnmatched(add: Boolean, counts: TraktSyncCounts): Boolean =
        if (add) {
            counts.addedMovies == 0 && counts.addedShows == 0 &&
                counts.existingMovies == 0 && counts.existingShows == 0 &&
                counts.totalNotFound > 0
        } else {
            counts.deletedMovies == 0 && counts.deletedShows == 0 && counts.totalNotFound > 0
        }

    /**
     * Single shared handler for Trakt `not_found` watchlist responses across all send paths
     * (`toggleWatchlist`, `flushTraktWatchlistMutationsOnly`, and `flushOfflineQueue`):
     * removes the queued mutation, rolls back local watchlist cache on add, AND clears
     * `velvetAddedMirror = false` so subsequent syncs never tombstone the user's Stremio item.
     */
    private suspend fun handleUnmatchedTraktWatchlistMutation(
        sessionGen: Long,
        mutation: TraktWatchlistMutation,
        rowId: Long,
    ) {
        traktStateMutex.withLock {
            if (traktSessionGen.get() != sessionGen) return@withLock
            database.withTransaction {
                database.offlineMutationDao().deleteById(rowId)
                if (mutation.add) {
                    database.watchlistDao().deleteById(mutation.itemId)
                    database.libraryItemDao().setVelvetAddedMirror(mutation.itemId, false)
                }
            }
        }
    }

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
            val startGen = stremioSessionGen.get()
            val instanceHash = sha256Hex(ref.transportUrl.trim())
            val extraKey = extra.entries.sortedBy { it.key }.joinToString("&") { "${it.key}=${it.value}" }
            val cacheKey = "$instanceHash|${ref.addonId}|${ref.type}|${ref.catalogId}|$extraKey"
            val now = clockMs()
            val cached = database.catalogCacheDao().get(cacheKey)
            if (!forceRefresh && cached != null && (now - cached.fetchedAtMs) <= catalogCacheTtlMs) {
                val cachedItems = runCatching {
                    json.decodeFromString(ListSerializer(MetaPreview.serializer()), cached.itemsJson)
                }.getOrNull()
                if (cachedItems != null) {
                    return CatalogPage(
                        ref = ref,
                        items = cachedItems,
                        hasMore = cachedItems.size >= 20,
                        fromCache = true,
                        fetchedAtEpochMs = cached.fetchedAtMs,
                    )
                }
            }

            val addon = getInstalledAddons().firstOrNull { it.transportUrl == ref.transportUrl }
                ?: AddonDescriptor(
                    transportUrl = ref.transportUrl,
                    manifest = AddonManifest(
                        id = ref.addonId,
                        version = "0.0.1",
                        name = ref.addonName,
                    ),
                )

            return try {
                val items = addonClient.fetchCatalog(addon, ref.type, ref.catalogId, extra)
                stremioStateMutex.withLock {
                    if (stremioSessionGen.get() == startGen) {
                        database.catalogCacheDao().upsert(
                            CatalogCacheEntity(
                                cacheKey = cacheKey,
                                addonId = ref.addonId,
                                type = ref.type,
                                catalogId = ref.catalogId,
                                itemsJson = json.encodeToString(ListSerializer(MetaPreview.serializer()), items),
                                fetchedAtMs = now,
                            ),
                        )
                    }
                }
                CatalogPage(
                    ref = ref,
                    items = items,
                    hasMore = items.size >= 20,
                    fromCache = false,
                    fetchedAtEpochMs = now,
                )
            } catch (e: Exception) {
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

    private inner class DefaultMetaRepository : MetaRepository {
        override suspend fun getMeta(type: String, id: String, forceRefresh: Boolean): MetaItem? {
            val startGen = stremioSessionGen.get()
            val cacheKey = "$type|$id"
            val now = clockMs()
            val cached = database.metaCacheDao().get(cacheKey)
            if (!forceRefresh && cached != null && (now - cached.fetchedAtMs) <= metaCacheTtlMs) {
                val parsed = runCatching { json.decodeFromString(MetaItem.serializer(), cached.metaJson) }.getOrNull()
                if (parsed != null) return parsed
            }
            val addons = getInstalledAddons()
            val fresh = addonClient.fetchMetaParallel(addons, type, id)
            if (fresh != null) {
                stremioStateMutex.withLock {
                    if (stremioSessionGen.get() == startGen) {
                        database.metaCacheDao().upsert(
                            MetaCacheEntity(
                                cacheKey = cacheKey,
                                type = type,
                                id = id,
                                metaJson = json.encodeToString(MetaItem.serializer(), fresh),
                                fetchedAtMs = now,
                            ),
                        )
                    }
                }
                return fresh
            }
            return cached?.let {
                runCatching { json.decodeFromString(MetaItem.serializer(), it.metaJson) }.getOrNull()
            }
        }
    }

    private inner class DefaultStreamRepository : StreamRepository {
        override suspend fun getStreams(type: String, id: String): AddonFanOutResult<AddonStream> =
            addonClient.fetchStreamsParallel(getInstalledAddons(), type, id)

        override suspend fun resolveStreamUrl(
            source: StreamSource,
            serverConfig: RemoteServerConfig?,
        ): String = when (source) {
            is StreamSource.DirectHttp -> source.url
            is StreamSource.RemoteTorrent -> {
                val cfg = serverConfig ?: withCreds { getRemoteServerConfig() }
                    ?: throw IllegalStateException("RemoteServerConfig is required to resolve torrent streams")
                remoteServerClient.resolveTorrent(cfg, source).url
            }
        }
    }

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
            val startGen = stremioSessionGen.get()
            val authKey = withCreds { getStremioAuthKey() }
            val accountScope = currentStremioAccountScope()
            if (authKey.isNullOrBlank() || accountScope == null) {
                return LibrarySyncOutcome(syncedRemoteCount = 0, pushedLocalCount = 0, queuedOffline = true)
            }

            // Refresh user metadata (including `traktLinked`) during sync.
            runCatching { accountClient.getUser(authKey) }.getOrNull()?.let { freshUser ->
                stremioStateMutex.withLock {
                    if (stremioSessionGen.get() == startGen) {
                        withCreds { saveStremioUser(freshUser) }
                    }
                }
            }

            val remoteItems = try {
                accountClient.getLibraryItems(authKey, all = true)
            } catch (_: Exception) {
                return LibrarySyncOutcome(syncedRemoteCount = 0, pushedLocalCount = 0, queuedOffline = true)
            }

            // Perform LWW merge + local Room writes atomically under stremioStateMutex while checking generation!
            var toPushWithMaxRowId: List<Pair<StremioLibraryItem, Long?>> = emptyList()
            var syncedRemoteCount = 0
            val stillValid = stremioStateMutex.withLock {
                if (stremioSessionGen.get() != startGen) return@withLock false

                val localEntities = database.libraryItemDao().getAll()
                val localMirrorMap = localEntities.associate { it.id to it.velvetAddedMirror }
                val localMap = localEntities.mapNotNull { entity -> entity.toDomain()?.let { entity.id to it } }.toMap()
                val remoteMap = remoteItems.associateBy { it.id }

                val mergeResult = LibrarySyncMerger.merge(localMap, remoteMap)
                syncedRemoteCount = mergeResult.updatedLocally.size

                if (mergeResult.updatedLocally.isNotEmpty()) {
                    val toStore = mergeResult.updatedLocally.map { item ->
                        item.toEntity(velvetAddedMirror = if (item.removed) false else (localMirrorMap[item.id] ?: false))
                    }
                    database.withTransaction {
                        database.libraryItemDao().upsertAll(toStore)
                        for (wonRemote in mergeResult.updatedLocally) {
                            database.offlineMutationDao().deleteByDedupeKey(
                                accountScope = accountScope,
                                mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                                dedupeKey = wonRemote.id,
                            )
                        }
                    }
                }

                // Capture exact pending row ID per item before bulk push so a concurrent newer write is never deleted.
                toPushWithMaxRowId = mergeResult.toPushRemote.map { item ->
                    val existingRow = database.offlineMutationDao().findByDedupeKey(
                        accountScope = accountScope,
                        mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                        dedupeKey = item.id,
                    )
                    item to existingRow?.id
                }
                true
            }
            if (!stillValid) {
                return LibrarySyncOutcome(syncedRemoteCount = 0, pushedLocalCount = 0, queuedOffline = false)
            }

            var pushedCount = 0
            var queuedOffline = false
            if (toPushWithMaxRowId.isNotEmpty()) {
                try {
                    val ack = accountClient.putLibraryItems(authKey, toPushWithMaxRowId.map { it.first })
                    if (ack) {
                        stremioStateMutex.withLock {
                            if (stremioSessionGen.get() == startGen) {
                                pushedCount = toPushWithMaxRowId.size
                                for ((item, maxRowId) in toPushWithMaxRowId) {
                                    if (maxRowId != null) {
                                        database.offlineMutationDao().deleteByDedupeKeyUpToId(
                                            accountScope = accountScope,
                                            mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                                            dedupeKey = item.id,
                                            maxId = maxRowId,
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        queuedOffline = true
                    }
                } catch (_: Exception) {
                    queuedOffline = true
                    stremioStateMutex.withLock {
                        if (stremioSessionGen.get() == startGen) {
                            for ((item, existingRowId) in toPushWithMaxRowId) {
                                val currentRow = database.offlineMutationDao().findByDedupeKey(
                                    accountScope = accountScope,
                                    mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                                    dedupeKey = item.id,
                                )
                                if (existingRowId == null && currentRow == null) {
                                    database.offlineMutationDao().enqueueReplacingDedupe(
                                        OfflineMutationEntity(
                                            accountScope = accountScope,
                                            mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                                            dedupeKey = item.id,
                                            payloadJson = json.encodeToString(StremioLibraryItem.serializer(), item),
                                            createdAtMs = clockMs(),
                                            lastError = "sync_push_failed",
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            stremioStateMutex.withLock {
                if (stremioSessionGen.get() == startGen) {
                    database.syncMetadataDao().upsert(
                        SyncMetadataEntity(KEY_LAST_SYNC_MS, clockMs().toString(), clockMs()),
                    )
                    notifyAccountChanged()
                }
            }

            return LibrarySyncOutcome(
                syncedRemoteCount = syncedRemoteCount,
                pushedLocalCount = pushedCount,
                queuedOffline = queuedOffline,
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
            val now = clockMs()
            val existingEntity = database.libraryItemDao().getById(item.id)
            val existing = existingEntity?.toDomain()
            val targetVideoId = videoId ?: existing?.state?.videoId ?: item.id
            val orderedVideoIds = if (item.type == "series") {
                getOrderedVideoIdsFromCache(item.type, item.id)
            } else {
                emptyList()
            }

            val posKey = "${item.id}|$targetVideoId"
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

            val lastPush = lastProgressPushMs[item.id]
            val shouldPushNow = progressResult.newlyCompleted ||
                isSeek ||
                isNewPlaySession ||
                lastPush == null ||
                (now - lastPush) >= progressSyncIntervalMs

            persistLibraryChangeAndMaybeSync(
                updated = updated,
                velvetAddedMirror = existingEntity?.velvetAddedMirror ?: false,
                pushNow = shouldPushNow,
            )
        }

        override suspend fun finishPlaybackSession(
            item: MetaPreview,
            positionMs: Long,
            durationMs: Long,
            videoId: String?,
        ) {
            val now = clockMs()
            val existingEntity = database.libraryItemDao().getById(item.id)
            val existing = existingEntity?.toDomain()
            val targetVideoId = videoId ?: existing?.state?.videoId ?: item.id
            lastPlaybackPositions.remove("${item.id}|$targetVideoId")

            val endedState = LibraryProgressCalculator.applyPlaybackEnded(
                prevState = existing?.state ?: LibraryItemState(videoId = targetVideoId),
                positionMs = positionMs,
                durationMs = durationMs,
                nowEpochMs = now,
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

            persistLibraryChangeAndMaybeSync(
                updated = updated,
                velvetAddedMirror = existingEntity?.velvetAddedMirror ?: false,
                pushNow = true,
            )
        }

        override suspend fun markWatched(item: MetaPreview, watched: Boolean, videoId: String?) {
            if (videoId != null && videoId != item.id) {
                markEpisodeWatched(item = item, videoId = videoId, orderedVideoIds = emptyList(), watched = watched)
                return
            }

            val now = clockMs()
            val existingEntity = database.libraryItemDao().getById(item.id)
            val existing = existingEntity?.toDomain()
            val prevState = existing?.state ?: LibraryItemState()
            val nextState = if (watched) {
                prevState.copy(
                    timesWatched = (prevState.timesWatched + 1).coerceAtLeast(1),
                    flaggedWatched = 1,
                    timeOffsetMs = 0L,
                    lastWatchedEpochMs = now,
                    videoId = videoId ?: prevState.videoId ?: item.id,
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

            persistLibraryChangeAndMaybeSync(
                updated = updated,
                velvetAddedMirror = existingEntity?.velvetAddedMirror ?: false,
                pushNow = true,
            )
        }

        override suspend fun markEpisodeWatched(
            item: MetaPreview,
            videoId: String,
            orderedVideoIds: List<String>,
            watched: Boolean,
        ) {
            val now = clockMs()
            val existingEntity = database.libraryItemDao().getById(item.id)
            val existing = existingEntity?.toDomain()

            // Resolve full episode order from caller -> meta cache -> live meta fetch.
            // If unavailable, pass emptyList() so `applyMarkEpisodeWatched` preserves any existing bitfield!
            val resolvedOrder = when {
                orderedVideoIds.isNotEmpty() -> orderedVideoIds
                else -> {
                    getOrderedVideoIdsFromCache(item.type, item.id).ifEmpty {
                        runCatching { meta.getMeta(item.type, item.id) }
                            .getOrNull()
                            ?.let { sortVideosToOrderedIds(it.videos) }
                            .orEmpty()
                    }
                }
            }

            val nextState = LibraryProgressCalculator.applyMarkEpisodeWatched(
                prevState = existing?.state ?: LibraryItemState(),
                videoId = videoId,
                orderedVideoIds = resolvedOrder,
                watched = watched,
                nowEpochMs = now,
            )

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

            persistLibraryChangeAndMaybeSync(
                updated = updated,
                velvetAddedMirror = existingEntity?.velvetAddedMirror ?: false,
                pushNow = true,
            )
        }

        override suspend fun removeFromLibrary(itemId: String) {
            val now = clockMs()
            val existingEntity = database.libraryItemDao().getById(itemId)
            val existing = existingEntity?.toDomain() ?: return
            val tombstone = existing.copy(
                removed = true,
                temp = false,
                mtimeEpochMs = maxOf(now, existing.mtimeEpochMs + 1L),
            )
            persistLibraryChangeAndMaybeSync(updated = tombstone, velvetAddedMirror = false, pushNow = true)
        }
    }

    private inner class DefaultWatchlistRepository : WatchlistRepository {
        override fun observeWatchlist(): Flow<List<WatchlistItem>> =
            combine(
                accountRevision,
                database.watchlistDao().observeAll(),
                database.libraryItemDao().observeAll(),
            ) { _, traktEntities, libraryEntities ->
                val traktConnected = credentialsStore.getTraktCredentials() != null &&
                    credentialsStore.getTraktToken() != null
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
            val now = clockMs()
            val traktConnected = withCreds { getTraktCredentials() != null && getTraktToken() != null }
            val traktScope = currentTraktAccountScope()
            val existingEntity = database.libraryItemDao().getById(item.id)
            val existingLib = existingEntity?.toDomain()

            val plan = WatchlistSyncEngine.buildTogglePlan(
                item = item,
                addToWatchlist = add,
                traktConnected = traktConnected,
                existingLibraryItem = existingLib,
                nowEpochMs = now,
                explicitIds = explicitIds,
            )

            // Do not send `{"ids":{}}` to Trakt when a title has no Trakt-mappable identifier.
            if (plan.unmappedForTrakt) {
                persistLibraryChangeAndMaybeSync(
                    updated = plan.stremioLibraryMutation,
                    velvetAddedMirror = false,
                    pushNow = true,
                )
                return WatchlistToggleResult.UnmappedForTrakt(item.id)
            }

            val nextMirrorFlag = when {
                !add -> false
                plan.markAsVelvetAddedMirror -> true
                else -> existingEntity?.velvetAddedMirror ?: false
            }

            val traktMutation = plan.traktMutation
            val traktMutationType = if (add) {
                OfflineMutationTypes.TRAKT_WATCHLIST_ADD
            } else {
                OfflineMutationTypes.TRAKT_WATCHLIST_REMOVE
            }
            val oppositeTraktType = if (add) {
                OfflineMutationTypes.TRAKT_WATCHLIST_REMOVE
            } else {
                OfflineMutationTypes.TRAKT_WATCHLIST_ADD
            }

            var stremioRowId: Long? = null
            var stremioGen = 0L
            var traktRowId: Long? = null
            var traktGen = 0L

            // Persist local state and BOTH write intents atomically in a single Room transaction.
            stremioStateMutex.withLock {
                traktStateMutex.withLock {
                    stremioGen = stremioSessionGen.get()
                    traktGen = traktSessionGen.get()
                    val stremioScope = currentStremioAccountScope()
                    database.withTransaction {
                        database.libraryItemDao().upsert(plan.stremioLibraryMutation.toEntity(velvetAddedMirror = nextMirrorFlag))
                        if (stremioScope != null) {
                            stremioRowId = database.offlineMutationDao().enqueueReplacingDedupe(
                                OfflineMutationEntity(
                                    accountScope = stremioScope,
                                    mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                                    dedupeKey = item.id,
                                    payloadJson = json.encodeToString(StremioLibraryItem.serializer(), plan.stremioLibraryMutation),
                                    createdAtMs = now,
                                ),
                            )
                        }
                        if (traktConnected && traktScope != null && traktMutation != null) {
                            if (add) {
                                val watchlistEntry = WatchlistItem(
                                    id = item.id,
                                    type = item.type,
                                    title = item.name,
                                    poster = item.poster,
                                    ids = traktMutation.ids,
                                    listedAtEpochMs = now,
                                    source = WatchlistSource.TRAKT,
                                )
                                database.watchlistDao().upsert(watchlistEntry.toEntity())
                            } else {
                                database.watchlistDao().deleteById(item.id)
                            }
                            database.offlineMutationDao().deleteByDedupeKey(traktScope, oppositeTraktType, item.id)
                            traktRowId = database.offlineMutationDao().enqueueReplacingDedupe(
                                OfflineMutationEntity(
                                    accountScope = traktScope,
                                    mutationType = traktMutationType,
                                    dedupeKey = item.id,
                                    payloadJson = json.encodeToString(TraktWatchlistMutation.serializer(), traktMutation),
                                    createdAtMs = now,
                                ),
                            )
                        }
                    }
                }
            }

            var anyQueuedOffline = false

            if (traktConnected && traktMutation != null && traktRowId != null) {
                when (sendTraktWatchlistMutation(traktMutation, traktRowId!!, traktGen)) {
                    TraktMutationSendResult.SUCCEEDED -> Unit
                    TraktMutationSendResult.QUEUED_OFFLINE -> anyQueuedOffline = true
                    TraktMutationSendResult.UNMATCHED -> {
                        handleUnmatchedTraktWatchlistMutation(traktGen, traktMutation, traktRowId!!)
                        if (stremioRowId != null) {
                            pushOrKeepQueuedLibraryItem(plan.stremioLibraryMutation, stremioRowId!!, stremioGen)
                        }
                        return WatchlistToggleResult.UnmatchedOnTrakt(item.id)
                    }
                }
            }

            if (stremioRowId != null) {
                val stremioOk = pushOrKeepQueuedLibraryItem(plan.stremioLibraryMutation, stremioRowId!!, stremioGen)
                if (!stremioOk) anyQueuedOffline = true
            }

            return if (anyQueuedOffline) WatchlistToggleResult.QueuedOffline else WatchlistToggleResult.Synced
        }

        private suspend fun sendTraktWatchlistMutation(
            mutation: TraktWatchlistMutation,
            rowId: Long,
            sessionGen: Long,
        ): TraktMutationSendResult {
            val session = runCatching { requireValidTraktSession() }.getOrNull()
                ?: return TraktMutationSendResult.QUEUED_OFFLINE
            if (traktSessionGen.get() != sessionGen) return TraktMutationSendResult.QUEUED_OFFLINE
            return try {
                val (creds, token) = session
                val counts = if (mutation.add) {
                    traktClient.addToWatchlist(creds, token.accessToken, mutation)
                } else {
                    traktClient.removeFromWatchlist(creds, token.accessToken, mutation)
                }
                if (isTraktMutationUnmatched(mutation.add, counts)) {
                    TraktMutationSendResult.UNMATCHED
                } else {
                    traktStateMutex.withLock {
                        if (traktSessionGen.get() == sessionGen) {
                            database.offlineMutationDao().deleteById(rowId)
                        }
                    }
                    TraktMutationSendResult.SUCCEEDED
                }
            } catch (_: Exception) {
                TraktMutationSendResult.QUEUED_OFFLINE
            }
        }

        override suspend fun setPersonalListEnabledOnHome(listId: String, enabled: Boolean) {
            database.personalListDao().setEnabledOnHome(listId, enabled)
        }

        override suspend fun syncWatchlistAndLists(forceRefresh: Boolean): WatchlistSyncOutcome {
            val startTraktGen = traktSessionGen.get()
            val startStremioGen = stremioSessionGen.get()
            val traktScope = currentTraktAccountScope()
            val session = requireValidTraktSession()
            if (session == null || traktScope == null) {
                val fallback = WatchlistSyncEngine.fallbackWatchlistFromStremioLibrary(
                    database.libraryItemDao().getAll().mapNotNull { it.toDomain() },
                )
                return WatchlistSyncOutcome(itemCount = fallback.size, personalListsCount = 0)
            }

            val (creds, token) = session

            // Flush any queued Trakt watchlist toggles first (using shared `not_found` handler!).
            flushTraktWatchlistMutationsOnly(traktScope, startTraktGen)

            // Collect still-unresolved local Trakt add intents so a failed POST + successful GET never deletes them!
            val stillPendingAdds = database.offlineMutationDao().getPendingForAccount(traktScope)
                .filter { it.mutationType == OfflineMutationTypes.TRAKT_WATCHLIST_ADD }
                .mapNotNull { runCatching { json.decodeFromString(TraktWatchlistMutation.serializer(), it.payloadJson) }.getOrNull() }
            val pendingTraktAddIds = stillPendingAdds.map { it.itemId }.toSet()

            val activities = traktClient.getLastActivities(creds, token.accessToken)
            val activityStamp = buildActivityFingerprint(activities)
            val prevStamp = database.syncMetadataDao().get(KEY_TRAKT_ACTIVITIES)?.value
            val cachedWatchlist = database.watchlistDao().getAll()
            val cachedLists = database.personalListDao().getLists()

            if (!forceRefresh && prevStamp != null && prevStamp == activityStamp && cachedWatchlist.isNotEmpty() && pendingTraktAddIds.isEmpty()) {
                return WatchlistSyncOutcome(
                    itemCount = cachedWatchlist.size,
                    personalListsCount = cachedLists.size,
                    skippedUnchangedByLastActivities = true,
                )
            }

            // Fetch ALL pages before mutating local Room state; partial page failures throw & preserve prior snapshot.
            val remoteWatchlist = traktClient.getWatchlist(creds, token.accessToken)
            val remoteLists = traktClient.getPersonalLists(creds, token.accessToken)
            val remoteListItemsByListId = LinkedHashMap<String, List<PersonalListItem>>(remoteLists.size)
            for (list in remoteLists) {
                remoteListItemsByListId[list.id] = traktClient.getPersonalListItems(creds, token.accessToken, list.id)
            }

            if (traktSessionGen.get() != startTraktGen) {
                return WatchlistSyncOutcome(itemCount = 0, personalListsCount = 0)
            }

            val localEntities = database.libraryItemDao().getAll()
            val localLibraryMap = localEntities
                .mapNotNull { e -> e.toDomain()?.let { e.id to it } }
                .toMap()
                .toMutableMap()
            val velvetMirrors = database.libraryItemDao().getVelvetAddedMirrorIds().toSet()

            // Before deleting any Stremio mirror absent from Trakt, verify current remote Stremio state
            // so watch history added on another Stremio device is never tombstoned.
            val preliminaryCheck = WatchlistSyncEngine.reconcileExternalTraktWatchlist(
                traktWatchlist = remoteWatchlist,
                localLibrary = localLibraryMap,
                velvetAddedMirrorIds = velvetMirrors,
                nowEpochMs = clockMs(),
                pendingTraktAddIds = pendingTraktAddIds,
            )
            val candidateMirrorIds = preliminaryCheck.stremioMirrorRemovals.map { it.id }
            val stremioAuthKey = withCreds { getStremioAuthKey() }
            val stremioScope = currentStremioAccountScope()
            var canSafelyDeleteMirrors = true
            if (candidateMirrorIds.isNotEmpty() && !stremioAuthKey.isNullOrBlank() && stremioSessionGen.get() == startStremioGen) {
                val liveRemoteMirrors = runCatching {
                    accountClient.getLibraryItems(stremioAuthKey, ids = candidateMirrorIds, all = false)
                }.getOrNull()
                if (liveRemoteMirrors == null) {
                    canSafelyDeleteMirrors = false
                } else {
                    for (remoteItem in liveRemoteMirrors) {
                        val existing = localLibraryMap[remoteItem.id]
                        localLibraryMap[remoteItem.id] = if (existing != null) {
                            LibrarySyncMerger.resolveConflict(existing, remoteItem)
                        } else {
                            remoteItem
                        }
                    }
                }
            }

            val enrichedRemote = remoteWatchlist.map { item ->
                val poster = item.poster ?: localLibraryMap[item.id]?.poster
                item.copy(poster = poster, source = WatchlistSource.TRAKT)
            }.toMutableList()

            // Preserve any unresolved local Trakt add in the local watchlist view until its POST succeeds.
            for (pendingAdd in stillPendingAdds) {
                val alreadyInRemote = enrichedRemote.any { it.id == pendingAdd.itemId || pendingAdd.ids.matches(it.ids) }
                if (!alreadyInRemote) {
                    val lib = localLibraryMap[pendingAdd.itemId]
                    enrichedRemote.add(
                        0,
                        WatchlistItem(
                            id = pendingAdd.itemId,
                            type = pendingAdd.type,
                            title = lib?.name ?: pendingAdd.itemId,
                            poster = lib?.poster,
                            ids = pendingAdd.ids,
                            listedAtEpochMs = pendingAdd.createdAtEpochMs,
                            source = WatchlistSource.TRAKT,
                        ),
                    )
                }
            }

            val reconciliation = WatchlistSyncEngine.reconcileExternalTraktWatchlist(
                traktWatchlist = enrichedRemote,
                localLibrary = localLibraryMap,
                velvetAddedMirrorIds = if (canSafelyDeleteMirrors) velvetMirrors else emptySet(),
                nowEpochMs = clockMs(),
                pendingTraktAddIds = pendingTraktAddIds,
            )

            val existingEnabledMap = cachedLists.associate { it.id to it.enabledOnHome }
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

            val queuedMirrorPushes = mutableListOf<Pair<StremioLibraryItem, Long>>()
            val committed = traktStateMutex.withLock {
                if (traktSessionGen.get() != startTraktGen) return@withLock false
                stremioStateMutex.withLock {
                    database.withTransaction {
                        database.watchlistDao().replaceAll(reconciliation.authoritativeWatchlist.map { it.toEntity() })
                        if (canSafelyDeleteMirrors && stremioSessionGen.get() == startStremioGen) {
                            for (oldMirrorId in velvetMirrors) {
                                if (oldMirrorId !in reconciliation.remainingVelvetMirrorIds) {
                                    database.libraryItemDao().setVelvetAddedMirror(oldMirrorId, false)
                                }
                            }
                            for (mirrorRemoval in reconciliation.stremioMirrorRemovals) {
                                database.libraryItemDao().upsert(mirrorRemoval.toEntity(velvetAddedMirror = false))
                                if (stremioScope != null) {
                                    val rId = database.offlineMutationDao().enqueueReplacingDedupe(
                                        OfflineMutationEntity(
                                            accountScope = stremioScope,
                                            mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                                            dedupeKey = mirrorRemoval.id,
                                            payloadJson = json.encodeToString(StremioLibraryItem.serializer(), mirrorRemoval),
                                            createdAtMs = clockMs(),
                                        ),
                                    )
                                    queuedMirrorPushes.add(mirrorRemoval to rId)
                                }
                            }
                        }

                        if (listEntities.isEmpty()) {
                            database.personalListDao().deleteAllItems()
                            database.personalListDao().deleteAllLists()
                        } else {
                            database.personalListDao().upsertLists(listEntities)
                            database.personalListDao().deleteListsNotIn(listEntities.map { it.id })
                        }
                        for ((listId, items) in remoteListItemsByListId) {
                            val itemEntities = items.map { item ->
                                PersonalListItemEntity(
                                    compositeKey = "$listId|${item.id}",
                                    listId = listId,
                                    rank = item.rank,
                                    id = item.id,
                                    type = item.type,
                                    title = item.title,
                                    itemJson = json.encodeToString(PersonalListItem.serializer(), item),
                                )
                            }
                            database.personalListDao().replaceItemsForList(listId, itemEntities)
                        }

                        database.syncMetadataDao().upsert(
                            SyncMetadataEntity(KEY_TRAKT_ACTIVITIES, activityStamp, clockMs()),
                        )
                    }
                }
                true
            }
            if (!committed) {
                return WatchlistSyncOutcome(itemCount = 0, personalListsCount = 0)
            }

            for ((mirrorRemoval, rowId) in queuedMirrorPushes) {
                pushOrKeepQueuedLibraryItem(mirrorRemoval, rowId, startStremioGen)
            }

            notifyAccountChanged()
            return WatchlistSyncOutcome(
                itemCount = reconciliation.authoritativeWatchlist.size,
                personalListsCount = remoteLists.size,
                skippedUnchangedByLastActivities = false,
                stremioMirrorsRemoved = if (canSafelyDeleteMirrors) reconciliation.stremioMirrorRemovals.size else 0,
            )
        }

        private suspend fun flushTraktWatchlistMutationsOnly(traktScope: String, startGen: Long) {
            val session = runCatching { requireValidTraktSession() }.getOrNull() ?: return
            if (traktSessionGen.get() != startGen) return
            val (creds, token) = session
            val pending = database.offlineMutationDao().getPendingForAccount(traktScope).filter {
                it.mutationType == OfflineMutationTypes.TRAKT_WATCHLIST_ADD ||
                    it.mutationType == OfflineMutationTypes.TRAKT_WATCHLIST_REMOVE
            }
            for (entity in pending) {
                if (traktSessionGen.get() != startGen) return
                val mutation = runCatching {
                    json.decodeFromString(TraktWatchlistMutation.serializer(), entity.payloadJson)
                }.getOrNull()
                if (mutation == null) {
                    database.offlineMutationDao().deleteById(entity.id)
                    continue
                }
                try {
                    val counts = if (entity.mutationType == OfflineMutationTypes.TRAKT_WATCHLIST_ADD) {
                        traktClient.addToWatchlist(creds, token.accessToken, mutation)
                    } else {
                        traktClient.removeFromWatchlist(creds, token.accessToken, mutation)
                    }
                    if (isTraktMutationUnmatched(mutation.add, counts)) {
                        handleUnmatchedTraktWatchlistMutation(startGen, mutation, entity.id)
                    } else {
                        database.offlineMutationDao().deleteById(entity.id)
                    }
                } catch (e: TraktApiException) {
                    database.offlineMutationDao().recordFailure(entity.id, e.errorCode)
                } catch (_: Exception) {
                    database.offlineMutationDao().recordFailure(entity.id, "trakt_watchlist_error")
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

    private inner class DefaultSearchRepository : SearchRepository {
        override suspend fun search(query: String, typeFilter: String?): AddonFanOutResult<MetaPreview> =
            addonClient.searchCatalogsParallel(getInstalledAddons(), query, typeFilter)
    }

    private inner class DefaultSubtitleRepository : SubtitleRepository {
        override suspend fun getSubtitles(
            type: String,
            id: String,
            extra: Map<String, String>,
        ): AddonFanOutResult<ExternalSubtitle> =
            addonClient.fetchSubtitlesParallel(getInstalledAddons(), type, id, extra)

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

    private inner class DefaultTraktScrobbleRepository : TraktScrobbleRepository {
        override suspend fun scrobble(request: TraktScrobbleRequest): ScrobbleExecutionResult =
            executeScrobbleSerialized(request)

        /**
         * Single durable per-play operation shared by direct `scrobble()` calls and offline replay:
         * - Serialized via [scrobbleMutex].
         * - Scopes completion keys & queued mutations to the authorized Trakt account ID.
         * - If a durable STOP row already exists for this play (prior attempt lost response / 502 /
         *   process death), reconciles against targeted Trakt history (`start_at`..`end_at` for this
         *   media type/item) BEFORE posting again, preventing duplicate entries via direct retries OR flush.
         */
        internal suspend fun executeScrobbleSerialized(
            request: TraktScrobbleRequest,
        ): ScrobbleExecutionResult = scrobbleMutex.withLock {
            val startGen = traktSessionGen.get()
            val traktScope = currentTraktAccountScope()
            val traktConnected = traktScope != null && withCreds { getTraktCredentials() != null && getTraktToken() != null }
            val scopedCompletionKey = if (traktScope != null) "$traktScope:${request.idempotencyKey}" else request.idempotencyKey
            val completedKeys = database.completedScrobbleDao().getAllKeys().toSet()

            // Pass unscoped key if scoped key is present in completedKeys.
            val normalizedCompleted = if (scopedCompletionKey in completedKeys) {
                setOf(request.idempotencyKey)
            } else {
                emptySet()
            }

            when (
                val decision = TraktScrobblePolicy.evaluate(
                    traktConnected = traktConnected,
                    request = request,
                    completedSessionKeys = normalizedCompleted,
                )
            ) {
                is ScrobbleDecision.Skip -> return@withLock ScrobbleExecutionResult.Skipped(decision.reason)
                ScrobbleDecision.SendDirectToTrakt -> Unit
            }

            val activeScope = traktScope!!
            var durableRowId: Long? = null
            var priorAttemptExists = false

            if (request.completesHistoryEntry) {
                val existingRow = database.offlineMutationDao().findByDedupeKey(
                    accountScope = activeScope,
                    mutationType = OfflineMutationTypes.TRAKT_SCROBBLE,
                    dedupeKey = request.idempotencyKey,
                )
                if (existingRow != null) {
                    durableRowId = existingRow.id
                    priorAttemptExists = true
                } else {
                    durableRowId = database.offlineMutationDao().enqueueReplacingDedupe(
                        OfflineMutationEntity(
                            accountScope = activeScope,
                            mutationType = OfflineMutationTypes.TRAKT_SCROBBLE,
                            dedupeKey = request.idempotencyKey,
                            payloadJson = json.encodeToString(TraktScrobbleRequest.serializer(), request),
                            createdAtMs = clockMs(),
                            attemptCount = 1,
                        ),
                    )
                }
            }

            try {
                val session = requireValidTraktSession()
                    ?: return@withLock ScrobbleExecutionResult.Skipped("trakt_disconnected")
                val (creds, token) = session

                // Reconcile against targeted Trakt history whenever a prior STOP attempt already existed.
                if (request.completesHistoryEntry && priorAttemptExists) {
                    val alreadyInHistory = isCompletionAlreadyInHistory(creds, token.accessToken, request)
                    if (alreadyInHistory) {
                        traktStateMutex.withLock {
                            if (traktSessionGen.get() == startGen) {
                                database.withTransaction {
                                    database.completedScrobbleDao().insert(
                                        CompletedScrobbleEntity(scopedCompletionKey, clockMs()),
                                    )
                                    durableRowId?.let { database.offlineMutationDao().deleteById(it) }
                                }
                            }
                        }
                        return@withLock ScrobbleExecutionResult.Skipped("reconciled_already_in_trakt_history")
                    }
                }

                val result = traktClient.scrobble(creds, token.accessToken, request)
                traktStateMutex.withLock {
                    if (traktSessionGen.get() == startGen) {
                        database.withTransaction {
                            if (request.completesHistoryEntry || result.historyEntryRecorded) {
                                database.completedScrobbleDao().insert(
                                    CompletedScrobbleEntity(scopedCompletionKey, clockMs()),
                                )
                            }
                            durableRowId?.let { database.offlineMutationDao().deleteById(it) }
                        }
                    }
                }
                ScrobbleExecutionResult.Sent(result)
            } catch (e: TraktApiException) {
                if (!request.completesHistoryEntry) {
                    return@withLock ScrobbleExecutionResult.Skipped("transient_non_completion_skipped")
                }
                durableRowId?.let { database.offlineMutationDao().recordFailure(it, e.errorCode) }
                ScrobbleExecutionResult.QueuedOffline(request.idempotencyKey)
            } catch (_: Exception) {
                if (!request.completesHistoryEntry) {
                    return@withLock ScrobbleExecutionResult.Skipped("transient_non_completion_skipped")
                }
                durableRowId?.let { database.offlineMutationDao().recordFailure(it, "trakt_scrobble_error") }
                ScrobbleExecutionResult.QueuedOffline(request.idempotencyKey)
            }
        }

        private suspend fun isCompletionAlreadyInHistory(
            creds: TraktClientCredentials,
            accessToken: String,
            request: TraktScrobbleRequest,
        ): Boolean {
            val startAt = (request.occurredAtEpochMs - HISTORY_RECONCILE_BACK_MS).coerceAtLeast(0L)
            val endAt = maxOf(request.occurredAtEpochMs, clockMs()) + HISTORY_RECONCILE_FWD_MS
            val recent = traktClient.getHistory(
                credentials = creds,
                accessToken = accessToken,
                mediaType = request.mediaType,
                itemIds = request.ids,
                startAtEpochMs = startAt,
                endAtEpochMs = endAt,
                limit = 100,
            )
            return recent.any { entry ->
                entry.mediaType == request.mediaType &&
                    entry.ids.matches(request.ids) &&
                    entry.season == request.season &&
                    entry.episode == request.episode &&
                    entry.watchedAtEpochMs in startAt..endAt
            }
        }
    }

    private inner class DefaultAccountRepository : AccountRepository {
        override fun observeAccountState(): Flow<AccountState> =
            combine(
                accountRevision,
                database.installedAddonDao().observeAll(),
                database.offlineMutationDao().observePendingCount(),
            ) { _, addons, pendingCount ->
                val user = credentialsStore.getStremioUser()
                val stremioSignedIn = !credentialsStore.getStremioAuthKey().isNullOrBlank()
                val credsConfigured = credentialsStore.getTraktCredentials() != null
                val traktConnected = credsConfigured && credentialsStore.getTraktToken() != null
                val remoteConfigured = credentialsStore.getRemoteServerConfig() != null
                val lastSync = database.syncMetadataDao().get(KEY_LAST_SYNC_MS)?.value?.toLongOrNull()
                AccountState(
                    stremioSignedIn = stremioSignedIn,
                    stremioUser = user,
                    installedAddonsCount = addons.size,
                    traktConnected = traktConnected,
                    traktCredentialsConfigured = credsConfigured,
                    stremioTraktLinked = user?.traktLinked == true,
                    remoteServerConfigured = remoteConfigured,
                    pendingOfflineMutationsCount = pendingCount,
                    lastSyncEpochMs = lastSync,
                )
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
            val authKey = accountClient.readQrLink(code) ?: return false
            val user = accountClient.getUser(authKey)
            val prevUserId = withCreds { getStremioUser()?.id }
            if (prevUserId != null && prevUserId != user.id) {
                clearStremioLocalStateLocked()
            }
            withCreds {
                saveStremioAuthKey(authKey)
                saveStremioUser(user)
            }
            refreshAddons()
            notifyAccountChanged()
            return true
        }

        override suspend fun signInStremioWithPassword(email: String, password: String): StremioUser {
            val session = accountClient.loginWithPassword(email, password)
            val prevUserId = withCreds { getStremioUser()?.id }
            if (prevUserId != null && prevUserId != session.user.id) {
                clearStremioLocalStateLocked()
            }
            withCreds {
                saveStremioAuthKey(session.authKey)
                saveStremioUser(session.user)
            }
            refreshAddons()
            notifyAccountChanged()
            return session.user
        }

        override suspend fun signOutStremio() {
            val authKey = withCreds { getStremioAuthKey() }
            clearStremioLocalStateLocked()
            withCreds { clearStremioSession() }
            if (!authKey.isNullOrBlank()) {
                runCatching { accountClient.logout(authKey) }
            }
            notifyAccountChanged()
        }

        override suspend fun refreshAddons(): List<AddonDescriptor> {
            val startGen = stremioSessionGen.get()
            val authKey = withCreds { getStremioAuthKey() }
                ?: return getInstalledAddons()
            val addons = accountClient.getAddonCollection(authKey, update = true)
            val now = clockMs()
            val entities = addons.mapIndexed { idx, descriptor ->
                InstalledAddonEntity(
                    transportUrl = descriptor.transportUrl,
                    addonId = descriptor.manifest.id,
                    orderIndex = idx,
                    descriptorJson = json.encodeToString(AddonDescriptor.serializer(), descriptor),
                    updatedAtMs = now,
                )
            }
            val saved = stremioStateMutex.withLock {
                if (stremioSessionGen.get() != startGen) return@withLock false
                database.installedAddonDao().replaceAll(entities)
                true
            }
            if (!saved) return emptyList()
            notifyAccountChanged()
            return addons
        }

        override suspend fun configureTraktCredentials(credentials: TraktClientCredentials) {
            withCreds { saveTraktCredentials(credentials) }
            notifyAccountChanged()
        }

        override suspend fun startTraktDeviceAuth(): TraktDeviceCode {
            val creds = withCreds { getTraktCredentials() }
                ?: throw IllegalStateException("Trakt credentials must be configured before starting device auth")
            return traktClient.requestDeviceCode(creds)
        }

        override suspend fun pollTraktDeviceAuth(deviceCode: String): TraktDevicePollResult {
            val startGen = traktSessionGen.get()
            val creds = withCreds { getTraktCredentials() }
                ?: throw IllegalStateException("Trakt credentials must be configured before polling device auth")
            val result = traktClient.pollDeviceToken(creds, deviceCode)
            if (result is TraktDevicePollResult.Authorized) {
                val accountSlug = runCatching {
                    traktClient.getAccountSlug(creds, result.token.accessToken)
                }.getOrElse {
                    "tok_${sha256Hex(result.token.refreshToken).take(16)}"
                }
                val accepted = traktStateMutex.withLock {
                    // Reject stale poll result if Trakt session changed (e.g. disconnect/switch) while polling.
                    if (traktSessionGen.get() != startGen) return@withLock false
                    val existingAccount = withCreds { getTraktAccountId() }
                    val existingToken = withCreds { getTraktToken() }
                    if (existingToken != null && existingAccount != accountSlug) {
                        // Clear previous account A's queues, caches, and completion keys before storing B!
                        traktSessionGen.incrementAndGet()
                        database.withTransaction {
                            database.watchlistDao().deleteAll()
                            database.personalListDao().deleteAllItems()
                            database.personalListDao().deleteAllLists()
                            database.offlineMutationDao().deleteByMutationTypes(OfflineMutationTypes.TRAKT_TYPES)
                            database.completedScrobbleDao().deleteAll()
                            database.syncMetadataDao().deleteByKey(KEY_TRAKT_ACTIVITIES)
                        }
                    }
                    withCreds {
                        saveTraktToken(result.token)
                        saveTraktAccountId(accountSlug)
                    }
                    true
                }
                if (!accepted) {
                    return TraktDevicePollResult.Expired
                }
                notifyAccountChanged()
            }
            return result
        }

        override suspend fun disconnectTrakt() {
            clearTraktLocalStateLocked()
            withCreds { clearTraktToken() }
            notifyAccountChanged()
        }

        override suspend fun getRemoteServerConfig(): RemoteServerConfig? =
            withCreds { getRemoteServerConfig() }

        override suspend fun setRemoteServerConfig(config: RemoteServerConfig) {
            withCreds { saveRemoteServerConfig(config) }
            notifyAccountChanged()
        }

        override suspend fun probeRemoteServer(config: RemoteServerConfig): ServerHealth =
            remoteServerClient.probeHealth(config)

        override suspend fun flushOfflineQueue(): OfflineQueueFlushResult {
            val startStremioGen = stremioSessionGen.get()
            val startTraktGen = traktSessionGen.get()
            val activeStremioScope = currentStremioAccountScope()
            val activeTraktScope = currentTraktAccountScope()
            val stremioAuthKey = withCreds { getStremioAuthKey() }

            val allPending = database.offlineMutationDao().getAllPending()
            var succeeded = 0
            var failed = 0
            var droppedAsStale = 0
            var skipped = 0

            // 1. Reconcile queued Stremio library mutations against current remote `_mtime` BEFORE pushing!
            val stremioMutations = allPending.filter { it.mutationType == OfflineMutationTypes.STREMIO_LIBRARY_PUT }
            val ownedStremio = mutableListOf<Pair<OfflineMutationEntity, StremioLibraryItem>>()
            for (entity in stremioMutations) {
                if (activeStremioScope == null || entity.accountScope != activeStremioScope) {
                    database.offlineMutationDao().deleteById(entity.id)
                    droppedAsStale++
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

            if (ownedStremio.isNotEmpty()) {
                if (stremioAuthKey.isNullOrBlank()) {
                    failed += ownedStremio.size
                } else {
                    val queuedIds = ownedStremio.map { it.second.id }.distinct()
                    val remoteMap = try {
                        accountClient.getLibraryItems(stremioAuthKey, ids = queuedIds, all = false)
                            .associateBy { it.id }
                    } catch (e: StremioAccountException) {
                        for ((entity, _) in ownedStremio) {
                            database.offlineMutationDao().recordFailure(entity.id, e.errorCode)
                        }
                        failed += ownedStremio.size
                        null
                    } catch (_: Exception) {
                        for ((entity, _) in ownedStremio) {
                            database.offlineMutationDao().recordFailure(entity.id, "reconcile_fetch_error")
                        }
                        failed += ownedStremio.size
                        null
                    }

                    if (remoteMap != null) {
                        val winners = mutableListOf<Pair<OfflineMutationEntity, StremioLibraryItem>>()
                        for ((entity, localItem) in ownedStremio) {
                            val remoteItem = remoteMap[localItem.id]
                            if (remoteItem != null) {
                                val winner = LibrarySyncMerger.resolveConflict(local = localItem, remote = remoteItem)
                                if (winner == remoteItem && remoteItem != localItem) {
                                    stremioStateMutex.withLock {
                                        if (stremioSessionGen.get() == startStremioGen) {
                                            val existingMirror = database.libraryItemDao().getById(remoteItem.id)?.velvetAddedMirror ?: false
                                            database.withTransaction {
                                                database.libraryItemDao().upsert(
                                                    remoteItem.toEntity(velvetAddedMirror = if (remoteItem.removed) false else existingMirror),
                                                )
                                                database.offlineMutationDao().deleteById(entity.id)
                                            }
                                            droppedAsStale++
                                        }
                                    }
                                    continue
                                }
                            }
                            winners.add(entity to localItem)
                        }

                        if (winners.isNotEmpty() && stremioSessionGen.get() == startStremioGen) {
                            try {
                                val ack = accountClient.putLibraryItems(stremioAuthKey, winners.map { it.second })
                                if (ack) {
                                    stremioStateMutex.withLock {
                                        if (stremioSessionGen.get() == startStremioGen) {
                                            for ((entity, _) in winners) {
                                                database.offlineMutationDao().deleteById(entity.id)
                                            }
                                            succeeded += winners.size
                                        }
                                    }
                                } else {
                                    for ((entity, _) in winners) {
                                        database.offlineMutationDao().recordFailure(entity.id, "datastore_put_unacknowledged")
                                    }
                                    failed += winners.size
                                }
                            } catch (e: StremioAccountException) {
                                for ((entity, _) in winners) {
                                    database.offlineMutationDao().recordFailure(entity.id, e.errorCode)
                                }
                                failed += winners.size
                            } catch (_: Exception) {
                                for ((entity, _) in winners) {
                                    database.offlineMutationDao().recordFailure(entity.id, "datastore_put_error")
                                }
                                failed += winners.size
                            }
                        }
                    }
                }
            }

            // 2. Replay Trakt mutations strictly matching the active authorized Trakt account scope!
            val traktMutations = allPending.filter { it.mutationType in OfflineMutationTypes.TRAKT_TYPES }
            val scrobbleRepo = scrobble as DefaultTraktScrobbleRepository
            for (entity in traktMutations) {
                if (traktSessionGen.get() != startTraktGen) break
                if (activeTraktScope == null || entity.accountScope != activeTraktScope) {
                    database.offlineMutationDao().deleteById(entity.id)
                    droppedAsStale++
                    continue
                }
                when (entity.mutationType) {
                    OfflineMutationTypes.TRAKT_SCROBBLE -> {
                        val req = runCatching {
                            json.decodeFromString(TraktScrobbleRequest.serializer(), entity.payloadJson)
                        }.getOrNull()
                        if (req == null || !req.completesHistoryEntry) {
                            database.offlineMutationDao().deleteById(entity.id)
                            skipped++
                            continue
                        }
                        when (scrobbleRepo.executeScrobbleSerialized(req)) {
                            is ScrobbleExecutionResult.Sent -> succeeded++
                            is ScrobbleExecutionResult.Skipped -> {
                                database.offlineMutationDao().deleteById(entity.id)
                                skipped++
                            }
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
                            database.offlineMutationDao().deleteById(entity.id)
                            skipped++
                            continue
                        }
                        val session = runCatching { requireValidTraktSession() }.getOrNull()
                        if (session == null) {
                            failed++
                            continue
                        }
                        try {
                            val (creds, token) = session
                            val counts = if (entity.mutationType == OfflineMutationTypes.TRAKT_WATCHLIST_ADD) {
                                traktClient.addToWatchlist(creds, token.accessToken, mutation)
                            } else {
                                traktClient.removeFromWatchlist(creds, token.accessToken, mutation)
                            }
                            if (isTraktMutationUnmatched(mutation.add, counts)) {
                                handleUnmatchedTraktWatchlistMutation(startTraktGen, mutation, entity.id)
                                droppedAsStale++
                            } else {
                                database.offlineMutationDao().deleteById(entity.id)
                                succeeded++
                            }
                        } catch (e: TraktApiException) {
                            database.offlineMutationDao().recordFailure(entity.id, e.errorCode)
                            failed++
                        } catch (_: Exception) {
                            database.offlineMutationDao().recordFailure(entity.id, "trakt_watchlist_error")
                            failed++
                        }
                    }

                    else -> {
                        database.offlineMutationDao().deleteById(entity.id)
                        skipped++
                    }
                }
            }

            notifyAccountChanged()
            return OfflineQueueFlushResult(
                succeeded = succeeded,
                failed = failed,
                droppedAsStale = droppedAsStale,
                skippedByGuard = skipped,
            )
        }
    }

    companion object {
        const val DEFAULT_PROGRESS_SYNC_INTERVAL_MS = 30_000L
        private const val DEFAULT_CATALOG_CACHE_TTL_MS = 15 * 60 * 1000L
        private const val DEFAULT_META_CACHE_TTL_MS = 60 * 60 * 1000L
        private const val HISTORY_RECONCILE_BACK_MS = 2 * 60 * 1000L
        private const val HISTORY_RECONCILE_FWD_MS = 5 * 60 * 1000L
        private const val KEY_TRAKT_ACTIVITIES = "trakt_last_activities"
        private const val KEY_LAST_SYNC_MS = "last_sync_epoch_ms"

        fun create(context: Context): DefaultVelvetDataClient = DefaultVelvetDataClient(
            database = VelvetDataDatabase.create(context),
            credentialsStore = SecureCredentialsStore(context),
        )
    }
}
