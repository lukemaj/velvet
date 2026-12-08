package com.velvet.core.data

import android.content.Context
import com.velvet.core.model.AccountState
import com.velvet.core.model.AddonDescriptor
import com.velvet.core.model.AddonStream
import com.velvet.core.model.CatalogPage
import com.velvet.core.model.CatalogRef
import com.velvet.core.model.ExternalSubtitle
import com.velvet.core.model.LibraryItemState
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
import com.velvet.core.model.TelemetryRedactor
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
import com.velvet.core.stremio.StremioAccountClient
import com.velvet.core.stremio.StremioAddonClient
import com.velvet.core.stremio.TraktClient
import com.velvet.core.stremio.TraktDevicePollResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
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

    private suspend fun getInstalledAddons(): List<AddonDescriptor> =
        database.installedAddonDao().getAll().mapNotNull { entity ->
            runCatching { json.decodeFromString(AddonDescriptor.serializer(), entity.descriptorJson) }.getOrNull()
        }

    private suspend fun requireValidTraktSession(): Pair<TraktClientCredentials, TraktToken>? {
        val creds = credentialsStore.getTraktCredentials() ?: return null
        val token = credentialsStore.getTraktToken() ?: return null
        val nowSec = clockMs() / 1000L
        return if (token.isExpired(nowSec)) {
            val refreshed = traktClient.refreshToken(creds, token.refreshToken)
            credentialsStore.saveTraktToken(refreshed)
            notifyAccountChanged()
            creds to refreshed
        } else {
            creds to token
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

    private suspend fun pushOrQueueLibraryItem(item: StremioLibraryItem): Boolean {
        val authKey = credentialsStore.getStremioAuthKey()
        if (authKey.isNullOrBlank()) {
            enqueueLibraryPut(item, "signed_out")
            return false
        }
        return try {
            accountClient.putLibraryItems(authKey, listOf(item))
            database.offlineMutationDao().deleteByDedupeKey(OfflineMutationTypes.STREMIO_LIBRARY_PUT, item.id)
            true
        } catch (e: Exception) {
            enqueueLibraryPut(item, TelemetryRedactor.redactText(e.message ?: e.javaClass.simpleName))
            false
        }
    }

    private suspend fun enqueueLibraryPut(item: StremioLibraryItem, reason: String) {
        database.offlineMutationDao().enqueueReplacingDedupe(
            OfflineMutationEntity(
                mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                dedupeKey = item.id,
                payloadJson = json.encodeToString(StremioLibraryItem.serializer(), item),
                createdAtMs = clockMs(),
                lastError = reason,
            ),
        )
    }

    private suspend fun pushOrQueueTraktWatchlistMutation(mutation: TraktWatchlistMutation): Boolean {
        val mutationType = if (mutation.add) {
            OfflineMutationTypes.TRAKT_WATCHLIST_ADD
        } else {
            OfflineMutationTypes.TRAKT_WATCHLIST_REMOVE
        }
        val oppositeType = if (mutation.add) {
            OfflineMutationTypes.TRAKT_WATCHLIST_REMOVE
        } else {
            OfflineMutationTypes.TRAKT_WATCHLIST_ADD
        }
        // Cancel any pending opposite toggle for the same item.
        database.offlineMutationDao().deleteByDedupeKey(oppositeType, mutation.itemId)

        val session = runCatching { requireValidTraktSession() }.getOrNull()
        if (session == null) {
            enqueueTraktWatchlist(mutationType, mutation, "trakt_session_unavailable")
            return false
        }
        return try {
            val (creds, token) = session
            if (mutation.add) {
                traktClient.addToWatchlist(creds, token.accessToken, mutation)
            } else {
                traktClient.removeFromWatchlist(creds, token.accessToken, mutation)
            }
            database.offlineMutationDao().deleteByDedupeKey(mutationType, mutation.itemId)
            true
        } catch (e: Exception) {
            enqueueTraktWatchlist(mutationType, mutation, TelemetryRedactor.redactText(e.message ?: e.javaClass.simpleName))
            false
        }
    }

    private suspend fun enqueueTraktWatchlist(
        mutationType: String,
        mutation: TraktWatchlistMutation,
        reason: String,
    ) {
        database.offlineMutationDao().enqueueReplacingDedupe(
            OfflineMutationEntity(
                mutationType = mutationType,
                dedupeKey = mutation.itemId,
                payloadJson = json.encodeToString(TraktWatchlistMutation.serializer(), mutation),
                createdAtMs = clockMs(),
                lastError = reason,
            ),
        )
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
            val extraKey = extra.entries.sortedBy { it.key }.joinToString("&") { "${it.key}=${it.value}" }
            val cacheKey = "${ref.addonId}|${ref.type}|${ref.catalogId}|$extraKey"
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
                    manifest = com.velvet.core.model.AddonManifest(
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
            val authKey = credentialsStore.getStremioAuthKey()
                ?: return LibrarySyncOutcome(syncedRemoteCount = 0, pushedLocalCount = 0, queuedOffline = true)

            val localEntities = database.libraryItemDao().getAll()
            val localMirrorMap = localEntities.associate { it.id to it.velvetAddedMirror }
            val localMap = localEntities.mapNotNull { entity -> entity.toDomain()?.let { entity.id to it } }.toMap()

            val remoteItems = try {
                accountClient.getLibraryItems(authKey, all = true)
            } catch (_: Exception) {
                return LibrarySyncOutcome(syncedRemoteCount = 0, pushedLocalCount = 0, queuedOffline = true)
            }
            val remoteMap = remoteItems.associateBy { it.id }

            val mergeResult = LibrarySyncMerger.merge(localMap, remoteMap)
            if (mergeResult.updatedLocally.isNotEmpty()) {
                val toStore = mergeResult.updatedLocally.map { item ->
                    item.toEntity(velvetAddedMirror = if (item.removed) false else (localMirrorMap[item.id] ?: false))
                }
                database.libraryItemDao().upsertAll(toStore)
            }

            var pushedCount = 0
            var queuedOffline = false
            if (mergeResult.toPushRemote.isNotEmpty()) {
                try {
                    accountClient.putLibraryItems(authKey, mergeResult.toPushRemote)
                    pushedCount = mergeResult.toPushRemote.size
                    for (pushed in mergeResult.toPushRemote) {
                        database.offlineMutationDao().deleteByDedupeKey(OfflineMutationTypes.STREMIO_LIBRARY_PUT, pushed.id)
                    }
                } catch (e: Exception) {
                    queuedOffline = true
                    val err = TelemetryRedactor.redactText(e.message ?: e.javaClass.simpleName)
                    for (item in mergeResult.toPushRemote) {
                        enqueueLibraryPut(item, err)
                    }
                }
            }

            database.syncMetadataDao().upsert(
                SyncMetadataEntity(KEY_LAST_SYNC_MS, clockMs().toString(), clockMs()),
            )
            notifyAccountChanged()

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
            val clampedPos = positionMs.coerceAtLeast(0L)
            val clampedDur = durationMs.coerceAtLeast(0L)
            val completed = clampedDur > 0L && (clampedPos.toDouble() / clampedDur.toDouble()) >= 0.85

            val prevState = existing?.state ?: LibraryItemState()
            val nextState = prevState.copy(
                lastWatchedEpochMs = now,
                timeOffsetMs = if (completed) 0L else clampedPos,
                durationMs = if (clampedDur > 0L) clampedDur else prevState.durationMs,
                timeWatchedMs = prevState.timeWatchedMs + clampedPos,
                overallTimeWatchedMs = prevState.overallTimeWatchedMs + clampedPos,
                timesWatched = if (completed) prevState.timesWatched + 1 else prevState.timesWatched,
                flaggedWatched = if (completed) 1 else prevState.flaggedWatched,
                videoId = videoId ?: prevState.videoId ?: item.id,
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

            database.libraryItemDao().upsert(
                updated.toEntity(velvetAddedMirror = existingEntity?.velvetAddedMirror ?: false),
            )
            pushOrQueueLibraryItem(updated)
        }

        override suspend fun markWatched(item: MetaPreview, watched: Boolean, videoId: String?) {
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

            database.libraryItemDao().upsert(
                updated.toEntity(velvetAddedMirror = existingEntity?.velvetAddedMirror ?: false),
            )
            pushOrQueueLibraryItem(updated)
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
            database.libraryItemDao().upsert(tombstone.toEntity(velvetAddedMirror = false))
            pushOrQueueLibraryItem(tombstone)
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
            }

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

        override suspend fun toggleWatchlist(item: MetaPreview, add: Boolean) {
            val now = clockMs()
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
            )

            // Update local Stremio Library cache immediately.
            val nextMirrorFlag = when {
                !add -> false
                plan.markAsVelvetAddedMirror -> true
                else -> existingEntity?.velvetAddedMirror ?: false
            }
            database.libraryItemDao().upsert(plan.stremioLibraryMutation.toEntity(velvetAddedMirror = nextMirrorFlag))

            // Update local Trakt Watchlist cache immediately when Trakt is connected.
            if (traktConnected) {
                if (add) {
                    val watchlistEntry = WatchlistItem(
                        id = item.id,
                        type = item.type,
                        title = item.name,
                        poster = item.poster,
                        ids = TraktMediaIds(imdb = item.id.takeIf { it.startsWith("tt") }),
                        listedAtEpochMs = now,
                        source = WatchlistSource.TRAKT,
                    )
                    database.watchlistDao().upsert(watchlistEntry.toEntity())
                } else {
                    database.watchlistDao().deleteById(item.id)
                }
            }

            // Dual-write: Trakt Watchlist + Stremio Library (both queue offline on failure).
            plan.traktMutation?.let { pushOrQueueTraktWatchlistMutation(it) }
            pushOrQueueLibraryItem(plan.stremioLibraryMutation)
        }

        override suspend fun setPersonalListEnabledOnHome(listId: String, enabled: Boolean) {
            database.personalListDao().setEnabledOnHome(listId, enabled)
        }

        override suspend fun syncWatchlistAndLists(forceRefresh: Boolean): WatchlistSyncOutcome {
            val session = requireValidTraktSession()
            if (session == null) {
                // Trakt disconnected: fallback to Stremio Library.
                val fallback = WatchlistSyncEngine.fallbackWatchlistFromStremioLibrary(
                    database.libraryItemDao().getAll().mapNotNull { it.toDomain() },
                )
                return WatchlistSyncOutcome(itemCount = fallback.size, personalListsCount = 0)
            }

            val (creds, token) = session

            // Flush any queued Trakt watchlist toggles first so local intent is applied before pull.
            flushTraktWatchlistMutationsOnly()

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

            val remoteWatchlist = traktClient.getWatchlist(creds, token.accessToken)
            val localEntities = database.libraryItemDao().getAll()
            val localLibraryMap = localEntities.mapNotNull { e -> e.toDomain()?.let { e.id to it } }.toMap()
            val velvetMirrors = database.libraryItemDao().getVelvetAddedMirrorIds().toSet()

            val enrichedRemote = remoteWatchlist.map { item ->
                val poster = item.poster ?: localLibraryMap[item.id]?.poster
                item.copy(poster = poster, source = WatchlistSource.TRAKT)
            }

            val reconciliation = WatchlistSyncEngine.reconcileExternalTraktWatchlist(
                traktWatchlist = enrichedRemote,
                localLibrary = localLibraryMap,
                velvetAddedMirrorIds = velvetMirrors,
                nowEpochMs = clockMs(),
            )

            database.watchlistDao().replaceAll(reconciliation.authoritativeWatchlist.map { it.toEntity() })

            // Clear velvetAddedMirror on mirrors no longer in Trakt (e.g. watched & auto-removed).
            for (oldMirrorId in velvetMirrors) {
                if (oldMirrorId !in reconciliation.remainingVelvetMirrorIds) {
                    database.libraryItemDao().setVelvetAddedMirror(oldMirrorId, false)
                }
            }

            // Remove unwatched Velvet-added Stremio mirrors without touching watched history.
            for (mirrorRemoval in reconciliation.stremioMirrorRemovals) {
                database.libraryItemDao().upsert(mirrorRemoval.toEntity(velvetAddedMirror = false))
                pushOrQueueLibraryItem(mirrorRemoval)
            }

            // Sync optional personal lists, preserving enabledOnHome preferences.
            val existingEnabledMap = cachedLists.associate { it.id to it.enabledOnHome }
            val remoteLists = traktClient.getPersonalLists(creds, token.accessToken)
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
            if (listEntities.isEmpty()) {
                database.personalListDao().deleteAllLists()
            } else {
                database.personalListDao().upsertLists(listEntities)
                database.personalListDao().deleteListsNotIn(listEntities.map { it.id })
            }

            for (list in remoteLists) {
                val items = traktClient.getPersonalListItems(creds, token.accessToken, list.id)
                val itemEntities = items.map { item ->
                    PersonalListItemEntity(
                        compositeKey = "${list.id}|${item.id}",
                        listId = list.id,
                        rank = item.rank,
                        id = item.id,
                        type = item.type,
                        title = item.title,
                        itemJson = json.encodeToString(PersonalListItem.serializer(), item),
                    )
                }
                database.personalListDao().replaceItemsForList(list.id, itemEntities)
            }

            database.syncMetadataDao().upsert(
                SyncMetadataEntity(KEY_TRAKT_ACTIVITIES, activityStamp, clockMs()),
            )
            notifyAccountChanged()

            return WatchlistSyncOutcome(
                itemCount = reconciliation.authoritativeWatchlist.size,
                personalListsCount = remoteLists.size,
                skippedUnchangedByLastActivities = false,
                stremioMirrorsRemoved = reconciliation.stremioMirrorRemovals.size,
            )
        }

        private suspend fun flushTraktWatchlistMutationsOnly() {
            val session = runCatching { requireValidTraktSession() }.getOrNull() ?: return
            val (creds, token) = session
            val pending = database.offlineMutationDao().getAllPending().filter {
                it.mutationType == OfflineMutationTypes.TRAKT_WATCHLIST_ADD ||
                    it.mutationType == OfflineMutationTypes.TRAKT_WATCHLIST_REMOVE
            }
            for (entity in pending) {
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
                } catch (e: Exception) {
                    database.offlineMutationDao().recordFailure(
                        entity.id,
                        TelemetryRedactor.redactText(e.message ?: e.javaClass.simpleName),
                    )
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
        override suspend fun scrobble(request: TraktScrobbleRequest): ScrobbleExecutionResult {
            val traktConnected = credentialsStore.getTraktCredentials() != null &&
                credentialsStore.getTraktToken() != null
            val stremioTraktLinked = credentialsStore.getStremioUser()?.traktLinked == true
            val overrideLinked = credentialsStore.isOverrideDirectScrobbleWhenStremioLinked()
            val completedKeys = database.completedScrobbleDao().getAllKeys().toSet()

            when (
                val decision = TraktScrobblePolicy.evaluate(
                    traktConnected = traktConnected,
                    stremioTraktLinked = stremioTraktLinked,
                    overrideDirectScrobbleWhenStremioLinked = overrideLinked,
                    request = request,
                    completedSessionKeys = completedKeys,
                )
            ) {
                is ScrobbleDecision.Skip -> return ScrobbleExecutionResult.Skipped(decision.reason)
                ScrobbleDecision.SendDirectToTrakt -> Unit
            }

            return try {
                val session = requireValidTraktSession()
                    ?: return ScrobbleExecutionResult.Skipped("trakt_disconnected")
                val (creds, token) = session
                val result = traktClient.scrobble(creds, token.accessToken, request)
                if (request.completesHistoryEntry || result.historyEntryRecorded) {
                    database.completedScrobbleDao().insert(
                        CompletedScrobbleEntity(request.idempotencyKey, clockMs()),
                    )
                }
                database.offlineMutationDao().deleteByDedupeKey(
                    OfflineMutationTypes.TRAKT_SCROBBLE,
                    request.idempotencyKey,
                )
                ScrobbleExecutionResult.Sent(result)
            } catch (e: Exception) {
                database.offlineMutationDao().enqueueReplacingDedupe(
                    OfflineMutationEntity(
                        mutationType = OfflineMutationTypes.TRAKT_SCROBBLE,
                        dedupeKey = request.idempotencyKey,
                        payloadJson = json.encodeToString(TraktScrobbleRequest.serializer(), request),
                        createdAtMs = clockMs(),
                        lastError = TelemetryRedactor.redactText(e.message ?: e.javaClass.simpleName),
                    ),
                )
                ScrobbleExecutionResult.QueuedOffline(request.idempotencyKey)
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
                val overrideLinked = credentialsStore.isOverrideDirectScrobbleWhenStremioLinked()
                val lastSync = database.syncMetadataDao().get(KEY_LAST_SYNC_MS)?.value?.toLongOrNull()
                AccountState(
                    stremioSignedIn = stremioSignedIn,
                    stremioUser = user,
                    installedAddonsCount = addons.size,
                    traktConnected = traktConnected,
                    traktCredentialsConfigured = credsConfigured,
                    traktDirectScrobbleBlockedByStremioLink = traktConnected && user?.traktLinked == true && !overrideLinked,
                    overrideDirectScrobbleWhenStremioLinked = overrideLinked,
                    pendingOfflineMutationsCount = pendingCount,
                    lastSyncEpochMs = lastSync,
                )
            }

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
            credentialsStore.saveStremioAuthKey(authKey)
            val user = accountClient.getUser(authKey)
            credentialsStore.saveStremioUser(user)
            refreshAddons()
            notifyAccountChanged()
            return true
        }

        override suspend fun signInStremioWithPassword(email: String, password: String): StremioUser {
            val session = accountClient.loginWithPassword(email, password)
            credentialsStore.saveStremioAuthKey(session.authKey)
            credentialsStore.saveStremioUser(session.user)
            refreshAddons()
            notifyAccountChanged()
            return session.user
        }

        override suspend fun signOutStremio() {
            val authKey = credentialsStore.getStremioAuthKey()
            if (!authKey.isNullOrBlank()) {
                runCatching { accountClient.logout(authKey) }
            }
            credentialsStore.clearStremioSession()
            database.installedAddonDao().deleteAll()
            notifyAccountChanged()
        }

        override suspend fun refreshAddons(): List<AddonDescriptor> {
            val authKey = credentialsStore.getStremioAuthKey()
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
            credentialsStore.clearTraktToken()
            database.watchlistDao().deleteAll()
            database.personalListDao().deleteAllLists()
            notifyAccountChanged()
        }

        override suspend fun setOverrideDirectScrobbleWhenStremioLinked(enabled: Boolean) {
            credentialsStore.setOverrideDirectScrobbleWhenStremioLinked(enabled)
            notifyAccountChanged()
        }

        override suspend fun flushOfflineQueue(): OfflineQueueFlushResult {
            val pending = database.offlineMutationDao().getAllPending()
            var succeeded = 0
            var failed = 0
            var skipped = 0

            for (entity in pending) {
                when (entity.mutationType) {
                    OfflineMutationTypes.STREMIO_LIBRARY_PUT -> {
                        val authKey = credentialsStore.getStremioAuthKey()
                        val item = runCatching {
                            json.decodeFromString(StremioLibraryItem.serializer(), entity.payloadJson)
                        }.getOrNull()
                        if (item == null) {
                            database.offlineMutationDao().deleteById(entity.id)
                            skipped++
                            continue
                        }
                        if (authKey.isNullOrBlank()) {
                            failed++
                            continue
                        }
                        try {
                            accountClient.putLibraryItems(authKey, listOf(item))
                            database.offlineMutationDao().deleteById(entity.id)
                            succeeded++
                        } catch (e: Exception) {
                            database.offlineMutationDao().recordFailure(
                                entity.id,
                                TelemetryRedactor.redactText(e.message ?: e.javaClass.simpleName),
                            )
                            failed++
                        }
                    }

                    OfflineMutationTypes.TRAKT_SCROBBLE -> {
                        val req = runCatching {
                            json.decodeFromString(TraktScrobbleRequest.serializer(), entity.payloadJson)
                        }.getOrNull()
                        if (req == null) {
                            database.offlineMutationDao().deleteById(entity.id)
                            skipped++
                            continue
                        }
                        when (scrobble.scrobble(req)) {
                            is ScrobbleExecutionResult.Sent -> {
                                database.offlineMutationDao().deleteById(entity.id)
                                succeeded++
                            }
                            is ScrobbleExecutionResult.Skipped -> {
                                database.offlineMutationDao().deleteById(entity.id)
                                skipped++
                            }
                            is ScrobbleExecutionResult.QueuedOffline -> {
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
                            if (entity.mutationType == OfflineMutationTypes.TRAKT_WATCHLIST_ADD) {
                                traktClient.addToWatchlist(creds, token.accessToken, mutation)
                            } else {
                                traktClient.removeFromWatchlist(creds, token.accessToken, mutation)
                            }
                            database.offlineMutationDao().deleteById(entity.id)
                            succeeded++
                        } catch (e: Exception) {
                            database.offlineMutationDao().recordFailure(
                                entity.id,
                                TelemetryRedactor.redactText(e.message ?: e.javaClass.simpleName),
                            )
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
            return OfflineQueueFlushResult(succeeded = succeeded, failed = failed, skippedByGuard = skipped)
        }
    }

    companion object {
        private const val DEFAULT_CATALOG_CACHE_TTL_MS = 15 * 60 * 1000L
        private const val DEFAULT_META_CACHE_TTL_MS = 60 * 60 * 1000L
        private const val KEY_TRAKT_ACTIVITIES = "trakt_last_activities"
        private const val KEY_LAST_SYNC_MS = "last_sync_epoch_ms"

        fun create(context: Context): DefaultVelvetDataClient = DefaultVelvetDataClient(
            database = VelvetDataDatabase.create(context),
            credentialsStore = SecureCredentialsStore(context),
        )
    }
}
