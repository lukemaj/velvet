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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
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
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.security.MessageDigest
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
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val work: CoroutineDispatcher = Dispatchers.Default,
) {
    // What screens have been shown, kept so a later toggle or progress report
    // can hand the data layer the full item it asks for.
    private val previews = ConcurrentHashMap<String, MetaPreview>()
    private val metas = ConcurrentHashMap<String, MetaItem>()
    private val sourceCache = ConcurrentHashMap<String, List<SourceOption>>()

    @Volatile
    var serverConfig: RemoteServerConfig? = null
        private set

    /**
     * Names the signed-in account without revealing it: a short hash of its id.
     * Resume records carry it, so one account never resumes from another's.
     */
    @Volatile
    var accountScope: String = NO_ACCOUNT
        private set

    /** Fires when the launcher's Watch Next row should be brought up to date: after a sync, and when playback pauses or ends. */
    val watchNextDue = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Drops everything cached for the signed-in account: titles seen, their details, their sources, open play sessions. */
    fun forgetAccount() {
        previews.clear()
        metas.clear()
        sourceCache.clear()
        sessions.clear()
    }

    private fun seen(preview: MetaPreview): Title {
        val title = preview.toTitle()
        previews.putIfAbsent(title.id, preview)
        return title
    }

    private fun previewFor(titleId: String): MetaPreview? =
        previews[titleId] ?: ContentKey.parse(titleId)?.let { MetaPreview(id = it.id, type = it.type, name = "") }

    /** Pulls the account's addons, library and watchlist. Safe to call on every start and after sign-in. */
    fun sync() {
        scope.launch(io) {
            serverConfig = runCatching { client.account.getRemoteServerConfig() }.getOrNull()
            if (!client.account.observeAccountState().first().stremioSignedIn) return@launch
            runCatching { client.account.refreshAddons() }
            runCatching { client.library.syncWithRemote() }
            runCatching { client.watchlist.syncWatchlistAndLists() }
            runCatching { client.account.flushOfflineQueue() }
            watchNextDue.tryEmit(Unit)
        }
    }

    suspend fun refreshServerConfig() {
        serverConfig = withContext(io) { runCatching { client.account.getRemoteServerConfig() }.getOrNull() }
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
            .flowOn(io)

    private val continueRow: Flow<HomeRow?> = client.library.observeContinueWatching().map { items ->
        items.filter { it.progressFraction > 0f }.distinctBy { it.type to it.id }.take(ROW_ITEMS).takeIf { it.isNotEmpty() }?.let { list ->
            list.forEach { previews.putIfAbsent(ContentKey(it.type, it.id).titleId, it.toPreview()) }
            HomeRow.ContinueWatching("continue", "Continue Watching", list.map(StremioLibraryItem::toContinueItem))
        }
    }

    /** Continue Watching as the launcher's Watch Next row needs it. */
    val continueWatching: Flow<List<ContinueItem>> = client.library.observeContinueWatching()
        .map { items -> items.filter { it.progressFraction > 0f }.distinctBy { it.type to it.id }.take(WATCH_NEXT_ITEMS).map(StremioLibraryItem::toContinueItem) }
        .distinctUntilChanged().flowOn(io)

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

    // One load of the Home catalogs serves the hero, the rows and Search's first page. It
    // stops five seconds after the last of them stops listening.
    private val homeCatalogs: Flow<List<HomeRow.Posters>> =
        catalogRows(limit = 10, withType = true) { true }.shareIn(scope, SharingStarted.WhileSubscribed(5_000L), replay = 1)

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
        }.flowOn(io)
    }

    // ---- watchlist and watched ----

    private val watchState = object : WatchStateRepository {
        override val watchlist: StateFlow<Set<String>> = client.watchlist.observeWatchlist()
            .map { items -> items.mapTo(HashSet()) { ContentKey(it.type, it.id).titleId } as Set<String> }
            .flowOn(io).stateIn(scope, SharingStarted.Eagerly, emptySet())

        override val watched: StateFlow<Set<String>> = client.library.observeLibrary()
            .map { items -> items.filter { it.isWatched }.mapTo(HashSet()) { ContentKey(it.type, it.id).titleId } as Set<String> }
            .flowOn(io).stateIn(scope, SharingStarted.Eagerly, emptySet())

        override fun setOnWatchlist(titleId: String, on: Boolean) {
            val preview = previewFor(titleId) ?: return
            scope.launch(io) { runCatching { client.watchlist.toggleWatchlist(preview, on) } }
        }

        override fun setWatched(titleId: String, watched: Boolean) {
            val preview = previewFor(titleId) ?: return
            scope.launch(io) { runCatching { client.library.markWatched(preview, watched) } }
        }
    }

    // ---- titles ----

    private suspend fun meta(key: ContentKey): MetaItem? = metas[key.titleId] ?: withContext(io) {
        runCatching { client.meta.getMeta(key.type, key.id) }.getOrNull()?.also {
            metas[key.titleId] = it
            previews[key.titleId] = it.toPreview()
        }
    }

    private suspend fun libraryItem(key: ContentKey): StremioLibraryItem? =
        withContext(io) { runCatching { client.library.observeItem(key.id).first() }.getOrNull() }

    private val titles = object : TitleRepository {
        override suspend fun details(titleId: String): TitleDetails? {
            val key = ContentKey.parse(titleId) ?: return null
            val meta = meta(key)
            // An addon that cannot describe the title still leaves what the row showed.
            val title = meta?.toTitle() ?: previews[titleId]?.toTitle() ?: return null
            val progress = libraryItem(key)?.takeIf { it.isInContinueWatching && it.progressFraction > 0f }?.toProgress(meta?.videos)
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
            val streams = withContext(io) { runCatching { client.streams.getStreams(key.type, videoId).items }.getOrNull().orEmpty() }
            // Reading a long source list is text work; it stays off the main thread.
            val found = withContext(work) { streams.mapIndexed { i, stream -> stream.toSourceOption(i) } }
            if (found.isNotEmpty()) sourceCache[videoId] = found
            return found
        }

        override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem? {
            val key = ContentKey.parse(titleId) ?: return null
            val meta = meta(key)
            val title = meta?.toTitle() ?: previews[titleId]?.toTitle() ?: return null
            val videoId = videoIdOf(meta, key, season, episode)
            val found = sources(titleId, season, episode)
            val item = libraryItem(key)
            val saved = item?.state?.takeIf { season == null || it.videoId == videoId }
            val ep = if (season != null && episode != null) episodesOf(meta?.videos.orEmpty(), season).firstOrNull { it.number == episode } else null
            return PlaybackItem(
                title = title,
                episode = ep ?: if (season != null && episode != null) Episode(season, episode, "Episode $episode") else null,
                durationMs = saved?.durationMs?.takeIf { it > 0L } ?: (title.runtimeMinutes ?: 0) * 60_000L,
                startPositionMs = saved?.timeOffsetMs ?: 0L,
                startPositionAtMs = if (saved != null) saved.lastWatchedEpochMs ?: item.mtimeEpochMs else 0L,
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
            // With no catalogs or no network there is nothing to wait for: show an empty page.
            val items = withTimeoutOrNull(TRENDING_WAIT_MS) { homeCatalogs.first { it.isNotEmpty() } }?.first()?.items?.uniqueTitles().orEmpty()
            return SearchResults("", items.take(4), items.drop(4).take(16))
        }

        override suspend fun search(query: String): SearchResults {
            val found = withContext(io) {
                runCatching { client.search.search(query).items }.getOrNull().orEmpty()
            }.map(::seen).uniqueTitles()
            return SearchResults(query, found.take(4), found.drop(4).take(24))
        }
    }

    // ---- playback reporting ----

    private class Session(val id: String, var lastLibraryWritePositionMs: Long, var wroteLibrary: Boolean = false)
    private val sessions = ConcurrentHashMap<String, Session>()

    // Reports are handled one at a time, in the order the player sent them. A pause can
    // never overtake the progress before it, and a finish is always the last word.
    private val reports = Channel<PlaybackReport>(Channel.UNLIMITED)
    private val reporter = PlaybackReporter { r -> reports.trySend(r) }


    private suspend fun handle(r: PlaybackReport) {
        val key = ContentKey.parse(r.titleId) ?: return
        val preview = previewFor(r.titleId) ?: return
        val videoId = videoIdOf(metas[r.titleId], key, r.season, r.episode).takeIf { r.season != null }
        val sessionKey = "${r.titleId}|${r.season}|${r.episode}"
        val session = if (r.moment == PlaybackMoment.Started) Session(UUID.randomUUID().toString(), r.positionMs).also { sessions[sessionKey] = it }
        else sessions[sessionKey] ?: return
        if (r.durationMs <= 0L) return

        when (r.moment) {
            PlaybackMoment.Stopped, PlaybackMoment.Finished -> {
                // The end of this play: the data layer settles the title (watched, next
                // episode, or off Continue Watching) from the final position.
                client.library.finishPlaybackSession(preview, r.positionMs, r.durationMs, videoId)
                sessions.remove(sessionKey)
            }
            PlaybackMoment.Paused, PlaybackMoment.Progress -> {
                // A write every LIBRARY_WRITE_MS of playback, at once after a jump, and on pause.
                val due = kotlin.math.abs(r.positionMs - session.lastLibraryWritePositionMs) >= LIBRARY_WRITE_MS
                if (r.positionMs > 0L && (r.moment == PlaybackMoment.Paused || r.seeked || due)) {
                    session.lastLibraryWritePositionMs = r.positionMs
                    client.library.recordPlaybackProgress(
                        preview, r.positionMs, r.durationMs, videoId, isSeek = r.seeked, isNewPlaySession = !session.wroteLibrary,
                    )
                    session.wroteLibrary = true
                }
            }
            PlaybackMoment.Started, PlaybackMoment.Resumed -> Unit
        }

        // Trakt: start, pause and stop only. The data layer decides whether to send.
        val action = when (r.moment) {
            PlaybackMoment.Started, PlaybackMoment.Resumed -> TraktScrobbleAction.START
            PlaybackMoment.Paused -> TraktScrobbleAction.PAUSE
            PlaybackMoment.Stopped, PlaybackMoment.Finished -> TraktScrobbleAction.STOP
            PlaybackMoment.Progress -> null
        }
        if (action != null) {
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
        }
        // The launcher's row changes when playback settles, not on every progress write.
        if (r.moment != PlaybackMoment.Progress && r.moment != PlaybackMoment.Started && r.moment != PlaybackMoment.Resumed) watchNextDue.tryEmit(Unit)
    }

    val data = VelvetData(home = home, watchState = watchState, titles = titles, search = search, playback = reporter, sourcePicks = sourcePicks)

    // Last in the class on purpose: these start work that touches the caches and sessions
    // declared above, and must not run before every one of them exists.
    init {
        scope.launch(io) {
            client.account.observeAccountState().collect { state ->
                val now = state.stremioUser?.id?.takeIf { state.stremioSignedIn }?.let(::accountScopeOf) ?: NO_ACCOUNT
                if (now != accountScope) {
                    // Another account, or none: nothing looked up for the previous one may be shown or played.
                    forgetAccount()
                    accountScope = now
                }
            }
        }
    }

    init {
        scope.launch(io) { for (r in reports) runCatching { handle(r) } }
    }

    private companion object {
        const val ROW_ITEMS = 40

        // Cinemeta's notification feeds. They answer only when given a list of library ids,
        // and without one repeat another catalog, so they are not rows.
        val FEED_CATALOGS = setOf("last-videos", "calendar-videos")
        const val WATCH_NEXT_ITEMS = 10
        const val LIBRARY_WRITE_MS = 30_000L
        const val TRENDING_WAIT_MS = 8_000L
        const val NO_ACCOUNT = "none"

        fun accountScopeOf(userId: String): String =
            MessageDigest.getInstance("SHA-256").digest(userId.toByteArray(Charsets.UTF_8)).take(8).joinToString("") { "%02x".format(it) }
    }
}
