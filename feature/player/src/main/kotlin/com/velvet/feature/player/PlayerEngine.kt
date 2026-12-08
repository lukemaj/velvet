package com.velvet.feature.player

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.view.Display
import android.view.SurfaceView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.Player
import androidx.media3.ui.SubtitleView
import com.velvet.core.model.PlaybackResumeRecord
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.StreamSource
import com.velvet.core.storage.PlaybackResumeStore
import com.velvet.player.PlaybackRequest
import com.velvet.player.VelvetPlayerController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * What the player screen needs from playback. [positionMs] is a cheap read the
 * screen polls on its own schedule; nothing here pushes position updates, so a
 * hidden HUD costs no recomposition.
 */
interface PlayerEngine {
    val playing: Boolean
    val ended: Boolean
    val durationMs: Long

    /** True or false once the audio path is known; null before, or when it cannot be known. */
    val decodingToPcm: Boolean?

    /** True while the picture has not started or has stalled. */
    val buffering: Boolean

    /** True once this engine has shown a picture, so its position is where the viewer really is. */
    val hasPlayed: Boolean

    /** Set when playback failed for good. Already redacted; safe to show. */
    val error: String?

    /** Buffered position, or null when the engine does not report one. */
    fun bufferedMs(): Long?
    fun positionMs(): Long
    fun togglePlay()
    fun seekTo(positionMs: Long)
    fun setSubtitlesEnabled(enabled: Boolean)

    /** Null when there is no video to show and the screen draws a still instead. */
    val video: VideoOutput?
    fun onStop()
    fun release()
}

interface VideoOutput {
    fun attach(surface: SurfaceView, subtitles: SubtitleView)
    fun detach()
}

/**
 * A clock that runs like playback, for a source with no stream behind it:
 * the fake catalog, or an addon source that is listed but not yet resolvable.
 */
class PreviewEngine(override val durationMs: Long, startPositionMs: Long) : PlayerEngine {
    override var playing by mutableStateOf(true)
        private set
    override var ended by mutableStateOf(false)
        private set
    override val decodingToPcm: Boolean? = null
    override val buffering: Boolean = false
    override val hasPlayed: Boolean = true
    override val error: String? = null
    override val video: VideoOutput? = null

    private var anchorPositionMs = startPositionMs
    private var anchorClockMs = SystemClock.elapsedRealtime()

    override fun positionMs(): Long {
        val pos = if (playing) anchorPositionMs + (SystemClock.elapsedRealtime() - anchorClockMs) else anchorPositionMs
        if (pos >= durationMs && !ended) {
            ended = true
            playing = false
            anchorPositionMs = durationMs
        }
        return pos.coerceIn(0L, durationMs)
    }

    override fun bufferedMs(): Long = (positionMs() + durationMs * 127 / 1000).coerceAtMost(durationMs)

    override fun togglePlay() {
        anchorPositionMs = positionMs()
        anchorClockMs = SystemClock.elapsedRealtime()
        if (!ended) playing = !playing
    }

    override fun seekTo(positionMs: Long) {
        anchorPositionMs = positionMs.coerceIn(0L, durationMs)
        anchorClockMs = SystemClock.elapsedRealtime()
        if (anchorPositionMs < durationMs) ended = false
    }

    override fun setSubtitlesEnabled(enabled: Boolean) = Unit
    override fun onStop() {
        if (playing) togglePlay()
    }
    override fun release() = Unit
}

/** How many modes the TV panel offers; one means frame-rate switching stays off. */
private fun displayModeCount(context: Context): Int {
    val displays = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    return displays.getDisplay(Display.DEFAULT_DISPLAY)?.supportedModes?.size ?: 1
}

/** What the app provides so real streams can play. */
class PlaybackDeps(
    val context: Context,
    val resumeStore: PlaybackResumeStore,
    val serverConfig: () -> RemoteServerConfig?,
    /** Identifies the signed-in account without naming it. Part of every resume key. */
    val accountScope: () -> String = { "none" },
    /** Outlives a screen: the last position is written here after a player has closed. */
    val background: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
)

