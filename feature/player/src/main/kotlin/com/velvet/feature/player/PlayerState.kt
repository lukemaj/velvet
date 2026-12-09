package com.velvet.feature.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.velvet.core.model.StreamSource
import com.velvet.feature.api.EpisodeRef
import com.velvet.feature.api.PlaybackItem
import com.velvet.feature.api.PlaybackMoment
import com.velvet.feature.api.PlaybackReport
import com.velvet.feature.api.SkipSegment
import com.velvet.feature.api.SourceOption
import com.velvet.feature.api.VelvetData
import com.velvet.feature.api.autoplaySource
import com.velvet.feature.api.chooseSource
import com.velvet.feature.api.matchRefreshedSourceIndex
import com.velvet.feature.api.pick
import com.velvet.feature.api.stableIdentityOccurrence
import com.velvet.feature.api.catalogRuntimeMs
import com.velvet.feature.api.rankedSourceIndices
import com.velvet.feature.api.firstEpisodeOf
import com.velvet.feature.api.nextInSeason
import com.velvet.feature.api.seasonAfter
import com.velvet.ui.KeyTarget
import com.velvet.ui.MenuHost
import com.velvet.ui.MenuItem
import com.velvet.ui.MenuModel
import com.velvet.ui.RemoteKey
import com.velvet.ui.Zone
import com.velvet.ui.ZoneFocus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

interface PlayerNavigator {
    /** Removes that player from the stack, wherever it sits by now. */
    fun close(screen: KeyTarget)
    fun message(text: String)

    /** Replaces this player with the next episode's. */
    fun playNext(titleId: String, season: Int, episode: Int, sourceIndex: Int)
    fun notAvailable(what: String)
}

internal const val SKIP = "skip"
internal const val OPTIONS = "opts"
internal const val TIMELINE = "time"
const val HUD_HIDE_MS = 4_000L
const val PROGRESS_REPORT_MS = 10_000L

/** How long a torrent source the player chose itself may go without a picture before the next one is tried. */
const val NO_PICTURE_MS = 20_000L

/** How many sources the player tries by itself before it hands the choice to the viewer. */
const val SOURCE_TRIES = 3

/** How often a source that has shown no picture is looked at. */
const val WATCH_STEP_MS = 1_000L

/** How far apart two readings of a torrent's progress are taken. */
const val PROGRESS_STEP_MS = 5_000L
private const val SEEK_STEP_MS = 10_000L

