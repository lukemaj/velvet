package com.velvet.feature.details

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import com.velvet.feature.api.*
import com.velvet.ui.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

interface DetailsNavigator {
    fun openDetails(titleId: String)
    fun play(
        titleId: String, season: Int?, episode: Int?, selectedSource: SourceOption?,
        sourceChosen: Boolean = false, previousSources: List<SourceOption> = emptyList(),
    )
    fun close(screen: KeyTarget)
    fun message(text: String)
}

internal const val BUTTONS = "btns"
internal const val SEASON = "season"
internal const val EPISODES = "eps"
internal const val SHEET = "sheet"
internal const val CAST = "cast"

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
    var sourcesLoaded by mutableStateOf(false)
        private set
    var current by mutableStateOf<Pair<Int, Int>?>(null)
        private set
    var currentEpisodeName by mutableStateOf<String?>(null)
        private set
    var watch by mutableStateOf(TitleWatch())
        private set
    /** Who is in the title, from metadata; null when there is nobody to show. */
    var cast by mutableStateOf<CastInfo?>(null)
        private set

    val rowState = CardRowState()
    val castRowState = CardRowState()
    /** The episodes row, or More Like This; the cast row goes under it when there is one. */
    val hasMainRow: Boolean get() = isSeries || details?.related?.isNotEmpty() == true
    val sheetState = LazyListState()
    val isSeries: Boolean get() = details?.title?.kind == TitleKind.Series
    val resumes: Boolean get() = watch.progress != null
    private val rowCount: Int get() = if (isSeries) episodes.size else details?.related?.size ?: 0
    val menu: MenuHost = MenuHost { focus }

    val focus: ZoneFocus = ZoneFocus(
        listOf(
            menu.zone,
            Zone(
                BUTTONS, count = { if (details == null) 0 else 4 },
                neighbors = { if (it == RemoteKey.Down) listOf(SEASON, EPISODES, CAST) else emptyList() },
                onAct = { i ->
                    val d = details ?: return@Zone
                    when (i) {
                        0 -> nav.play(
                            titleId, current?.first, current?.second,
                            sources.getOrNull(sourceIndex).takeIf { sourcesLoaded && pickedHere },
                            sourceChosen = sourcesLoaded && pickedHere,
                            previousSources = if (sourcesLoaded && pickedHere) sources else emptyList(),
                        )
                        1 -> openSheet()
                        2 -> scope.launch { data.watchState.setOnWatchlist(titleId, titleId !in data.watchState.watchlist.value).notice?.let(nav::message) }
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
                enter = { episodeInProgress()?.let { n -> episodes.indexOfFirst { it.number == n } }?.coerceAtLeast(0) ?: 0 },
                neighbors = { when (it) { RemoteKey.Up -> listOf(SEASON, BUTTONS); RemoteKey.Down -> listOf(CAST); else -> emptyList() } },
                onAct = { i ->
                    if (isSeries) episodes.getOrNull(i)?.let { nav.play(titleId, it.season, it.number, null) }
                    else details?.related?.getOrNull(i)?.let { nav.openDetails(it.id) }
                },
            ),
            Zone(CAST, count = { cast?.size ?: 0 }, neighbors = { if (it == RemoteKey.Up) listOf(EPISODES, SEASON, BUTTONS) else emptyList() }),
            Zone(SHEET, count = { if (sheetOpen) sources.size else 0 }, columns = 1, onAct = { i ->
                sourceIndex = i; pickedHere = true
                sources.getOrNull(i)?.let { data.sourcePicks.remember(titleId, it.pick) }
                closeSheet()
            }),
        ),
        start = BUTTONS,
    )

    private var sourcesJob: Job? = null
    private var lookup: SourceLookup? = null
    private var pickedHere = false

    private fun currentRuntimeMs(): Long =
        catalogRuntimeMs(details?.title, current?.let { c -> episodes.firstOrNull { it.season == c.first && it.number == c.second } })

    /** One lookup of the sources for one video; [batches] holds the latest answer, null before the first. */
    private inner class SourceLookup(val season: Int?, val episode: Int?) {
        val videoId = data.titles.videoId(titleId, season, episode)
        val batches = MutableStateFlow<SourceBatch?>(null)
        private val job = scope.launch { data.titles.observeSources(titleId, season, episode).collect { batches.value = it } }
        fun cancel() = job.cancel()
    }

    private fun SourceLookup?.isFor(season: Int?, episode: Int?) = this != null && this.season == season && this.episode == episode

    /** [keepPick] when late metadata points the same screen at another video id: the viewer's pick stands if it is still offered. */
    private fun loadSources(prefetched: SourceLookup? = null, keepPick: Boolean = false) {
        sourcesJob?.cancel()
        if (lookup !== prefetched) lookup?.cancel()
        sourcesLoaded = false
        pickedHere = pickedHere && keepPick
        val now = prefetched ?: SourceLookup(current?.first, current?.second)
        lookup = now
        sourcesJob = scope.launch {
            var picksSeen = if (keepPick) data.sourcePicks.changes.value else null
            now.batches.filterNotNull().combine(data.sourcePicks.changes) { batch, picks -> batch to picks }.collect { (batch, picks) ->
                // A late addon must not move the viewer's own choice; a pick made since, here or in the player, does.
                val keep = if (pickedHere && picks == picksSeen) sources.getOrNull(sourceIndex) else null
                picksSeen = picks
                showSources(batch.sources, keep)
                sourcesLoaded = batch.complete || batch.sources.isNotEmpty()
            }
        }
    }

    private fun showSources(found: List<SourceOption>, keep: SourceOption?) {
        val focused = if (sheetOpen) sources.getOrNull(focus.index) else null
        sources = found
        sourceIndex = keep?.let { found.indexOfSame(it) }?.takeIf { it >= 0 }
            ?: chooseSource(found, data.sourcePicks.pickFor(titleId), currentRuntimeMs(), originalLanguage = details?.title?.originalLanguage)
        if (pickedHere && found.getOrNull(sourceIndex)?.pick?.exact != data.sourcePicks.pickFor(titleId)?.exact) pickedHere = false
        if (!sheetOpen) return
        if (found.isEmpty()) closeSheet()
        else focus.focus(SHEET, focused?.let { found.indexOfSame(it) }?.takeIf { it >= 0 } ?: sourceIndex)
    }

    /** Ids and positions shift as addons answer; the stream itself does not. */
    private fun List<SourceOption>.indexOfSame(source: SourceOption): Int =
        if (source.stream == null) indexOfFirst { it.id == source.id } else indexOfFirst { it.pick.exact == source.pick.exact }

    private fun follow(now: TitleWatch) {
        watch = now
        val p = now.progress ?: return
        val target = (p.season ?: return) to (p.episode ?: return)
        if (!isSeries || target == current) return
        current = target
        currentEpisodeName = episodes.firstOrNull { it.season == target.first && it.number == target.second }?.name
        loadSources()
    }

    /** A slower, preferred addon or a refresh changed the title while it is open. The language has its own flow. */
    private suspend fun applyMetadata(now: TitleMetadata) {
        val before = details ?: return
        details = before.copy(
            title = now.title.copy(
                ratings = now.title.ratings.mergeWith(before.title.ratings),
                originalLanguage = before.title.originalLanguage,
                originalLanguageInferred = before.title.originalLanguageInferred,
            ),
            // An addon that lists no episodes takes none away from the screen.
            seasons = now.seasons.ifEmpty { before.seasons },
        )
        if (!isSeries || now.seasons.isEmpty()) return
        val resumes = watch.progress?.let { p -> p.season?.let { s -> p.episode?.let { e -> s to e } } }
        val shown = season.takeIf { before.seasons.isNotEmpty() && it in now.seasons }
            ?: resumes?.first?.takeIf { it in now.seasons } ?: now.seasons.first()
        showEpisodes(shown, data.titles.episodes(titleId, shown))
        val target = current?.takeIf { it.first in now.seasons } ?: resumes ?: firstEpisodeOf(season, episodes.map { it.number })?.let { season to it.episode }
        val sameVideo = target == current && lookup?.videoId == data.titles.videoId(titleId, target?.first, target?.second)
        current = target
        if (target?.first == season) currentEpisodeName = episodes.firstOrNull { it.number == target.second }?.name
        if (!sameVideo) loadSources(keepPick = true)
    }

    private fun showEpisodes(shown: Int, list: List<Episode>) {
        val focused = if (focus.zoneId == EPISODES) episodes.getOrNull(focus.index)?.number else null
        val moved = shown != season || list.map { it.number } != episodes.map { it.number }
        season = shown
        episodes = list
        if (!moved) return
        if (focus.zoneId != EPISODES) focus.forget(EPISODES)
        else if (!focus.focus(EPISODES, list.indexOfFirst { it.number == focused }.coerceAtLeast(0))) focus.focus(BUTTONS, 0)
    }

    private fun applyOriginalLanguageState(state: OriginalLanguage) {
        val curDetails = details ?: return
        val nextLanguage = state.code
        val nextInferred = state.inferred
        val langChanged = nextLanguage != curDetails.title.originalLanguage
        if (langChanged || curDetails.title.originalLanguageInferred != nextInferred) {
            details = curDetails.copy(
                title = curDetails.title.copy(originalLanguage = nextLanguage, originalLanguageInferred = nextInferred),
            )
        }
        if (langChanged && sourcesLoaded && !pickedHere && sources.isNotEmpty()) {
            sourceIndex = chooseSource(sources, data.sourcePicks.pickFor(titleId), currentRuntimeMs(), originalLanguage = nextLanguage)
        }
    }

    init {
        scope.launch {
            val initialEpisode = data.titles.cachedResumeEpisode(titleId)
            var prefetched: SourceLookup? = when {
                titleId.startsWith("movie:") -> SourceLookup(null, null)
                initialEpisode != null -> SourceLookup(initialEpisode.first, initialEpisode.second)
                else -> null
            }
            val d = data.titles.details(titleId)
            if (d == null) { prefetched?.cancel(); return@launch nav.close(this@DetailsState) }
            details = d
            if (d.title.kind == TitleKind.Series && d.seasons.isNotEmpty()) {
                season = d.progress?.season ?: d.seasons.first()
                val progressEp = d.progress?.episode
                if (progressEp != null && !prefetched.isFor(season, progressEp)) {
                    prefetched?.cancel()
                    prefetched = SourceLookup(season, progressEp)
                }
                episodes = data.titles.episodes(titleId, season)
                val episode = progressEp ?: firstEpisodeOf(season, episodes.map { it.number })?.episode
                if (episode != null) {
                    current = season to episode
                    currentEpisodeName = episodes.firstOrNull { it.number == episode }?.name
                }
            }
            watch = TitleWatch(progress = d.progress)
            focus.focus(BUTTONS, 0)
            if (!prefetched.isFor(current?.first, current?.second)) { prefetched?.cancel(); prefetched = null }
            loadSources(prefetched)
            scope.launch {
                val enriched = try { data.titles.ratings(titleId) } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }
                val curDetails = details ?: return@launch
                if (enriched != null) {
                    val merged = curDetails.title.ratings.mergeWith(enriched)
                    if (merged != curDetails.title.ratings) {
                        details = curDetails.copy(title = curDetails.title.copy(ratings = merged))
                    }
                }
                val live = data.titles.cachedOriginalLanguageState(titleId)
                val fetchedLang = enriched?.originalLanguage
                when {
                    live != null -> applyOriginalLanguageState(live)
                    fetchedLang != null -> applyOriginalLanguageState(OriginalLanguage.Explicit(fetchedLang))
                }
            }
            scope.launch { loadCast() }
            scope.launch {
                data.titles.observeMetadata(titleId).collectIndexed { i, now ->
                    applyMetadata(now)
                    if (i > 0 && cast == null) loadCast()
                }
            }
            scope.launch {
                data.titles.observeOriginalLanguage(titleId).collect(::applyOriginalLanguageState)
            }
            data.titles.watch(titleId).collect(::follow)
        }
    }

    private suspend fun loadCast() {
        cast = try { data.titles.cast(titleId, null, null) } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }
            ?.takeIf { it.size > 0 }
    }

    fun episodeInProgress(): Int? = watch.progress?.takeIf { isSeries && it.season == season }?.episode
    fun episodeProgress(number: Int): WatchProgress? = watch.progress?.takeIf { isSeries && it.season == season && it.episode == number }
    fun isWatchedEpisode(number: Int): Boolean = EpisodeRef(season, number) in watch.watchedEpisodes

    private fun openSheet() {
        if (sources.isEmpty()) return
        sheetOpen = true; focus.trap = setOf(SHEET); focus.focus(SHEET, sourceIndex)
    }

    private fun closeSheet() {
        sheetOpen = false; focus.trap = null; focus.focus(BUTTONS, 1)
    }

    private fun openSeasonMenu() {
        val d = details ?: return
        if (d.seasons.isEmpty()) return
        menu.open(MenuModel("Season", d.seasons.map { MenuItem(seasonLabel(it)) }, selected = d.seasons.indexOf(season).coerceAtLeast(0)) { i ->
            scope.launch {
                season = d.seasons[i]
                episodes = data.titles.episodes(titleId, season)
                focus.forget(EPISODES)
                rowState.scrollToItem(0)
            }
        })
    }

    override fun onRemoteKey(key: RemoteKey): Boolean {
        if (key == RemoteKey.Back) {
            when { menu.isOpen -> menu.close(); sheetOpen -> closeSheet(); else -> return false }
            return true
        }
        return focus.handle(key)
    }
}

fun seasonLabel(season: Int): String = if (season == 0) "Specials" else "Season $season"
