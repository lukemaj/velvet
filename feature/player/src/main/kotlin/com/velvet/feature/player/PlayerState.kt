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
import com.velvet.feature.api.nextEpisode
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
import kotlinx.coroutines.launch

interface PlayerNavigator {
    fun back()

    /** Replaces this player with the next episode's. */
    fun playNext(titleId: String, season: Int, episode: Int, sourceIndex: Int)
    fun notAvailable(what: String)
}

internal const val SKIP = "skip"
internal const val OPTIONS = "opts"
internal const val TIMELINE = "time"
const val HUD_HIDE_MS = 4_000L
const val PROGRESS_REPORT_MS = 10_000L
private const val SEEK_STEP_MS = 10_000L

/** The player as state: an engine, the HUD's visibility, and focus inside the HUD. */
class PlayerState(
    private val titleId: String,
    private val season: Int?,
    private val episode: Int?,
    initialSourceIndex: Int,
    private val data: VelvetData,
    private val nav: PlayerNavigator,
    private val scope: CoroutineScope,
    private val deps: PlaybackDeps?,
) : KeyTarget {
    var item by mutableStateOf<PlaybackItem?>(null)
        private set
    var engine by mutableStateOf<PlayerEngine?>(null)
        private set
    var sourceIndex by mutableIntStateOf(initialSourceIndex)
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

    private fun report(moment: PlaybackMoment) {
        val e = engine ?: return
        lastProgressReportMs = e.positionMs()
        data.playback.report(PlaybackReport(titleId, season, episode, moment, lastProgressReportMs, e.durationMs))
    }

    /** Progress goes out every [PROGRESS_REPORT_MS] of playback, from whichever poll is running. */
    private fun reportProgressIfDue(positionMs: Long) {
        if (kotlin.math.abs(positionMs - lastProgressReportMs) >= PROGRESS_REPORT_MS) report(PlaybackMoment.Progress)
    }

    init {
        scope.launch {
            val loaded = data.titles.playback(titleId, season, episode) ?: return@launch nav.back()
            item = loaded
            sourceIndex = sourceIndex.coerceIn(0, maxOf(0, loaded.sources.size - 1))
            problem = loaded.problem
            if (problem != null) return@launch
            startEngine(loaded, loaded.startPositionMs)
            if (problem != null) return@launch
            report(PlaybackMoment.Started)
            refresh()
            focus.focus(restZone())
            armHide()
        }
    }

    private fun startEngine(loaded: PlaybackItem, positionMs: Long) {
        engine?.release()
        val stream = loaded.sources.getOrNull(sourceIndex)?.stream
        if (stream is StreamSource.RemoteTorrent && deps != null && deps.serverConfig() == null) {
            // This source plays through the streaming server, and none is set.
            engine = null
            problem = "This source needs your streaming server. Set its address in Settings, then play again."
            return
        }
        problem = null
        engine = if (stream != null && deps != null) {
            val key = listOfNotNull(titleId, season, episode).joinToString(":")
            ControllerEngine(deps, key, stream, loaded.durationMs, subtitlesEnabled = subtitleIndex > 0, scope = scope, accountPositionMs = positionMs)
        } else {
            PreviewEngine(loaded.durationMs, positionMs)
        }
    }

    private fun restZone(): String = if (segment != null) SKIP else TIMELINE

    /** Reads the engine into what the HUD draws. Called once a second while it shows. */
    fun refresh() {
        val e = engine ?: return
        val pos = e.positionMs()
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
        val pos = e.positionMs()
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
        advancing = true
        report(PlaybackMoment.Finished)
        val loaded = item
        val played = source
        val s = season
        val ep = episode
        if (loaded == null || played == null || s == null || ep == null) return nav.back()
        scope.launch {
            val seasons = data.titles.details(titleId)?.seasons.orEmpty()
            val next = nextEpisode(EpisodeRef(s, ep), data.titles.episodes(titleId, s).size, seasons)
            val candidates = if (next != null) data.titles.sources(titleId, next.season, next.episode) else emptyList()
            val pick = if (next != null) autoplaySource(played, candidates) else null
            // Autoplay only continues the same binge group; otherwise the viewer chooses.
            if (next != null && pick != null) nav.playNext(titleId, next.season, next.episode, candidates.indexOf(pick)) else nav.back()
        }
    }

    private fun armHide() {
        hideJob?.cancel()
        hideJob = scope.launch {
            while (true) {
                delay(HUD_HIDE_MS)
                // Paused playback and an open menu keep the HUD up.
                if (engine?.playing == true && !menu.isOpen) break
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

    private fun togglePlay() {
        val e = engine ?: return
        e.togglePlay()
        report(if (e.playing) PlaybackMoment.Resumed else PlaybackMoment.Paused)
        refresh()
        armHide()
    }

    private fun seekBy(deltaMs: Long) {
        val e = engine ?: return
        e.seekTo((e.positionMs() + deltaMs).coerceIn(0L, e.durationMs))
        refresh()
    }

    private fun skipSegment() {
        val s = segment ?: return
        engine?.seekTo(s.endMs)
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
            2 -> menu.open(MenuModel("Source", loaded.sources.map { s ->
                MenuItem("${s.quality} · ${s.dynamicRange}", "${s.audio} · ${s.sizeLabel} · ${s.addonName}", if (s.decodesToPcm) pcmBadge(s).first else null)
            }, sourceIndex) { pickSource(it) })
            else -> nav.notAvailable("Cast")
        }
    }

    private fun pickSource(i: Int) {
        if (i == sourceIndex) return
        val loaded = item ?: return
        val at = engine?.positionMs() ?: 0L
        sourceIndex = i
        audioIndex = 0
        startEngine(loaded, at)
        refresh()
    }

    override fun onRemoteKey(key: RemoteKey): Boolean {
        if (key == RemoteKey.PlayPause) {
            togglePlay()
            if (!hudVisible) wake()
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

    private var stoppedAtMs: Long? = null

    fun onStop() {
        val e = engine ?: return
        stoppedAtMs = e.positionMs()
        if (!advancing) report(PlaybackMoment.Stopped)
        e.onStop()
        hudVisible = true
        hideJob?.cancel()
    }

    /** The app is visible again. A real stream was torn down in [onStop] and starts over where it stopped. */
    fun onStart() {
        val at = stoppedAtMs ?: return
        stoppedAtMs = null
        val loaded = item ?: return
        if (engine is ControllerEngine) {
            startEngine(loaded, at)
            report(PlaybackMoment.Started)
        }
        refresh()
    }

    fun release() {
        hideJob?.cancel()
        // Leaving the player. A finished title already said so, and a stopped app already reported.
        if (!advancing && stoppedAtMs == null) report(PlaybackMoment.Stopped)
        engine?.release()
        engine = null
    }
}