/** The player as state: an engine, the HUD's visibility, and focus inside the HUD. */
class PlayerState(
    private val titleId: String,
    season: Int?,
    episode: Int?,
    private val initialSourceIndex: Int?,
    private val data: VelvetData,
    private val nav: PlayerNavigator,
    private val scope: CoroutineScope,
    private val deps: PlaybackDeps?,
    /**
     * For a series opened without an episode (the Home hero's Play): find the
     * episode in progress, or the first one, inside this screen's own scope so
     * leaving the screen cancels the lookup.
     */
    private val resumeSeries: Boolean = false,
    private val engines: EngineFactory = engineFactory(deps),
    /** True when sources that play through the streaming server cannot, because none is set. */
    private val serverMissing: () -> Boolean = { deps != null && deps.serverConfig() == null },
    /** The source handed in was picked by the viewer just now, on the title screen. It is theirs: nothing is tried in its place. */
    sourceChosenByViewer: Boolean = false,
    /**
     * This player continues the episode before it by itself. Whatever it tries
     * stays in the release that episode played, its binge group; when that has
     * nothing left the viewer chooses.
     */
    val continuesBinge: Boolean = false,
    /** Asks the streaming server how a torrent is coming along. Null when it cannot say. */
    private val torrentProgress: suspend (StreamSource.RemoteTorrent) -> TorrentProgress? = deps?.torrentProgress ?: { null },
    /** The source selected on Details, matched by stable identity against freshly fetched sources instead of a stale row index. */
    private val initialSource: SourceOption? = null,
    /** 0-based position of [initialSource] among entries sharing its stable identity. */
    private val initialSourceOccurrence: Int = 0,
    /** False when the navigator is stopped: the lookup may finish, but playback waits for [onStart]. */
    initiallyStarted: Boolean = true,
) : KeyTarget {
    private var season: Int? = season
    private var episode: Int? = episode

    var item by mutableStateOf<PlaybackItem?>(null)
        private set
    var engine by mutableStateOf<PlayerEngine?>(null)
        private set
    var sourceIndex by mutableIntStateOf(initialSourceIndex ?: 0)
        private set
    var audioIndex by mutableIntStateOf(0)
        private set
    var subtitleIndex by mutableIntStateOf(0)
        private set

    /** False once the HUD has faded: nothing of it is composed until a key brings it back. */
    var hudVisible by mutableStateOf(true)
        private set

    /** Position as the HUD shows it. Only written while the HUD is visible. */
    var shownPositionMs by mutableLongStateOf(0L)
        private set
    var segment by mutableStateOf<SkipSegment?>(null)
        private set

    /** Why playback cannot start, in words for the viewer. Null while it can. */
    var problem by mutableStateOf<String?>(null)
        private set

    val source: SourceOption? get() = item?.sources?.getOrNull(sourceIndex)
    val menu: MenuHost = MenuHost { focus }

    val focus: ZoneFocus = ZoneFocus(
        listOf(
            menu.zone,
            Zone(
                SKIP, count = { if (segment != null && !menu.isOpen) 1 else 0 },
                neighbors = { if (it == RemoteKey.Down) listOf(OPTIONS) else emptyList() },
                onAct = { skipSegment() },
            ),
            Zone(
                OPTIONS, count = { 4 },
                neighbors = { when (it) { RemoteKey.Up -> listOf(SKIP); RemoteKey.Down -> listOf(TIMELINE); else -> emptyList() } },
                onAct = { openOption(it) },
            ),
            Zone(
                TIMELINE, count = { 1 },
                neighbors = { if (it == RemoteKey.Up) listOf(OPTIONS) else emptyList() },
                onEdge = { key ->
                    when (key) {
                        RemoteKey.Left -> { seekBy(-SEEK_STEP_MS); true }
                        RemoteKey.Right -> { seekBy(SEEK_STEP_MS); true }
                        else -> false
                    }
                },
                onAct = { togglePlay() },
            ),
        ),
        start = TIMELINE,
    )

    private var hideJob: Job? = null
    private var wasInSegment = false
    private var advancing = false
    private var lastProgressReportMs = 0L

    /** True between a Started report and the Stopped or Finished that ends it. */
    private var sessionOpen = false

    // Whether any engine of the open play has shown a picture.
    private var shownInThisPlay = false

    // An engine's first picture comes after its last report as often as not. It is noted
    // whenever a report goes out and before an engine is let go, so a picture shown just
    // before a source switch still counts for the play.
    private fun notePicture() {
        if (engine?.hasPlayed == true) {
            everShown = true
            if (sessionOpen) shownInThisPlay = true
        }
        noteLength()
    }

    // A picture has been shown on this screen, by any engine, in any of its plays. From then
    // on the play is under way and every engine carries it on; until then an engine opens it.
    private var everShown = false

    // The length measured by the last source that showed a picture.
    private var measuredMs = 0L

    private fun noteLength() {
        val e = engine ?: return
        if (e.hasPlayed && e.measuredDurationMs > 0L) measuredMs = e.measuredDurationMs
    }

    /**
     * The length of what is playing. The play owns it, not the engine: it is
     * the length measured by the last source that showed a picture, and a
     * source that is still loading, which knows only the catalog's runtime or
     * nothing, never replaces it. The catalog's runtime stands only until
     * something has been measured.
     */
    val durationMs: Long
        get() = engine?.takeIf { it.hasPlayed }?.measuredDurationMs?.takeIf { it > 0L }
            ?: measuredMs.takeIf { it > 0L }
            ?: item?.durationMs?.takeIf { it > 0L }
            ?: 0L

    // The length a jump is held within: one that was measured, by the play or with the record
    // it started from. Zero when there is none, and never the catalog's runtime.
    private val measuredBoundMs: Long
        get() = engine?.takeIf { it.hasPlayed }?.measuredDurationMs?.takeIf { it > 0L }
            ?: measuredMs.takeIf { it > 0L }
            ?: handedIn.measuredMs.takeIf { it > 0L }
            ?: 0L

    private fun report(moment: PlaybackMoment, seeked: Boolean = false) {
        val e = engine ?: return
        // Before a play is open there is nothing to pause, resume or stop.
        if (moment != PlaybackMoment.Started && !sessionOpen) return
        when (moment) {
            PlaybackMoment.Started -> {
                sessionOpen = true
                shownInThisPlay = false
            }
            PlaybackMoment.Stopped, PlaybackMoment.Finished -> sessionOpen = false
            else -> Unit
        }
        if (e.hasPlayed) {
            shownInThisPlay = true
            everShown = true
        }
        noteLength()
        lastProgressReportMs = positionMs
        data.playback.report(PlaybackReport(titleId, season, episode, moment, lastProgressReportMs, durationMs, seeked, played = shownInThisPlay))
    }

    /** False between the app leaving the screen and coming back. Nothing starts playing then. */
    private var started = initiallyStarted
    private var released = false
    private var loadJob: Job? = null
    private var startWhenVisible: SavedPosition? = null

    /**
     * Where the play stands while the current engine has shown no picture: the
     * account's position when the title was opened, the place the first engine
     * chose, the spot the viewer was at when the source was switched, or a jump
     * made since. It is the play's position until a picture is up.
     */
    private var handedIn = SavedPosition(0L, 0L)

    // The current engine is the one that opened the play.
    private var opensPlay = false

    /**
     * Where the play is. The play owns this, as it owns its length: an engine
     * is asked only once it has shown a picture. One that is still loading knows
     * where it was told to start, may bound that by a stream that is shorter
     * than the play was, and may read a record of its own a moment later; none
     * of that is where the viewer is.
     */
    val positionMs: Long get() = engine?.takeIf { it.hasPlayed }?.positionMs() ?: handedIn.positionMs

    /**
     * Where the engine that replaces the current one starts. An engine that has
     * not shown a picture yet stands where it was told to start, which after a
     * source switch is no longer where the title was opened.
     */
    private fun carried(): SavedPosition =
        carriedPosition(engine?.positionMs(), engine?.hasPlayed == true, handedIn, System.currentTimeMillis())

    // A jump the viewer makes while the source still loads is where they want to be. The engine
    // has shown nothing, so it is not asked where the viewer is; the jump is kept here, and
    // an engine that replaces this one starts from it.
    private fun jumped(e: PlayerEngine, toMs: Long) {
        if (e.hasPlayed) return
        handedIn = SavedPosition(toMs, System.currentTimeMillis(), measuredMs = handedIn.measuredMs, byViewer = true)
    }

    private var announceJob: Job? = null

    /**
     * Tells the data layer a new engine is playing, once that engine knows where
     * it starts: it may pick a newer position this TV holds over the one handed
     * in, and the report must carry the place playback really begins. A source
     * switch stays inside the play that is already open, as a jump; only the
     * first engine, or the one after a stop, opens a new play.
     */
    private fun announce(started: PlayerEngine) {
        announceJob?.cancel()
        announceJob = scope.launch {
            val chosen = started.awaitStart()
            if (engine !== started) return@launch
            // Where this engine really starts, which may be a newer spot this TV holds than the
            // account's. An engine that replaces it before any picture starts there too, not
            // back at the older one. Only the engine that opens the play has that choice: one
            // that carries the play on was told where it is. And a jump the viewer made while
            // it was choosing stands.
            // The place it chose is as old as the record it came from. Only a jump the viewer
            // makes is of now; a choice stamped now would outrank the record another source
            // has for this video, and send the viewer who picks that source back to the start.
            if (opensPlay && !handedIn.byViewer) handedIn = SavedPosition(chosen, started.startRecordAtMs, measuredMs = started.startMeasuredMs)
            if (sessionOpen) report(PlaybackMoment.Progress, seeked = true) else report(PlaybackMoment.Started)
        }
    }

    /** Why nothing is playing, whichever side it came from: the data, the server setting, or the player. */
    val failure: String? get() = problem ?: engine?.error?.let { "This source could not be played.\n$it" }

    /**
     * Progress goes out every [PROGRESS_REPORT_MS] of playback, from whichever
     * poll is running, and at once when the play's first picture is seen: until
     * that report the data layer keeps the play to itself.
     */
    private fun reportProgressIfDue(positionMs: Long) {
        val firstPicture = sessionOpen && !shownInThisPlay && engine?.hasPlayed == true
        if (firstPicture || kotlin.math.abs(positionMs - lastProgressReportMs) >= PROGRESS_REPORT_MS) report(PlaybackMoment.Progress)
    }

    init {
        loadJob = scope.launch {
            if (resumeSeries && this@PlayerState.season == null) {
                val details = data.titles.details(titleId)
                if (released || !isActive) return@launch
                val first = details?.seasons?.firstOrNull()
                val start = details?.progress?.let { p -> if (p.season != null && p.episode != null) EpisodeRef(p.season!!, p.episode!!) else null }
                    ?: first?.let { firstEpisodeOf(it, data.titles.episodes(titleId, it).map { e -> e.number }) }
                if (released || !isActive) return@launch
                this@PlayerState.season = start?.season
                this@PlayerState.episode = start?.episode
            }
            val loaded = data.titles.playback(titleId, this@PlayerState.season, this@PlayerState.episode)
            if (released || !isActive) return@launch
            if (loaded == null) {
                // A launcher card or link for a title the account no longer has.
                nav.message("This title is no longer available")
                return@launch nav.close(this@PlayerState)
            }
            item = loaded
            // Resolve the handed-in source by stable identity against freshly fetched sources
            // (or fall back to normal ranking), never a stale row index from Details.
            val runtimeMs = catalogRuntimeMs(loaded.title, loaded.episode)
            sourceIndex = when {
                initialSource != null -> matchRefreshedSourceIndex(initialSource, loaded.sources, runtimeMs, initialSourceOccurrence)
                initialSourceIndex != null -> initialSourceIndex
                else -> chooseSource(loaded.sources, data.sourcePicks.pickFor(titleId), runtimeMs)
            }.coerceIn(0, maxOf(0, loaded.sources.size - 1))
            problem = loaded.problem
            if (problem != null) return@launch
            if (continuesBinge) bingeGroup = loaded.sources.getOrNull(sourceIndex)?.bingeGroup
            val from = SavedPosition(loaded.startPositionMs, loaded.startPositionAtMs, measuredMs = loaded.startMeasuredMs)
            handedIn = from
            if (!started) {
                // The lookup finished after the viewer left for the launcher. Playing now
                // would be sound from a screen nobody sees; wait until the app is back.
                startWhenVisible = from
                return@launch
            }
            begin(loaded, from)
        }
    }

    private fun begin(loaded: PlaybackItem, from: SavedPosition) {
        startEngine(loaded, from)
        if (problem != null) return
        engine?.let(::announce)
        watchForPicture()
        refresh()
        focus.focus(restZone())
        armHide()
    }

    // The sources this player has started by itself, in the order it tried them.
    private val triedByItself = mutableListOf<Int>()

    // A source the viewer picked, on the title screen or in the list here, is theirs: nothing
    // is tried in its place. A choice remembered from another day is only where to begin.
    private var viewerChose = sourceChosenByViewer
    private var pictureJob: Job? = null

    /** True once the source playing is the viewer's own pick, which the player then keeps to. */
    val keepsToViewersSource: Boolean get() = viewerChose

    // For a player that continues a binge: the group its sources must share. Null otherwise.
    private var bingeGroup: String? = null

    // Direct URLs can carry short-lived tokens; at most one automatic re-resolution per play.
    private var autoRefreshedDirect = false
    private val failedDirectUrls = mutableSetOf<String>()
    private var refreshJob: Job? = null
    private var pendingRefresh: PendingRefresh? = null

    private data class PendingRefresh(
        val wanted: SourceOption,
        val preferredOccurrence: Int,
        val failedUrl: String?,
        val fromAutoFallback: Boolean,
        val from: SavedPosition,
        val paused: Boolean,
    )

    /**
     * Watches a source the player chose itself until it shows a picture, and
     * gives it up for the next best one when it will not: up to [SOURCE_TRIES]
     * in all, then the list is put in front of the viewer.
     *
     * A source that fails outright, a stream the TV cannot decode for one, is
     * given up at once. A torrent that has shown nothing after [NO_PICTURE_MS]
     * is given up if it is going nowhere: no peers, or nothing downloaded over
     * the last [PROGRESS_STEP_MS]. One that is downloading is left to it, and
     * looked at again every [PROGRESS_STEP_MS], until the engine's own limit
     * fails it. When the server cannot say how the torrent is doing, the time
     * alone decides. A directly served source has no swarm to wait for and is
     * not hurried; only its failure counts.
     */
    private fun watchForPicture() {
        pictureJob?.cancel()
        val watched = engine ?: return
        if (viewerChose) return
        val torrent = source?.stream as? StreamSource.RemoteTorrent
        pictureJob = scope.launch {
            var waitedMs = 0L
            var before: TorrentProgress? = null
            // What the latest reading said. It stands until the next one.
            var goingNowhere = false
            while (true) {
                delay(WATCH_STEP_MS)
                waitedMs += WATCH_STEP_MS
                // Away from the screen nothing is tried; coming back starts the stream and this watch again.
                if (engine !== watched || watched.hasPlayed || viewerChose || !started) return@launch
                // With a menu open nothing changes under the viewer's hands: the decision to
                // switch waits until it is closed, and a source picked there ends this watch.
                // The readings go on meanwhile, so the decision is made on fresh ones.
                val mayDecide = !menu.isOpen
                if (watched.error != null) {
                    if (mayDecide) break else continue
                }
                if (torrent == null) continue
                // A reading one step before the first decision, to measure progress against.
                if (waitedMs == NO_PICTURE_MS - PROGRESS_STEP_MS) before = torrentProgress(torrent)
                if (waitedMs >= NO_PICTURE_MS && (waitedMs - NO_PICTURE_MS) % PROGRESS_STEP_MS == 0L) {
                    val now = torrentProgress(torrent)
                    if (engine !== watched || watched.hasPlayed || viewerChose || !started) return@launch
                    val earlier = before
                    goingNowhere = !(now != null && earlier != null && now.peers > 0 && now.downloadedBytes > earlier.downloadedBytes)
                    before = now
                }
                if (goingNowhere && !menu.isOpen) break
            }
            tryNextSource()
        }
    }

    // The sources the player may still try by itself, best first.
    private fun untried(loaded: PlaybackItem, withinGroup: Boolean): List<Int> =
        rankedSourceIndices(loaded.sources, catalogRuntimeMs(loaded.title, loaded.episode)).filter { it !in triedByItself && (!withinGroup || bingeGroup == null || loaded.sources[it].bingeGroup == bingeGroup) }

    // [mayTryAnother] is false for a source the viewer picked: when that one fails nothing is
    // tried in its place, and the list is shown.
    private fun tryNextSource(mayTryAnother: Boolean = true) {
        val loaded = item ?: return
        val failedDirectUrl = (loaded.sources.getOrNull(sourceIndex)?.stream as? StreamSource.DirectHttp)?.url
        if (failedDirectUrl != null) {
            failedDirectUrls += failedDirectUrl
            data.titles.invalidateSources(titleId, season, episode)
        }
        if (sourceIndex !in triedByItself) triedByItself += sourceIndex
        val next = untried(loaded, withinGroup = true).firstOrNull()
        if (!mayTryAnother || next == null || triedByItself.size >= SOURCE_TRIES) {
            if (mayTryAnother && next == null && failedDirectUrl != null && !autoRefreshedDirect) {
                autoRefreshedDirect = true
                val wanted = loaded.sources[sourceIndex]
                refreshFailedDirectSource(
                    loaded = loaded,
                    wanted = wanted,
                    preferredOccurrence = stableIdentityOccurrence(loaded.sources, sourceIndex),
                    failedUrl = failedDirectUrl,
                    fromAutoFallback = true,
                    from = carried(),
                    paused = viewerPaused,
                )
                return
            }
            giveUpOnSources(loaded)
            return
        }
        nav.message("Trying another source")
        // Not remembered as the viewer's choice: it is not one.
        val from = carried()
        // A viewer who pressed Pause while the source was loading wants it paused. The source
        // changed without their doing; what they asked for did not. An engine that stopped
        // itself, having failed or run out of time, is not a viewer who paused.
        val paused = viewerPaused
        sourceIndex = next
        audioIndex = 0
        startEngine(loaded, from)
        if (problem != null) return
        if (paused && engine?.playing == true) engine?.togglePlay()
        engine?.let(::announce)
        watchForPicture()
        refresh()
    }

    private fun giveUpOnSources(loaded: PlaybackItem) {
        // The play that was open ends here, as it does for any source that cannot start.
        notePicture()
        if (sessionOpen) report(PlaybackMoment.Stopped)
        announceJob?.cancel()
        engine?.release()
        engine = null
        problem = if (triedByItself.size > 1) "None of the ${triedByItself.size} sources tried would start. Choose another one." else "This source would not start."
        hudVisible = true
        hideJob?.cancel()
        // The list, on the source to try next: the best one not tried yet, from any
        // release now that the viewer chooses. With nothing else left it is on the source
        // that failed, which OK starts again.
        if (loaded.sources.isNotEmpty()) openSourceList(untried(loaded, withinGroup = false).firstOrNull() ?: sourceIndex)
    }

    private fun refreshFailedDirectSource(
        loaded: PlaybackItem,
        wanted: SourceOption,
        preferredOccurrence: Int,
        failedUrl: String?,
        fromAutoFallback: Boolean,
        from: SavedPosition,
        paused: Boolean,
    ) {
        val pending = PendingRefresh(wanted, preferredOccurrence, failedUrl, fromAutoFallback, from, paused)
        pendingRefresh = pending
        refreshJob?.cancel()
        if (!started) return
        refreshJob = scope.launch {
            val fresh = data.titles.refreshSources(titleId, season, episode)
            if (released || !started || !isActive) return@launch
            pendingRefresh = null
            val updated = if (fresh.isNotEmpty()) loaded.copy(sources = fresh) else loaded
            item = updated
            if (fresh.isEmpty()) {
                if (failedUrl != null) data.titles.invalidateSources(titleId, season, episode)
                if (fromAutoFallback) {
                    giveUpOnSources(updated)
                } else {
                    val fallbackIdx = matchRefreshedSourceIndex(wanted, updated.sources, catalogRuntimeMs(updated.title, updated.episode), preferredOccurrence)
                    if (fallbackIdx >= 0) startPickedSource(updated, fallbackIdx, from, paused = false) else giveUpOnSources(updated)
                }
                return@launch
            }
            val chosenIndex = matchRefreshedSourceIndex(wanted, fresh, catalogRuntimeMs(updated.title, updated.episode), preferredOccurrence)
            val freshUrl = (fresh.getOrNull(chosenIndex)?.stream as? StreamSource.DirectHttp)?.url
            val stillFailedUrl = freshUrl != null && (freshUrl == failedUrl || freshUrl in failedDirectUrls)
            if (stillFailedUrl) {
                // Never leave a just-failed direct URL cached for a later reopen or retry.
                data.titles.invalidateSources(titleId, season, episode)
            }
            if (fromAutoFallback && stillFailedUrl) {
                // Addon returned the same failing URL; stop automatic retries and let the viewer retry manually.
                sourceIndex = chosenIndex
                giveUpOnSources(updated)
                return@launch
            }
            if (fromAutoFallback) {
                triedByItself.clear()
                sourceIndex = chosenIndex
                audioIndex = 0
                startEngine(updated, from)
                if (problem != null) return@launch
                if (paused && engine?.playing == true) engine?.togglePlay()
                engine?.let(::announce)
                watchForPicture()
                refresh()
            } else {
                startPickedSource(updated, chosenIndex, from, paused = false)
            }
        }
    }

    private fun startPickedSource(loaded: PlaybackItem, i: Int, from: SavedPosition, paused: Boolean) {
        viewerPaused = paused
        sourceIndex = i
        loaded.sources.getOrNull(i)?.let { data.sourcePicks.remember(titleId, it.pick) }
        audioIndex = 0
        startEngine(loaded, from)
        if (problem == null) engine?.let(::announce)
        refresh()
        // The controls fade once this source's picture is up, as after any start. A pick made
        // from the failure screen comes here with nothing else left to start that.
        armHide()
    }

    // An engine opens the play for as long as no picture has been shown: it may find a newer
    // place on this TV, and starts a title that was at its end over. Once a picture has been
    // shown the play is under way, and every engine after that carries it on from exactly
    // where it is, whichever screen the viewer picked its source on.
    private fun startEngine(loaded: PlaybackItem, from: SavedPosition) {
        if (released || !started || !scope.isActive) return
        notePicture()
        // Where the play stands is kept here whatever comes of this start: a source that
        // cannot even be tried leaves the failure screen, and the play is still where it was.
        handedIn = from
        val stream = loaded.sources.getOrNull(sourceIndex)?.stream
        if (stream is StreamSource.RemoteTorrent && serverMissing()) {
            // This source plays through the streaming server, and none is set. Nothing will
            // play, so the play that is open ends here; it is finished while the engine that
            // played it can still say where it stopped.
            if (sessionOpen) report(PlaybackMoment.Stopped)
            engine?.release()
            engine = null
            problem = "This source needs your streaming server. Set its address in Settings, then play again."
            return
        }
        engine?.release()
        problem = null
        val key = listOfNotNull(titleId, season, episode).joinToString(":")
        // A jump the viewer made is where they asked to be. It is not a record to be weighed
        // against this TV's, nor a resume point to be dropped for being a few seconds in.
        opensPlay = !everShown && !from.byViewer
        val start = if (opensPlay) EngineStart.Opening(from) else EngineStart.Continuing(from.positionMs)
        engine = engines.create(key, stream, loaded, start, subtitleIndex > 0, scope)
    }

    private fun restZone(): String = if (segment != null) SKIP else TIMELINE

    /** Reads the engine into what the HUD draws. Called once a second while it shows. */
    fun refresh() {
        val e = engine ?: return
        val pos = positionMs
        shownPositionMs = pos
        val now = activeSegment(pos, item?.skipSegments.orEmpty())
        if (now != segment) {
            segment = now
            if (now == null && focus.zoneId == SKIP) focus.focus(TIMELINE)
        }
        wasInSegment = now != null
        if (e.ended) onEnded() else if (e.playing) reportProgressIfDue(pos)
    }

    /**
     * The hidden HUD's look at playback. Returns how long to wait before the
     * next one. Writes no state unless playback ended or a skip segment began.
     */
    fun hiddenPoll(): Long {
        val e = engine ?: return HIDDEN_POLL_MS
        val pos = positionMs
        val segments = item?.skipSegments.orEmpty()
        if (e.ended) {
            onEnded()
            return HIDDEN_POLL_MS
        }
        reportProgressIfDue(pos)
        val inSegment = activeSegment(pos, segments) != null
        if (inSegment && !wasInSegment) wake()
        wasInSegment = inSegment
        return hiddenPollDelayMs(pos, segments)
    }

    private fun onEnded() {
        if (advancing) return
        // A stream that ends without ever having shown a picture did not play: the title is
        // not finished and the next episode is not due. It is a source that failed.
        // That goes for the engine that ended, whatever an earlier source of the play showed:
        // a shorter cut switched to past its end has shown nothing of itself.
        if (engine?.hasPlayed != true) {
            pictureJob?.cancel()
            tryNextSource(mayTryAnother = !viewerChose)
            return
        }
        report(PlaybackMoment.Finished)
        afterTheEnd()
    }

    // What follows the end of a title: the next episode of the same release, or leaving.
    private fun afterTheEnd() {
        advancing = true
        val loaded = item
        val played = source
        val s = season
        val ep = episode
        if (loaded == null || played == null || s == null || ep == null) return nav.close(this)
        scope.launch {
            val current = EpisodeRef(s, ep)
            // The real successor: the next number this season has, else the next season's first.
            val next = nextInSeason(current, data.titles.episodes(titleId, s).map { it.number })
                ?: seasonAfter(current, data.titles.details(titleId)?.seasons.orEmpty())
                    ?.let { following -> firstEpisodeOf(following, data.titles.episodes(titleId, following).map { it.number }) }
            val candidates = if (next != null) data.titles.sources(titleId, next.season, next.episode) else emptyList()
            val pick = if (next != null) autoplaySource(played, candidates) else null
            // Autoplay only continues the same binge group; otherwise the viewer chooses.
            // And only in front of a viewer: if the app left the screen while the next episode
            // was looked up, nothing starts playing behind the launcher.
            if (next != null && pick != null && started) nav.playNext(titleId, next.season, next.episode, candidates.indexOf(pick)) else nav.close(this@PlayerState)
        }
    }

    private fun armHide() {
        hideJob?.cancel()
        hideJob = scope.launch {
            while (true) {
                delay(HUD_HIDE_MS)
                // Paused playback, an open menu, and a stream that is still loading keep the
                // HUD up: a hidden HUD over a picture that has not started is a blank screen.
                // Ready is not a picture either: the controls go only once a frame is on screen.
                if (engine?.playing == true && engine?.buffering != true && engine?.hasPlayed == true && !menu.isOpen) break
            }
            hudVisible = false
        }
    }

    private fun wake() {
        refresh()
        hudVisible = true
        focus.focus(restZone())
        armHide()
    }

    // The viewer's own Pause, as opposed to an engine that stopped playing by itself.
    private var viewerPaused = false

    private fun togglePlay() {
        val e = engine ?: return
        e.togglePlay()
        viewerPaused = !e.playing
        report(if (e.playing) PlaybackMoment.Resumed else PlaybackMoment.Paused)
        refresh()
        armHide()
    }

    private fun seekBy(deltaMs: Long) {
        val e = engine ?: return
        // Bounded by a length that was measured: the play's, or the one that came with the
        // record it started from. A catalog's runtime is no bound, it can be a quarter of an
        // hour short; and with nothing measured yet there is no bound until the stream says.
        val length = measuredBoundMs
        val target = (positionMs + deltaMs).coerceAtLeast(0L).let { if (length > 0L) it.coerceAtMost(length) else it }
        e.seekTo(target)
        jumped(e, target)
        report(PlaybackMoment.Progress, seeked = true)
        refresh()
    }

    private fun skipSegment() {
        val s = segment ?: return
        engine?.seekTo(s.endMs)
        engine?.let { jumped(it, s.endMs) }
        report(PlaybackMoment.Progress, seeked = true)
        refresh()
        focus.focus(TIMELINE)
    }

    private fun openOption(i: Int) {
        val loaded = item ?: return
        when (i) {
            0 -> if (loaded.audioTracks.isEmpty()) nav.notAvailable("Choosing an audio track") else menu.open(MenuModel("Audio", loaded.audioTracks.mapIndexed { n, t ->
                // The first track is the source's own; only it can need decoding on the TV.
                MenuItem(t.label, if (n == 0) source?.audio ?: t.detail else t.detail, if (n == 0 && source?.decodesToPcm == true) pcmBadge(source!!).first else null)
            }, audioIndex) { audioIndex = it })
            1 -> menu.open(MenuModel("Subtitles", loaded.subtitleTracks.map { MenuItem(it.label, it.detail) }, subtitleIndex) {
                subtitleIndex = it
                engine?.setSubtitlesEnabled(it > 0)
            })
            2 -> openSourceList(sourceIndex)
            else -> nav.notAvailable("Cast")
        }
    }

    // The tick stays on the source that is current; [highlighted] is only where focus starts.
    private fun openSourceList(highlighted: Int) {
        val loaded = item ?: return
        menu.open(MenuModel("Source", loaded.sources.map { s ->
            MenuItem(joined(s.quality, s.dynamicRange), joined(s.audio, s.sizeLabel, s.addonName), if (s.decodesToPcm) pcmBadge(s).first else null)
        }, selected = sourceIndex, focused = highlighted) { pickSource(it) })
    }

    private fun pickSource(i: Int) {
        val loaded = item ?: return
        // Confirming a source in the list makes it the viewer's, the one already playing or
        // loading included: from here on nothing is tried in its place.
        viewerChose = true
        pictureJob?.cancel()
        refreshJob?.cancel()
        pendingRefresh = null
        // The same source again, while it is playing or still loading, changes nothing else.
        // One that has failed or was given up is started afresh.
        if (i == sourceIndex && engine != null && failure == null) return
        // Retrying a failed direct URL always re-resolves streams from the addon in case its token expired.
        val picked = loaded.sources.getOrNull(i)
        val pickedDirect = picked?.stream as? StreamSource.DirectHttp
        if (picked != null && pickedDirect != null && (pickedDirect.url in failedDirectUrls || (i == sourceIndex && engine?.error != null))) {
            failedDirectUrls += pickedDirect.url
            data.titles.invalidateSources(titleId, season, episode)
            refreshFailedDirectSource(
                loaded = loaded,
                wanted = picked,
                preferredOccurrence = stableIdentityOccurrence(loaded.sources, i),
                failedUrl = pickedDirect.url,
                fromAutoFallback = false,
                from = carried(),
                paused = false,
            )
            return
        }
        // The spot the viewer is at now is newer than anything stored for the other source.
        // A source that never started has no such spot: the saved position still stands.
        val from = carried()
        startPickedSource(loaded, i, from, paused = false)
    }

    override fun onRemoteKey(key: RemoteKey): Boolean {
        if (failure != null || item == null) {
            // Nothing is playing. The only things on screen are the message and, when there
            // are other sources, the button that lists them: OK opens that list, Back leaves.
            if (key == RemoteKey.Back) {
                if (!menu.isOpen) return false
                menu.close()
                return true
            }
            if (menu.isOpen) return focus.handle(key)
            if (key == RemoteKey.Enter && canChooseSource) openSourceList(sourceIndex)
            return true
        }
        // Play only plays and Pause only pauses; the combined key toggles.
        val playing = engine?.playing == true
        val transport = when (key) {
            RemoteKey.PlayPause -> true
            RemoteKey.Play -> !playing
            RemoteKey.Pause -> playing
            else -> null
        }
        if (transport != null) {
            if (transport) togglePlay()
            if (!hudVisible) wake()
            return true
        }
        if (key == RemoteKey.FastForward || key == RemoteKey.Rewind) {
            if (!hudVisible) wake()
            seekBy(if (key == RemoteKey.FastForward) SEEK_STEP_MS else -SEEK_STEP_MS)
            armHide()
            return true
        }
        if (!hudVisible) {
            // Back leaves the player; any other key only brings the HUD back.
            if (key == RemoteKey.Back) return false
            wake()
            return true
        }
        armHide()
        if (key == RemoteKey.Back) {
            if (menu.isOpen) { menu.close(); return true }
            return false
        }
        return focus.handle(key)
    }

    /** Whether the failure screen can offer the source list: to choose another one, or to try the only one again. */
    val canChooseSource: Boolean get() = (item?.sources?.size ?: 0) > 0

    /** What the failure screen's one button says. */
    val chooseSourceLabel: String get() = if ((item?.sources?.size ?: 0) > 1) "Choose another source" else "Try this source again"

    private var stoppedAt: SavedPosition? = null
    private var endedWhileLeaving = false

    fun onStop() {
        started = false
        pictureJob?.cancel()
        val wasRefreshing = refreshJob?.isActive == true
        refreshJob?.cancel()
        refreshJob = null
        if (!wasRefreshing) pendingRefresh = null
        val e = engine ?: return
        val failedDirectUrl = (source?.stream as? StreamSource.DirectHttp)?.url
        if (e.error != null && failedDirectUrl != null) {
            failedDirectUrls += failedDirectUrl
            data.titles.invalidateSources(titleId, season, episode)
        }
        stoppedAt = carried()
        // The stream had played to its end, and the app was left before that was acted on.
        // The stop reported below settles the title where it stands, at its end.
        val length = e.measuredDurationMs
        endedWhileLeaving = e.hasPlayed && (e.ended || (length > 0L && e.positionMs() >= length))
        announceJob?.cancel()
        if (sessionOpen) report(PlaybackMoment.Stopped)
        e.onStop()
        hudVisible = true
        hideJob?.cancel()
    }

    /** The app is visible again. A real stream was torn down in [onStop] and starts over where it stopped. */
    fun onStart() {
        started = true
        val loaded = item ?: return
        startWhenVisible?.let { from ->
            startWhenVisible = null
            return begin(loaded, from)
        }
        pendingRefresh?.let { pending ->
            pendingRefresh = null
            stoppedAt = null
            refreshFailedDirectSource(
                loaded = loaded,
                wanted = pending.wanted,
                preferredOccurrence = pending.preferredOccurrence,
                failedUrl = pending.failedUrl,
                fromAutoFallback = pending.fromAutoFallback,
                from = pending.from,
                paused = false,
            )
            return
        }
        val from = stoppedAt ?: return
        stoppedAt = null
        if (endedWhileLeaving) {
            // Nothing is left to play. Starting the stream over at its end would only end it
            // again without a picture, which reads as a source that failed. The title was
            // finished: go on as after any end.
            endedWhileLeaving = false
            if (!advancing) afterTheEnd()
            return
        }
        if (engine?.endsOnStop == true) {
            startEngine(loaded, from)
            // The stream starts over playing. A Pause from before the app was left is over.
            viewerPaused = false
            if (problem == null) engine?.let(::announce)
            watchForPicture()
        }
        refresh()
        // The HUD came back up while the app was away; let it fade again.
        armHide()
    }

    fun release() {
        released = true
        loadJob?.cancel()
        loadJob = null
        hideJob?.cancel()
        announceJob?.cancel()
        pictureJob?.cancel()
        refreshJob?.cancel()
        pendingRefresh = null
        val failedDirectUrl = (source?.stream as? StreamSource.DirectHttp)?.url
        if (engine?.error != null && failedDirectUrl != null) {
            failedDirectUrls += failedDirectUrl
            data.titles.invalidateSources(titleId, season, episode)
        }
        // Leaving the player. A finished title already said so, and a stopped app already reported.
        if (sessionOpen) report(PlaybackMoment.Stopped)
        engine?.release()
        engine = null
    }
}

private fun joined(vararg parts: String): String = parts.filter { it.isNotBlank() }.joinToString(" · ")
