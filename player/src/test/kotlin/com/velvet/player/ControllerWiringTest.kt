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
            idle()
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
}
