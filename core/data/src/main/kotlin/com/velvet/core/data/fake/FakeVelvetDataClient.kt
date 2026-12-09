package com.velvet.core.data.fake

import com.velvet.core.data.AccountRepository
import com.velvet.core.data.CatalogRepository
import com.velvet.core.data.LibraryRepository
import com.velvet.core.data.LibrarySyncOutcome
import com.velvet.core.data.LibraryWriteResult
import com.velvet.core.data.MetaRepository
import com.velvet.core.data.OfflineQueueFlushResult
import com.velvet.core.data.PlaySessionHandle
import com.velvet.core.data.ScrobbleExecutionResult
import com.velvet.core.data.SearchRepository
import com.velvet.core.data.StreamRepository
import com.velvet.core.data.SubtitleRepository
import com.velvet.core.data.TraktScrobbleRepository
import com.velvet.core.data.VelvetDataClient
import com.velvet.core.data.WatchlistRepository
import com.velvet.core.data.WatchlistSyncOutcome
import com.velvet.core.data.WatchlistToggleResult
import com.velvet.core.data.episodeWatchedOrder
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
import com.velvet.core.model.ManifestCatalog
import com.velvet.core.model.ManifestCatalogExtra
import com.velvet.core.model.ManifestResource
import com.velvet.core.model.MetaItem
import com.velvet.core.model.MetaPreview
import com.velvet.core.model.PersonalList
import com.velvet.core.model.PersonalListItem
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.SeriesInfo
import com.velvet.core.model.StreamBehaviorHints
import com.velvet.core.model.StreamSource
import com.velvet.core.model.StremioLibraryItem
import com.velvet.core.model.StremioQrLinkCode
import com.velvet.core.model.StremioUser
import com.velvet.core.model.SubtitleFormat
import com.velvet.core.model.SubtitleParseResult
import com.velvet.core.model.SubtitleParser
import com.velvet.core.model.SubtitleSelectionResult
import com.velvet.core.model.SubtitleTrackDescriptor
import com.velvet.core.model.SubtitleTrackPolicy
import com.velvet.core.model.TraktClientCredentials
import com.velvet.core.model.TraktDeviceCode
import com.velvet.core.model.TraktMediaIds
import com.velvet.core.model.TraktScrobbleRequest
import com.velvet.core.model.TraktScrobbleResult
import com.velvet.core.model.TraktToken
import com.velvet.core.model.VideoEpisode
import com.velvet.core.model.WatchlistItem
import com.velvet.core.model.WatchlistKey
import com.velvet.core.model.WatchlistSource
import com.velvet.core.stremio.AddonFanOutResult
import com.velvet.core.stremio.ServerHealth
import com.velvet.core.stremio.TraktDevicePollResult
import java.security.MessageDigest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map

