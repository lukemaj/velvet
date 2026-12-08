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
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.StreamSource
import com.velvet.core.storage.PlaybackResumeStore
import com.velvet.player.PlaybackRequest
import com.velvet.player.VelvetPlayerController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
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
)

/** Real playback: Milestone 1's [VelvetPlayerController], SurfaceView under the UI. */
class ControllerEngine(
    deps: PlaybackDeps,
    contentKey: String,
    stream: StreamSource,
    private val fallbackDurationMs: Long,
    subtitlesEnabled: Boolean,
    scope: CoroutineScope,
    /**
     * Where the account says this title was left. The controller resumes from
     * its own store; when that has nothing, playback jumps here once.
     */
    private val accountPositionMs: Long = 0L,
) : PlayerEngine, VideoOutput {
    private val controller = VelvetPlayerController(
        context = deps.context,
        resumeStore = deps.resumeStore,
        supportedDisplayModesCount = displayModeCount(deps.context),
    )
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
    private var accountResumePending = accountPositionMs > 0L
    private var reportedDurationMs by mutableLongStateOf(0L)
    override val durationMs: Long get() = reportedDurationMs.takeIf { it > 0L } ?: fallbackDurationMs
    override val video: VideoOutput get() = this

    // The controller reports position every few seconds; between reports the
    // engine advances it by the clock.
    private var anchorPositionMs = 0L
    private var anchorClockMs = SystemClock.elapsedRealtime()
    private var advancing = false
    private var everPlayed = false
    private val job: Job
    private val startTimeout: Job

    init {
        job = scope.launch {
            controller.uiState.collect { ui ->
                if (ui.durationMs > 0L) reportedDurationMs = ui.durationMs
                anchorPositionMs = ui.positionMs
                anchorClockMs = SystemClock.elapsedRealtime()
                advancing = ui.playbackState == Player.STATE_READY
                if (advancing) everPlayed = true
                buffering = !advancing && ui.status != "ENDED" && ui.status != "ERROR"
                if (ui.status == "ERROR") error = ui.lastError ?: "Playback failed"
                if (advancing && accountResumePending) {
                    accountResumePending = false
                    resumeTarget(ui.positionMs, accountPositionMs, durationMs)?.let(::seekTo)
                }
                if (ui.status == "ENDED") {
                    ended = true
                    playing = false
                }
                if (ui.audioState.mode != com.velvet.core.model.AudioPlaybackMode.UNKNOWN) decodingToPcm = ui.audioState.showPcmBadge
            }
        }
        // A source with nothing behind it (a dead torrent) would load forever. Say so instead.
        startTimeout = scope.launch {
            delay(START_TIMEOUT_MS)
            if (!everPlayed && error == null) {
                error = "The stream did not start within ${START_TIMEOUT_MS / 1000} seconds."
                playing = false
                controller.onStop()
            }
        }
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
    }

    override fun positionMs(): Long {
        val pos = if (playing && advancing) anchorPositionMs + (SystemClock.elapsedRealtime() - anchorClockMs) else anchorPositionMs
        return pos.coerceIn(0L, durationMs.coerceAtLeast(0L))
    }

    override fun bufferedMs(): Long? = null

    override fun togglePlay() {
        anchorPositionMs = positionMs()
        anchorClockMs = SystemClock.elapsedRealtime()
        controller.togglePlayPause()
        playing = !playing
    }

    override fun seekTo(positionMs: Long) {
        anchorPositionMs = positionMs.coerceIn(0L, durationMs)
        anchorClockMs = SystemClock.elapsedRealtime()
        ended = false
        controller.seekTo(anchorPositionMs)
    }

    override fun setSubtitlesEnabled(enabled: Boolean) = controller.setSubtitlesEnabled(enabled)
    override fun attach(surface: SurfaceView, subtitles: SubtitleView) = controller.attachViews(surface, subtitles)
    override fun detach() = controller.detachViews()
    override fun onStop() {
        playing = false
        controller.onStop()
    }
    override fun release() {
        job.cancel()
        startTimeout.cancel()
        controller.release()
    }

    private companion object {
        const val START_TIMEOUT_MS = 45_000L
    }
}
