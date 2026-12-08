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
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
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
) : VelvetDataClient {

    private val accountRevision = MutableStateFlow(0L)
    private val stremioSessionGen = AtomicLong(0L)
    private val traktSessionGen = AtomicLong(0L)
    private val traktRefreshMutex = Mutex()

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

    private fun currentStremioAccountScope(): String? =
        credentialsStore.getStremioUser()?.id?.takeIf { it.isNotBlank() }?.let { "stremio:$it" }

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private suspend fun getInstalledAddons(): List<AddonDescriptor> =
        database.installedAddonDao().getAll().mapNotNull { entity ->
            runCatching { json.decodeFromString(AddonDescriptor.serializer(), entity.descriptorJson) }.getOrNull()
        }

    private suspend fun getOrderedVideoIdsFromCache(type: String, id: String): List<String> {
        val cached = database.metaCacheDao().get("$type|$id") ?: return emptyList()
        val metaItem = runCatching { json.decodeFromString(MetaItem.serializer(), cached.metaJson) }.getOrNull()
            ?: return emptyList()
        return metaItem.videos
            .sortedWith(
                compareBy<com.velvet.core.model.VideoEpisode>(
                    { it.season ?: Int.MIN_VALUE },
                    { it.episode ?: Int.MIN_VALUE },
                    { it.releasedIso ?: "" },
                ),
            )
            .map { it.id }
    }

    /**
     * Serializes single-use Trakt refresh token rotation under [traktRefreshMutex] so
     * concurrent callers never double-spend a refresh token.
     */
    private suspend fun requireValidTraktSession(): Pair<TraktClientCredentials, TraktToken>? {
        val creds = credentialsStore.getTraktCredentials() ?: return null
        val initialToken = credentialsStore.getTraktToken() ?: return null
        val nowSec = clockMs() / 1000L
        if (!initialToken.isExpired(nowSec)) {
            return creds to initialToken
        }
        return traktRefreshMutex.withLock {
            val latestCreds = credentialsStore.getTraktCredentials() ?: return@withLock null
            val latestToken = credentialsStore.getTraktToken() ?: return@withLock null
            val checkSec = clockMs() / 1000L
            if (!latestToken.isExpired(checkSec)) {
                return@withLock latestCreds to latestToken
            }
            val startGen = traktSessionGen.get()
            val refreshed = traktClient.refreshToken(latestCreds, latestToken.refreshToken)
            if (traktSessionGen.get() != startGen) {
                return@withLock null
            }
            credentialsStore.saveTraktToken(refreshed)
            notifyAccountChanged()
            latestCreds to refreshed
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
        stremioSessionGen.incrementAndGet()
        database.withTransaction {
            database.installedAddonDao().deleteAll()
            database.catalogCacheDao().deleteAll()
            database.libraryItemDao().deleteAll()
            database.offlineMutationDao().deleteByMutationTypes(OfflineMutationTypes.STREMIO_TYPES)
            database.syncMetadataDao().deleteByKey(KEY_LAST_SYNC_MS)
        }
    }

    private suspend fun clearTraktLocalStateLocked() {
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

    private suspend fun pushOrKeepQueuedLibraryItem(
        item: StremioLibraryItem,
        accountScope: String,
        sessionGen: Long,
    ): Boolean {
        val authKey = credentialsStore.getStremioAuthKey()
        if (authKey.isNullOrBlank() || stremioSessionGen.get() != sessionGen) {
            return false
        }
        return try {
            val ack = accountClient.putLibraryItems(authKey, listOf(item))
            if (ack && stremioSessionGen.get() == sessionGen) {
                database.offlineMutationDao().deleteByDedupeKey(
                    accountScope = accountScope,
                    mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                    dedupeKey = item.id,
                )
            }
            ack
        } catch (e: StremioAccountException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun persistLibraryChangeAndSync(
        updated: StremioLibraryItem,
        velvetAddedMirror: Boolean,
    ) {
        val sessionGen = stremioSessionGen.get()
        val accountScope = currentStremioAccountScope()
        database.withTransaction {
            database.libraryItemDao().upsert(updated.toEntity(velvetAddedMirror = velvetAddedMirror))
            if (accountScope != null) {
                database.offlineMutationDao().enqueueReplacingDedupe(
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
        if (accountScope != null) {
            pushOrKeepQueuedLibraryItem(updated, accountScope, sessionGen)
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
                database.metaCacheDao().upsert(
                    MetaCacheEntity(
                        cacheKey = cacheKey,
                        type = type,
                        id = id,
                        metaJson = json.encodeToString(MetaItem.serializer(), fresh),
                        fetchedAtMs = now,
                    ),
                )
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
                val cfg = serverConfig ?: credentialsStore.getRemoteServerConfig()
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
            val authKey = credentialsStore.getStremioAuthKey()
            val accountScope = currentStremioAccountScope()
            if (authKey.isNullOrBlank() || accountScope == null) {
                return LibrarySyncOutcome(syncedRemoteCount = 0, pushedLocalCount = 0, queuedOffline = true)
            }

            // Refresh user metadata (including `traktLinked`) during sync.
            runCatching { accountClient.getUser(authKey) }.getOrNull()?.let { freshUser ->
                if (stremioSessionGen.get() == startGen) {
                    credentialsStore.saveStremioUser(freshUser)
                }
            }

            val remoteItems = try {
                accountClient.getLibraryItems(authKey, all = true)
            } catch (_: Exception) {
                return LibrarySyncOutcome(syncedRemoteCount = 0, pushedLocalCount = 0, queuedOffline = true)
            }
            if (stremioSessionGen.get() != startGen) {
                return LibrarySyncOutcome(syncedRemoteCount = 0, pushedLocalCount = 0, queuedOffline = false)
            }

            val localEntities = database.libraryItemDao().getAll()
            val localMirrorMap = localEntities.associate { it.id to it.velvetAddedMirror }
            val localMap = localEntities.mapNotNull { entity -> entity.toDomain()?.let { entity.id to it } }.toMap()
            val remoteMap = remoteItems.associateBy { it.id }

            val mergeResult = LibrarySyncMerger.merge(localMap, remoteMap)
            if (stremioSessionGen.get() != startGen) {
                return LibrarySyncOutcome(syncedRemoteCount = 0, pushedLocalCount = 0, queuedOffline = false)
            }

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

            var pushedCount = 0
            var queuedOffline = false
            if (mergeResult.toPushRemote.isNotEmpty()) {
                try {
                    val ack = accountClient.putLibraryItems(authKey, mergeResult.toPushRemote)
                    if (ack && stremioSessionGen.get() == startGen) {
                        pushedCount = mergeResult.toPushRemote.size
                        for (pushed in mergeResult.toPushRemote) {
                            database.offlineMutationDao().deleteByDedupeKey(
                                accountScope = accountScope,
                                mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                                dedupeKey = pushed.id,
                            )
                        }
                    } else {
                        queuedOffline = true
                    }
                } catch (_: Exception) {
                    queuedOffline = true
                    if (stremioSessionGen.get() == startGen) {
                        for (item in mergeResult.toPushRemote) {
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

            if (stremioSessionGen.get() == startGen) {
                database.syncMetadataDao().upsert(
                    SyncMetadataEntity(KEY_LAST_SYNC_MS, clockMs().toString(), clockMs()),
                )
                notifyAccountChanged()
            }

            return LibrarySyncOutcome(
                syncedRemoteCount = mergeResult.updatedLocally.size,
                pushedLocalCount = pushedCount,
                queuedOffline = queuedOffline,
            )
        }

        override suspend fun recordPlaybackProgress(
            item: MetaPreview,
            positionMs: Long,
            durationMs: Long,
            videoId: String?,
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

            val nextState = LibraryProgressCalculator.applyProgress(
                prevState = existing?.state ?: LibraryItemState(),
                positionMs = positionMs,
                durationMs = durationMs,
                videoId = targetVideoId,
                nowEpochMs = now,
                orderedVideoIds = orderedVideoIds,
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

            persistLibraryChangeAndSync(
                updated = updated,
                velvetAddedMirror = existingEntity?.velvetAddedMirror ?: false,
            )
        }

        override suspend fun markWatched(item: MetaPreview, watched: Boolean, videoId: String?) {
            if (videoId != null && videoId != item.id) {
                val ordered = getOrderedVideoIdsFromCache(item.type, item.id)
                markEpisodeWatched(item = item, videoId = videoId, orderedVideoIds = ordered, watched = watched)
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

            persistLibraryChangeAndSync(
                updated = updated,
                velvetAddedMirror = existingEntity?.velvetAddedMirror ?: false,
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
            val resolvedOrder = if (orderedVideoIds.isNotEmpty()) {
                orderedVideoIds
            } else {
                getOrderedVideoIdsFromCache(item.type, item.id).ifEmpty { listOf(videoId) }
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

            persistLibraryChangeAndSync(
                updated = updated,
                velvetAddedMirror = existingEntity?.velvetAddedMirror ?: false,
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
            persistLibraryChangeAndSync(updated = tombstone, velvetAddedMirror = false)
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
            val stremioGen = stremioSessionGen.get()
            val traktGen = traktSessionGen.get()
            val stremioScope = currentStremioAccountScope()
            val traktConnected = credentialsStore.getTraktCredentials() != null &&
                credentialsStore.getTraktToken() != null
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
                persistLibraryChangeAndSync(
                    updated = plan.stremioLibraryMutation,
                    velvetAddedMirror = false,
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

            // Persist local state and BOTH write intents atomically in a single Room transaction.
            database.withTransaction {
                database.libraryItemDao().upsert(plan.stremioLibraryMutation.toEntity(velvetAddedMirror = nextMirrorFlag))
                if (stremioScope != null) {
                    database.offlineMutationDao().enqueueReplacingDedupe(
                        OfflineMutationEntity(
                            accountScope = stremioScope,
                            mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                            dedupeKey = item.id,
                            payloadJson = json.encodeToString(StremioLibraryItem.serializer(), plan.stremioLibraryMutation),
                            createdAtMs = now,
                        ),
                    )
                }
                if (traktConnected && traktMutation != null) {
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
                    database.offlineMutationDao().deleteByDedupeKey(TRAKT_ACCOUNT_SCOPE, oppositeTraktType, item.id)
                    database.offlineMutationDao().enqueueReplacingDedupe(
                        OfflineMutationEntity(
                            accountScope = TRAKT_ACCOUNT_SCOPE,
                            mutationType = traktMutationType,
                            dedupeKey = item.id,
                            payloadJson = json.encodeToString(TraktWatchlistMutation.serializer(), traktMutation),
                            createdAtMs = now,
                        ),
                    )
                }
            }

            var anyQueuedOffline = false

            if (traktConnected && traktMutation != null) {
                val traktOutcome = sendTraktWatchlistMutation(traktMutation, traktMutationType, traktGen)
                when (traktOutcome) {
                    TraktMutationSendResult.SUCCEEDED -> Unit
                    TraktMutationSendResult.QUEUED_OFFLINE -> anyQueuedOffline = true
                    TraktMutationSendResult.UNMATCHED -> {
                        // Roll back local Trakt watchlist state & clear queue so it does not silently vanish later.
                        database.withTransaction {
                            if (add) {
                                database.watchlistDao().deleteById(item.id)
                                database.libraryItemDao().setVelvetAddedMirror(item.id, false)
                            }
                            database.offlineMutationDao().deleteByDedupeKey(TRAKT_ACCOUNT_SCOPE, traktMutationType, item.id)
                        }
                        if (stremioScope != null) {
                            pushOrKeepQueuedLibraryItem(plan.stremioLibraryMutation, stremioScope, stremioGen)
                        }
                        return WatchlistToggleResult.UnmatchedOnTrakt(item.id)
                    }
                }
            }

            if (stremioScope != null) {
                val stremioOk = pushOrKeepQueuedLibraryItem(plan.stremioLibraryMutation, stremioScope, stremioGen)
                if (!stremioOk) anyQueuedOffline = true
            }

            return if (anyQueuedOffline) WatchlistToggleResult.QueuedOffline else WatchlistToggleResult.Synced
        }

        private suspend fun sendTraktWatchlistMutation(
            mutation: TraktWatchlistMutation,
            mutationType: String,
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
                val unmatched = if (mutation.add) {
                    counts.addedMovies == 0 && counts.addedShows == 0 &&
                        counts.existingMovies == 0 && counts.existingShows == 0 &&
                        counts.totalNotFound > 0
                } else {
                    counts.deletedMovies == 0 && counts.deletedShows == 0 && counts.totalNotFound > 0
                }
                if (unmatched) {
                    TraktMutationSendResult.UNMATCHED
                } else {
                    if (traktSessionGen.get() == sessionGen) {
                        database.offlineMutationDao().deleteByDedupeKey(TRAKT_ACCOUNT_SCOPE, mutationType, mutation.itemId)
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
            val session = requireValidTraktSession()
            if (session == null) {
                val fallback = WatchlistSyncEngine.fallbackWatchlistFromStremioLibrary(
                    database.libraryItemDao().getAll().mapNotNull { it.toDomain() },
                )
                return WatchlistSyncOutcome(itemCount = fallback.size, personalListsCount = 0)
            }

            val (creds, token) = session

            // Flush any queued Trakt watchlist toggles first so local intent is applied before pull.
            flushTraktWatchlistMutationsOnly(startTraktGen)

            val activities = traktClient.getLastActivities(creds, token.accessToken)
            val activityStamp = buildActivityFingerprint(activities)
            val prevStamp = database.syncMetadataDao().get(KEY_TRAKT_ACTIVITIES)?.value
            val cachedWatchlist = database.watchlistDao().getAll()
            val cachedLists = database.personalListDao().getLists()

            if (!forceRefresh && prevStamp != null && prevStamp == activityStamp && cachedWatchlist.isNotEmpty()) {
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
            val remoteWatchlistIds = remoteWatchlist.map { it.id }.toSet()
            val candidateMirrorIds = velvetMirrors.filter { it !in remoteWatchlistIds }
            val stremioAuthKey = credentialsStore.getStremioAuthKey()
            val stremioScope = currentStremioAccountScope()
            var canSafelyDeleteMirrors = true
            if (candidateMirrorIds.isNotEmpty() && !stremioAuthKey.isNullOrBlank() && stremioSessionGen.get() == startStremioGen) {
                val liveRemoteMirrors = runCatching {
                    accountClient.getLibraryItems(stremioAuthKey, ids = candidateMirrorIds, all = false)
                }.getOrNull()
                if (liveRemoteMirrors == null) {
                    // Fail safe: do not delete Stremio mirrors if we cannot verify remote watch history.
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
            }

            val reconciliation = WatchlistSyncEngine.reconcileExternalTraktWatchlist(
                traktWatchlist = enrichedRemote,
                localLibrary = localLibraryMap,
                velvetAddedMirrorIds = if (canSafelyDeleteMirrors) velvetMirrors else emptySet(),
                nowEpochMs = clockMs(),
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

            // Atomically commit reconciled watchlist, personal lists, and sync timestamp.
            database.withTransaction {
                database.watchlistDao().replaceAll(reconciliation.authoritativeWatchlist.map { it.toEntity() })
                if (canSafelyDeleteMirrors) {
                    for (oldMirrorId in velvetMirrors) {
                        if (oldMirrorId !in reconciliation.remainingVelvetMirrorIds) {
                            database.libraryItemDao().setVelvetAddedMirror(oldMirrorId, false)
                        }
                    }
                    for (mirrorRemoval in reconciliation.stremioMirrorRemovals) {
                        database.libraryItemDao().upsert(mirrorRemoval.toEntity(velvetAddedMirror = false))
                        if (stremioScope != null) {
                            database.offlineMutationDao().enqueueReplacingDedupe(
                                OfflineMutationEntity(
                                    accountScope = stremioScope,
                                    mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                                    dedupeKey = mirrorRemoval.id,
                                    payloadJson = json.encodeToString(StremioLibraryItem.serializer(), mirrorRemoval),
                                    createdAtMs = clockMs(),
                                ),
                            )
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

            if (canSafelyDeleteMirrors && stremioScope != null) {
                for (mirrorRemoval in reconciliation.stremioMirrorRemovals) {
                    pushOrKeepQueuedLibraryItem(mirrorRemoval, stremioScope, startStremioGen)
                }
            }

            notifyAccountChanged()
            return WatchlistSyncOutcome(
                itemCount = reconciliation.authoritativeWatchlist.size,
                personalListsCount = remoteLists.size,
                skippedUnchangedByLastActivities = false,
                stremioMirrorsRemoved = if (canSafelyDeleteMirrors) reconciliation.stremioMirrorRemovals.size else 0,
            )
        }

        private suspend fun flushTraktWatchlistMutationsOnly(startGen: Long) {
            val session = runCatching { requireValidTraktSession() }.getOrNull() ?: return
            if (traktSessionGen.get() != startGen) return
            val (creds, token) = session
            val pending = database.offlineMutationDao().getPendingForAccount(TRAKT_ACCOUNT_SCOPE).filter {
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
                    if (entity.mutationType == OfflineMutationTypes.TRAKT_WATCHLIST_ADD) {
                        traktClient.addToWatchlist(creds, token.accessToken, mutation)
                    } else {
                        traktClient.removeFromWatchlist(creds, token.accessToken, mutation)
                    }
                    database.offlineMutationDao().deleteById(entity.id)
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
            executeScrobble(request = request, reconcileHistoryFirst = false)

        internal suspend fun executeScrobble(
            request: TraktScrobbleRequest,
            reconcileHistoryFirst: Boolean,
        ): ScrobbleExecutionResult {
            val startGen = traktSessionGen.get()
            val traktConnected = credentialsStore.getTraktCredentials() != null &&
                credentialsStore.getTraktToken() != null
            val completedKeys = database.completedScrobbleDao().getAllKeys().toSet()

            when (
                val decision = TraktScrobblePolicy.evaluate(
                    traktConnected = traktConnected,
                    request = request,
                    completedSessionKeys = completedKeys,
                )
            ) {
                is ScrobbleDecision.Skip -> return ScrobbleExecutionResult.Skipped(decision.reason)
                ScrobbleDecision.SendDirectToTrakt -> Unit
            }

            // Persist completion STOP intent in Room BEFORE the network call so a lost response or
            // process death mid-flight is retried safely with history reconciliation.
            var durableRowId: Long? = null
            if (request.completesHistoryEntry && !reconcileHistoryFirst) {
                durableRowId = database.offlineMutationDao().enqueueReplacingDedupe(
                    OfflineMutationEntity(
                        accountScope = TRAKT_ACCOUNT_SCOPE,
                        mutationType = OfflineMutationTypes.TRAKT_SCROBBLE,
                        dedupeKey = request.idempotencyKey,
                        payloadJson = json.encodeToString(TraktScrobbleRequest.serializer(), request),
                        createdAtMs = clockMs(),
                        attemptCount = 1,
                    ),
                )
            }

            return try {
                val session = requireValidTraktSession()
                    ?: return ScrobbleExecutionResult.Skipped("trakt_disconnected")
                val (creds, token) = session

                // On ambiguous retry (lost response / process death / queued offline), check recent Trakt
                // history FIRST so we never post a duplicate history entry.
                if (request.completesHistoryEntry && reconcileHistoryFirst) {
                    val alreadyInHistory = isCompletionAlreadyInHistory(creds, token.accessToken, request)
                    if (alreadyInHistory) {
                        if (traktSessionGen.get() == startGen) {
                            database.completedScrobbleDao().insert(
                                CompletedScrobbleEntity(request.idempotencyKey, clockMs()),
                            )
                            database.offlineMutationDao().deleteByDedupeKey(
                                TRAKT_ACCOUNT_SCOPE,
                                OfflineMutationTypes.TRAKT_SCROBBLE,
                                request.idempotencyKey,
                            )
                        }
                        return ScrobbleExecutionResult.Skipped("reconciled_already_in_trakt_history")
                    }
                }

                val result = traktClient.scrobble(creds, token.accessToken, request)
                if (traktSessionGen.get() == startGen) {
                    if (request.completesHistoryEntry || result.historyEntryRecorded) {
                        database.completedScrobbleDao().insert(
                            CompletedScrobbleEntity(request.idempotencyKey, clockMs()),
                        )
                    }
                    database.offlineMutationDao().deleteByDedupeKey(
                        TRAKT_ACCOUNT_SCOPE,
                        OfflineMutationTypes.TRAKT_SCROBBLE,
                        request.idempotencyKey,
                    )
                }
                ScrobbleExecutionResult.Sent(result)
            } catch (e: TraktApiException) {
                // Only completion STOP events are queued for offline replay; never replay stale START/PAUSE.
                if (!request.completesHistoryEntry) {
                    return ScrobbleExecutionResult.Skipped("transient_non_completion_skipped")
                }
                if (durableRowId != null) {
                    database.offlineMutationDao().recordFailure(durableRowId, e.errorCode)
                }
                ScrobbleExecutionResult.QueuedOffline(request.idempotencyKey)
            } catch (_: Exception) {
                if (!request.completesHistoryEntry) {
                    return ScrobbleExecutionResult.Skipped("transient_non_completion_skipped")
                }
                if (durableRowId != null) {
                    database.offlineMutationDao().recordFailure(durableRowId, "trakt_scrobble_error")
                }
                ScrobbleExecutionResult.QueuedOffline(request.idempotencyKey)
            }
        }

        private suspend fun isCompletionAlreadyInHistory(
            creds: TraktClientCredentials,
            accessToken: String,
            request: TraktScrobbleRequest,
        ): Boolean {
            val recent = traktClient.getHistory(creds, accessToken, limit = 25)
            return recent.any { entry ->
                entry.mediaType == request.mediaType &&
                    entry.ids.matches(request.ids) &&
                    entry.season == request.season &&
                    entry.episode == request.episode &&
                    abs(entry.watchedAtEpochMs - request.occurredAtEpochMs) <= HISTORY_RECONCILE_WINDOW_MS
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
            val prevUserId = credentialsStore.getStremioUser()?.id
            if (prevUserId != null && prevUserId != user.id) {
                clearStremioLocalStateLocked()
            }
            credentialsStore.saveStremioAuthKey(authKey)
            credentialsStore.saveStremioUser(user)
            refreshAddons()
            notifyAccountChanged()
            return true
        }

        override suspend fun signInStremioWithPassword(email: String, password: String): StremioUser {
            val session = accountClient.loginWithPassword(email, password)
            val prevUserId = credentialsStore.getStremioUser()?.id
            if (prevUserId != null && prevUserId != session.user.id) {
                clearStremioLocalStateLocked()
            }
            credentialsStore.saveStremioAuthKey(session.authKey)
            credentialsStore.saveStremioUser(session.user)
            refreshAddons()
            notifyAccountChanged()
            return session.user
        }

        override suspend fun signOutStremio() {
            val authKey = credentialsStore.getStremioAuthKey()
            // Invalidate active Stremio session and clear all per-account local data atomically.
            clearStremioLocalStateLocked()
            credentialsStore.clearStremioSession()
            if (!authKey.isNullOrBlank()) {
                runCatching { accountClient.logout(authKey) }
            }
            notifyAccountChanged()
        }

        override suspend fun refreshAddons(): List<AddonDescriptor> {
            val startGen = stremioSessionGen.get()
            val authKey = credentialsStore.getStremioAuthKey()
                ?: return getInstalledAddons()
            val addons = accountClient.getAddonCollection(authKey, update = true)
            if (stremioSessionGen.get() != startGen) return emptyList()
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
            database.installedAddonDao().replaceAll(entities)
            notifyAccountChanged()
            return addons
        }

        override suspend fun configureTraktCredentials(credentials: TraktClientCredentials) {
            credentialsStore.saveTraktCredentials(credentials)
            notifyAccountChanged()
        }

        override suspend fun startTraktDeviceAuth(): TraktDeviceCode {
            val creds = credentialsStore.getTraktCredentials()
                ?: throw IllegalStateException("Trakt credentials must be configured before starting device auth")
            return traktClient.requestDeviceCode(creds)
        }

        override suspend fun pollTraktDeviceAuth(deviceCode: String): TraktDevicePollResult {
            val creds = credentialsStore.getTraktCredentials()
                ?: throw IllegalStateException("Trakt credentials must be configured before polling device auth")
            val result = traktClient.pollDeviceToken(creds, deviceCode)
            if (result is TraktDevicePollResult.Authorized) {
                credentialsStore.saveTraktToken(result.token)
                notifyAccountChanged()
            }
            return result
        }

        override suspend fun disconnectTrakt() {
            clearTraktLocalStateLocked()
            credentialsStore.clearTraktToken()
            notifyAccountChanged()
        }

        override suspend fun getRemoteServerConfig(): RemoteServerConfig? =
            withContext(Dispatchers.IO) { credentialsStore.getRemoteServerConfig() }

        override suspend fun setRemoteServerConfig(config: RemoteServerConfig) {
            withContext(Dispatchers.IO) { credentialsStore.saveRemoteServerConfig(config) }
            notifyAccountChanged()
        }

        override suspend fun probeRemoteServer(config: RemoteServerConfig): ServerHealth =
            remoteServerClient.probeHealth(config)

        override suspend fun flushOfflineQueue(): OfflineQueueFlushResult {
            val startStremioGen = stremioSessionGen.get()
            val startTraktGen = traktSessionGen.get()
            val activeStremioScope = currentStremioAccountScope()
            val stremioAuthKey = credentialsStore.getStremioAuthKey()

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
                    // Belongs to another/signed-out account: never replay into active account!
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

                    if (remoteMap != null && stremioSessionGen.get() == startStremioGen) {
                        val winners = mutableListOf<Pair<OfflineMutationEntity, StremioLibraryItem>>()
                        for ((entity, localItem) in ownedStremio) {
                            val remoteItem = remoteMap[localItem.id]
                            if (remoteItem != null) {
                                val winner = LibrarySyncMerger.resolveConflict(local = localItem, remote = remoteItem)
                                if (winner == remoteItem && remoteItem != localItem) {
                                    // Remote beat our offline edit (e.g. another device deleted or completed it):
                                    // adopt remote state locally and drop the losing queued write!
                                    val existingMirror = database.libraryItemDao().getById(remoteItem.id)?.velvetAddedMirror ?: false
                                    database.withTransaction {
                                        database.libraryItemDao().upsert(
                                            remoteItem.toEntity(velvetAddedMirror = if (remoteItem.removed) false else existingMirror),
                                        )
                                        database.offlineMutationDao().deleteById(entity.id)
                                    }
                                    droppedAsStale++
                                    continue
                                }
                            }
                            winners.add(entity to localItem)
                        }

                        if (winners.isNotEmpty() && stremioSessionGen.get() == startStremioGen) {
                            try {
                                val ack = accountClient.putLibraryItems(stremioAuthKey, winners.map { it.second })
                                if (ack && stremioSessionGen.get() == startStremioGen) {
                                    for ((entity, _) in winners) {
                                        database.offlineMutationDao().deleteById(entity.id)
                                    }
                                    succeeded += winners.size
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

            // 2. Replay Trakt mutations (scrobbles reconcile against Trakt history first!).
            val traktMutations = allPending.filter { it.mutationType in OfflineMutationTypes.TRAKT_TYPES }
            val scrobbleRepo = scrobble as DefaultTraktScrobbleRepository
            for (entity in traktMutations) {
                if (traktSessionGen.get() != startTraktGen) break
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
                        when (scrobbleRepo.executeScrobble(req, reconcileHistoryFirst = true)) {
                            is ScrobbleExecutionResult.Sent -> {
                                database.offlineMutationDao().deleteById(entity.id)
                                succeeded++
                            }
                            is ScrobbleExecutionResult.Skipped -> {
                                database.offlineMutationDao().deleteById(entity.id)
                                skipped++
                            }
                            is ScrobbleExecutionResult.QueuedOffline -> {
                                database.offlineMutationDao().recordFailure(entity.id, "trakt_scrobble_retry_failed")
                                failed++
                            }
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
                            val unmatched = if (entity.mutationType == OfflineMutationTypes.TRAKT_WATCHLIST_ADD) {
                                counts.addedMovies == 0 && counts.addedShows == 0 &&
                                    counts.existingMovies == 0 && counts.existingShows == 0 &&
                                    counts.totalNotFound > 0
                            } else {
                                counts.deletedMovies == 0 && counts.deletedShows == 0 && counts.totalNotFound > 0
                            }
                            database.offlineMutationDao().deleteById(entity.id)
                            if (unmatched) {
                                if (entity.mutationType == OfflineMutationTypes.TRAKT_WATCHLIST_ADD) {
                                    database.watchlistDao().deleteById(mutation.itemId)
                                }
                                droppedAsStale++
                            } else {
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
        private const val DEFAULT_CATALOG_CACHE_TTL_MS = 15 * 60 * 1000L
        private const val DEFAULT_META_CACHE_TTL_MS = 60 * 60 * 1000L
        private const val HISTORY_RECONCILE_WINDOW_MS = 15 * 60 * 1000L
        private const val TRAKT_ACCOUNT_SCOPE = "trakt"
        private const val KEY_TRAKT_ACTIVITIES = "trakt_last_activities"
        private const val KEY_LAST_SYNC_MS = "last_sync_epoch_ms"

        fun create(context: Context): DefaultVelvetDataClient = DefaultVelvetDataClient(
            database = VelvetDataDatabase.create(context),
            credentialsStore = SecureCredentialsStore(context),
        )
    }
}
