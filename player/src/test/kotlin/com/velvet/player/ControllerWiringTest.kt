package com.velvet.player

import android.content.Context
import android.net.Uri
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
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.SubtitleParser
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.ExternalSubtitle
import com.velvet.core.model.StreamSource
import com.velvet.core.model.SubtitleFormat
import com.velvet.core.model.tracks.AudioMemory
import com.velvet.core.model.tracks.AudioRole
import com.velvet.core.model.tracks.SubtitleMemory
import com.velvet.core.model.tracks.TitleTrackMemory
import com.velvet.core.model.tracks.TrackPreferences
import com.velvet.core.model.tracks.TrackRef
import com.velvet.core.storage.PlaybackResumeStore
import com.velvet.core.storage.VelvetDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
 * reverted. The default request points at a closed local port.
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

    @Test
    fun mkvWithHevcDolbyVisionTagReachesThePlayerAsAv1() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(Buffer().write(dolbyVisionMatroska())))
            val player = started(request().copy(
                source = StreamSource.DirectHttp(server.url("/av1.mkv").toString()),
            )).playerForTest!!

            // The test observes the format supplied to track selection without a hardware decoder.
            val selector = controller.trackSelectorForTest!!
            selector.parameters = selector.buildUponParameters().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).build()
            val deadline = System.nanoTime() + 5_000_000_000L
            while (player.currentTracks.isEmpty && player.playerError == null && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(10))
                Thread.sleep(10)
            }
            assertNull(player.playerError)
            val format = player.currentTracks.groups.single { it.type == C.TRACK_TYPE_VIDEO }.getTrackFormat(0)
            assertEquals(MimeTypes.VIDEO_AV1, format.sampleMimeType)
            assertNull(format.codecs)
        }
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
    fun smartTrackSelectionAppliesEngineResultThroughDefaultTrackSelector() {
        controller.passthroughCheck = { it.sampleMimeType == MimeTypes.AUDIO_E_AC3 }
        started(request().copy(trackPreferences = TrackPreferences(audioLanguages = listOf("en", "pl"))))

        val trueHd = Format.Builder().setId("a0").setSampleMimeType(MimeTypes.AUDIO_TRUEHD)
            .setLanguage("en").setChannelCount(8).setLabel("TrueHD Atmos 7.1").setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()
        val eac3Atmos = Format.Builder().setId("a1").setSampleMimeType(MimeTypes.AUDIO_E_AC3)
            .setLanguage("en").setChannelCount(6).setLabel("DDP 5.1 Atmos").build()
        val fullSrt = Format.Builder().setId("t0").setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES)
            .setCodecs(MimeTypes.APPLICATION_SUBRIP).setCueReplacementBehavior(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE)
            .setLanguage("en").build()
        val forcedTx3g = Format.Builder().setId("t1").setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES)
            .setCodecs(MimeTypes.APPLICATION_TX3G).setCueReplacementBehavior(Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE)
            .setLanguage("en").setSelectionFlags(C.SELECTION_FLAG_FORCED).build()

        val groups = listOf(
            TrackGroup("a0", trueHd),
            TrackGroup("a1", eac3Atmos),
            TrackGroup("t0", fullSrt),
            TrackGroup("t1", forcedTx3g),
        )
        val tracks = Tracks(groups.map { g -> Tracks.Group(g, false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(false)) })

        controller.playerListenerForTest.onTracksChanged(tracks)

        val params = controller.trackSelectorForTest!!.parameters
        assertEquals("passthrough Atmos wins over decoded TrueHD", listOf(0), params.overrides[groups[1]]?.trackIndices)
        assertFalse("text enabled for forced track", params.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT))
        assertEquals("forced track selected for spoken audio", listOf(0), params.overrides[groups[3]]?.trackIndices)

        val live = controller.uiState.value.tracks
        assertEquals(2, live.audio.size)
        assertEquals(TrackRef(1, 0), live.audio.first { it.selected }.ref)
        assertEquals(2, live.text.size)
        assertTrue("SRT merge-mode is offset adjustable", live.text[0].offsetAdjustable)
        assertFalse("tx3g replace-mode is not offset adjustable (D-e)", live.text[1].offsetAdjustable)
        assertEquals(TrackRef(3, 0), live.selectedTextTrack?.ref)
    }

    @Test
    fun manualAudioAndSubtitlePicksUpdateSelectorOverridesAndTracks() {
        started(request().copy(trackPreferences = TrackPreferences(audioLanguages = listOf("en", "pl"))))

        val enAudio = Format.Builder().setId("a0").setSampleMimeType(MimeTypes.AUDIO_E_AC3).setLanguage("en").setChannelCount(6).build()
        val plAudio = Format.Builder().setId("a1").setSampleMimeType(MimeTypes.AUDIO_AC3).setLanguage("pl").setChannelCount(6).build()
        val enSub = Format.Builder().setId("t0").setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES)
            .setCodecs(MimeTypes.APPLICATION_SUBRIP).setCueReplacementBehavior(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE)
            .setLanguage("en").build()
        val plSub = Format.Builder().setId("t1").setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES)
            .setCodecs(MimeTypes.APPLICATION_SUBRIP).setCueReplacementBehavior(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE)
            .setLanguage("pl").build()

        val groups = listOf(TrackGroup("a0", enAudio), TrackGroup("a1", plAudio), TrackGroup("t0", enSub), TrackGroup("t1", plSub))
        val tracks = Tracks(groups.map { g -> Tracks.Group(g, false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(false)) })
        controller.playerListenerForTest.onTracksChanged(tracks)

        controller.selectAudioTrack(TrackRef(1, 0))
        controller.selectSubtitleTrack(TrackRef(3, 0))

        val params = controller.trackSelectorForTest!!.parameters
        assertEquals(listOf(0), params.overrides[groups[1]]?.trackIndices)
        assertEquals(listOf(0), params.overrides[groups[3]]?.trackIndices)
        assertFalse(params.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT))
        assertEquals(TrackRef(1, 0), controller.uiState.value.tracks.audio.first { it.selected }.ref)
        assertEquals(TrackRef(3, 0), controller.uiState.value.tracks.selectedTextTrack?.ref)

        controller.selectSubtitleTrack(null)
        val offParams = controller.trackSelectorForTest!!.parameters
        assertTrue(offParams.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT))
        assertEquals(null, controller.uiState.value.tracks.selectedTextTrack)
    }

    @Test
    fun twoSameLanguageAddonSubtitlesReceiveDistinctConfigurationIds() {
        val subs = listOf(
            ExternalSubtitle(id = "same-id", lang = "en", url = "https://subs.invalid/first.srt", label = "English", format = SubtitleFormat.SRT),
            ExternalSubtitle(id = "same-id", lang = "en", url = "https://subs.invalid/second.srt", label = "English", format = SubtitleFormat.SRT),
        )
        started(request().copy(externalSubtitles = subs, trackPreferences = TrackPreferences()))

        val configs = controller.playerForTest!!.currentMediaItem!!.localConfiguration!!.subtitleConfigurations
        assertEquals(2, configs.size)
        val ids = configs.map { it.id }
        assertTrue("all ids start with addon:", ids.all { it?.startsWith("addon:") == true })
        assertEquals("distinct ids prevent shared cue history", 2, ids.toSet().size)
    }

    @Test
    fun rememberedTitleTrackMemoryWinsOnStartup() {
        val memory = TitleTrackMemory(
            audio = AudioMemory(language = "pl", codec = MimeTypes.AUDIO_AC3, channelCount = 6, label = null, role = AudioRole.STANDARD, ordinal = 1),
            subtitle = SubtitleMemory.Track(language = "en", forced = false, hearingImpaired = false, label = "English", external = false, commentary = false, ordinal = 0),
        )
        started(request().copy(trackPreferences = TrackPreferences(audioLanguages = listOf("en", "pl")), titleTrackMemory = memory))

        val enAudio = Format.Builder().setId("a0").setSampleMimeType(MimeTypes.AUDIO_E_AC3).setLanguage("en").setChannelCount(6).build()
        val plAudio = Format.Builder().setId("a1").setSampleMimeType(MimeTypes.AUDIO_AC3).setLanguage("pl").setChannelCount(6).build()
        val enSub = Format.Builder().setId("t0").setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES)
            .setCodecs(MimeTypes.APPLICATION_SUBRIP).setCueReplacementBehavior(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE)
            .setLanguage("en").setLabel("English").build()
        val groups = listOf(TrackGroup("a0", enAudio), TrackGroup("a1", plAudio), TrackGroup("t0", enSub))
        val tracks = Tracks(groups.map { g -> Tracks.Group(g, false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(false)) })

        controller.playerListenerForTest.onTracksChanged(tracks)

        val params = controller.trackSelectorForTest!!.parameters
        assertEquals("remembered Polish audio beats English preference", listOf(0), params.overrides[groups[1]]?.trackIndices)
        assertEquals("remembered English subtitle turns on even for spoken Polish audio", listOf(0), params.overrides[groups[2]]?.trackIndices)
    }

    @Test
    fun manualAudioChangeRerunsSubtitleRuleUnlessSubtitlePickedManually() {
        started(request().copy(trackPreferences = TrackPreferences(audioLanguages = listOf("en", "pl"))))

        val enAudio = Format.Builder().setId("a0").setSampleMimeType(MimeTypes.AUDIO_E_AC3).setLanguage("en").setChannelCount(6).build()
        val jaAudio = Format.Builder().setId("a1").setSampleMimeType(MimeTypes.AUDIO_AAC).setLanguage("ja").setChannelCount(2).build()
        val enSub = Format.Builder().setId("t0").setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES)
            .setCodecs(MimeTypes.APPLICATION_SUBRIP).setCueReplacementBehavior(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE)
            .setLanguage("en").build()

        val groups = listOf(TrackGroup("a0", enAudio), TrackGroup("a1", jaAudio), TrackGroup("t0", enSub))
        val tracks = Tracks(groups.map { g -> Tracks.Group(g, false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(false)) })

        controller.playerListenerForTest.onTracksChanged(tracks)
        assertTrue("English audio starts with subtitles auto off", controller.trackSelectorForTest!!.parameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT))
        assertNull(controller.uiState.value.tracks.selectedTextTrack)

        // Manual switch to unspoken Japanese audio re-runs subtitle rule -> English subtitles turn on.
        controller.selectAudioTrack(TrackRef(1, 0))
        val afterJa = controller.trackSelectorForTest!!.parameters
        assertFalse("English subtitles turn on for manual Japanese audio", afterJa.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT))
        assertEquals(listOf(0), afterJa.overrides[groups[2]]?.trackIndices)
        assertEquals(TrackRef(2, 0), controller.uiState.value.tracks.selectedTextTrack?.ref)
        assertTrue(controller.uiState.value.subtitlesEnabled)

        // Switching back to spoken English audio turns auto subtitles off again.
        controller.selectAudioTrack(TrackRef(0, 0))
        assertTrue("auto subtitles turn off again on spoken English", controller.trackSelectorForTest!!.parameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT))
        assertNull(controller.uiState.value.tracks.selectedTextTrack)

        // Once the viewer manually turns subtitles off, later manual audio switches keep them off.
        controller.selectSubtitleTrack(null)
        controller.selectAudioTrack(TrackRef(1, 0))
        assertTrue("manual subtitle off stays off after manual audio switch", controller.trackSelectorForTest!!.parameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT))
        assertNull(controller.uiState.value.tracks.selectedTextTrack)
    }

    @Test
    fun twoAddonsWithSameSubtitleIdGetDistinctOffsetKeys() {
        val subs = listOf(
            ExternalSubtitle(id = "1", lang = "en", url = "https://addon-a.invalid/sub/1.srt", addonId = "addon.a", format = SubtitleFormat.SRT),
            ExternalSubtitle(id = "1", lang = "en", url = "https://addon-b.invalid/sub/1.srt", addonId = "addon.b", format = SubtitleFormat.SRT),
            ExternalSubtitle(id = "1", lang = "en", url = "https://addon-a.invalid/sub/alt.srt", addonId = "addon.a", format = SubtitleFormat.SRT),
        )
        started(request().copy(externalSubtitles = subs, trackPreferences = TrackPreferences()))

        val configs = controller.playerForTest!!.currentMediaItem!!.localConfiguration!!.subtitleConfigurations
        assertEquals(3, configs.size)

        val groups = configs.mapIndexed { idx, cfg ->
            val fmt = Format.Builder()
                .setId(cfg.id)
                .setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES)
                .setCodecs(MimeTypes.APPLICATION_SUBRIP)
                .setCueReplacementBehavior(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE)
                .setLanguage(cfg.language)
                .build()
            TrackGroup("sub$idx", fmt)
        }
        val tracks = Tracks(groups.map { g -> Tracks.Group(g, false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(false)) })
        controller.playerListenerForTest.onTracksChanged(tracks)

        val keys = controller.uiState.value.tracks.text.map { it.offsetTrackKey }
        assertEquals(3, keys.size)
        assertNotEquals("different addons with same id never share timing", keys[0], keys[1])
        assertNotEquals("different URLs with same id never share timing", keys[0], keys[2])
        assertNotEquals(keys[1], keys[2])
    }

    @Test
    fun extensionlessWebVttDetectedFromContentTypeAndHeaderSniff() {
        val vttBody = "WEBVTT\n\n00:00:01.000 --> 00:00:03.000\nHello VTT\n"
        val server = MockWebServer()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse = when (request.path) {
                "/download/1001" -> MockResponse().setHeader("Content-Type", "text/vtt; charset=utf-8").setBody(vttBody)
                "/download/1002" -> MockResponse().setHeader("Content-Type", "text/plain").setBody(vttBody)
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        try {
            val urlByCt = server.url("/download/1001").toString()
            val urlBySniff = server.url("/download/1002").toString()
            val subs = listOf(
                ExternalSubtitle(id = "ct", lang = "en", url = urlByCt, addonId = "addon.a", format = SubtitleFormat.UNSUPPORTED),
                ExternalSubtitle(id = "sniff", lang = "en", url = urlBySniff, addonId = "addon.a", format = SubtitleFormat.UNSUPPORTED),
            )
            started(request().copy(externalSubtitles = subs, trackPreferences = TrackPreferences()))

            val configs = controller.playerForTest!!.currentMediaItem!!.localConfiguration!!.subtitleConfigurations
            assertEquals(2, configs.size)
            assertTrue(configs.all { it.mimeType == SniffingSubtitleParserFactory.AUTO_SUBTITLE_MIME })

            val dsFactory = controller.dataSourceFactoryForTest!!
            val parserFactory = controller.subtitleParserFactoryForTest!!

            for (cfg in configs) {
                val ds = dsFactory.createDataSource()
                val bytes = try {
                    ds.open(DataSpec(cfg.uri))
                    val buf = ByteArray(1024)
                    val read = ds.read(buf, 0, buf.size)
                    buf.copyOf(read.coerceAtLeast(0))
                } finally {
                    ds.close()
                }
                val fmt = Format.Builder().setId(cfg.id).setSampleMimeType(cfg.mimeType).build()
                assertTrue(parserFactory.supportsFormat(fmt))
                assertEquals(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE, parserFactory.getCueReplacementBehavior(fmt))

                val parsed = mutableListOf<CuesWithTiming>()
                parserFactory.create(fmt).parse(bytes, 0, bytes.size, SubtitleParser.OutputOptions.allCues()) { parsed += it }
                assertEquals("extensionless WebVTT yields cue for ${cfg.id}", listOf("Hello VTT"), parsed.flatMap { it.cues }.map { it.text.toString() })
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun externalSubtitleDownloadNeverInheritsVideoStreamHeaders() {
        val server = MockWebServer()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse = when (request.path) {
                "/stream/video" -> MockResponse().setHeader("Content-Type", "video/mp4").setBody("video-bytes")
                "/subs/track" -> MockResponse().setHeader("Content-Type", "text/vtt").setBody("WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nSub\n")
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        try {
            val videoUrl = server.url("/stream/video").toString()
            val subUrl = server.url("/subs/track").toString()
            val req = request().copy(
                source = StreamSource.DirectHttp(
                    url = videoUrl,
                    requestHeaders = mapOf(
                        "Authorization" to "Bearer video-secret",
                        "Cookie" to "session=private-cookie",
                        "X-Proxy-Header" to "stream-only",
                    ),
                ),
                externalSubtitles = listOf(
                    ExternalSubtitle(id = "s1", lang = "en", url = subUrl, addonId = "addon.subs", format = SubtitleFormat.WEBVTT),
                ),
                trackPreferences = TrackPreferences(),
            )
            started(req)

            val dsFactory = controller.dataSourceFactoryForTest!!
            val videoDs = dsFactory.createDataSource()
            try {
                videoDs.open(DataSpec(Uri.parse(videoUrl)))
            } finally {
                videoDs.close()
            }
            val subDs = dsFactory.createDataSource()
            try {
                subDs.open(DataSpec(Uri.parse(subUrl)))
            } finally {
                subDs.close()
            }

            // Drain any ExoPlayer auto-started requests by matching path.
            val requests = mutableListOf<okhttp3.mockwebserver.RecordedRequest>()
            while (true) {
                val r = server.takeRequest(100, java.util.concurrent.TimeUnit.MILLISECONDS) ?: break
                requests += r
            }
            val videoReq = requests.first { it.path == "/stream/video" }
            val subReq = requests.first { it.path == "/subs/track" }

            assertEquals("Bearer video-secret", videoReq.getHeader("Authorization"))
            assertEquals("session=private-cookie", videoReq.getHeader("Cookie"))
            assertEquals("stream-only", videoReq.getHeader("X-Proxy-Header"))

            assertNull("subtitle request must not inherit Authorization", subReq.getHeader("Authorization"))
            assertNull("subtitle request must not inherit Cookie", subReq.getHeader("Cookie"))
            assertNull("subtitle request must not inherit proxyHeaders", subReq.getHeader("X-Proxy-Header"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun subtitle404Or410NeverTriggersTorrentExpiredUrlRecovery() {
        val videoUrl = "http://127.0.0.1:1/video.mkv"
        val subUrl = "https://subs.invalid/missing.srt"
        val torrentReq = request().copy(
            source = StreamSource.RemoteTorrent(infoHash = "a".repeat(40), fileIdx = 0),
            serverConfig = com.velvet.core.model.RemoteServerConfig.parse("http://127.0.0.1:1").getOrThrow(),
            simulateExpiredUrl = videoUrl,
            externalSubtitles = listOf(
                ExternalSubtitle(id = "s1", lang = "en", url = subUrl, addonId = "addon.subs", format = SubtitleFormat.SRT),
            ),
        )
        started(torrentReq)

        // A 404 on an external subtitle URL must NEVER trigger torrent URL re-resolution.
        val sub404 = androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException(
            404, "Not Found", null, emptyMap(), DataSpec(Uri.parse(subUrl)), ByteArray(0),
        )
        controller.playerListenerForTest.onPlayerError(
            PlaybackException("sub 404", sub404, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS),
        )
        assertEquals("subtitle 404 must not enter RECOVERING_EXPIRED_URL", "ERROR", controller.uiState.value.status)

        // A 410 on another non-video URL also must not trigger torrent URL re-resolution.
        started(torrentReq)
        val other410 = androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException(
            410, "Gone", null, emptyMap(), DataSpec(Uri.parse("https://other.invalid/redirected-sub")), ByteArray(0),
        )
        controller.playerListenerForTest.onPlayerError(
            PlaybackException("sub 410", other410, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS),
        )
        assertEquals("non-video 410 must not enter RECOVERING_EXPIRED_URL", "ERROR", controller.uiState.value.status)

        // A 404 on the video's own URL still triggers expired-URL recovery.
        started(torrentReq)
        val video404 = androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException(
            404, "Not Found", null, emptyMap(), DataSpec(Uri.parse(videoUrl)), ByteArray(0),
        )
        controller.playerListenerForTest.onPlayerError(
            PlaybackException("video 404", video404, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS),
        )
        assertEquals("video 404 triggers torrent URL recovery", "RECOVERING_EXPIRED_URL", controller.uiState.value.status)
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

    @Test
    fun aPcmRetryClearsVideoDecoderCountersBeforeRebuild() {
        started(request())
        val oldCounters = androidx.media3.exoplayer.DecoderCounters().apply {
            renderedOutputBufferCount = 120
            droppedBufferCount = 4
        }
        controller.analyticsListenerForTest.onVideoEnabled(eventTime(), oldCounters)
        assertEquals(oldCounters, controller.videoDecoderCountersForTest)

        val sinkError = AudioSink.InitializationException(0, 48_000, 0, 0, 0, Format.Builder().build(), false, null)
        controller.playerListenerForTest.onPlayerError(
            PlaybackException("sink", sinkError, PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED),
        )

        assertEquals("old player counters cleared before rebuilt player reports its own", null, controller.videoDecoderCountersForTest)
    }

    @Test
    fun aSourceSwitchResetsVideoAspectAndVideoSizeChangeReplacesDisplayedBitmapCues() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val surface = android.view.SurfaceView(context)
        val subView = androidx.media3.ui.SubtitleView(context).apply {
            layout(0, 0, 1920, 1080) // 16:9 viewport
        }
        controller.attachViews(surface, subView)
        val shown = mutableListOf<List<Cue>>()
        controller.cueDisplay = { shown += it }

        // First stream is 2.4:1 letterboxed.
        started(request(id = "wide", subtitles = true))
        controller.playerListenerForTest.onVideoSizeChanged(androidx.media3.common.VideoSize(1920, 800))

        // Switch to a second stream; before onVideoSizeChanged arrives, a bitmap cue authored on a
        // 1920x800 (2.4:1) canvas must NOT use the previous stream's 2.4:1 aspect ratio.
        started(request(id = "next", subtitles = true))
        val bitmap = android.graphics.Bitmap.createBitmap(240, 80, android.graphics.Bitmap.Config.ARGB_8888)
        val rawCue = Cue.Builder()
            .setBitmap(bitmap)
            .setPosition(0.1f)
            .setPositionAnchor(Cue.ANCHOR_TYPE_START)
            .setSize(240f / 1920f)
            .setLine(0.85f, Cue.LINE_TYPE_FRACTION)
            .setLineAnchor(Cue.ANCHOR_TYPE_START)
            .setBitmapHeight(80f / 800f)
            .build()
        controller.playerListenerForTest.onCues(CueGroup(listOf(rawCue), 0L))
        val beforeAspect = shown.last().single()
        assertEquals("stale aspect from previous stream was reset", 0.85f, beforeAspect.line, 1e-4f)
        val observedBeforeResize = controller.subtitleCuesObservedForTest

        // Now stream 2 reports 2.4:1: the currently displayed bitmap cue is re-placed into the
        // letterboxed video plane without double-counting observed cues.
        controller.playerListenerForTest.onVideoSizeChanged(androidx.media3.common.VideoSize(1920, 800))
        val afterAspect = shown.last().single()
        assertTrue(
            "bitmap cue re-placed into letterboxed video plane (line ${afterAspect.line} < ${beforeAspect.line})",
            afterAspect.line < beforeAspect.line - 0.05f,
        )
        assertEquals("re-placing does not double-count cues", observedBeforeResize, controller.subtitleCuesObservedForTest)
    }

    @Test
    fun onHardwareFrameRenderedPostsControllerAndMetricsWorkToMainThread() {
        started(request(windowSec = 60))
        controller.analyticsListenerForTest.onAudioPositionAdvancing(eventTime(), System.currentTimeMillis())
        val gen = controller.playerGenerationForTest
        val renderNs = System.nanoTime() + 1_000_000_000L

        val worker = Thread { controller.onHardwareFrameRendered(gen, renderNs) }
        worker.start()
        worker.join()

        // Before the main looper runs, none of the main-thread controller/metrics state is mutated.
        assertEquals("firstRenderNs deferred to main thread", -1L, controller.firstRenderNsForTest)
        assertEquals("window start deferred to main thread", -1L, controller.scoredWindowStartNsForTest)
        assertEquals("metrics callback deferred to main thread", 0L, controller.buildTelemetryReport().onFrameRenderedCallbacks)

        idle()
        assertEquals(renderNs, controller.firstRenderNsForTest)
        assertEquals(renderNs, controller.scoredWindowStartNsForTest)
        assertEquals(1L, controller.buildTelemetryReport().onFrameRenderedCallbacks)
    }

    @Test
    fun pausingBehindTheStartupCoverRevealsAtTheFirstFrameWhileKeepingScoringPaused() {
        started(request())
        assertFalse("starts behind cover", controller.startupRevealedForTest)

        // Viewer pauses while still behind the startup cover, before the first frame arrives.
        controller.togglePlayPause()
        assertFalse(controller.playerForTest!!.playWhenReady)
        assertFalse("still covered before any frame", controller.startupRevealedForTest)

        // First frame renders: no audio will play while paused, so the cover lifts at once without
        // waiting for the 3 s reveal timeout, and scoring stays paused.
        controller.onHardwareFrameRendered(controller.playerGenerationForTest, System.nanoTime())
        idle()
        assertTrue("revealed at first frame when paused behind cover", controller.startupRevealedForTest)
        assertFalse("scoring stays paused", controller.scoringEligibleForTest)
    }

    @Test
    fun consecutivePlayersShareOneBaseOkHttpConnectionPoolAndDispatcher() {
        started(request(id = "first"))
        val firstClient = controller.callFactoryForTest!!.clientForTest

        started(request(id = "second"))
        val secondClient = controller.callFactoryForTest!!.clientForTest

        assertTrue("shared ConnectionPool across players", firstClient.connectionPool === secondClient.connectionPool)
        assertTrue("shared Dispatcher across players", firstClient.dispatcher === secondClient.dispatcher)
    }

    @Test
    fun aDropRecordedBetweenFrameCallbackAndMainDispatchCountsInTheEligibleInterval() {
        started(request(windowSec = 60))
        val counters = androidx.media3.exoplayer.DecoderCounters().apply {
            renderedOutputBufferCount = 10
            droppedBufferCount = 0
        }
        controller.analyticsListenerForTest.onVideoEnabled(eventTime(), counters)
        controller.analyticsListenerForTest.onAudioPositionAdvancing(eventTime(), System.currentTimeMillis())
        val gen = controller.playerGenerationForTest
        val t0 = System.nanoTime()
        controller.onHardwareFrameRendered(gen, t0)
        idle()

        // Seek and enter the 2 s post-READY cooldown.
        controller.seekTo(10_000L)
        controller.playerListenerForTest.onPlaybackStateChanged(androidx.media3.common.Player.STATE_READY)
        val firstAfterReadyNs = System.nanoTime() + 1_000_000L
        controller.onHardwareFrameRendered(gen, firstAfterReadyNs)
        idle()

        // Frame callback fires BEFORE the 2 s cooldown boundary while droppedBufferCount == 0.
        controller.onHardwareFrameRendered(gen, firstAfterReadyNs + 33_000_000L)
        // Before main dispatches that callback, 1 drop is recorded on the decoder counters.
        counters.droppedBufferCount = 1
        idle()

        // Advance past the real 2 s cooldown boundary so the boundary timer opens the eligible
        // interval from the pre-boundary sample; closing the window must credit that 1 drop
        // (1 of 1), not attribute it to before the cooldown boundary.
        val cooldownEndNs = firstAfterReadyNs + EligibleIntervalMetricsTracker.DEFAULT_POST_READY_COOLDOWN_NS
        val waitMs = ((cooldownEndNs - System.nanoTime()) / 1_000_000L + 20L).coerceAtLeast(0L)
        if (waitMs > 0L) Thread.sleep(waitMs)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(2_100L))
        assertTrue("eligible interval opened after cooldown boundary", controller.scoringEligibleForTest)

        val report = controller.closeScoredWindowNow()
        assertEquals("drop recorded after callback must count in the eligible interval", 1L, report.eligibleDroppedFrames)
        assertEquals("0 eligible renders alongside the 1 drop (1 of 1)", 0L, report.eligibleRenderedFrames)
        assertEquals(100.0, report.eligibleDropRatePct, 1e-6)
    }

    @Test
    fun httpGetCountsAccumulateAcrossAPcmRetryRebuildAndResetOnNewStart() {
        started(request(id = "run1"))
        controller.transferListenerForTest!!.recordOpen(excluded = false, position = 500_000L)
        assertEquals(1, controller.buildTelemetryReport().httpSummary.steadyStateOpens)

        val sinkError = AudioSink.InitializationException(0, 48_000, 0, 0, 0, Format.Builder().build(), false, null)
        controller.playerListenerForTest.onPlayerError(
            PlaybackException("sink", sinkError, PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED),
        )

        val afterRebuild = controller.buildTelemetryReport().httpSummary
        assertEquals("steady GET before PCM retry survives rebuild", 1, afterRebuild.steadyStateOpens)
        assertEquals("total GETs accumulate across PCM retry", 1, afterRebuild.totalOpens)

        // A steady open at a lower offset on the rebuilt player must not be miscounted as a
        // backward jump against the retired player's lastEndOffsetBytes (500_000L).
        controller.transferListenerForTest!!.recordOpen(excluded = false, position = 10_000L)
        assertEquals(
            "onPlayerRebuilt resets lastEndOffsetBytes so rebuilt player has no false backward jump",
            0,
            controller.buildTelemetryReport().httpSummary.backwardJumps,
        )

        // A new bench run resets GET counts.
        started(request(id = "run2"))
        assertEquals(0, controller.buildTelemetryReport().httpSummary.steadyStateOpens)
        assertEquals(0, controller.buildTelemetryReport().httpSummary.totalOpens)
    }

    @Test
    fun pcmRetryRebuildTracksRebuiltExclusionOpensSeparatelyFromPriorSeekOpens() {
        started(request(id = "pcm_retry_opens"))
        val listener = controller.transferListenerForTest!!

        listener.onSeekOrSwitchStarted()
        listener.recordOpen(excluded = true, position = 100_000L)
        assertEquals(listOf(1), controller.opensPerSeekForTest)
        assertEquals(emptyList<Int>(), controller.rebuiltOpensPerExclusionForTest)

        val sinkError = AudioSink.InitializationException(0, 48_000, 0, 0, 0, Format.Builder().build(), false, null)
        controller.playerListenerForTest.onPlayerError(
            PlaybackException("sink", sinkError, PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED),
        )

        // Rebuild restart open plus one post-rebuild seek with 2 opens.
        listener.recordOpen(excluded = true, position = 100_000L)
        listener.onSeekOrSwitchStarted()
        listener.recordOpen(excluded = true, position = 200_000L)
        listener.recordOpen(excluded = true, position = 201_000L)

        assertEquals(listOf(1), controller.opensPerSeekForTest)
        assertEquals(listOf(1, 2), controller.rebuiltOpensPerExclusionForTest)
        assertEquals(listOf(1, 2), controller.buildTelemetryReport().httpSummary.pcmRetryExclusionOpens)
    }

    @Test
    fun aVideoSizeChangeNeverRedrawsACachedBitmapCueWhenSubtitlesAreOff() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val surface = android.view.SurfaceView(context)
        val subView = androidx.media3.ui.SubtitleView(context).apply {
            layout(0, 0, 1920, 1080)
        }
        controller.attachViews(surface, subView)
        val shown = mutableListOf<List<Cue>>()
        controller.cueDisplay = { shown += it }

        started(request(id = "subs", subtitles = true))
        val bitmap = android.graphics.Bitmap.createBitmap(240, 80, android.graphics.Bitmap.Config.ARGB_8888)
        val rawCue = Cue.Builder()
            .setBitmap(bitmap)
            .setPosition(0.1f)
            .setPositionAnchor(Cue.ANCHOR_TYPE_START)
            .setSize(240f / 1920f)
            .setLine(0.85f, Cue.LINE_TYPE_FRACTION)
            .setLineAnchor(Cue.ANCHOR_TYPE_START)
            .setBitmapHeight(80f / 800f)
            .build()
        controller.playerListenerForTest.onCues(CueGroup(listOf(rawCue), 0L))
        assertEquals(1, shown.last().size)

        // Disable subtitles: clears display and cached raw cues.
        controller.setSubtitlesEnabled(false)
        assertTrue("cleared when disabled", shown.last().isEmpty())

        // Video size change while subtitles are off must not redraw the old bitmap cue.
        controller.playerListenerForTest.onVideoSizeChanged(androidx.media3.common.VideoSize(1920, 800))
        assertTrue("video size change with subtitles off does not redraw cached bitmap", shown.last().isEmpty())

        // Re-enabling subtitles and resizing must also not resurrect the cleared pre-disable cue.
        controller.setSubtitlesEnabled(true)
        controller.playerListenerForTest.onVideoSizeChanged(androidx.media3.common.VideoSize(1920, 800))
        assertTrue("re-enabling does not resurrect stale bitmap cue", shown.last().isEmpty())
    }

    @Test
    fun pauseInsidePostSeekCooldownCancelsPendingBoundarySoResumeSchedulesANewOne() {
        started(request(windowSec = 60))
        controller.analyticsListenerForTest.onAudioPositionAdvancing(eventTime(), System.currentTimeMillis())
        val gen = controller.playerGenerationForTest
        controller.onHardwareFrameRendered(gen, System.nanoTime())
        idle()

        // Seek and enter the 2 s post-READY cooldown.
        controller.seekTo(10_000L)
        controller.playerListenerForTest.onPlaybackStateChanged(androidx.media3.common.Player.STATE_READY)
        controller.onHardwareFrameRendered(gen, System.nanoTime() + 1_000_000L)
        idle()
        assertTrue("cooldown boundary scheduled after first post-seek frame", controller.hasPendingCooldownForTest)

        // Pause inside the 2 s cooldown: cancels the old boundary runnable.
        controller.togglePlayPause()
        assertFalse("pause cancels the pending cooldown runnable", controller.hasPendingCooldownForTest)

        // Resume and render a frame: schedules a fresh cooldown boundary for the post-resume frame.
        controller.togglePlayPause()
        val afterResumeNs = System.nanoTime() + 1_000_000L
        controller.onHardwareFrameRendered(gen, afterResumeNs)
        idle()
        assertTrue("fresh cooldown boundary scheduled after resume", controller.hasPendingCooldownForTest)
        assertFalse("still inside the fresh post-resume cooldown", controller.scoringEligibleForTest)

        // Let the fresh post-resume cooldown boundary elapse and verify scoring opens cleanly.
        val newBoundaryNs = afterResumeNs + EligibleIntervalMetricsTracker.DEFAULT_POST_READY_COOLDOWN_NS
        val waitMs = ((newBoundaryNs - System.nanoTime()) / 1_000_000L + 20L).coerceAtLeast(0L)
        if (waitMs > 0L) Thread.sleep(waitMs)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(2_100L))
        assertTrue("eligible interval opens at the fresh post-resume cooldown boundary", controller.scoringEligibleForTest)
    }

    @Test
    fun videoVisibleStaysFalseAfterFirstFrameUntilStartupCoverLifts() {
        started(request())
        val gen = controller.playerGenerationForTest

        // Media3 renders the first frame while the black startup cover is still waiting on audio playout.
        controller.playerListenerForTest.onRenderedFirstFrame()
        controller.onHardwareFrameRendered(gen, System.nanoTime())
        idle()

        assertEquals("PLAYING", controller.uiState.value.status)
        assertFalse("startup cover is still up", controller.startupRevealedForTest)
        assertFalse("viewer has not seen a picture while covered", controller.uiState.value.videoVisible)

        // Audio playout starts and lifts the startup cover: now videoVisible becomes true.
        controller.analyticsListenerForTest.onAudioPositionAdvancing(eventTime(), System.currentTimeMillis())
        idle()

        assertTrue(controller.startupRevealedForTest)
        assertTrue("viewer sees the picture once the cover lifts", controller.uiState.value.videoVisible)
    }

    @Test
    fun selectSubtitleOffAndAudioSwitchToOffClearCachedRawBitmapCues() {
        started(
            request(subtitles = true).copy(
                trackPreferences = TrackPreferences(
                    audioLanguages = listOf("ja", "en"),
                    spokenLanguages = listOf("en"),
                ),
            ),
        )
        val shown = mutableListOf<List<Cue>>()
        controller.cueDisplay = { shown += it }

        val jaAudio = Format.Builder().setId("a0").setSampleMimeType(MimeTypes.AUDIO_AAC).setLanguage("ja").build()
        val enAudio = Format.Builder().setId("a1").setSampleMimeType(MimeTypes.AUDIO_AAC).setLanguage("en").build()
        val enSub = Format.Builder().setId("t0").setSampleMimeType(MimeTypes.APPLICATION_PGS).setLanguage("en").build()
        val tracks = Tracks(
            listOf(
                Tracks.Group(TrackGroup("audio", jaAudio, enAudio), false, intArrayOf(C.FORMAT_HANDLED, C.FORMAT_HANDLED), booleanArrayOf(true, false)),
                Tracks.Group(TrackGroup("text", enSub), false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(true)),
            ),
        )
        controller.playerListenerForTest.onTracksChanged(tracks)
        val enAudioRef = controller.uiState.value.tracks.audio.single { it.candidate.language == "en" }.ref
        val enSubRef = controller.uiState.value.tracks.text.single { it.candidate.language == "en" }.ref

        val bitmap = android.graphics.Bitmap.createBitmap(10, 10, android.graphics.Bitmap.Config.ARGB_8888).apply {
            setPixel(1, 1, android.graphics.Color.WHITE)
        }
        val rawCue = Cue.Builder()
            .setBitmap(bitmap)
            .setPosition(0.1f)
            .setPositionAnchor(Cue.ANCHOR_TYPE_START)
            .setSize(240f / 1920f)
            .setLine(0.85f, Cue.LINE_TYPE_FRACTION)
            .setLineAnchor(Cue.ANCHOR_TYPE_START)
            .setBitmapHeight(80f / 800f)
            .build()

        // Path 1: manual selectSubtitleTrack(null) must clear currentRawCues so re-enabling + resize never resurrects it.
        controller.playerListenerForTest.onCues(CueGroup(listOf(rawCue), 0L))
        assertEquals(1, shown.last().size)
        controller.selectSubtitleTrack(null)
        assertTrue("cleared on selectSubtitleTrack(null)", shown.last().isEmpty())
        controller.selectSubtitleTrack(enSubRef)
        controller.playerListenerForTest.onVideoSizeChanged(androidx.media3.common.VideoSize(1920, 800))
        assertTrue("re-enabling after selectSubtitleTrack(null) must not resurrect stale bitmap cue", shown.last().isEmpty())

        // Path 2: fresh session (no remembered manual subtitle pick) where selectAudioTrack
        // switches to a spoken language (TextChoice.Off) must also clear currentRawCues.
        started(
            request(subtitles = true).copy(
                trackPreferences = TrackPreferences(
                    audioLanguages = listOf("ja", "en"),
                    spokenLanguages = listOf("en"),
                ),
            ),
        )
        shown.clear()
        controller.cueDisplay = { shown += it }
        controller.playerListenerForTest.onTracksChanged(tracks)
        controller.playerListenerForTest.onCues(CueGroup(listOf(rawCue), 0L))
        assertEquals(1, shown.last().size)
        controller.selectAudioTrack(enAudioRef)
        assertTrue("cleared when selectAudioTrack picks TextChoice.Off", shown.last().isEmpty())
        controller.selectSubtitleTrack(enSubRef)
        controller.playerListenerForTest.onVideoSizeChanged(androidx.media3.common.VideoSize(1920, 800))
        assertTrue("re-enabling after selectAudioTrack TextChoice.Off must not resurrect stale bitmap cue", shown.last().isEmpty())
    }

    @Test
    fun externalSubtitlesInPlaybackRequestReachExoPlayerMediaItem() {
        val subs = listOf(
            com.velvet.core.model.ExternalSubtitle("sub-en", "eng", "https://subs.invalid/en.srt", label = "English"),
            com.velvet.core.model.ExternalSubtitle("sub-pl", "pol", "https://subs.invalid/pl.vtt", label = "Polish"),
        )
        started(request().copy(subtitlesEnabled = false, externalSubtitles = subs))
        val configs = controller.playerForTest!!.currentMediaItem!!.localConfiguration!!.subtitleConfigurations
        assertEquals(listOf("https://subs.invalid/en.srt", "https://subs.invalid/pl.vtt"), configs.map { it.uri.toString() })
        assertEquals(listOf("eng", "pol"), configs.map { it.language })
        assertEquals(listOf("application/x-subrip", "text/vtt"), configs.map { it.mimeType })
    }

    @Test
    fun corruptTorrentStreamRecoversOnceThenSurfacesReadableUnwrappedError() {
        val videoUrl = "http://127.0.0.1:1/video.mkv"
        val torrentReq = request().copy(
            source = StreamSource.RemoteTorrent(infoHash = "b".repeat(40), fileIdx = 0),
            serverConfig = com.velvet.core.model.RemoteServerConfig.parse("http://127.0.0.1:1").getOrThrow(),
            simulateExpiredUrl = videoUrl,
        )
        started(torrentReq)
        val varintError = PlaybackException(
            "Source error",
            androidx.media3.exoplayer.upstream.Loader.UnexpectedLoaderException(
                IllegalStateException("No valid varint length mask found"),
            ),
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
        )

        // First corrupt-piece crash on a RemoteTorrent enters bounded recovery instead of dying immediately.
        controller.playerListenerForTest.onPlayerError(varintError)
        assertEquals("RECOVERING_CORRUPT_STREAM", controller.uiState.value.status)
        assertNull("must not surface fatal error during recovery", controller.uiState.value.lastError)

        // Advance past the retry delay so the player re-prepares at the current position.
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(3))
        assertEquals("PREPARING", controller.uiState.value.status)

        // A second crash at the same unadvanced position stops retrying and surfaces a readable cause
        // (unwrapped from Loader.UnexpectedLoaderException so R8 never turns it into a 1-letter name).
        controller.playerListenerForTest.onPlayerError(varintError)
        assertEquals("ERROR", controller.uiState.value.status)
        assertEquals("ERROR_CODE_IO_UNSPECIFIED: IllegalStateException", controller.uiState.value.lastError)

        // DirectHttp streams do not trigger torrent corrupt-stream recovery, and still unwrap the cause.
        started(request())
        controller.playerListenerForTest.onPlayerError(varintError)
        assertEquals("ERROR", controller.uiState.value.status)
        assertEquals("ERROR_CODE_IO_UNSPECIFIED: IllegalStateException", controller.uiState.value.lastError)
    }

    @Test
    fun formatPlayerErrorNeverLeaksObfuscatedClassNameOrRendererTrackLabel() {
        @Suppress("ClassName")
        class o : Exception("raw-internal")
        val err = PlaybackException(
            "MediaCodecAudioRenderer error, format=Format(1, private-marker-track-label, audio/eac3)",
            o(),
            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
        )
        val formatted = VelvetPlayerController.formatPlayerError(err)
        assertEquals("ERROR_CODE_AUDIO_TRACK_INIT_FAILED", formatted)
        assertFalse("must not leak track label from renderer message", formatted.contains("private-marker"))
    }

    @Test
    fun corruptTorrentStreamRequiresForwardProgressForSecondRecoveryAndCapsAtTwo() {
        val videoUrl = "http://127.0.0.1:1/video.mkv"
        val torrentReq = request().copy(
            source = StreamSource.RemoteTorrent(infoHash = "c".repeat(40), fileIdx = 0),
            serverConfig = com.velvet.core.model.RemoteServerConfig.parse("http://127.0.0.1:1").getOrThrow(),
            simulateExpiredUrl = videoUrl,
        )
        val varintError = PlaybackException(
            "Source error",
            androidx.media3.exoplayer.upstream.Loader.UnexpectedLoaderException(
                IllegalStateException("No valid varint length mask found"),
            ),
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
        )

        // Backward seek after attempt 1 must NOT qualify for a second recovery.
        started(torrentReq)
        controller.seekTo(20_000L)
        idle()
        controller.playerListenerForTest.onPlayerError(varintError)
        assertEquals("RECOVERING_CORRUPT_STREAM", controller.uiState.value.status)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(3))
        assertEquals("PREPARING", controller.uiState.value.status)

        controller.seekTo(5_000L)
        idle()
        controller.playerListenerForTest.onPlayerError(varintError)
        assertEquals("backward seek must not earn another recovery", "ERROR", controller.uiState.value.status)

        // Forward advance >= 5 s earns attempt 2; a 3rd crash hits the 2-attempt cap.
        started(torrentReq)
        controller.seekTo(10_000L)
        idle()
        controller.playerListenerForTest.onPlayerError(varintError)
        assertEquals("RECOVERING_CORRUPT_STREAM", controller.uiState.value.status)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(3))
        assertEquals("PREPARING", controller.uiState.value.status)

        controller.seekTo(20_000L)
        idle()
        controller.playerListenerForTest.onPlayerError(varintError)
        assertEquals("forward progress >= 5s qualifies for attempt 2", "RECOVERING_CORRUPT_STREAM", controller.uiState.value.status)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(3))
        assertEquals("PREPARING", controller.uiState.value.status)

        controller.seekTo(40_000L)
        idle()
        controller.playerListenerForTest.onPlayerError(varintError)
        assertEquals("third crash exceeds 2-attempt cap", "ERROR", controller.uiState.value.status)
    }

    @Test
    fun updateOriginalLanguageSwitchesAudioAndSubtitlesUnlessUserPickedAudio() {
        fun audioGroup(lang: String, label: String, selected: Boolean, isDefault: Boolean = false) = Tracks.Group(
            TrackGroup(
                Format.Builder()
                    .setSampleMimeType(MimeTypes.AUDIO_AAC)
                    .setLanguage(lang)
                    .setLabel(label)
                    .setChannelCount(2)
                    .setSelectionFlags(if (isDefault) C.SELECTION_FLAG_DEFAULT else 0)
                    .build(),
            ),
            false,
            intArrayOf(C.FORMAT_HANDLED),
            booleanArrayOf(selected),
        )
        val enGroup = audioGroup("en", "English", selected = true, isDefault = true)
        val jaGroup = audioGroup("ja", "Japanese", selected = false)
        val enSubGroup = textGroup("en", selected = false)
        val tracks = Tracks(listOf(enGroup, jaGroup, enSubGroup))
        val prefs = TrackPreferences(audioLanguages = listOf("en"), subtitleLanguage = "en")

        // 1. Cold start (originalLanguage = null) selects English + subs off; late "ja" switches to Japanese + English subs.
        started(request(id = "late_lang", telemetry = true).copy(trackPreferences = prefs, originalLanguage = null))
        controller.playerListenerForTest.onTracksChanged(tracks)
        assertEquals("en", controller.uiState.value.tracks.audio.firstOrNull { it.selected }?.candidate?.language)
        assertNull(controller.uiState.value.tracks.selectedTextTrack)

        controller.updateOriginalLanguage("ja")
        assertEquals("ja", controller.uiState.value.tracks.audio.firstOrNull { it.selected }?.candidate?.language)
        assertEquals("en", controller.uiState.value.tracks.selectedTextTrack?.candidate?.language)
        val selectorParams = controller.trackSelectorForTest!!.parameters
        assertEquals(jaGroup.mediaTrackGroup, selectorParams.overrides.values.firstOrNull { it.type == C.TRACK_TYPE_AUDIO }?.mediaTrackGroup)
        assertEquals(enSubGroup.mediaTrackGroup, selectorParams.overrides.values.firstOrNull { it.type == C.TRACK_TYPE_TEXT }?.mediaTrackGroup)

        // 2. User manually selects English in-session -> late "ja" must NOT override user's pick.
        started(request(id = "late_lang_manual").copy(trackPreferences = prefs, originalLanguage = null))
        controller.playerListenerForTest.onTracksChanged(tracks)
        controller.selectAudioTrack(TrackRef(0, 0))
        controller.updateOriginalLanguage("ja")
        assertEquals("en", controller.uiState.value.tracks.audio.firstOrNull { it.selected }?.candidate?.language)
        assertEquals(enGroup.mediaTrackGroup, controller.trackSelectorForTest!!.parameters.overrides.values.firstOrNull { it.type == C.TRACK_TYPE_AUDIO }?.mediaTrackGroup)

        // 3. Remembered audio pick from prior session -> late "ja" must NOT override.
        val rememberedEn = AudioMemory(language = "en", codec = MimeTypes.AUDIO_AAC, channelCount = 2, label = "English", role = AudioRole.STANDARD, ordinal = 0)
        started(request(id = "late_lang_mem").copy(trackPreferences = prefs, titleTrackMemory = TitleTrackMemory(audio = rememberedEn), originalLanguage = null))
        controller.playerListenerForTest.onTracksChanged(tracks)
        controller.updateOriginalLanguage("ja")
        assertEquals("en", controller.uiState.value.tracks.audio.firstOrNull { it.selected }?.candidate?.language)

        // 4. Remembered subtitle-only choice (no audio pick) -> late "ja" switches audio while preserving SubtitleMemory.Off.
        started(request(id = "late_lang_submem").copy(trackPreferences = prefs, titleTrackMemory = TitleTrackMemory(subtitle = SubtitleMemory.Off), originalLanguage = null))
        controller.playerListenerForTest.onTracksChanged(tracks)
        assertEquals("en", controller.uiState.value.tracks.audio.firstOrNull { it.selected }?.candidate?.language)
        controller.updateOriginalLanguage("ja")
        assertEquals("ja", controller.uiState.value.tracks.audio.firstOrNull { it.selected }?.candidate?.language)
        assertNull("remembered SubtitleMemory.Off must stay off", controller.uiState.value.tracks.selectedTextTrack)

        // 5. Late "ja" arriving BEFORE first onTracksChanged applies immediately on first track announcement.
        started(request(id = "late_lang_before_tracks").copy(trackPreferences = prefs, originalLanguage = null))
        controller.updateOriginalLanguage("ja")
        controller.playerListenerForTest.onTracksChanged(tracks)
        assertEquals("ja", controller.uiState.value.tracks.audio.firstOrNull { it.selected }?.candidate?.language)
        assertEquals("en", controller.uiState.value.tracks.selectedTextTrack?.candidate?.language)

        // 6. Same-player recovery announces Tracks.EMPTY, late "ja" arrives while tracks are empty,
        // then non-empty tracks return -> pending reselection must switch audio to "ja" + "en" subs.
        started(request(id = "late_lang_during_recovery").copy(trackPreferences = prefs, originalLanguage = null))
        controller.playerListenerForTest.onTracksChanged(tracks)
        assertEquals("en", controller.uiState.value.tracks.audio.firstOrNull { it.selected }?.candidate?.language)
        controller.playerListenerForTest.onTracksChanged(Tracks.EMPTY)
        controller.updateOriginalLanguage("ja")
        controller.playerListenerForTest.onTracksChanged(tracks)
        assertEquals("ja", controller.uiState.value.tracks.audio.firstOrNull { it.selected }?.candidate?.language)
        assertEquals("en", controller.uiState.value.tracks.selectedTextTrack?.candidate?.language)
        assertEquals(jaGroup.mediaTrackGroup, controller.trackSelectorForTest!!.parameters.overrides.values.firstOrNull { it.type == C.TRACK_TYPE_AUDIO }?.mediaTrackGroup)

        // 7. Known fallback language ("ja") corrected later by explicit language ("en") switches audio to "en" + subs off.
        started(request(id = "late_lang_correction").copy(trackPreferences = prefs, originalLanguage = "ja"))
        controller.playerListenerForTest.onTracksChanged(tracks)
        assertEquals("ja", controller.uiState.value.tracks.audio.firstOrNull { it.selected }?.candidate?.language)
        controller.updateOriginalLanguage("en")
        assertEquals("en", controller.uiState.value.tracks.audio.firstOrNull { it.selected }?.candidate?.language)
        assertNull(controller.uiState.value.tracks.selectedTextTrack)

        // 8. Inferred fallback ("ja") invalidated later (updateOriginalLanguage(null), e.g. co-production meta)
        // switches audio back to preferred "en" + subs off, both live and across Tracks.EMPTY recovery,
        // while preserving an explicit viewer pick.
        started(request(id = "late_lang_cleared").copy(trackPreferences = prefs, originalLanguage = "ja"))
        controller.playerListenerForTest.onTracksChanged(tracks)
        assertEquals("ja", controller.uiState.value.tracks.audio.firstOrNull { it.selected }?.candidate?.language)
        controller.updateOriginalLanguage(null)
        assertEquals("en", controller.uiState.value.tracks.audio.firstOrNull { it.selected }?.candidate?.language)
        assertNull(controller.uiState.value.tracks.selectedTextTrack)

        started(request(id = "late_lang_cleared_recovery").copy(trackPreferences = prefs, originalLanguage = "ja"))
        controller.playerListenerForTest.onTracksChanged(tracks)
        controller.playerListenerForTest.onTracksChanged(Tracks.EMPTY)
        controller.updateOriginalLanguage(null)
        controller.playerListenerForTest.onTracksChanged(tracks)
        assertEquals("en", controller.uiState.value.tracks.audio.firstOrNull { it.selected }?.candidate?.language)
        assertNull(controller.uiState.value.tracks.selectedTextTrack)

        started(request(id = "late_lang_cleared_manual").copy(trackPreferences = prefs, originalLanguage = "ja"))
        controller.playerListenerForTest.onTracksChanged(tracks)
        controller.selectAudioTrack(TrackRef(1, 0))
        controller.updateOriginalLanguage(null)
        assertEquals("manual ja pick must survive fallback invalidation", "ja", controller.uiState.value.tracks.audio.firstOrNull { it.selected }?.candidate?.language)
    }
}
