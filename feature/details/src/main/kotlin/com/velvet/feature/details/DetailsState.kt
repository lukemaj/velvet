package com.velvet.feature.details

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.velvet.feature.api.Episode
import com.velvet.feature.api.SourceOption
import com.velvet.feature.api.TitleDetails
import com.velvet.feature.api.TitleKind
import com.velvet.feature.api.EpisodeRef
import com.velvet.feature.api.TitleWatch
import com.velvet.feature.api.VelvetData
import com.velvet.feature.api.WatchProgress
import com.velvet.feature.api.chooseSource
import com.velvet.feature.api.firstEpisodeOf
import com.velvet.feature.api.pick
import com.velvet.feature.api.notice
import com.velvet.feature.api.catalogRuntimeMs
import com.velvet.feature.api.stableIdentityOccurrence
import com.velvet.ui.KeyTarget
import com.velvet.ui.MenuHost
import com.velvet.ui.MenuItem
import com.velvet.ui.MenuModel
import com.velvet.ui.RemoteKey
import com.velvet.ui.Zone
import com.velvet.ui.ZoneFocus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

interface DetailsNavigator {
    fun openDetails(titleId: String)

    /**
     * [season] and [episode] are null for a movie. A null [selectedSource] lets the
     * player choose; otherwise the player matches [selectedSource] by stable
     * identity against the freshly loaded source list, falling back to ranking.
     * [sourceChosen] says the viewer picked that source on this screen just now;
     * the player then keeps to it.
     */
    fun play(
        titleId: String,
        season: Int?,
        episode: Int?,
        selectedSource: SourceOption?,
        sourceChosen: Boolean = false,
        sourceOccurrence: Int = 0,
    )

    /** Removes that screen from the stack, wherever it sits by now. */
    fun close(screen: KeyTarget)
    fun message(text: String)
}

internal const val BUTTONS = "btns"
internal const val SEASON = "season"
internal const val EPISODES = "eps"
internal const val SHEET = "sheet"

