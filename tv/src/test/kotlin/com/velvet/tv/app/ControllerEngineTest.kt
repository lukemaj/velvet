package com.velvet.tv.app

import android.content.Context
import android.view.SurfaceView
import androidx.media3.common.Player
import androidx.media3.ui.SubtitleView
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.StreamSource
import com.velvet.feature.player.ControllerEngine
import com.velvet.feature.player.FIRST_FRAME_STATUS
import com.velvet.feature.player.PlaybackDeps
import com.velvet.feature.player.SavedPosition
import com.velvet.feature.player.StreamController
import com.velvet.player.PlaybackRequest
import com.velvet.player.PlayerUiState
import com.velvet.tv.app.data.TemporaryResumeRows
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** When the real engine says a picture was shown, with the player underneath it stood in for. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ControllerEngineTest {
    private class Stub : StreamController {
        override val uiState = MutableStateFlow(PlayerUiState())
        val requests = mutableListOf<PlaybackRequest>()
        override fun start(request: PlaybackRequest) {
            requests += request
        }
        override fun togglePlayPause() = Unit
        override fun seekTo(positionMs: Long) = Unit
        override fun setSubtitlesEnabled(enabled: Boolean) = Unit
        override fun attachViews(surface: SurfaceView, subtitles: SubtitleView) = Unit
        override fun detachViews() = Unit
        override fun release() = Unit
    }

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun TestScope.engine(player: Stub, startMs: Long) = ControllerEngine(
        PlaybackDeps(context, resumeRows = { TemporaryResumeRows() }, serverConfig = { null }, background = backgroundScope),
        titleKey = "movie:fixture", stream = StreamSource.DirectHttp(url = "https://example.invalid/file"),
        fallbackDurationMs = 7_200_000L, subtitlesEnabled = false, scope = backgroundScope,
        requested = SavedPosition(startMs, 1_000L), controllers = { player },
    )

    @Test
    fun aPlayerThatIsOnlyReadyHasShownNothingAndItsFirstRenderedFrameIsThePicture() = runTest(UnconfinedTestDispatcher()) {
        val player = Stub()
        val engine = engine(player, startMs = 300_000L)
        runCurrent()
        assertEquals("the stream was handed to the player", 1, player.requests.size)

        // Buffered and ready at the place it resumes: nothing has been drawn yet.
        player.uiState.value = PlayerUiState(status = "READY", playbackState = Player.STATE_READY, positionMs = 300_000L, durationMs = 7_200_000L)
        runCurrent()
        assertFalse("ready is not a picture", engine.hasPlayed)
        assertFalse(engine.buffering)

        // The controller's first rendered frame.
        player.uiState.value = player.uiState.value.copy(status = FIRST_FRAME_STATUS)
        runCurrent()
        assertTrue(engine.hasPlayed)
        engine.release()
    }

    @Test
    fun aFirstFrameIsKeptEvenWhenItsStatusIsReplacedBeforeAnyoneCouldReadIt() = runTest(StandardTestDispatcher()) {
        val player = Stub()
        val engine = engine(player, startMs = 0L)
        runCurrent()
        // The frame is rendered and, in the same breath, the viewer's Pause or a rebuffer puts
        // another status in its place. A reader that waits its turn sees only the last one.
        player.uiState.value = PlayerUiState(status = FIRST_FRAME_STATUS, playbackState = Player.STATE_READY)
        player.uiState.value = PlayerUiState(status = "BUFFERING", playbackState = Player.STATE_BUFFERING)
        assertTrue("the picture was shown, and that is not forgotten", engine.hasPlayed)
        runCurrent()
        assertTrue(engine.hasPlayed)
        engine.release()
    }

    @Test
    fun readyAndMovingOnIsStillNoPictureWithoutAFirstFrame() = runTest(UnconfinedTestDispatcher()) {
        val player = Stub()
        val engine = engine(player, startMs = 300_000L)
        runCurrent()
        player.uiState.value = PlayerUiState(status = "READY", playbackState = Player.STATE_READY, positionMs = 320_000L, durationMs = 7_200_000L)
        runCurrent()
        assertFalse(engine.hasPlayed)
        engine.release()
    }

    @Test
    fun aFailureIsReadFromItsMessageAfterThePlayerHasGoneIdle() = runTest(UnconfinedTestDispatcher()) {
        val player = Stub()
        val engine = engine(player, startMs = 0L)
        runCurrent()
        // The decoder fails; the player reports the error and at once goes idle, which is the
        // status a reader finds. The message is still there.
        player.uiState.value = PlayerUiState(status = "IDLE", playbackState = Player.STATE_IDLE, lastError = "ERROR_CODE_DECODING_FAILED: MediaCodecVideoDecoderException")
        runCurrent()
        assertEquals("ERROR_CODE_DECODING_FAILED: MediaCodecVideoDecoderException", engine.error)
        assertFalse("it is not still loading", engine.buffering)
        engine.release()
    }
}
