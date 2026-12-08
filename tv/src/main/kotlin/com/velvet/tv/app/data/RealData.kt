package com.velvet.tv.app.data

import com.velvet.core.data.VelvetDataClient
import com.velvet.core.model.CatalogRef
import com.velvet.core.model.MetaItem
import com.velvet.core.model.MetaPreview
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.StremioLibraryItem
import com.velvet.core.model.TraktMediaIds
import com.velvet.core.model.TraktMediaType
import com.velvet.core.model.TraktScrobbleAction
import com.velvet.core.model.TraktScrobbleRequest
import com.velvet.feature.api.ContinueItem
import com.velvet.feature.api.Episode
import com.velvet.feature.api.HomeRepository
import com.velvet.feature.api.HomeRow
import com.velvet.feature.api.InMemorySourcePicks
import com.velvet.feature.api.SourcePicks
import com.velvet.feature.api.PlaybackItem
import com.velvet.feature.api.PlaybackMoment
import com.velvet.feature.api.PlaybackReport
import com.velvet.feature.api.PlaybackReporter
import com.velvet.feature.api.SearchRepository
import com.velvet.feature.api.SearchResults
import com.velvet.feature.api.Section
import com.velvet.feature.api.SourceOption
import com.velvet.feature.api.Title
import com.velvet.feature.api.TitleDetails
import com.velvet.feature.api.TitleRepository
import com.velvet.feature.api.TrackOption
import com.velvet.feature.api.VelvetData
import com.velvet.feature.api.WatchStateRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The account's real data behind the screen interfaces: Stremio addons and
 * library, the Trakt watchlist, streams, and playback reporting, all through
 * `:core:data`'s [VelvetDataClient]. Screens never see that client's models.
 *
 * Everything that may touch the network, the database or the key store runs
 * on the IO dispatcher, so no screen call blocks a frame.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RealData(
    private val client: VelvetDataClient,
    private val scope: CoroutineScope,
    private val sourcePicks: SourcePicks = InMemorySourcePicks(),
) {
    // What screens have been shown, kept so a later toggle or progress report
    // can hand the data layer the full item it asks for.
    private val previews = ConcurrentHashMap<String, MetaPreview>()
    private val metas = ConcurrentHashMap<String, MetaItem>()
    private val sourceCache = ConcurrentHashMap<String, List<SourceOption>>()

    @Volatile
    var serverConfig: RemoteServerConfig? = null
        private set

    private fun seen(preview: MetaPreview): Title {
        val title = preview.toTitle()
        previews.putIfAbsent(title.id, preview)
        return title
    }

    private fun previewFor(titleId: String): MetaPreview? =
        previews[titleId] ?: ContentKey.parse(titleId)?.let { MetaPreview(id = it.id, type = it.type, name = "") }

    /** Pulls the account's addons, library and watchlist. Safe to call on every start and after sign-in. */
    fun sync() {
        scope.launch(Dispatchers.IO) {
            serverConfig = runCatching { client.account.getRemoteServerConfig() }.getOrNull()
            if (!client.account.observeAccountState().first().stremioSignedIn) return@launch
            runCatching { client.account.refreshAddons() }
            runCatching { client.library.syncWithRemote() }
            runCatching { client.watchlist.syncWatchlistAndLists() }
            runCatching { client.account.flushOfflineQueue() }
        }
    }

    suspend fun refreshServerConfig() {
        serverConfig = withContext(Dispatchers.IO) { runCatching { client.account.getRemoteServerConfig() }.getOrNull() }
    }

    // ---- rows ----

    private fun typeLabel(type: String) = when (type) {
        "movie" -> "Movies"
        "series" -> "Series"
        else -> type.replaceFirstChar { it.uppercase() }
    }

    /** One row per catalog, appearing as each loads. A catalog that fails or is empty is left out. */
    private fun catalogRows(limit: Int, withType: Boolean, pick: (CatalogRef) -> Boolean): Flow<List<HomeRow.Posters>> =
        client.catalogs.observeHomeCatalogs()
            .map { refs -> refs.filter { it.catalogId !in FEED_CATALOGS && pick(it) }.take(limit) }
            .distinctUntilChanged()
            .flatMapLatest { refs ->
                channelFlow {
                    val slots = arrayOfNulls<HomeRow.Posters>(refs.size)
                    send(emptyList())
                    refs.forEachIndexed { i, ref ->
                        launch {
                            val items = runCatching { client.catalogs.loadCatalogPage(ref).items }.getOrNull().orEmpty()
                            if (items.isEmpty()) return@launch
                            val row = HomeRow.Posters(
                                id = "${ref.addonId}|${ref.type}|${ref.catalogId}",
                                heading = if (withType) "${ref.name} · ${typeLabel(ref.type)}" else ref.name,
                                items = items.map(::seen).uniqueTitles().take(ROW_ITEMS),
                            )
                            send(synchronized(slots) { slots[i] = row; slots.filterNotNull() })
                        }
                    }
                    awaitClose()
                }
            }
            .flowOn(Dispatchers.IO)

    private val continueRow: Flow<HomeRow?> = client.library.observeContinueWatching().map { items ->
        items.filter { it.progressFraction > 0f }.distinctBy { it.type to it.id }.take(ROW_ITEMS).takeIf { it.isNotEmpty() }?.let { list ->
            list.forEach { previews.putIfAbsent(ContentKey(it.type, it.id).titleId, it.toPreview()) }
            HomeRow.ContinueWatching("continue", "Continue Watching", list.map(StremioLibraryItem::toContinueItem))
        }
    }

    /** Continue Watching as the launcher's Watch Next row needs it. */
    val continueWatching: Flow<List<ContinueItem>> = client.library.observeContinueWatching()
        .map { items -> items.filter { it.progressFraction > 0f }.distinctBy { it.type to it.id }.take(WATCH_NEXT_ITEMS).map(StremioLibraryItem::toContinueItem) }
        .distinctUntilChanged().flowOn(Dispatchers.IO)

    private val watchlistRow: Flow<HomeRow?> = client.watchlist.observeWatchlist().map { items ->
        items.takeIf { it.isNotEmpty() }?.let { list -> HomeRow.Posters("watchlist", "Watchlist", list.map { seen(it.toPreview()) }.uniqueTitles().take(ROW_ITEMS)) }
    }

    private val personalListRows: Flow<List<HomeRow>> = client.watchlist.observeHomePersonalLists().flatMapLatest { lists ->
        if (lists.isEmpty()) flowOf(emptyList())
        else combine(lists.map { list ->
            client.watchlist.observePersonalListItems(list.id).map { items ->
                items.takeIf { it.isNotEmpty() }?.let { HomeRow.Posters("list:${list.id}", list.name, it.map { i -> seen(i.toPreview()) }.uniqueTitles().take(ROW_ITEMS)) }
            }
        }) { rows -> rows.filterNotNull() }
    }

    private fun libraryRow(type: String, heading: String): Flow<HomeRow?> = client.library.observeLibrary().map { items ->
        items.filter { it.isInLibrary && it.type == type }.sortedByDescending { it.mtimeEpochMs }.take(ROW_ITEMS).takeIf { it.isNotEmpty() }
            ?.let { list -> HomeRow.Posters("library:$type", heading, list.map { seen(it.toPreview()) }.uniqueTitles()) }
    }

    private val homeCatalogs = catalogRows(limit = 10, withType = true) { true }

    private val home = object : HomeRepository {
        // The hero shows the first loaded catalog's leading titles.
        override val featured: Flow<List<Title>> =
            homeCatalogs.map { rows -> rows.firstOrNull()?.items?.take(6).orEmpty() }.distinctUntilChanged()

        override fun rows(section: Section): Flow<List<HomeRow>> = when (section) {
            Section.Home -> combine(continueRow, watchlistRow, personalListRows, homeCatalogs) { cw, wl, lists, catalogs ->
                listOfNotNull(cw, wl) + lists + catalogs
            }
            Section.Movies -> catalogRows(limit = 12, withType = false) { it.type == "movie" }.map { it }
            Section.Series -> catalogRows(limit = 12, withType = false) { it.type == "series" }.map { it }
            Section.Library -> combine(continueRow, watchlistRow, libraryRow("movie", "Movies"), libraryRow("series", "Series"), personalListRows) { cw, wl, m, s, lists ->
                listOfNotNull(cw, wl, m, s) + lists
            }
        }.flowOn(Dispatchers.IO)
    }

    // ---- watchlist and watched ----

    private val watchState = object : WatchStateRepository {
        override val watchlist: StateFlow<Set<String>> = client.watchlist.observeWatchlist()
            .map { items -> items.mapTo(HashSet()) { ContentKey(it.type, it.id).titleId } as Set<String> }
            .flowOn(Dispatchers.IO).stateIn(scope, SharingStarted.Eagerly, emptySet())

        override val watched: StateFlow<Set<String>> = client.library.observeLibrary()
            .map { items -> items.filter { it.isWatched }.mapTo(HashSet()) { ContentKey(it.type, it.id).titleId } as Set<String> }
            .flowOn(Dispatchers.IO).stateIn(scope, SharingStarted.Eagerly, emptySet())

        override fun setOnWatchlist(titleId: String, on: Boolean) {
            val preview = previewFor(titleId) ?: return
            scope.launch(Dispatchers.IO) { runCatching { client.watchlist.toggleWatchlist(preview, on) } }
        }

        override fun setWatched(titleId: String, watched: Boolean) {
            val preview = previewFor(titleId) ?: return
            scope.launch(Dispatchers.IO) { runCatching { client.library.markWatched(preview, watched) } }
        }
    }

    // ---- titles ----

    private suspend fun meta(key: ContentKey): MetaItem? = metas[key.titleId] ?: withContext(Dispatchers.IO) {
        runCatching { client.meta.getMeta(key.type, key.id) }.getOrNull()?.also {
            metas[key.titleId] = it
            previews[key.titleId] = it.toPreview()
        }
    }

    private suspend fun libraryItem(key: ContentKey): StremioLibraryItem? =
        withContext(Dispatchers.IO) { runCatching { client.library.observeItem(key.id).first() }.getOrNull() }

    private val titles = object : TitleRepository {
        override suspend fun details(titleId: String): TitleDetails? {
            val key = ContentKey.parse(titleId) ?: return null
            val meta = meta(key)
            // An addon that cannot describe the title still leaves what the row showed.
            val title = meta?.toTitle() ?: previews[titleId]?.toTitle() ?: return null
            val progress = libraryItem(key)?.takeIf { it.isInContinueWatching && it.progressFraction > 0f }?.toProgress()
            return TitleDetails(title = title, seasons = seasonsOf(meta?.videos.orEmpty()), progress = progress, related = emptyList())
        }

        override suspend fun episodes(titleId: String, season: Int): List<Episode> {
            val key = ContentKey.parse(titleId) ?: return emptyList()
            return episodesOf(meta(key)?.videos.orEmpty(), season)
        }

        override suspend fun sources(titleId: String, season: Int?, episode: Int?): List<SourceOption> {
            val key = ContentKey.parse(titleId) ?: return emptyList()
            val videoId = videoIdOf(meta(key), key, season, episode)
            sourceCache[videoId]?.let { return it }
            val found = withContext(Dispatchers.IO) {
                runCatching { client.streams.getStreams(key.type, videoId).items }.getOrNull().orEmpty()
            }.mapIndexed { i, stream -> stream.toSourceOption(i) }
            if (found.isNotEmpty()) sourceCache[videoId] = found
            return found
        }

        override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem? {
            val key = ContentKey.parse(titleId) ?: return null
            val meta = meta(key)
            val title = meta?.toTitle() ?: previews[titleId]?.toTitle() ?: return null
            val videoId = videoIdOf(meta, key, season, episode)
            val found = sources(titleId, season, episode)
            val saved = libraryItem(key)?.state?.takeIf { season == null || it.videoId == videoId }
            val ep = if (season != null && episode != null) episodesOf(meta?.videos.orEmpty(), season).firstOrNull { it.number == episode } else null
            return PlaybackItem(
                title = title,
                episode = ep ?: if (season != null && episode != null) Episode(season, episode, "Episode $episode") else null,
                durationMs = saved?.durationMs?.takeIf { it > 0L } ?: (title.runtimeMinutes ?: 0) * 60_000L,
                startPositionMs = saved?.timeOffsetMs ?: 0L,
                sources = found,
                audioTracks = emptyList(),
                subtitleTracks = listOf(TrackOption("Off"), TrackOption("On", "The stream's own subtitles")),
                skipSegments = emptyList(),
                problem = if (found.isEmpty()) "No sources were found for this title. Check the addons on your account." else null,
            )
        }
    }

    // ---- search ----

    private val search = object : SearchRepository {
        override suspend fun trending(): SearchResults {
            val items = homeCatalogs.first { it.isNotEmpty() }.first().items.uniqueTitles()
            return SearchResults("", items.take(4), items.drop(4).take(16))
        }

        override suspend fun search(query: String): SearchResults {
            val found = withContext(Dispatchers.IO) {
                runCatching { client.search.search(query).items }.getOrNull().orEmpty()
            }.map(::seen).uniqueTitles()
            return SearchResults(query, found.take(4), found.drop(4).take(24))
        }
    }

    // ---- playback reporting ----

    private class Session(val id: String, var lastLibraryWritePositionMs: Long)
    private val sessions = ConcurrentHashMap<String, Session>()

    private val reporter = PlaybackReporter { r -> scope.launch(Dispatchers.IO) { handle(r) } }

    private suspend fun handle(r: PlaybackReport) {
        val key = ContentKey.parse(r.titleId) ?: return
        val preview = previewFor(r.titleId) ?: return
        val videoId = videoIdOf(metas[r.titleId], key, r.season, r.episode)
        val sessionKey = "${r.titleId}|${r.season}|${r.episode}"
        val session = if (r.moment == PlaybackMoment.Started) Session(UUID.randomUUID().toString(), r.positionMs).also { sessions[sessionKey] = it }
        else sessions[sessionKey] ?: return
        if (r.durationMs <= 0L) return

        // Library: a write every LIBRARY_WRITE_MS of playback, and whenever playback pauses or ends.
        val settled = r.moment == PlaybackMoment.Paused || r.moment == PlaybackMoment.Stopped || r.moment == PlaybackMoment.Finished
        val due = kotlin.math.abs(r.positionMs - session.lastLibraryWritePositionMs) >= LIBRARY_WRITE_MS
        if (r.positionMs > 0L && (settled || (r.moment == PlaybackMoment.Progress && due))) {
            session.lastLibraryWritePositionMs = r.positionMs
            runCatching { client.library.recordPlaybackProgress(preview, r.positionMs, r.durationMs, videoId.takeIf { r.season != null }) }
        }

        // Trakt: start, pause and stop only. The data layer decides whether to send.
        val action = when (r.moment) {
            PlaybackMoment.Started, PlaybackMoment.Resumed -> TraktScrobbleAction.START
            PlaybackMoment.Paused -> TraktScrobbleAction.PAUSE
            PlaybackMoment.Stopped, PlaybackMoment.Finished -> TraktScrobbleAction.STOP
            PlaybackMoment.Progress -> null
        } ?: return
        runCatching {
            client.scrobble.scrobble(
                TraktScrobbleRequest(
                    action = action,
                    mediaType = if (r.season != null) TraktMediaType.EPISODE else TraktMediaType.MOVIE,
                    ids = TraktMediaIds.fromContentId(key.id),
                    season = r.season,
                    episode = r.episode,
                    progressPercent = (r.positionMs * 100.0 / r.durationMs).coerceIn(0.0, 100.0),
                    sessionId = session.id,
                    occurredAtEpochMs = System.currentTimeMillis(),
                ),
            )
        }
        if (action == TraktScrobbleAction.STOP) sessions.remove(sessionKey)
    }

    val data = VelvetData(home = home, watchState = watchState, titles = titles, search = search, playback = reporter, sourcePicks = sourcePicks)

    private companion object {
        const val ROW_ITEMS = 40

        // Cinemeta's notification feeds. They answer only when given a list of library ids,
        // and without one repeat another catalog, so they are not rows.
        val FEED_CATALOGS = setOf("last-videos", "calendar-videos")
        const val WATCH_NEXT_ITEMS = 10
        const val LIBRARY_WRITE_MS = 30_000L
    }
}