/** Real playback: Milestone 1's [VelvetPlayerController], SurfaceView under the UI. */
class ControllerEngine(
    private val deps: PlaybackDeps,
    titleKey: String,
    private val stream: StreamSource,
    private val fallbackDurationMs: Long,
    subtitlesEnabled: Boolean,
    scope: CoroutineScope,
    /** A position from outside this TV's store: the account's, or where the viewer is when switching source. */
    private val requested: SavedPosition? = null,
) : PlayerEngine, VideoOutput {
    private val controller = VelvetPlayerController(
        context = deps.context,
        resumeStore = deps.resumeStore,
        supportedDisplayModesCount = displayModeCount(deps.context),
    )
    private val contentKey = resumeKey(deps.accountScope(), titleKey, stream, deps.serverConfig())

    /** What the viewer wants. The player is brought in line once it is ready. */
    override var playing by mutableStateOf(true)
        private set
    override var ended by mutableStateOf(false)
        private set
    override var decodingToPcm by mutableStateOf<Boolean?>(null)
        private set
    override var buffering by mutableStateOf(true)
        private set
    override var error by mutableStateOf<String?>(null)
        private set
    private var reportedDurationMs by mutableLongStateOf(0L)
    override val durationMs: Long get() = reportedDurationMs.takeIf { it > 0L } ?: fallbackDurationMs
    override val video: VideoOutput get() = this

    // The controller reports position every few seconds; between reports the
    // engine advances it by the clock.
    private var anchorPositionMs = requested?.positionMs ?: 0L
    private var anchorClockMs = SystemClock.elapsedRealtime()
    private var ready = false
    private var actuallyPlaying = true
    override var hasPlayed = false
        private set
    private var stopped = false
    private val job: Job
    private val startTimeout: Job

    init {
        job = scope.launch {
            // Decide where to start and leave that as this source's record. The controller
            // resumes from it. The app's store keeps no address or header, so the controller
            // resolves the source afresh every time.
            val local = runCatching { deps.resumeStore.get(contentKey) }.getOrNull()
            val start = startPosition(local?.let { SavedPosition(it.positionMs, it.updatedAtMs) }, requested, fallbackDurationMs)
            anchorPositionMs = start
            runCatching {
                deps.resumeStore.save(
                    PlaybackResumeRecord(
                        contentKey = contentKey, source = withoutCredentials(stream), positionMs = start,
                        durationMs = local?.durationMs ?: fallbackDurationMs, updatedAtMs = System.currentTimeMillis(), lastResolvedUrl = null,
                    ),
                )
            }
            if (stopped) return@launch
            controller.start(
                PlaybackRequest(
                    fixtureId = "app",
                    contentKey = contentKey,
                    source = stream,
                    serverConfig = deps.serverConfig(),
                    subtitlesEnabled = subtitlesEnabled,
                    telemetryEnabled = false,
                ),
            )
            controller.uiState.collect { ui ->
                if (ui.durationMs > 0L) reportedDurationMs = ui.durationMs
                if (ui.positionMs > 0L || ready) anchorPositionMs = ui.positionMs
                anchorClockMs = SystemClock.elapsedRealtime()
                ready = ui.playbackState == Player.STATE_READY
                if (ready) hasPlayed = true
                buffering = !ready && ui.status != "ENDED" && ui.status != "ERROR"
                if (ui.status == "ERROR") error = ui.lastError ?: "Playback failed"
                if (ui.status == "ENDED") {
                    ended = true
                    playing = false
                    actuallyPlaying = false
                }
                if (ui.audioState.mode != com.velvet.core.model.AudioPlaybackMode.UNKNOWN) decodingToPcm = ui.audioState.showPcmBadge
                applyIntent()
            }
        }
        // A source with nothing behind it (a dead torrent) would load forever. Say so instead.
        startTimeout = scope.launch {
            delay(START_TIMEOUT_MS)
            if (!hasPlayed && error == null) {
                error = "The stream did not start within ${START_TIMEOUT_MS / 1000} seconds."
                playing = false
                stop()
            }
        }
    }

    /** Sends the one toggle the controller offers, only when the player is ready and out of line with the viewer. */
    private fun applyIntent() {
        if (!ended && needsToggle(ready, wantPlaying = playing, actuallyPlaying = actuallyPlaying)) {
            controller.togglePlayPause()
            actuallyPlaying = playing
        }
    }

    override fun positionMs(): Long {
        val advancing = ready && actuallyPlaying
        val pos = if (advancing) anchorPositionMs + (SystemClock.elapsedRealtime() - anchorClockMs) else anchorPositionMs
        return pos.coerceIn(0L, durationMs.coerceAtLeast(0L).takeIf { it > 0L } ?: Long.MAX_VALUE)
    }

    override fun bufferedMs(): Long? = null

    override fun togglePlay() {
        anchorPositionMs = positionMs()
        anchorClockMs = SystemClock.elapsedRealtime()
        playing = !playing
        applyIntent()
    }

    override fun seekTo(positionMs: Long) {
        anchorPositionMs = positionMs.coerceAtLeast(0L).let { if (durationMs > 0L) it.coerceAtMost(durationMs) else it }
        anchorClockMs = SystemClock.elapsedRealtime()
        ended = false
        controller.seekTo(anchorPositionMs)
    }

    override fun setSubtitlesEnabled(enabled: Boolean) = controller.setSubtitlesEnabled(enabled)
    override fun attach(surface: SurfaceView, subtitles: SubtitleView) = controller.attachViews(surface, subtitles)
    override fun detach() = controller.detachViews()
    override fun onStop() {
        playing = false
        stop()
    }

    override fun release() = stop()

    /**
     * Ends this engine for good: the read of the saved position, the wait for
     * the stream, and inside the controller the resolving of the source, which
     * only its release cancels. Coming back to the app builds a fresh engine.
     */
    private fun stop() {
        if (stopped) return
        stopped = true
        job.cancel()
        startTimeout.cancel()
        // The controller's own last write is cancelled along with it, so the place the
        // viewer stopped at is written here.
        if (hasPlayed) {
            val record = PlaybackResumeRecord(
                contentKey = contentKey, source = withoutCredentials(stream), positionMs = positionMs(),
                durationMs = durationMs, updatedAtMs = System.currentTimeMillis(), lastResolvedUrl = null,
            )
            val store = deps.resumeStore
            deps.background.launch { runCatching { store.save(record) } }
        }
        controller.release()
    }

    private companion object {
        const val START_TIMEOUT_MS = 45_000L
    }
}
