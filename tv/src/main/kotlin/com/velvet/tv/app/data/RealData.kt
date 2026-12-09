package com.velvet.tv.app.data

import com.velvet.core.data.VelvetDataClient
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.async
import com.velvet.feature.api.EpisodeRef
import com.velvet.feature.api.WriteOutcome
import com.velvet.core.data.LibraryWriteResult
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
import kotlinx.coroutines.flow.onStart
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
    /**
     * Called when an account leaves this TV for good, with that account's scope:
     * what the app stored for it outside this class goes too. Only that account's
     * data: by the time the clean-up runs, another account may already be storing its own.
     */
    private val onAccountGone: (String) -> Unit = {},
    /** Which account's data this TV holds, remembered across restarts. */
    private val owner: AccountOwner = InMemoryAccountOwner(),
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

    /**
     * One stay of one account on this TV, or of none. [number] grows with every
     * change, so work begun for an earlier stay can tell it is no longer wanted.
     */
    private data class AccountSession(val number: Int, val scope: String, val replacedAnother: Boolean)

    private val session = MutableStateFlow<AccountSession?>(null)

    // Counts account changes. Work carries the number it started under and is dropped when it differs.
    @Volatile
    private var epoch = 0

    // Says the launcher's Watch Next row should be brought up to date: after a sync, and when
    // playback pauses or ends. Carries the epoch of the work that asked.
    private val watchNextDue = MutableSharedFlow<Int>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Short notes for the viewer about something that could not be saved. */
    val messages = MutableSharedFlow<String>(extraBufferCapacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * Takes everything held in memory for the account out of sight: titles seen,
     * their details, their sources, open play sessions, playback reports still
     * waiting. The launcher's row is emptied, and nothing begun before this call
     * can fill it again. Nothing stored is deleted: the same account may be back.
     */
    private fun hide() {
        val next = ++epoch
        previews.clear()
        metas.clear()
        sourceCache.clear()
        sessions.clear()
        accountScope = NO_ACCOUNT
        session.value = AccountSession(next, NO_ACCOUNT, replacedAnother = true)
    }

    /** Deletes what this TV stored for the account that is gone for good, and for no other. */
    private fun purge(departing: String) {
        owner.scope = null
        onAccountGone(departing)
    }

    /**
     * The viewer signed out. Only this, and another account taking the place of
     * the one this TV last knew, delete stored data. An account that merely
     * cannot be read for a while (its stored credentials failed to open) is
     * hidden and keeps its data.
     */
    fun signedOut() {
        // Whose data goes is settled before anything is cleared.
        val departing = owner.scope ?: accountScope.takeIf { it != NO_ACCOUNT }
        hide()
        if (departing != null) purge(departing)
    }

    /**
     * A flow of something that belongs to the account, as the screens may see
     * it. While no account is known it is [nothing]; when another account takes
     * over, a screen that is open is emptied at once and then gets the new
     * account's own.
     */
    private fun <T> owned(nothing: T, ofAccount: Flow<T>): Flow<T> = session.filterNotNull().flatMapLatest { current ->
        if (current.scope == NO_ACCOUNT) flowOf(nothing) else ofAccount.onStart { emit(nothing) }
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
            // The account this sync is for, once this class has taken note of it.
            val startedIn = session.filterNotNull().first { it.scope != NO_ACCOUNT }.number
            runCatching { client.account.refreshAddons() }
            runCatching { client.library.syncWithRemote() }
            runCatching { client.watchlist.syncWatchlistAndLists() }
            runCatching { client.account.flushOfflineQueue() }
            watchNextDue.tryEmit(startedIn)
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

    private val continueRow: Flow<HomeRow?> = owned(null, client.library.observeContinueWatching().map { items ->
        items.filter { it.progressFraction > 0f }.distinctBy { it.type to it.id }.take(ROW_ITEMS).takeIf { it.isNotEmpty() }?.let { list ->
            list.forEach { previews.putIfAbsent(ContentKey(it.type, it.id).titleId, it.toPreview()) }
            HomeRow.ContinueWatching("continue", "Continue Watching", list.map(StremioLibraryItem::toContinueItem))
        }
    })

    private val continueWatching: Flow<List<ContinueItem>> = client.library.observeContinueWatching()
        .map { items -> items.filter { it.progressFraction > 0f }.distinctBy { it.type to it.id }.take(WATCH_NEXT_ITEMS).map(StremioLibraryItem::toContinueItem) }
        .distinctUntilChanged().flowOn(io)

    /**
     * What the launcher's Watch Next row should hold, each time it should change.
     * Signed out, or right after one account replaced another, that is nothing.
     * While an account is signed in it is that account's Continue Watching, sent
     * when a sync or a play that began under the same account has settled. Work
     * begun under an earlier account is ignored, so it cannot put its titles back.
     * Collect with `collectLatest`, so a newer list always replaces an older one.
     */
    val watchNext: Flow<List<ContinueItem>> = session.filterNotNull().flatMapLatest { current ->
        flow {
            if (current.replacedAnother || current.scope == NO_ACCOUNT) emit(emptyList())
            if (current.scope != NO_ACCOUNT) {
                watchNextDue.filter { it == current.number }.collect { emit(continueWatching.first()) }
            }
        }
    }

    private val watchlistRow: Flow<HomeRow?> = owned(null, client.watchlist.observeWatchlist().map { items ->
        items.takeIf { it.isNotEmpty() }?.let { list -> HomeRow.Posters("watchlist", "Watchlist", list.map { seen(it.toPreview()) }.uniqueTitles().take(ROW_ITEMS)) }
    })

    private val personalListRows: Flow<List<HomeRow>> = owned(emptyList(), client.watchlist.observeHomePersonalLists().flatMapLatest { lists ->
        if (lists.isEmpty()) flowOf(emptyList())
        else combine(lists.map { list ->
            client.watchlist.observePersonalListItems(list.id).map { items ->
                items.takeIf { it.isNotEmpty() }?.let { HomeRow.Posters("list:${list.id}", list.name, it.map { i -> seen(i.toPreview()) }.uniqueTitles().take(ROW_ITEMS)) }
            }
        }) { rows -> rows.filterNotNull() }
    })

    private fun libraryRow(type: String, heading: String): Flow<HomeRow?> = owned(null, client.library.observeLibrary().map { items ->
        items.filter { it.isInLibrary && it.type == type }.sortedByDescending { it.mtimeEpochMs }.take(ROW_ITEMS).takeIf { it.isNotEmpty() }
            ?.let { list -> HomeRow.Posters("library:$type", heading, list.map { seen(it.toPreview()) }.uniqueTitles()) }
    })

    // One load of the Home catalogs serves the hero, the rows and Search's first page. It
    // stops five seconds after the last of them stops listening and then forgets what it
    // held. Another account starts it over, from an empty list.
    //
    // Every list carries the number of the account session it was loaded for, and is handed
    // out only while that session is the current one. A subscriber that arrives after the
    // account changed, while the new account's catalogs are still on their way, gets an
    // empty list, never the previous account's rows.
    private val sessionCatalogs: Flow<Pair<Int, List<HomeRow.Posters>>> =
        session.filterNotNull().flatMapLatest { current ->
            val rows = if (current.scope == NO_ACCOUNT) flowOf(emptyList()) else catalogRows(limit = 10, withType = true) { true }
            // A screen that is already open is emptied at once; it does not wait for the new rows.
            rows.onStart { emit(emptyList()) }.map { current.number to it }
        }.shareIn(scope, SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000L, replayExpirationMillis = 0L), replay = 1)

    private val homeCatalogs: Flow<List<HomeRow.Posters>> =
        sessionCatalogs.map { (number, rows) -> if (number == epoch) rows else emptyList() }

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
        override val watchlist: StateFlow<Set<String>> = owned(
            emptySet<String>(),
            client.watchlist.observeWatchlist().map { items -> items.mapTo(HashSet()) { ContentKey(it.type, it.id).titleId } as Set<String> },
        ).flowOn(io).stateIn(scope, SharingStarted.Eagerly, emptySet())

        override val watched: StateFlow<Set<String>> = owned(
            emptySet<String>(),
            client.library.observeLibrary().map { items -> items.filter { it.isWatched }.mapTo(HashSet()) { ContentKey(it.type, it.id).titleId } as Set<String> },
        ).flowOn(io).stateIn(scope, SharingStarted.Eagerly, emptySet())

        // The sets above follow the data layer, which keeps a change only when it was
        // saved (or, for Trakt, queued). So a failed change leaves the screen as it was.
        override suspend fun setOnWatchlist(titleId: String, on: Boolean): WriteOutcome {
            val preview = previewFor(titleId) ?: return WriteOutcome.Refused
            // The data layer writes the account's own list first and Trakt only after that was
            // saved, so one answer covers both: a failure means nothing changed anywhere.
            return write { watchlistOutcome(client.watchlist.toggleWatchlist(preview, on)) }
        }

        override suspend fun setWatched(titleId: String, watched: Boolean): WriteOutcome {
            val preview = previewFor(titleId) ?: return WriteOutcome.Refused
            return write { libraryOutcome(client.library.markWatched(preview, watched)) }
        }

        // In the app's scope: leaving the screen does not abandon a change half made.
        private suspend fun write(change: suspend () -> WriteOutcome): WriteOutcome =
            scope.async(io) { runCatching { change() }.getOrDefault(WriteOutcome.Refused) }.await()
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
            // A movie and an episode can carry the same addon id; their streams are not the same.
            val cacheKey = "${key.type}|$videoId"
            sourceCache[cacheKey]?.let { return it }
            val streams = withContext(io) { runCatching { client.streams.getStreams(key.type, videoId).items }.getOrNull().orEmpty() }
            // Reading a long source list is text work; it stays off the main thread.
            val found = withContext(work) { streams.mapIndexed { i, stream -> stream.toSourceOption(i) } }
            if (found.isNotEmpty()) sourceCache[cacheKey] = found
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

    /** The season and episode an addon's own video id stands for, read from the title's episode list. */
    suspend fun episodeFor(titleId: String, videoId: String): EpisodeRef? {
        val key = ContentKey.parse(titleId) ?: return null
        return episodeOfVideo(meta(key)?.videos.orEmpty(), videoId)
    }

    // ---- playback reporting ----

    private class Session(val id: String, var lastLibraryWritePositionMs: Long, var wroteLibrary: Boolean = false)
    private val sessions = ConcurrentHashMap<String, Session>()

    /** A report and the account epoch it was made under. */
    private class Queued(val report: PlaybackReport, val epoch: Int)

    // Reports are handled one at a time, in the order the player sent them. A pause can
    // never overtake the progress before it, and a finish is always the last word.
    private val reports = Channel<Queued>(Channel.UNLIMITED)
    private val reporter = PlaybackReporter { r -> reports.trySend(Queued(r, epoch)) }

    private suspend fun handle(queued: Queued) {
        val r = queued.report
        // Made under an account that has since left: it must reach neither the library nor Trakt.
        fun stale() = queued.epoch != epoch
        if (stale()) return
        val key = ContentKey.parse(r.titleId) ?: return
        val preview = previewFor(r.titleId) ?: return
        val videoId = videoIdOf(metas[r.titleId], key, r.season, r.episode).takeIf { r.season != null }
        val sessionKey = "${r.titleId}|${r.season}|${r.episode}"
        val ending = r.moment == PlaybackMoment.Stopped || r.moment == PlaybackMoment.Finished
        val session = if (r.moment == PlaybackMoment.Started) Session(UUID.randomUUID().toString(), r.positionMs).also { sessions[sessionKey] = it }
        else sessions[sessionKey] ?: return
        if (ending) sessions.remove(sessionKey)
        if (r.durationMs <= 0L) return

        // One library write. The first of a play opens it there, under this episode's own id.
        // The bookkeeping moves only when the write was saved, so a failed one is tried again.
        suspend fun record(): LibraryWriteResult? {
            if (stale()) return null
            val result = client.library.recordPlaybackProgress(
                preview, r.positionMs, r.durationMs, videoId,
                isSeek = r.seeked && session.wroteLibrary, isNewPlaySession = !session.wroteLibrary,
            )
            if (result == LibraryWriteResult.Saved) {
                session.wroteLibrary = true
                session.lastLibraryWritePositionMs = r.positionMs
            }
            return result
        }

        when (r.moment) {
            // Written at once, at the position playback starts from, so the title and episode
            // being watched are known from the first second and a short play still counts.
            PlaybackMoment.Started -> record()
            PlaybackMoment.Paused, PlaybackMoment.Progress -> {
                // A write every LIBRARY_WRITE_MS of playback, at once after a jump (to the very
                // start included), and on pause.
                val due = kotlin.math.abs(r.positionMs - session.lastLibraryWritePositionMs) >= LIBRARY_WRITE_MS
                if (!session.wroteLibrary || r.seeked || due || (r.moment == PlaybackMoment.Paused && r.positionMs > 0L)) record()
            }
            PlaybackMoment.Stopped, PlaybackMoment.Finished -> {
                // The data layer must know which episode this was before it settles it.
                if (!session.wroteLibrary) record()
                if (stale()) return
                // The end of this play: the data layer settles the title (watched, next
                // episode, or off Continue Watching) from the final position.
                val result = client.library.finishPlaybackSession(preview, r.positionMs, r.durationMs, videoId)
                // Progress is otherwise saved without a word. A stop that was lost is worth one.
                if (!stale()) {
                    if (result == LibraryWriteResult.Offline) messages.tryEmit(PROGRESS_NOT_SAVED)
                    if (result is LibraryWriteResult.NotSaved) messages.tryEmit(PROGRESS_REFUSED)
                }
            }
            PlaybackMoment.Resumed -> Unit
        }

        // Trakt: start, pause and stop only. The data layer decides whether to send.
        val action = when (r.moment) {
            PlaybackMoment.Started, PlaybackMoment.Resumed -> TraktScrobbleAction.START
            PlaybackMoment.Paused -> TraktScrobbleAction.PAUSE
            PlaybackMoment.Stopped, PlaybackMoment.Finished -> TraktScrobbleAction.STOP
            PlaybackMoment.Progress -> null
        }
        if (action != null && !stale()) {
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
        if (r.moment == PlaybackMoment.Paused || ending) watchNextDue.tryEmit(queued.epoch)
    }

    val data = VelvetData(home = home, watchState = watchState, titles = titles, search = search, playback = reporter, sourcePicks = sourcePicks)

    // Last in the class on purpose: these start work that touches the caches and sessions
    // declared above, and must not run before every one of them exists.
    init {
        scope.launch(io) {
            var first = true
            client.account.observeAccountState().collect { state ->
                val now = state.stremioUser?.id?.takeIf { state.stremioSignedIn }?.let(::accountScopeOf) ?: NO_ACCOUNT
                if (now == NO_ACCOUNT) {
                    // No user can be read. That is a sign-out, or stored credentials that would
                    // not open just now; this class cannot tell which. Either way nothing of the
                    // account may be shown, and nothing stored is deleted: [signedOut] does that.
                    if (first) session.value = AccountSession(epoch, NO_ACCOUNT, replacedAnother = false)
                    else if (accountScope != NO_ACCOUNT) hide()
                } else {
                    // A different account than the one this TV last held data for: that data goes.
                    val last = owner.scope
                    val tookOver = last != null && last != now
                    if (tookOver) purge(last!!)
                    owner.scope = now
                    if (now != accountScope) {
                        // The first account seen after start keeps what Home may have loaded already.
                        if (!first) hide()
                        accountScope = now
                        // Found at start in place of the account this TV last held: the launcher
                        // still shows that one's titles, and must be emptied before the new sync.
                        session.value = AccountSession(epoch, now, replacedAnother = !first || tookOver)
                        // An account that appears while the app runs is synced here, whoever signed it in.
                        if (!first) sync()
                    }
                }
                first = false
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
        const val PROGRESS_NOT_SAVED = "Progress not saved, no connection"
        const val PROGRESS_REFUSED = "Progress not saved"

        fun accountScopeOf(userId: String): String =
            MessageDigest.getInstance("SHA-256").digest(userId.toByteArray(Charsets.UTF_8)).take(8).joinToString("") { "%02x".format(it) }
    }
}

/** Remembers which account's stored data this TV holds: a short hash of its id, or null for none. */
interface AccountOwner {
    var scope: String?
}

class InMemoryAccountOwner : AccountOwner {
    override var scope: String? = null
}
