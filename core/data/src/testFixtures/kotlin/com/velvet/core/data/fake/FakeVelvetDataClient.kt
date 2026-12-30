package com.velvet.core.data.fake

import com.velvet.core.data.*
import com.velvet.core.model.*
import com.velvet.core.stremio.AddonFanOutResult
import com.velvet.core.stremio.AddonStreamBatch
import com.velvet.core.stremio.ServerHealth
import com.velvet.core.stremio.TraktDevicePollResult
import java.security.MessageDigest
import kotlinx.coroutines.flow.*

/**
 * Deterministic in-memory [VelvetDataClient] populated with synthetic public-safe fixtures
 * for previews and unit tests.
 */
class FakeVelvetDataClient(
    initialTraktConnected: Boolean = true,
    initialStremioSignedIn: Boolean = true,
) : VelvetDataClient {

    private val fakeAddons = MutableStateFlow(sampleAddons())
    private val fakeCatalogRefs = MutableStateFlow(sampleCatalogRefs())
    private val fakeLibrary = MutableStateFlow(sampleLibraryItems().associateBy { it.id })
    private val fakeWatchlist = MutableStateFlow(sampleWatchlistItems())
    private val fakePersonalLists = MutableStateFlow(samplePersonalLists())
    private val fakePersonalListItems = MutableStateFlow(samplePersonalListItems())
    private var fakeRemoteServerConfig: RemoteServerConfig? = null
    private var fakeSessionGeneration: Long = 0L
    private val devicePollAttempts = mutableMapOf<String, Int>()
    private val metaById: Map<String, MetaItem> = sampleMetaItems().associateBy { it.id }

    private val fakeAccountState = MutableStateFlow(
        AccountState(
            stremioSignedIn = initialStremioSignedIn,
            stremioUser = if (initialStremioSignedIn) StremioUser(id = "user_demo", traktLinked = false) else null,
            installedAddonsCount = 2,
            traktConnected = initialTraktConnected,
            traktCredentialsConfigured = initialTraktConnected,
            stremioTraktLinked = false,
            remoteServerConfigured = false,
            pendingOfflineMutationsCount = 0,
            lastSyncEpochMs = BASE_EPOCH_MS,
        ),
    )

    private fun typeConflict(item: MetaPreview): Boolean =
        fakeLibrary.value[item.id]?.let { WatchlistKey.normalizeType(it.type) != WatchlistKey.normalizeType(item.type) } ?: false

    override val catalogs: CatalogRepository = object : CatalogRepository {
        override fun observeHomeCatalogs(): Flow<List<CatalogRef>> = fakeCatalogRefs
        override suspend fun loadCatalogPage(ref: CatalogRef, extra: Map<String, String>, forceRefresh: Boolean): CatalogPage =
            CatalogPage(ref, metaById.values.filter { it.type == ref.type }.map { it.toPreview() }, hasMore = false, fromCache = !forceRefresh, fetchedAtEpochMs = BASE_EPOCH_MS)
    }

    override val meta: MetaRepository = object : MetaRepository {
        override suspend fun getMeta(type: String, id: String, forceRefresh: Boolean): MetaItem? = metaById[id]
        override fun observeMetaUpdates(): Flow<MetaUpdate> = kotlinx.coroutines.flow.emptyFlow()
    }

    override val streams: StreamRepository = object : StreamRepository {
        override fun observeStreams(type: String, id: String): Flow<AddonStreamBatch> = super.observeStreams(type, id)

        override suspend fun getStreams(type: String, id: String): AddonFanOutResult<AddonStream> = AddonFanOutResult(
            items = listOf(
                AddonStream(
                    addonId = "fake.http.addon", addonName = "Synthetic Direct",
                    name = "4K DV • Atmos (E-AC-3 JOC)", description = "Synthetic 4K Dolby Vision Direct HTTP fixture",
                    source = StreamSource.DirectHttp("https://example.invalid/streams/$id/main.mp4", mapOf("User-Agent" to "VelvetFake/1.0"), false, "velvet-fake-4k-dv"),
                    behaviorHints = StreamBehaviorHints(notWebReady = false, bingeGroup = "velvet-fake-4k-dv", proxyHeadersRequest = mapOf("User-Agent" to "VelvetFake/1.0")),
                ),
                AddonStream(
                    addonId = "fake.remote.addon", addonName = "Synthetic Remote",
                    name = "4K HDR10 • Remote Server", description = "Synthetic RemoteTorrent fixture",
                    source = StreamSource.RemoteTorrent(infoHash = syntheticHash("velvet-synthetic-stream:$type:$id"), fileIdx = 0, seriesInfo = if (type == "series") SeriesInfo(1, 1) else null, bingeGroup = "velvet-fake-remote-hdr"),
                    behaviorHints = StreamBehaviorHints(bingeGroup = "velvet-fake-remote-hdr"),
                ),
            ),
        )

        override suspend fun resolveStreamUrl(source: StreamSource, serverConfig: RemoteServerConfig?): String = when (source) {
            is StreamSource.DirectHttp -> source.url
            is StreamSource.RemoteTorrent -> "${(serverConfig ?: fakeRemoteServerConfig)?.baseUrl ?: "https://example.invalid/remote"}/${source.infoHash}/${source.fileIdx ?: 0}"
        }
    }

    override val library: LibraryRepository = object : LibraryRepository {
        private inner class FakePlay(
            val handle: PlaySessionHandle,
            val videoId: String = handle.videoId,
            var lastPositionMs: Long? = null,
            var newPlayPending: Boolean = handle.isNewPlay,
            var closed: Boolean = false,
            var startTimeWatchedMs: Long? = null,
        ) {
            fun startTimeWatched(existing: StremioLibraryItem?): Long = startTimeWatchedMs
                ?: (if (newPlayPending || existing?.state?.videoId != videoId) 0L else existing.state.timeWatchedMs).also { startTimeWatchedMs = it }
        }

        private val fakePlays = mutableMapOf<Long, FakePlay>()
        private var nextFakePlayId = 0L
        private val fakeExplicitlyMarkedWatched = mutableSetOf<String>()

        override fun observeLibrary(): Flow<List<StremioLibraryItem>> = fakeLibrary.map { LibrarySyncMerger.activeLibrary(it.values) }
        override fun observeContinueWatching(): Flow<List<StremioLibraryItem>> = fakeLibrary.map { LibrarySyncMerger.continueWatching(it.values) }
        override fun observeItem(id: String): Flow<StremioLibraryItem?> = fakeLibrary.map { it[id] }
        override suspend fun syncWithRemote(): LibrarySyncOutcome = LibrarySyncOutcome(syncedRemoteCount = 0)

        private fun liveFakePlay(handle: PlaySessionHandle): Pair<FakePlay?, LibraryWriteResult?> = when {
            handle.accountSessionGeneration != fakeSessionGeneration -> null to LibraryWriteResult.SessionChanged
            else -> fakePlays[handle.id]?.let { it to null } ?: (null to LibraryWriteResult.PlaySessionClosed)
        }

        private fun updateRow(item: MetaPreview, state: LibraryItemState, now: Long, tempOnProgress: Boolean) {
            val current = fakeLibrary.value.toMutableMap()
            val row = current[item.id] ?: StremioLibraryItem(item.id, item.name, item.type, item.poster, removed = true, temp = true, ctimeEpochMs = now, mtimeEpochMs = now)
            current[item.id] = row.copy(mtimeEpochMs = now, temp = if (tempOnProgress) row.temp || (row.removed && state.timeOffsetMs > 0L) else row.temp, state = state)
            fakeLibrary.value = current
        }

        override suspend fun openPlaySession(item: MetaPreview, videoId: String, isNewPlay: Boolean): PlaySessionHandle {
            require(videoId.isNotBlank()) { "videoId is required" }
            when (WatchlistKey.normalizeType(item.type)) {
                "series" -> require(videoId != item.id) { "a series play must name the episode" }
                "movie" -> require(videoId == item.id) { "a movie play's videoId is the movie id" }
            }
            fakePlays.entries.removeAll { it.value.handle.item.id == item.id }
            val handle = PlaySessionHandle(++nextFakePlayId, fakeSessionGeneration, item, videoId, isNewPlay)
            fakePlays[handle.id] = FakePlay(handle)
            if (isNewPlay) fakeExplicitlyMarkedWatched.remove("${item.id}|$videoId")
            return handle
        }

        override suspend fun recordPlaybackProgress(handle: PlaySessionHandle, positionMs: Long, durationMs: Long, isSeek: Boolean): LibraryWriteResult {
            val (play, refused) = liveFakePlay(handle)
            if (play == null) return refused!!
            if (play.closed) return LibraryWriteResult.PlaySessionClosed
            val item = handle.item
            if (typeConflict(item)) return LibraryWriteResult.NotSaved(TYPE_CONFLICT)
            val existing = fakeLibrary.value[item.id]
            val now = (existing?.mtimeEpochMs ?: BASE_EPOCH_MS) + 1_000L
            val result = LibraryProgressCalculator.applyProgress(
                prevState = existing?.state ?: LibraryItemState(), previousPlaybackPositionMs = play.lastPositionMs,
                positionMs = positionMs, durationMs = durationMs, videoId = play.videoId, nowEpochMs = now,
                orderedVideoIds = episodeWatchedOrder(metaById[item.id]?.videos.orEmpty()), isSeek = isSeek,
                isNewPlaySession = play.newPlayPending, playStartTimeWatchedMs = play.startTimeWatched(existing),
            )
            play.newPlayPending = false
            play.lastPositionMs = result.lastPlaybackPositionMs
            updateRow(item, result.state, now, tempOnProgress = true)
            return LibraryWriteResult.Saved
        }

        override suspend fun finishPlaybackSession(handle: PlaySessionHandle, positionMs: Long, durationMs: Long): LibraryWriteResult {
            val (play, refused) = liveFakePlay(handle)
            if (play == null) return refused!!
            if (play.closed) return LibraryWriteResult.Saved
            val item = handle.item
            if (typeConflict(item)) return LibraryWriteResult.NotSaved(TYPE_CONFLICT)
            val existing = fakeLibrary.value[item.id]
            val now = (existing?.mtimeEpochMs ?: BASE_EPOCH_MS) + 1_000L
            val clampedPos = positionMs.coerceAtLeast(0L)
            val trailingDeltaMs = play.lastPositionMs?.let { (clampedPos - it).coerceAtLeast(0L) } ?: 0L
            val ended = LibraryProgressCalculator.applyPlaybackEnded(
                prevState = existing?.state ?: LibraryItemState(videoId = play.videoId), positionMs = clampedPos,
                durationMs = durationMs, nowEpochMs = now, explicitlyMarkedWatchedInPlay = fakeExplicitlyMarkedWatched.remove("${item.id}|${play.videoId}"),
                videoId = play.videoId, additionalElapsedMs = trailingDeltaMs, orderedVideoIds = episodeWatchedOrder(metaById[item.id]?.videos.orEmpty()),
                isNewPlaySession = play.newPlayPending, playStartTimeWatchedMs = play.startTimeWatched(existing),
            )
            updateRow(item, ended, now, tempOnProgress = true)
            play.closed = true
            return LibraryWriteResult.Saved
        }

        override suspend fun markWatched(item: MetaPreview, watched: Boolean, videoId: String?): LibraryWriteResult {
            if (typeConflict(item)) return LibraryWriteResult.NotSaved(TYPE_CONFLICT)
            if (videoId != null && videoId != item.id) {
                return markEpisodeWatched(item, videoId, episodeWatchedOrder(metaById[item.id]?.videos.orEmpty()), watched)
            }
            val existing = fakeLibrary.value[item.id]
            val now = (existing?.mtimeEpochMs ?: BASE_EPOCH_MS) + 1_000L
            val targetVideoId = videoId ?: existing?.state?.videoId ?: item.id
            if (watched) fakeExplicitlyMarkedWatched.add("${item.id}|$targetVideoId") else fakeExplicitlyMarkedWatched.remove("${item.id}|$targetVideoId")
            val next = (existing?.state ?: LibraryItemState()).copy(
                timesWatched = if (watched) 1 else 0, flaggedWatched = if (watched) 1 else 0,
                timeOffsetMs = if (watched) 0L else existing?.state?.timeOffsetMs ?: 0L,
                watchedBitfield = if (!watched && videoId == null) null else existing?.state?.watchedBitfield,
                lastWatchedEpochMs = now, videoId = videoId ?: item.id,
            )
            updateRow(item, next, now, tempOnProgress = false)
            return LibraryWriteResult.Saved
        }

        override suspend fun markEpisodeWatched(item: MetaPreview, videoId: String, orderedVideoIds: List<String>, watched: Boolean): LibraryWriteResult {
            if (typeConflict(item)) return LibraryWriteResult.NotSaved(TYPE_CONFLICT)
            val existing = fakeLibrary.value[item.id]
            val now = (existing?.mtimeEpochMs ?: BASE_EPOCH_MS) + 1_000L
            val ids = orderedVideoIds.ifEmpty { episodeWatchedOrder(metaById[item.id]?.videos.orEmpty()).ifEmpty { listOf(videoId) } }
            updateRow(item, LibraryProgressCalculator.applyMarkEpisodeWatched(existing?.state ?: LibraryItemState(), videoId, ids, watched, now), now, tempOnProgress = false)
            return LibraryWriteResult.Saved
        }

        override suspend fun removeFromLibrary(type: String, itemId: String): LibraryWriteResult {
            if (typeConflict(MetaPreview(itemId, type, itemId))) return LibraryWriteResult.NotSaved(TYPE_CONFLICT)
            val current = fakeLibrary.value.toMutableMap()
            val existing = current[itemId] ?: return LibraryWriteResult.Saved
            current[itemId] = existing.copy(removed = true, temp = false, mtimeEpochMs = existing.mtimeEpochMs + 1_000L)
            fakeLibrary.value = current
            return LibraryWriteResult.Saved
        }
    }

    override val watchlist: WatchlistRepository = object : WatchlistRepository {
        override fun observeWatchlist(): Flow<List<WatchlistItem>> = fakeWatchlist
        override fun observeIsOnWatchlist(type: String, id: String): Flow<Boolean> =
            WatchlistKey.of(type, id).let { key -> fakeWatchlist.map { list -> list.any { it.key == key } } }
        override fun observePersonalLists(): Flow<List<PersonalList>> =
            combine(fakeAccountState, fakePersonalLists) { acc, lists -> if (acc.traktConnected) lists else emptyList() }
        override fun observeHomePersonalLists(): Flow<List<PersonalList>> =
            observePersonalLists().map { list -> list.filter { it.enabledOnHome } }
        override fun observePersonalListItems(listId: String): Flow<List<PersonalListItem>> =
            combine(fakeAccountState, fakePersonalListItems) { acc, map -> if (acc.traktConnected) map[listId].orEmpty() else emptyList() }

        override suspend fun toggleWatchlist(item: MetaPreview, add: Boolean, explicitIds: TraktMediaIds?): WatchlistToggleResult {
            if (typeConflict(item)) return WatchlistToggleResult.NotSaved(TYPE_CONFLICT)
            val key = WatchlistKey.of(item.type, item.id)
            val stored = fakeWatchlist.value.firstOrNull { it.key == key }
            val ids = (if (!add) stored?.ids?.takeIf { it.hasAnyTraktMappableId() } else null)
                ?: explicitIds?.takeIf { it.hasAnyTraktMappableId() }
                ?: TraktMediaIds.fromContentId(item.id)
            if (fakeAccountState.value.traktConnected && !ids.hasAnyTraktMappableId()) return WatchlistToggleResult.UnmappedForTrakt(item.id)
            val current = fakeWatchlist.value.toMutableList().apply { removeAll { it.key == key } }
            if (add) {
                val src = if (fakeAccountState.value.traktConnected) WatchlistSource.TRAKT else WatchlistSource.STREMIO_LIBRARY_FALLBACK
                current.add(0, WatchlistItem(key.contentId, key.type, item.name, poster = item.poster, ids = ids, listedAtEpochMs = BASE_EPOCH_MS, source = src))
            }
            fakeWatchlist.value = current
            return WatchlistToggleResult.Synced
        }

        override suspend fun setPersonalListEnabledOnHome(listId: String, enabled: Boolean) {
            fakePersonalLists.value = fakePersonalLists.value.map { if (it.id == listId) it.copy(enabledOnHome = enabled) else it }
        }

        override suspend fun syncWatchlistAndLists(forceRefresh: Boolean): WatchlistSyncOutcome =
            WatchlistSyncOutcome(fakeWatchlist.value.size, fakePersonalLists.value.size)
    }

    override val search: SearchRepository = object : SearchRepository {
        override suspend fun search(query: String, typeFilter: String?): AddonFanOutResult<MetaPreview> {
            val q = query.trim().lowercase().ifEmpty { return AddonFanOutResult(emptyList()) }
            return AddonFanOutResult(metaById.values.filter { (typeFilter == null || it.type == typeFilter) && it.name.lowercase().contains(q) }.map { it.toPreview() })
        }
    }

    override val subtitles: SubtitleRepository = object : SubtitleRepository {
        override suspend fun getSubtitles(type: String, id: String, extra: Map<String, String>): AddonFanOutResult<ExternalSubtitle> = AddonFanOutResult(
            listOf(
                ExternalSubtitle("sub_en_srt", "eng", "https://example.invalid/subs/$id/en.srt", "English (SRT)", "fake.subs.addon", SubtitleFormat.SRT),
                ExternalSubtitle("sub_pl_vtt", "pol", "https://example.invalid/subs/$id/pl.vtt", "Polish (WebVTT)", "fake.subs.addon", SubtitleFormat.WEBVTT),
            ),
        )

        override suspend fun loadExternalSubtitle(subtitle: ExternalSubtitle): SubtitleParseResult = SubtitleParser.parseExternal(
            if (subtitle.format == SubtitleFormat.WEBVTT) "WEBVTT\n\n00:00:01.000 --> 00:00:04.000\nSynthetic WebVTT line one."
            else "1\n00:00:01,000 --> 00:00:04,000\nSynthetic SRT line one.",
            subtitle.format,
        )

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

    override val scrobble: TraktScrobbleRepository = object : TraktScrobbleRepository {
        override suspend fun scrobble(request: TraktScrobbleRequest): ScrobbleExecutionResult =
            ScrobbleExecutionResult.Sent(TraktScrobbleResult(request.action.name.lowercase(), request.progressPercent, request.completesHistoryEntry))
    }

    override val account: AccountRepository = object : AccountRepository {
        override fun observeAccountState(): Flow<AccountState> = fakeAccountState
        override fun observeInstalledAddons(): Flow<List<AddonDescriptor>> = fakeAddons
        override suspend fun startStremioQrLogin(): StremioQrLinkCode = StremioQrLinkCode("DEMO-CODE", "https://link.stremio.com/DEMO-CODE", "https://example.invalid/qr/demo.png")
        override suspend fun pollStremioQrLogin(code: String): Boolean {
            fakeSessionGeneration++
            fakeAccountState.value = fakeAccountState.value.copy(stremioSignedIn = true, stremioUser = StremioUser(id = "user_demo", traktLinked = false))
            return true
        }
        override suspend fun signInStremioWithPassword(email: String, password: String): StremioUser =
            StremioUser(id = "user_demo", traktLinked = false).also {
                fakeSessionGeneration++
                fakeAccountState.value = fakeAccountState.value.copy(stremioSignedIn = true, stremioUser = it)
            }
        override suspend fun signOutStremio() {
            fakeSessionGeneration++
            fakeLibrary.value = emptyMap()
            fakeAccountState.value = fakeAccountState.value.copy(stremioSignedIn = false, stremioUser = null)
        }
        override suspend fun refreshAddons(): List<AddonDescriptor> = fakeAddons.value
        override suspend fun configureTraktCredentials(credentials: TraktClientCredentials) {
            fakeAccountState.value = fakeAccountState.value.copy(traktCredentialsConfigured = true)
        }
        override suspend fun setTmdbApiKey(key: String) {
            require(key.isNotBlank()) { "A blank TMDB key is not saved" }
            fakeAccountState.value = fakeAccountState.value.copy(tmdbKeyConfigured = true)
        }
        override suspend fun clearTmdbApiKey() {
            fakeAccountState.value = fakeAccountState.value.copy(tmdbKeyConfigured = false)
        }
        override suspend fun startTraktDeviceAuth(): TraktDeviceCode {
            devicePollAttempts["fake_device_code"] = 0
            return TraktDeviceCode("fake_device_code", "VELV-1234", "https://trakt.tv/activate", 600, 5)
        }
        override suspend fun pollTraktDeviceAuth(deviceCode: String): TraktDevicePollResult {
            val attempt = (devicePollAttempts[deviceCode] ?: 0) + 1
            devicePollAttempts[deviceCode] = attempt
            if (attempt == 1) return TraktDevicePollResult.Pending
            fakeAccountState.value = fakeAccountState.value.copy(traktConnected = true)
            return TraktDevicePollResult.Authorized(TraktToken("fake_access_token", "fake_refresh_token", 7_776_000L, 1_760_000_000L))
        }
        override suspend fun disconnectTrakt() {
            fakeWatchlist.value = emptyList()
            fakeAccountState.value = fakeAccountState.value.copy(traktConnected = false)
        }
        override suspend fun getRemoteServerConfig(): RemoteServerConfig? = fakeRemoteServerConfig
        override suspend fun setRemoteServerConfig(config: RemoteServerConfig) {
            fakeRemoteServerConfig = config
            fakeAccountState.value = fakeAccountState.value.copy(remoteServerConfigured = true)
        }
        override suspend fun probeRemoteServer(config: RemoteServerConfig): ServerHealth = ServerHealth(true, 200, 2L * 1024L * 1024L * 1024L)
        override suspend fun flushOfflineQueue(): OfflineQueueFlushResult = OfflineQueueFlushResult(0, 0, 0, 0)
    }

    private companion object {
        const val BASE_EPOCH_MS = 1_760_000_000_000L

        fun syntheticHash(seed: String): String =
            MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }.take(40)

        fun sampleAddons(): List<AddonDescriptor> = listOf(
            AddonDescriptor(
                transportUrl = "https://example.invalid/cinemeta/manifest.json",
                manifest = AddonManifest(
                    id = "fake.cinemeta", version = "1.0.0", name = "Synthetic Catalog", types = listOf("movie", "series"),
                    resources = listOf(ManifestResource("catalog"), ManifestResource("meta")),
                    catalogs = listOf(
                        ManifestCatalog("movie", "top", "Featured Films", listOf(ManifestCatalogExtra("search"), ManifestCatalogExtra("genre", options = listOf("Sci-Fi", "Drama")))),
                        ManifestCatalog("series", "top", "Featured Series", listOf(ManifestCatalogExtra("search"))),
                    ),
                ),
            ),
            AddonDescriptor(
                transportUrl = "https://example.invalid/streams/manifest.json",
                manifest = AddonManifest("fake.streams", "1.0.0", "Synthetic Streams", types = listOf("movie", "series"), resources = listOf(ManifestResource("stream"), ManifestResource("subtitles"))),
            ),
        )

        fun sampleCatalogRefs(): List<CatalogRef> = listOf(
            CatalogRef("fake.cinemeta", "Synthetic Catalog", "https://example.invalid/cinemeta/manifest.json", "movie", "top", "Featured Films", supportsSearch = true, genres = listOf("Sci-Fi", "Drama")),
            CatalogRef("fake.cinemeta", "Synthetic Catalog", "https://example.invalid/cinemeta/manifest.json", "series", "top", "Featured Series", supportsSearch = true),
        )

        fun sampleMetaItems(): List<MetaItem> = listOf(
            MetaItem(
                id = "tt9000001", type = "movie", name = "Orbital Horizon", releaseInfo = "2025", runtime = "128 min", imdbRating = "8.4",
                genres = listOf("Sci-Fi", "Drama"), description = "A synthetic 4K Dolby Vision sci-fi fixture for Direction B UI development.",
                cast = listOf("Alex Mercer", "Elena Rostova", "Marcus Vance"), directors = listOf("Claire Lindqvist"),
            ),
            MetaItem(
                id = "tt9000002", type = "movie", name = "Glass Meridian", releaseInfo = "2024", runtime = "114 min", imdbRating = "7.9",
                genres = listOf("Thriller"), description = "A synthetic noir thriller fixture for catalog and watchlist rows.", cast = listOf("Jonas Hale", "Mira Solis"),
            ),
            MetaItem(
                id = "tt9000101", type = "series", name = "Signal North", releaseInfo = "2024–", runtime = "52 min", imdbRating = "8.7",
                genres = listOf("Mystery", "Sci-Fi"), description = "A synthetic anthology series fixture with season and episode entries.",
                cast = listOf("Nadia Novak", "Tomasz Kowalski"),
                videos = listOf(VideoEpisode("tt9000101:1:1", "First Broadcast", 1, 1), VideoEpisode("tt9000101:1:2", "Cold Carrier", 1, 2)),
            ),
        )

        fun sampleLibraryItems(): List<StremioLibraryItem> = listOf(
            StremioLibraryItem(
                id = "tt9000001", name = "Orbital Horizon", type = "movie", removed = false, temp = false,
                ctimeEpochMs = 1_759_900_000_000L, mtimeEpochMs = BASE_EPOCH_MS,
                state = LibraryItemState(lastWatchedEpochMs = BASE_EPOCH_MS, timeOffsetMs = 2_700_000L, durationMs = 7_680_000L, videoId = "tt9000001"),
            ),
        )

        fun sampleWatchlistItems(): List<WatchlistItem> = listOf(
            WatchlistItem("tt9000002", "movie", "Glass Meridian", year = 2024, ids = TraktMediaIds(imdb = "tt9000002", trakt = 1002L), listedAtEpochMs = 1_759_950_000_000L, source = WatchlistSource.TRAKT),
        )

        fun samplePersonalLists(): List<PersonalList> = listOf(
            PersonalList("list_4k_ref", "4k-reference-cinema", "4K Reference Cinema", "Synthetic personal list fixture", 2, BASE_EPOCH_MS, enabledOnHome = true),
        )

        fun samplePersonalListItems(): Map<String, List<PersonalListItem>> = mapOf(
            "list_4k_ref" to listOf(
                PersonalListItem("list_4k_ref", 1, "tt9000001", "movie", "Orbital Horizon", 2025, ids = TraktMediaIds(imdb = "tt9000001", trakt = 1001L)),
                PersonalListItem("list_4k_ref", 2, "tt9000101", "series", "Signal North", 2024, ids = TraktMediaIds(imdb = "tt9000101", trakt = 1101L)),
            ),
        )
    }
}

private const val TYPE_CONFLICT = "type_conflict"