/** Title Details as state: the title, its episodes or related titles, the chosen source. */
class DetailsState(
    private val titleId: String,
    private val data: VelvetData,
    private val nav: DetailsNavigator,
    private val scope: CoroutineScope,
) : KeyTarget {
    var details by mutableStateOf<TitleDetails?>(null)
        private set
    var season by mutableIntStateOf(1)
        private set
    var episodes by mutableStateOf<List<Episode>>(emptyList())
        private set
    var sources by mutableStateOf<List<SourceOption>>(emptyList())
        private set
    var sourceIndex by mutableIntStateOf(0)
        private set
    var sheetOpen by mutableStateOf(false)
        private set

    val rowState = LazyListState()
    val sheetState = LazyListState()
    var sourcesLoaded by mutableStateOf(false)
        private set
    val isSeries: Boolean get() = details?.title?.kind == TitleKind.Series

    /** The episode Play starts: the one in progress, or the first. Null for a movie. */
    var current by mutableStateOf<Pair<Int, Int>?>(null)
        private set
    var currentEpisodeName by mutableStateOf<String?>(null)
        private set

    /**
     * What the account holds about this title, kept up to date while the screen
     * is open, also while it sits under the player. The watched button, the
     * episode marks and the episode Play resumes all read it.
     */
    var watch by mutableStateOf(TitleWatch())
        private set

    /** True when Play would resume rather than start. */
    val resumes: Boolean get() = watch.progress != null

    private val rowCount: Int get() = if (isSeries) episodes.size else details?.related?.size ?: 0

    // Declared before `focus`; it only asks for focus once a menu opens.
    val menu: MenuHost = MenuHost { focus }

    val focus: ZoneFocus = ZoneFocus(
        listOf(
            menu.zone,
            Zone(
                BUTTONS, count = { if (details == null) 0 else 4 },
                neighbors = { if (it == RemoteKey.Down) listOf(SEASON, EPISODES) else emptyList() },
                onAct = { i ->
                    val d = details ?: return@Zone
                    when (i) {
                        // Hand Play the chosen SourceOption (with its stable-identity occurrence) only
                        // when the viewer manually picked one here; otherwise hand null so PlayerState
                        // ranks with the latest remembered pick and original language.
                        0 -> nav.play(
                            titleId,
                            current?.first,
                            current?.second,
                            sources.getOrNull(sourceIndex).takeIf { sourcesLoaded && pickedHere },
                            sourceChosen = sourcesLoaded && pickedHere,
                            sourceOccurrence = if (sourcesLoaded && pickedHere) stableIdentityOccurrence(sources, sourceIndex) else 0,
                        )
                        1 -> openSheet()
                        // The buttons show what the data layer holds, so a change that was not
                        // kept leaves them as they were; the viewer is told why.
                        2 -> scope.launch { data.watchState.setOnWatchlist(titleId, titleId !in data.watchState.watchlist.value).notice?.let(nav::message) }
                        // The same saved flag the button shows, so pressing it again takes the mark back.
                        else -> scope.launch { data.watchState.setWatched(d.title.id, !watch.watched).notice?.let(nav::message) }
                    }
                },
            ),
            Zone(
                SEASON, count = { if (isSeries) 1 else 0 },
                neighbors = { when (it) { RemoteKey.Up -> listOf(BUTTONS); RemoteKey.Down -> listOf(EPISODES); else -> emptyList() } },
                onAct = { openSeasonMenu() },
            ),
            Zone(
                EPISODES, count = { rowCount },
                // A series row opens on the episode in progress.
                enter = { episodeInProgress()?.let { n -> episodes.indexOfFirst { it.number == n } }?.coerceAtLeast(0) ?: 0 },
                neighbors = { if (it == RemoteKey.Up) listOf(SEASON, BUTTONS) else emptyList() },
                onAct = { i ->
                    // Another episode has its own source list; the player picks from it.
                    if (isSeries) episodes.getOrNull(i)?.let { nav.play(titleId, it.season, it.number, null) }
                    else details?.related?.getOrNull(i)?.let { nav.openDetails(it.id) }
                },
            ),
            Zone(SHEET, count = { if (sheetOpen) sources.size else 0 }, columns = 1, onAct = { i ->
                sourceIndex = i
                pickedHere = true
                sources.getOrNull(i)?.let {
                    remembering = true
                    try {
                        data.sourcePicks.remember(titleId, it.pick)
                        selfPickChange = data.sourcePicks.changes.value
                    } finally {
                        remembering = false
                    }
                }
                closeSheet()
            }),
        ),
        start = BUTTONS,
    )

    private var sourcesJob: Job? = null

    // The source shown was picked in this screen's sheet, for the sources now loaded. Not one
    // remembered from before, and not one the ranking chose.
    private var pickedHere = false
    private var remembering = false
    private var selfPickChange = -1

    // Loads the sources of the episode Play starts (or of the movie). They come from every
    // addon and can take seconds; the page does not wait for them.
    private fun loadSources() {
        sourcesJob?.cancel()
        sourcesLoaded = false
        pickedHere = false
        selfPickChange = -1
        val cur = current
        sourcesJob = scope.launch {
            val found = data.titles.sources(titleId, cur?.first, cur?.second)
            // The viewer's own earlier choice for this title, else the best picture and sound.
            val runtimeMs = catalogRuntimeMs(details?.title, cur?.let { c -> episodes.firstOrNull { it.season == c.first && it.number == c.second } })
            sources = found
            // The viewer's own choice for this title, else the best picture and sound. It is read
            // now and again whenever it changes: this screen stays open under the player, and a
            // source chosen there is the one the label names and Play starts with.
            data.sourcePicks.changes.collect { change ->
                if (!remembering && change != selfPickChange) {
                    sourceIndex = chooseSource(
                        sources,
                        data.sourcePicks.pickFor(titleId),
                        runtimeMs,
                        originalLanguage = details?.title?.originalLanguage,
                    )
                    pickedHere = false
                }
                sourcesLoaded = true
            }
        }
    }

    // Play starts the episode the account would resume. When that moves, because another
    // episode was started from the row below, Play moves with it.
    private fun follow(now: TitleWatch) {
        watch = now
        val p = now.progress ?: return
        val target = (p.season ?: return) to (p.episode ?: return)
        if (!isSeries || target == current) return
        current = target
        currentEpisodeName = episodes.firstOrNull { it.season == target.first && it.number == target.second }?.name
        loadSources()
    }

    init {
        scope.launch {
            val d = data.titles.details(titleId) ?: return@launch nav.close(this@DetailsState)
            details = d
            if (d.title.kind == TitleKind.Series && d.seasons.isNotEmpty()) {
                season = d.progress?.season ?: d.seasons.first()
                episodes = data.titles.episodes(titleId, season)
                // An unstarted series starts at the first episode its first season really has,
                // which is not always number 1.
                val episode = d.progress?.episode ?: firstEpisodeOf(season, episodes.map { it.number })?.episode
                if (episode != null) {
                    current = season to episode
                    currentEpisodeName = episodes.firstOrNull { it.number == episode }?.name
                }
            }
            watch = TitleWatch(progress = d.progress)
            focus.focus(BUTTONS, 0)
            loadSources()
            scope.launch {
                val enriched = try {
                    data.titles.ratings(titleId)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                } ?: return@launch
                val currentDetails = details ?: return@launch
                val merged = currentDetails.title.ratings.mergeWith(enriched)
                val nextLanguage = enriched.originalLanguage ?: currentDetails.title.originalLanguage
                val languageChanged = nextLanguage != currentDetails.title.originalLanguage
                if (merged != currentDetails.title.ratings || languageChanged) {
                    details = currentDetails.copy(
                        title = currentDetails.title.copy(
                            ratings = merged,
                            originalLanguage = nextLanguage,
                        ),
                    )
                }
                if (languageChanged && sourcesLoaded && !pickedHere && sources.isNotEmpty()) {
                    val cur = current
                    val runtimeMs = catalogRuntimeMs(
                        details?.title,
                        cur?.let { c -> episodes.firstOrNull { it.season == c.first && it.number == c.second } },
                    )
                    sourceIndex = chooseSource(
                        sources,
                        data.sourcePicks.pickFor(titleId),
                        runtimeMs,
                        originalLanguage = nextLanguage,
                    )
                }
            }
            data.titles.watch(titleId).collect(::follow)
        }
    }

    /** Episode number in progress within the shown season, if any. */
    fun episodeInProgress(): Int? = watch.progress?.takeIf { isSeries && it.season == season }?.episode

    /** Live progress for [number] when it is the episode currently in progress in the shown season. */
    fun episodeProgress(number: Int): WatchProgress? =
        watch.progress?.takeIf { isSeries && it.season == season && it.episode == number }

    /** Whether the account has this episode of the shown season marked watched. Never guessed from the resume point. */
    fun isWatchedEpisode(number: Int): Boolean = EpisodeRef(season, number) in watch.watchedEpisodes

    private fun openSheet() {
        if (sources.isEmpty()) return
        sheetOpen = true
        focus.trap = setOf(SHEET)
        focus.focus(SHEET, sourceIndex)
    }

    private fun closeSheet() {
        sheetOpen = false
        focus.trap = null
        focus.focus(BUTTONS, 1)
    }

    private fun openSeasonMenu() {
        val d = details ?: return
        // A series whose addon lists no seasons has nothing to choose: a menu with no entries
        // would take focus and have nowhere to put it.
        if (d.seasons.isEmpty()) return
        // Only the season that is picked has its episodes fetched.
        val items = d.seasons.map { s -> MenuItem(seasonLabel(s)) }
        menu.open(
            MenuModel("Season", items, selected = d.seasons.indexOf(season).coerceAtLeast(0)) { i ->
                scope.launch {
                    season = d.seasons[i]
                    episodes = data.titles.episodes(titleId, season)
                    focus.forget(EPISODES)
                    rowState.scrollToItem(0)
                }
            },
        )
    }

    override fun onRemoteKey(key: RemoteKey): Boolean {
        if (key == RemoteKey.Back) {
            when {
                menu.isOpen -> menu.close()
                sheetOpen -> closeSheet()
                else -> return false
            }
            return true
        }
        return focus.handle(key)
    }
}

/** How a season number reads in headings and menus: season 0 is Specials. */
fun seasonLabel(season: Int): String = if (season == 0) "Specials" else "Season $season"