/**
 * Deterministic in-memory [VelvetDataClient] populated with synthetic public-safe fixtures
 * for parallel Milestone 3 Compose TV UI development, previews, and UI tests.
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
    /** Mirrors the real client's account-session generation: sign-in or sign-out kills open handles. */
    private var fakeSessionGeneration: Long = 0L

    /** D-3, exactly as the real client: a same-id library row of another type is another title. */
    private fun typeConflict(item: MetaPreview): Boolean {
        val existing = fakeLibrary.value[item.id] ?: return false
        return WatchlistKey.normalizeType(existing.type) != WatchlistKey.normalizeType(item.type)
    }
    private val devicePollAttempts = mutableMapOf<String, Int>()

    private val fakeAccountState = MutableStateFlow(
        AccountState(
            stremioSignedIn = initialStremioSignedIn,
            stremioUser = if (initialStremioSignedIn) {
                StremioUser(id = "user_demo", traktLinked = false)
            } else {
                null
            },
            installedAddonsCount = 2,
            traktConnected = initialTraktConnected,
            traktCredentialsConfigured = initialTraktConnected,
            stremioTraktLinked = false,
            remoteServerConfigured = false,
            pendingOfflineMutationsCount = 0,
            lastSyncEpochMs = 1_760_000_000_000L,
        ),
    )

    private val metaById: Map<String, MetaItem> = sampleMetaItems().associateBy { it.id }

    override val catalogs: CatalogRepository = object : CatalogRepository {
        override fun observeHomeCatalogs(): Flow<List<CatalogRef>> = fakeCatalogRefs

        override suspend fun loadCatalogPage(
            ref: CatalogRef,
            extra: Map<String, String>,
            forceRefresh: Boolean,
        ): CatalogPage {
            val items = metaById.values
                .filter { it.type == ref.type }
                .map { it.toPreview() }
            return CatalogPage(
                ref = ref,
                items = items,
                hasMore = false,
                fromCache = !forceRefresh,
                fetchedAtEpochMs = 1_760_000_000_000L,
            )
        }
    }

    override val meta: MetaRepository = object : MetaRepository {
        override suspend fun getMeta(type: String, id: String, forceRefresh: Boolean): MetaItem? =
            metaById[id]
    }

    override val streams: StreamRepository = object : StreamRepository {
        override suspend fun getStreams(type: String, id: String): AddonFanOutResult<AddonStream> {
            val generatedHash = syntheticHash("velvet-synthetic-stream:$type:$id")
            val syntheticStreams = listOf(
                AddonStream(
                    addonId = "fake.http.addon",
                    addonName = "Synthetic Direct",
                    name = "4K DV • Atmos (E-AC-3 JOC)",
                    description = "Synthetic 4K Dolby Vision Direct HTTP fixture",
                    source = StreamSource.DirectHttp(
                        url = "https://example.invalid/streams/$id/main.mp4",
                        requestHeaders = mapOf("User-Agent" to "VelvetFake/1.0"),
                        notWebReady = false,
                        bingeGroup = "velvet-fake-4k-dv",
                    ),
                    behaviorHints = StreamBehaviorHints(
                        notWebReady = false,
                        bingeGroup = "velvet-fake-4k-dv",
                        proxyHeadersRequest = mapOf("User-Agent" to "VelvetFake/1.0"),
                    ),
                ),
                AddonStream(
                    addonId = "fake.remote.addon",
                    addonName = "Synthetic Remote",
                    name = "4K HDR10 • Remote Server",
                    description = "Synthetic RemoteTorrent fixture",
                    source = StreamSource.RemoteTorrent(
                        infoHash = generatedHash,
                        fileIdx = 0,
                        seriesInfo = if (type == "series") SeriesInfo(season = 1, episode = 1) else null,
                        bingeGroup = "velvet-fake-remote-hdr",
                    ),
                    behaviorHints = StreamBehaviorHints(
                        bingeGroup = "velvet-fake-remote-hdr",
                    ),
                ),
            )
            return AddonFanOutResult(items = syntheticStreams)
        }

        override suspend fun resolveStreamUrl(
            source: StreamSource,
            serverConfig: RemoteServerConfig?,
        ): String = when (source) {
            is StreamSource.DirectHttp -> source.url
            is StreamSource.RemoteTorrent -> {
                val base = (serverConfig ?: fakeRemoteServerConfig)?.baseUrl ?: "https://example.invalid/remote"
                "$base/${source.infoHash}/${source.fileIdx ?: 0}"
            }
        }
    }

    override val library: LibraryRepository = object : LibraryRepository {
        override fun observeLibrary(): Flow<List<StremioLibraryItem>> =
            fakeLibrary.map { LibrarySyncMerger.activeLibrary(it.values) }

        override fun observeContinueWatching(): Flow<List<StremioLibraryItem>> =
            fakeLibrary.map { LibrarySyncMerger.continueWatching(it.values) }

        override fun observeItem(id: String): Flow<StremioLibraryItem?> =
            fakeLibrary.map { it[id] }

        override suspend fun syncWithRemote(): LibrarySyncOutcome =
            LibrarySyncOutcome(syncedRemoteCount = 0)

        private inner class FakePlay(
            val handle: PlaySessionHandle,
            val videoId: String = handle.videoId,
            var lastPositionMs: Long? = null,
            var newPlayPending: Boolean = handle.isNewPlay,
            var closed: Boolean = false,
            /** Watch time when this play started; completion needs this play to cross 70 %. */
            var startTimeWatchedMs: Long? = null,
        )

        private fun FakePlay.startTimeWatched(existing: StremioLibraryItem?): Long =
            startTimeWatchedMs ?: (
                if (newPlayPending || existing?.state?.videoId != videoId) 0L else existing.state.timeWatchedMs
                ).also { startTimeWatchedMs = it }

        private val fakePlays = mutableMapOf<Long, FakePlay>()
        private var nextFakePlayId = 0L
        private val fakeExplicitlyMarkedWatched = mutableSetOf<String>()

        private fun liveFakePlay(handle: PlaySessionHandle): Pair<FakePlay?, LibraryWriteResult?> {
            if (handle.accountSessionGeneration != fakeSessionGeneration) return null to LibraryWriteResult.SessionChanged
            val play = fakePlays[handle.id] ?: return null to LibraryWriteResult.PlaySessionClosed
            return play to null
        }

        override suspend fun openPlaySession(
            item: MetaPreview,
            videoId: String,
            isNewPlay: Boolean,
        ): PlaySessionHandle {
            // D-4, exactly as the real client.
            require(videoId.isNotBlank()) { "videoId is required" }
            when (WatchlistKey.normalizeType(item.type)) {
                "series" -> require(videoId != item.id) { "a series play must name the episode" }
                "movie" -> require(videoId == item.id) { "a movie play's videoId is the movie id" }
            }
            val resolvedVideoId = videoId
            fakePlays.entries.removeAll { it.value.handle.item.id == item.id }
            val handle = PlaySessionHandle(
                id = ++nextFakePlayId,
                accountSessionGeneration = fakeSessionGeneration,
                item = item,
                videoId = resolvedVideoId,
                isNewPlay = isNewPlay,
            )
            fakePlays[handle.id] = FakePlay(handle)
            if (isNewPlay) fakeExplicitlyMarkedWatched.remove("${item.id}|$resolvedVideoId")
            return handle
        }

        override suspend fun recordPlaybackProgress(
            handle: PlaySessionHandle,
            positionMs: Long,
            durationMs: Long,
            isSeek: Boolean,
        ): LibraryWriteResult {
            val (play, refused) = liveFakePlay(handle)
            if (play == null) return refused!!
            if (play.closed) return LibraryWriteResult.PlaySessionClosed
            val item = handle.item
            if (typeConflict(item)) return LibraryWriteResult.NotSaved(TYPE_CONFLICT)
            val current = fakeLibrary.value.toMutableMap()
            val existing = current[item.id]
            val now = (existing?.mtimeEpochMs ?: 1_760_000_000_000L) + 1000L
            val orderedIds = episodeWatchedOrder(metaById[item.id]?.videos.orEmpty())
            val playStart = play.startTimeWatched(existing)
            val result = LibraryProgressCalculator.applyProgress(
                prevState = existing?.state ?: LibraryItemState(),
                previousPlaybackPositionMs = play.lastPositionMs,
                positionMs = positionMs,
                durationMs = durationMs,
                videoId = play.videoId,
                nowEpochMs = now,
                orderedVideoIds = orderedIds,
                isSeek = isSeek,
                isNewPlaySession = play.newPlayPending,
                playStartTimeWatchedMs = playStart,
            )
            play.newPlayPending = false
            play.lastPositionMs = result.lastPlaybackPositionMs
            current[item.id] = (existing ?: StremioLibraryItem(
                id = item.id,
                name = item.name,
                type = item.type,
                poster = item.poster,
                removed = true,
                temp = true,
                ctimeEpochMs = now,
                mtimeEpochMs = now,
            )).let { row ->
                // As the real client and Stremio: playing a non-library title with a resume point
                // makes it a temp row, so it shows in Continue Watching.
                row.copy(
                    mtimeEpochMs = now,
                    temp = row.temp || (row.removed && result.state.timeOffsetMs > 0L),
                    state = result.state,
                )
            }
            fakeLibrary.value = current
            return LibraryWriteResult.Saved
        }

        override suspend fun finishPlaybackSession(
            handle: PlaySessionHandle,
            positionMs: Long,
            durationMs: Long,
        ): LibraryWriteResult {
            val (play, refused) = liveFakePlay(handle)
            if (play == null) return refused!!
            if (play.closed) return LibraryWriteResult.Saved
            val item = handle.item
            if (typeConflict(item)) return LibraryWriteResult.NotSaved(TYPE_CONFLICT)
            val current = fakeLibrary.value.toMutableMap()
            val existing = current[item.id]
            val now = (existing?.mtimeEpochMs ?: 1_760_000_000_000L) + 1000L
            val videoId = play.videoId
            val posKey = "${item.id}|$videoId"
            val explicitMark = fakeExplicitlyMarkedWatched.remove(posKey)
            val clampedPos = positionMs.coerceAtLeast(0L)
            val trailingDeltaMs = play.lastPositionMs?.let { (clampedPos - it).coerceAtLeast(0L) } ?: 0L
            val orderedIds = episodeWatchedOrder(metaById[item.id]?.videos.orEmpty())
            val ended = LibraryProgressCalculator.applyPlaybackEnded(
                prevState = existing?.state ?: LibraryItemState(videoId = videoId),
                positionMs = clampedPos,
                durationMs = durationMs,
                nowEpochMs = now,
                explicitlyMarkedWatchedInPlay = explicitMark,
                videoId = videoId,
                additionalElapsedMs = trailingDeltaMs,
                orderedVideoIds = orderedIds,
                isNewPlaySession = play.newPlayPending,
                playStartTimeWatchedMs = play.startTimeWatched(existing),
            )
            current[item.id] = (existing ?: StremioLibraryItem(
                id = item.id,
                name = item.name,
                type = item.type,
                poster = item.poster,
                removed = true,
                temp = true,
                ctimeEpochMs = now,
                mtimeEpochMs = now,
            )).let { row ->
                row.copy(
                    mtimeEpochMs = now,
                    temp = row.temp || (row.removed && ended.timeOffsetMs > 0L),
                    state = ended,
                )
            }
            fakeLibrary.value = current
            play.closed = true
            return LibraryWriteResult.Saved
        }

        override suspend fun markWatched(item: MetaPreview, watched: Boolean, videoId: String?): LibraryWriteResult {
            if (typeConflict(item)) return LibraryWriteResult.NotSaved(TYPE_CONFLICT)
            if (videoId != null && videoId != item.id) {
                return markEpisodeWatched(
                    item = item,
                    videoId = videoId,
                    orderedVideoIds = episodeWatchedOrder(metaById[item.id]?.videos.orEmpty()),
                    watched = watched,
                )
            }
            val current = fakeLibrary.value.toMutableMap()
            val existing = current[item.id]
            val now = (existing?.mtimeEpochMs ?: 1_760_000_000_000L) + 1000L
            val targetVideoId = videoId ?: existing?.state?.videoId ?: item.id
            if (watched) fakeExplicitlyMarkedWatched.add("${item.id}|$targetVideoId") else fakeExplicitlyMarkedWatched.remove("${item.id}|$targetVideoId")
            current[item.id] = (existing ?: StremioLibraryItem(
                id = item.id,
                name = item.name,
                type = item.type,
                poster = item.poster,
                removed = true,
                temp = true,
                ctimeEpochMs = now,
                mtimeEpochMs = now,
            )).copy(
                mtimeEpochMs = now,
                state = (existing?.state ?: LibraryItemState()).copy(
                    timesWatched = if (watched) 1 else 0,
                    flaggedWatched = if (watched) 1 else 0,
                    timeOffsetMs = if (watched) 0L else existing?.state?.timeOffsetMs ?: 0L,
                    watchedBitfield = if (!watched && videoId == null) null else existing?.state?.watchedBitfield,
                    lastWatchedEpochMs = now,
                    videoId = videoId ?: item.id,
                ),
            )
            fakeLibrary.value = current
            return LibraryWriteResult.Saved
        }

        override suspend fun markEpisodeWatched(
            item: MetaPreview,
            videoId: String,
            orderedVideoIds: List<String>,
            watched: Boolean,
        ): LibraryWriteResult {
            if (typeConflict(item)) return LibraryWriteResult.NotSaved(TYPE_CONFLICT)
            val current = fakeLibrary.value.toMutableMap()
            val existing = current[item.id]
            val now = (existing?.mtimeEpochMs ?: 1_760_000_000_000L) + 1000L
            val ids = orderedVideoIds.ifEmpty { episodeWatchedOrder(metaById[item.id]?.videos.orEmpty()).ifEmpty { listOf(videoId) } }
            val nextState = LibraryProgressCalculator.applyMarkEpisodeWatched(
                prevState = existing?.state ?: LibraryItemState(),
                videoId = videoId,
                orderedVideoIds = ids,
                watched = watched,
                nowEpochMs = now,
            )
            current[item.id] = (existing ?: StremioLibraryItem(
                id = item.id,
                name = item.name,
                type = item.type,
                poster = item.poster,
                removed = true,
                temp = true,
                ctimeEpochMs = now,
                mtimeEpochMs = now,
            )).copy(
                mtimeEpochMs = now,
                state = nextState,
            )
            fakeLibrary.value = current
            return LibraryWriteResult.Saved
        }

        override suspend fun removeFromLibrary(type: String, itemId: String): LibraryWriteResult {
            if (typeConflict(MetaPreview(itemId, type, itemId))) return LibraryWriteResult.NotSaved(TYPE_CONFLICT)
            val current = fakeLibrary.value.toMutableMap()
            val existing = current[itemId] ?: return LibraryWriteResult.Saved
            current[itemId] = existing.copy(removed = true, temp = false, mtimeEpochMs = existing.mtimeEpochMs + 1000L)
            fakeLibrary.value = current
            return LibraryWriteResult.Saved
        }
    }

    override val watchlist: WatchlistRepository = object : WatchlistRepository {
        override fun observeWatchlist(): Flow<List<WatchlistItem>> = fakeWatchlist

        override fun observeIsOnWatchlist(type: String, id: String): Flow<Boolean> {
            val key = WatchlistKey.of(type, id)
            return fakeWatchlist.map { list -> list.any { it.key == key } }
        }

        // Personal lists come from Trakt: nothing is shown while Trakt is disconnected.
        override fun observePersonalLists(): Flow<List<PersonalList>> =
            combine(fakeAccountState, fakePersonalLists) { account, lists ->
                if (account.traktConnected) lists else emptyList()
            }

        override fun observeHomePersonalLists(): Flow<List<PersonalList>> =
            observePersonalLists().map { list -> list.filter { it.enabledOnHome } }

        override fun observePersonalListItems(listId: String): Flow<List<PersonalListItem>> =
            combine(fakeAccountState, fakePersonalListItems) { account, map ->
                if (account.traktConnected) map[listId].orEmpty() else emptyList()
            }

        override suspend fun toggleWatchlist(
            item: MetaPreview,
            add: Boolean,
            explicitIds: TraktMediaIds?,
        ): WatchlistToggleResult {
            if (typeConflict(item)) return WatchlistToggleResult.NotSaved(TYPE_CONFLICT)
            val key = WatchlistKey.of(item.type, item.id)
            val stored = fakeWatchlist.value.firstOrNull { it.key == key }
            val ids = (if (!add) stored?.ids?.takeIf { it.hasAnyTraktMappableId() } else null)
                ?: explicitIds?.takeIf { it.hasAnyTraktMappableId() }
                ?: TraktMediaIds.fromContentId(item.id)
            if (fakeAccountState.value.traktConnected && !ids.hasAnyTraktMappableId()) {
                return WatchlistToggleResult.UnmappedForTrakt(item.id)
            }
            val current = fakeWatchlist.value.toMutableList()
            current.removeAll { it.key == key }
            if (add) {
                current.add(
                    0,
                    WatchlistItem(
                        id = key.contentId,
                        type = key.type,
                        title = item.name,
                        poster = item.poster,
                        ids = ids,
                        listedAtEpochMs = 1_760_000_000_000L,
                        source = if (fakeAccountState.value.traktConnected) {
                            WatchlistSource.TRAKT
                        } else {
                            WatchlistSource.STREMIO_LIBRARY_FALLBACK
                        },
                    ),
                )
            }
            fakeWatchlist.value = current
            return WatchlistToggleResult.Synced
        }

        override suspend fun setPersonalListEnabledOnHome(listId: String, enabled: Boolean) {
            fakePersonalLists.value = fakePersonalLists.value.map { list ->
                if (list.id == listId) list.copy(enabledOnHome = enabled) else list
            }
        }

        override suspend fun syncWatchlistAndLists(forceRefresh: Boolean): WatchlistSyncOutcome =
            WatchlistSyncOutcome(
                itemCount = fakeWatchlist.value.size,
                personalListsCount = fakePersonalLists.value.size,
            )
    }

    override val search: SearchRepository = object : SearchRepository {
        override suspend fun search(query: String, typeFilter: String?): AddonFanOutResult<MetaPreview> {
            val q = query.trim().lowercase()
            if (q.isEmpty()) return AddonFanOutResult(emptyList())
            val matches = metaById.values
                .filter { (typeFilter == null || it.type == typeFilter) && it.name.lowercase().contains(q) }
                .map { it.toPreview() }
            return AddonFanOutResult(items = matches)
        }
    }

    override val subtitles: SubtitleRepository = object : SubtitleRepository {
        override suspend fun getSubtitles(
            type: String,
            id: String,
            extra: Map<String, String>,
        ): AddonFanOutResult<ExternalSubtitle> = AddonFanOutResult(
            items = listOf(
                ExternalSubtitle(
                    id = "sub_en_srt",
                    lang = "eng",
                    url = "https://example.invalid/subs/$id/en.srt",
                    label = "English (SRT)",
                    addonId = "fake.subs.addon",
                    format = SubtitleFormat.SRT,
                ),
                ExternalSubtitle(
                    id = "sub_pl_vtt",
                    lang = "pol",
                    url = "https://example.invalid/subs/$id/pl.vtt",
                    label = "Polish (WebVTT)",
                    addonId = "fake.subs.addon",
                    format = SubtitleFormat.WEBVTT,
                ),
            ),
        )

        override suspend fun loadExternalSubtitle(subtitle: ExternalSubtitle): SubtitleParseResult {
            val sample = if (subtitle.format == SubtitleFormat.WEBVTT) {
                """
                WEBVTT

                00:00:01.000 --> 00:00:04.000
                Synthetic WebVTT line one.
                """.trimIndent()
            } else {
                """
                1
                00:00:01,000 --> 00:00:04,000
                Synthetic SRT line one.
                """.trimIndent()
            }
            return SubtitleParser.parseExternal(sample, subtitle.format)
        }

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

    override val scrobble: TraktScrobbleRepository = object : TraktScrobbleRepository {
        override suspend fun scrobble(request: TraktScrobbleRequest): ScrobbleExecutionResult =
            ScrobbleExecutionResult.Sent(
                TraktScrobbleResult(
                    action = request.action.name.lowercase(),
                    progressPercent = request.progressPercent,
                    historyEntryRecorded = request.completesHistoryEntry,
                ),
            )
    }

    override val account: AccountRepository = object : AccountRepository {
        override fun observeAccountState(): Flow<AccountState> = fakeAccountState
        override fun observeInstalledAddons(): Flow<List<AddonDescriptor>> = fakeAddons

        override suspend fun startStremioQrLogin(): StremioQrLinkCode = StremioQrLinkCode(
            code = "DEMO-CODE",
            link = "https://link.stremio.com/DEMO-CODE",
            qrCodeUrl = "https://example.invalid/qr/demo.png",
        )

        override suspend fun pollStremioQrLogin(code: String): Boolean {
            fakeSessionGeneration++
            fakeAccountState.value = fakeAccountState.value.copy(
                stremioSignedIn = true,
                stremioUser = StremioUser(id = "user_demo", traktLinked = false),
            )
            return true
        }

        override suspend fun signInStremioWithPassword(email: String, password: String): StremioUser {
            val user = StremioUser(id = "user_demo", traktLinked = false)
            fakeSessionGeneration++
            fakeAccountState.value = fakeAccountState.value.copy(stremioSignedIn = true, stremioUser = user)
            return user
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

        override suspend fun startTraktDeviceAuth(): TraktDeviceCode {
            devicePollAttempts["fake_device_code"] = 0
            return TraktDeviceCode(
                deviceCode = "fake_device_code",
                userCode = "VELV-1234",
                verificationUrl = "https://trakt.tv/activate",
                expiresInSec = 600,
                intervalSec = 5,
            )
        }

        /**
         * Models real Trakt device-code transitions: first poll returns [TraktDevicePollResult.Pending]
         * while leaving `traktConnected = false`; subsequent poll returns [TraktDevicePollResult.Authorized]
         * and flips `traktConnected = true`.
         */
        override suspend fun pollTraktDeviceAuth(deviceCode: String): TraktDevicePollResult {
            val attempt = (devicePollAttempts[deviceCode] ?: 0) + 1
            devicePollAttempts[deviceCode] = attempt
            if (attempt == 1) {
                return TraktDevicePollResult.Pending
            }
            val token = TraktToken(
                accessToken = "fake_access_token",
                refreshToken = "fake_refresh_token",
                expiresInSec = 7_776_000L,
                createdAtEpochSec = 1_760_000_000L,
            )
            fakeAccountState.value = fakeAccountState.value.copy(traktConnected = true)
            return TraktDevicePollResult.Authorized(token)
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

        override suspend fun probeRemoteServer(config: RemoteServerConfig): ServerHealth =
            ServerHealth(reachable = true, httpStatus = 200, cacheSizeBytes = 2L * 1024L * 1024L * 1024L)

        override suspend fun flushOfflineQueue(): OfflineQueueFlushResult =
            OfflineQueueFlushResult(succeeded = 0, failed = 0, droppedAsStale = 0, skippedByGuard = 0)
    }

    private companion object {
        fun syntheticHash(seed: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(seed.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
                .take(40)

        fun sampleAddons(): List<AddonDescriptor> = listOf(
            AddonDescriptor(
                transportUrl = "https://example.invalid/cinemeta/manifest.json",
                manifest = AddonManifest(
                    id = "fake.cinemeta",
                    version = "1.0.0",
                    name = "Synthetic Catalog",
                    types = listOf("movie", "series"),
                    resources = listOf(ManifestResource("catalog"), ManifestResource("meta")),
                    catalogs = listOf(
                        ManifestCatalog(
                            type = "movie",
                            id = "top",
                            name = "Featured Films",
                            extra = listOf(ManifestCatalogExtra("search"), ManifestCatalogExtra("genre", options = listOf("Sci-Fi", "Drama"))),
                        ),
                        ManifestCatalog(
                            type = "series",
                            id = "top",
                            name = "Featured Series",
                            extra = listOf(ManifestCatalogExtra("search")),
                        ),
                    ),
                ),
            ),
            AddonDescriptor(
                transportUrl = "https://example.invalid/streams/manifest.json",
                manifest = AddonManifest(
                    id = "fake.streams",
                    version = "1.0.0",
                    name = "Synthetic Streams",
                    types = listOf("movie", "series"),
                    resources = listOf(ManifestResource("stream"), ManifestResource("subtitles")),
                ),
            ),
        )

        fun sampleCatalogRefs(): List<CatalogRef> = listOf(
            CatalogRef(
                addonId = "fake.cinemeta",
                addonName = "Synthetic Catalog",
                transportUrl = "https://example.invalid/cinemeta/manifest.json",
                type = "movie",
                catalogId = "top",
                name = "Featured Films",
                supportsSearch = true,
                genres = listOf("Sci-Fi", "Drama"),
            ),
            CatalogRef(
                addonId = "fake.cinemeta",
                addonName = "Synthetic Catalog",
                transportUrl = "https://example.invalid/cinemeta/manifest.json",
                type = "series",
                catalogId = "top",
                name = "Featured Series",
                supportsSearch = true,
            ),
        )

        fun sampleMetaItems(): List<MetaItem> = listOf(
            MetaItem(
                id = "tt9000001",
                type = "movie",
                name = "Orbital Horizon",
                releaseInfo = "2025",
                runtime = "128 min",
                imdbRating = "8.4",
                genres = listOf("Sci-Fi", "Drama"),
                description = "A synthetic 4K Dolby Vision sci-fi fixture for Direction B UI development.",
                cast = listOf("Alex Mercer", "Elena Rostova", "Marcus Vance"),
                directors = listOf("Claire Lindqvist"),
            ),
            MetaItem(
                id = "tt9000002",
                type = "movie",
                name = "Glass Meridian",
                releaseInfo = "2024",
                runtime = "114 min",
                imdbRating = "7.9",
                genres = listOf("Thriller"),
                description = "A synthetic noir thriller fixture for catalog and watchlist rows.",
                cast = listOf("Jonas Hale", "Mira Solis"),
            ),
            MetaItem(
                id = "tt9000101",
                type = "series",
                name = "Signal North",
                releaseInfo = "2024–",
                runtime = "52 min",
                imdbRating = "8.7",
                genres = listOf("Mystery", "Sci-Fi"),
                description = "A synthetic anthology series fixture with season and episode entries.",
                cast = listOf("Nadia Novak", "Tomasz Kowalski"),
                videos = listOf(
                    VideoEpisode(id = "tt9000101:1:1", title = "First Broadcast", season = 1, episode = 1),
                    VideoEpisode(id = "tt9000101:1:2", title = "Cold Carrier", season = 1, episode = 2),
                ),
            ),
        )

        fun sampleLibraryItems(): List<StremioLibraryItem> = listOf(
            StremioLibraryItem(
                id = "tt9000001",
                name = "Orbital Horizon",
                type = "movie",
                removed = false,
                temp = false,
                ctimeEpochMs = 1_759_900_000_000L,
                mtimeEpochMs = 1_760_000_000_000L,
                state = LibraryItemState(
                    lastWatchedEpochMs = 1_760_000_000_000L,
                    timeOffsetMs = 2_700_000L,
                    durationMs = 7_680_000L,
                    videoId = "tt9000001",
                ),
            ),
        )

        fun sampleWatchlistItems(): List<WatchlistItem> = listOf(
            WatchlistItem(
                id = "tt9000002",
                type = "movie",
                title = "Glass Meridian",
                year = 2024,
                ids = TraktMediaIds(imdb = "tt9000002", trakt = 1002L),
                listedAtEpochMs = 1_759_950_000_000L,
                source = WatchlistSource.TRAKT,
            ),
        )

        fun samplePersonalLists(): List<PersonalList> = listOf(
            PersonalList(
                id = "list_4k_ref",
                slug = "4k-reference-cinema",
                name = "4K Reference Cinema",
                description = "Synthetic personal list fixture",
                itemCount = 2,
                updatedAtEpochMs = 1_760_000_000_000L,
                enabledOnHome = true,
            ),
        )

        fun samplePersonalListItems(): Map<String, List<PersonalListItem>> = mapOf(
            "list_4k_ref" to listOf(
                PersonalListItem(
                    listId = "list_4k_ref",
                    rank = 1,
                    id = "tt9000001",
                    type = "movie",
                    title = "Orbital Horizon",
                    year = 2025,
                    ids = TraktMediaIds(imdb = "tt9000001", trakt = 1001L),
                ),
                PersonalListItem(
                    listId = "list_4k_ref",
                    rank = 2,
                    id = "tt9000101",
                    type = "series",
                    title = "Signal North",
                    year = 2024,
                    ids = TraktMediaIds(imdb = "tt9000101", trakt = 1101L),
                ),
            ),
        )
    }
}

private const val TYPE_CONFLICT = "type_conflict"
