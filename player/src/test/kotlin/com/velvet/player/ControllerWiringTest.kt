package com.velvet.player

import android.content.Context
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Timeline
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.StreamSource
import com.velvet.core.storage.PlaybackResumeStore
import com.velvet.core.storage.VelvetDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * Wiring tests through the real controller: each fails when the controller line it names is
 * reverted. The stream URL points at a closed local port, so nothing is fetched.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ControllerWiringTest {
    private lateinit var db: VelvetDatabase
    private lateinit var controller: VelvetPlayerController

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, VelvetDatabase::class.java).allowMainThreadQueries().build()
        controller = VelvetPlayerController(context, PlaybackResumeStore(db.playbackResumeDao()))
    }

    @After
    fun tearDown() {
        controller.release()
        db.close()
    }

    private fun request(id: String = "wiring", subtitles: Boolean = false, preferred: String? = null, windowSec: Int = 0, telemetry: Boolean = false) =
        PlaybackRequest(
            fixtureId = id,
            contentKey = id,
            source = StreamSource.DirectHttp("http://127.0.0.1:9/$id.mp4"),
            subtitlesEnabled = subtitles,
            preferredSubtitleLanguage = preferred,
            windowSec = windowSec,
            resumeFromSaved = false,
            telemetryEnabled = telemetry,
        )

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun started(req: PlaybackRequest): VelvetPlayerController {
        controller.start(req)
        idle()
        assertNotNull("player built", controller.playerForTest)
        return controller
    }

    private fun eventTime() = AnalyticsListener.EventTime(
        0L, Timeline.EMPTY, 0, null, 0L, Timeline.EMPTY, 0, null, 0L, 0L,
    )

    private fun textGroup(language: String, selected: Boolean) = Tracks.Group(
        TrackGroup(Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_TX3G).setLanguage(language).build()),
        false,
        intArrayOf(C.FORMAT_HANDLED),
        booleanArrayOf(selected),
    )

    @Test
    fun setSubtitlesEnabledGoesThroughTheSubtitleToggle() {
        started(request())
        val option = TextTrackOption(1, 0, "en", supported = true)
        val applied = mutableListOf<Pair<Boolean, TextTrackOption?>>()
        controller.subtitleToggle = SubtitleToggle({ listOf(option) }, { enabled, choice -> applied += enabled to choice })

        controller.setSubtitlesEnabled(true)

        assertEquals(listOf(true to option), applied)
    }

    @Test
    fun aPcmRetryCoversTheVideoAgain() {
        started(request())
        controller.analyticsListenerForTest.onAudioPositionAdvancing(eventTime(), System.currentTimeMillis())
        assertTrue(controller.startupRevealedForTest)

        val sinkError = AudioSink.InitializationException(0, 48_000, 0, 0, 0, Format.Builder().build(), false, null)
        controller.playerListenerForTest.onPlayerError(
            PlaybackException("sink", sinkError, PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED),
        )

        assertFalse("rebuilt player starts covered", controller.startupRevealedForTest)
    }

    @Test
    fun theScoredWindowStartsAtTheFirstVisibleFrame() {
        started(request(windowSec = 60))
        // Audio starts first (cover removed, nothing rendered yet); the first frame renders later.
        controller.analyticsListenerForTest.onAudioPositionAdvancing(eventTime(), System.currentTimeMillis())
        val renderNs = System.nanoTime() + 5_000_000_000L
        controller.onHardwareFrameRendered(controller.playerGenerationForTest, renderNs)
        idle()

        assertEquals(renderNs, controller.scoredWindowStartNsForTest)
    }

    @Test
    fun theChoosersExplicitSelectionIsKept() {
        started(request(subtitles = true, preferred = "pl", telemetry = true))
        ShadowLog.clear()
        val tracks = Tracks(listOf(textGroup("en", selected = false), textGroup("pl", selected = false)))
        controller.playerListenerForTest.onTracksChanged(tracks)
        val chosen = controller.trackSelectorForTest!!.parameters.overrides.values.single()
        assertEquals("pl", chosen.mediaTrackGroup.getFormat(0).language)

        // A later track update (selection not applied yet) must not re-run the chooser.
        controller.playerListenerForTest.onTracksChanged(Tracks(tracks.groups))
        assertEquals(chosen, controller.trackSelectorForTest!!.parameters.overrides.values.single())
        val selections = ShadowLog.getLogsForTag(VelvetPlayerController.TELEMETRY_TAG).count { "SUBTITLE_SELECTED" in it.msg }
        assertEquals("selected once", 1, selections)
    }

    @Test
    fun aSourceSwitchClearsTheSubtitlesOnScreen() {
        started(request(id = "first"))
        val shown = mutableListOf<List<Cue>>()
        controller.cueDisplay = { shown += it }
        controller.playerListenerForTest.onCues(CueGroup(listOf(Cue.Builder().setText("line").build()), 0L))

        started(request(id = "second"))

        assertTrue("cleared on switch", shown.last().isEmpty())
    }

    @Test
    fun aFrameCallbackFromTheReplacedPlayerIsIgnored() {
        started(request(id = "first"))
        val stale = controller.playerGenerationForTest
        // A first-frame post from the old player is still queued when the source switches.
        controller.onHardwareFrameRendered(stale, System.nanoTime())
        controller.start(request(id = "second"))
        controller.onHardwareFrameRendered(stale, System.nanoTime()) // late direct callback
        idle()

        assertEquals(-1L, controller.firstRenderNsForTest)
        // The new player's audio-less startup needs two of its own frames, not one plus a stale one.
        controller.playerListenerForTest.onTracksChanged(
            Tracks(listOf(Tracks.Group(TrackGroup(Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H265).build()), false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(true)))),
        )
        controller.onHardwareFrameRendered(controller.playerGenerationForTest, System.nanoTime())
        idle()
        assertFalse(controller.startupRevealedForTest)
    }

    @Test
    fun pauseDuringBufferingPauses() {
        started(request())
        val exo = controller.playerForTest!!
        assertTrue(exo.playWhenReady)
        assertFalse("not playing yet", exo.isPlaying)

        controller.togglePlayPause()

        assertFalse(exo.playWhenReady)
    }

    @Test
    fun cuesAfterASeekInsideTheWindowAreCounted() {
        started(request(subtitles = true, windowSec = 60))
        controller.cueDisplay = {}
        controller.analyticsListenerForTest.onAudioPositionAdvancing(eventTime(), System.currentTimeMillis())
        controller.onHardwareFrameRendered(controller.playerGenerationForTest, System.nanoTime())
        idle()
        controller.seekTo(10_000L)
        controller.playerListenerForTest.onCues(CueGroup(listOf(Cue.Builder().setText("line").build()), 0L))

        assertEquals(1, controller.cueCounterForTest.inWindow)
        assertEquals(1, controller.cueCounterForTest.inWindowAfterSeek)
    }

    @Test
    fun aSubtitleToggleWhileResolvingIsAppliedWhenThePlayerIsBuilt() {
        // The resume lookup is held open, so the controller is deterministically still RESOLVING.
        val lookupDone = kotlinx.coroutines.CompletableDeferred<Unit>()
        val heldDao = object : com.velvet.core.storage.PlaybackResumeDao {
            override suspend fun upsert(entity: com.velvet.core.storage.PlaybackResumeEntity) = Unit
            override suspend fun getByContentKey(contentKey: String): com.velvet.core.storage.PlaybackResumeEntity? {
                lookupDone.await()
                return null
            }
            override suspend fun getMostRecent(): com.velvet.core.storage.PlaybackResumeEntity? = null
            override suspend fun deleteByContentKey(contentKey: String) = Unit
        }
        val resolving = VelvetPlayerController(ApplicationProvider.getApplicationContext(), PlaybackResumeStore(heldDao))
        try {
            resolving.start(request(subtitles = false).copy(resumeFromSaved = true))
            idle()
            assertEquals("still resolving", null, resolving.playerForTest)
            resolving.setSubtitlesEnabled(true)
            assertTrue(resolving.uiState.value.subtitlesEnabled)

            lookupDone.complete(Unit)
            val deadline = System.currentTimeMillis() + 10_000L
            while (resolving.trackSelectorForTest == null && System.currentTimeMillis() < deadline) {
                idle()
                Thread.sleep(10)
            }
            val params = resolving.trackSelectorForTest!!.parameters
            assertFalse("text enabled in the built player", params.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT))
        } finally {
            resolving.release()
        }
    }

    @Test
    fun aPcmRetryRetiresTheOldPlayerBeforeTheRebuild() {
        started(request())
        val before = controller.playerGenerationForTest
        val sinkError = AudioSink.InitializationException(0, 48_000, 0, 0, 0, Format.Builder().build(), false, null)
        controller.playerListenerForTest.onPlayerError(
            PlaybackException("sink", sinkError, PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED),
        )
        // One bump retiring the failing player before the restart, one for the rebuild's release.
        assertEquals(before + 2, controller.playerGenerationForTest)
    }

    @Test
    fun aPcmRetryWhilePausedShowsTheFirstFrameAtOnceAndKeepsScoringPaused() {
        started(request())
        controller.analyticsListenerForTest.onAudioPositionAdvancing(eventTime(), System.currentTimeMillis())
        controller.onHardwareFrameRendered(controller.playerGenerationForTest, System.nanoTime())
        idle()
        controller.togglePlayPause() // the viewer pauses

        val sinkError = AudioSink.InitializationException(0, 48_000, 0, 0, 0, Format.Builder().build(), false, null)
        controller.playerListenerForTest.onPlayerError(
            PlaybackException("sink", sinkError, PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED),
        )
        assertFalse("rebuilt player starts covered", controller.startupRevealedForTest)

        // The rebuilt, paused player renders its first frame: no audio will start, so it is shown now
        // (no 3 s reveal timeout has elapsed: the looper clock has not advanced).
        controller.onHardwareFrameRendered(controller.playerGenerationForTest, System.nanoTime())
        idle()
        assertTrue("revealed at the first frame", controller.startupRevealedForTest)
        assertFalse("scoring stays paused", controller.scoringEligibleForTest)
    }

    @Test
    fun resumingBeforeAPausedRebuildShowsAFrameWaitsForAudioAgain() {
        started(request())
        controller.analyticsListenerForTest.onAudioPositionAdvancing(eventTime(), System.currentTimeMillis())
        controller.onHardwareFrameRendered(controller.playerGenerationForTest, System.nanoTime())
        idle()
        controller.togglePlayPause() // pause
        val sinkError = AudioSink.InitializationException(0, 48_000, 0, 0, 0, Format.Builder().build(), false, null)
        controller.playerListenerForTest.onPlayerError(
            PlaybackException("sink", sinkError, PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED),
        )
        controller.togglePlayPause() // resume before the rebuilt player shows anything

        controller.onHardwareFrameRendered(controller.playerGenerationForTest, System.nanoTime())
        idle()
        assertFalse("playing again: the cover waits for audio, not the paused rule", controller.startupRevealedForTest)
    }

    @Test
    fun bitmapPixelsAreScannedOnlyWhileAScoredWindowIsOpen() {
        started(request(subtitles = true, windowSec = 60))
        controller.cueDisplay = {}
        val bitmap = android.graphics.Bitmap.createBitmap(10, 10, android.graphics.Bitmap.Config.ARGB_8888).apply { setPixel(1, 1, android.graphics.Color.WHITE) }
        fun cues() = CueGroup(listOf(Cue.Builder().setBitmap(bitmap).setSize(0.1f).setBitmapHeight(0.1f).build()), 0L)
        val before = TvCues.pixelScans.get()
        controller.playerListenerForTest.onCues(cues()) // no window yet
        assertEquals("no scan outside the window", before, TvCues.pixelScans.get())
        controller.analyticsListenerForTest.onAudioPositionAdvancing(eventTime(), System.currentTimeMillis())
        controller.onHardwareFrameRendered(controller.playerGenerationForTest, System.nanoTime())
        idle() // the scored window opens at the first visible frame
        controller.playerListenerForTest.onCues(cues())
        assertEquals("scanned inside the window", before + 1, TvCues.pixelScans.get())
    }
}
