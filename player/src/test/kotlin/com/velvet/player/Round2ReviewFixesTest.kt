package com.velvet.player

import android.content.Context
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.ExternalSubtitle
import com.velvet.core.model.StreamSource
import com.velvet.core.model.SubtitleFormat
import com.velvet.core.model.subtitles.SubtitleOffsetKey
import com.velvet.core.model.tracks.SubtitleMemory
import com.velvet.core.model.tracks.TitleTrackMemory
import com.velvet.core.model.tracks.TrackPreferences
import com.velvet.core.model.tracks.TrackSelectionEngine
import com.velvet.core.storage.PlaybackResumeDao
import com.velvet.core.storage.PlaybackResumeEntity
import com.velvet.core.storage.PlaybackResumeStore
import java.time.Duration
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * End-to-end Robolectric verification of Round 2 review findings through the real
 * [VelvetPlayerController]:
 * - Finding 2: 404 or HTML-as-text/vtt external subtitles finish cleanly so playback reaches ENDED.
 * - Finding 3: Media3 MergingMediaPeriod-prefixed addon format IDs stay external and keep pure hash offset keys.
 * - Finding 4: Remembered addon subtitle picks match by addonId|id|url hash across flipped addon order.
 * - Finding 7: Manual audio switch to an unspoken language applies the subtitle rule when remembered sub is missing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Round2ReviewFixesTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var server: MockWebServer
    private lateinit var controller: VelvetPlayerController

    private val memoryDao = object : PlaybackResumeDao {
        private val map = LinkedHashMap<String, PlaybackResumeEntity>()
        override suspend fun upsert(entity: PlaybackResumeEntity) { map[entity.contentKey] = entity }
        override suspend fun getByContentKey(contentKey: String): PlaybackResumeEntity? = map[contentKey]
        override suspend fun getMostRecent(): PlaybackResumeEntity? = map.values.lastOrNull()
        override suspend fun deleteByContentKey(contentKey: String) { map.remove(contentKey) }
    }

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        if (::controller.isInitialized) controller.release()
        server.shutdown()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))

    private fun waitUntil(what: String, timeoutMs: Long = 12_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) {
                val ui = if (::controller.isInitialized) controller.uiState.value else null
                "timed out waiting for $what; status=${ui?.status} playbackState=${ui?.playbackState} error=${ui?.lastError}"
            }
            idle()
            Thread.sleep(10)
        }
    }

    private fun serveClipAndSubtitle(subPath: String, subResponse: () -> MockResponse): ByteArray {
        val clipBytes = javaClass.getResourceAsStream("/media/lang-eng-hrv-1s.mp4")!!.readBytes()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/clip.mp4" -> MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "video/mp4")
                    .setBody(Buffer().write(clipBytes))
                subPath -> subResponse()
                else -> MockResponse().setResponseCode(404)
            }
        }
        return clipBytes
    }

    @Test
    fun failed404ExternalSubtitleStillReachesEndedState() {
        serveClipAndSubtitle("/broken.srt") { MockResponse().setResponseCode(404) }
        controller = VelvetPlayerController(
            context = context,
            resumeStore = PlaybackResumeStore(memoryDao),
        ).apply { passthroughCheck = { false } }
        val brokenSub = ExternalSubtitle(
            id = "missing-en",
            lang = "en",
            url = server.url("/broken.srt").toString(),
            addonId = "opensubs",
            format = SubtitleFormat.SRT,
        )
        controller.start(
            PlaybackRequest(
                fixtureId = "r2-404-sub",
                contentKey = "r2-404-sub",
                source = StreamSource.DirectHttp(server.url("/clip.mp4").toString()),
                externalSubtitles = listOf(brokenSub),
                subtitlesEnabled = true,
                preferredSubtitleLanguage = "en",
                telemetryEnabled = false,
            ),
        )
        waitUntil("player builds") { controller.playerForTest != null }
        // Disable video/audio renderers in Robolectric headless runtime so timing advances straight to EOS while text renderer stays active.
        val selector = controller.trackSelectorForTest!!
        selector.parameters = selector.buildUponParameters()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .build()

        waitUntil("tracks announced with 404 addon subtitle") {
            controller.uiState.value.tracks.text.isNotEmpty()
        }
        val textTrack = controller.uiState.value.tracks.text.single()
        assertTrue("MergingMediaPeriod addon subtitle must be reported as external", textTrack.candidate.external)
        controller.selectSubtitleTrack(textTrack.ref)

        waitUntil("playback reaches STATE_ENDED despite 404 external subtitle") {
            controller.uiState.value.playbackState == Player.STATE_ENDED
        }
        assertNull("no fatal player error on 404 external subtitle", controller.uiState.value.lastError)
    }

    @Test
    fun htmlLabelledTextVttExternalSubtitleStillReachesEndedState() {
        serveClipAndSubtitle("/error-page.vtt") {
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/vtt; charset=utf-8")
                .setBody("<!DOCTYPE html><html><body>502 Bad Gateway</body></html>")
        }
        controller = VelvetPlayerController(
            context = context,
            resumeStore = PlaybackResumeStore(memoryDao),
        ).apply { passthroughCheck = { false } }
        val htmlVttSub = ExternalSubtitle(
            id = "html-vtt",
            lang = "en",
            url = server.url("/error-page.vtt").toString(),
            addonId = "opensubs",
            format = SubtitleFormat.WEBVTT,
        )
        controller.start(
            PlaybackRequest(
                fixtureId = "r2-html-vtt",
                contentKey = "r2-html-vtt",
                source = StreamSource.DirectHttp(server.url("/clip.mp4").toString()),
                externalSubtitles = listOf(htmlVttSub),
                subtitlesEnabled = true,
                preferredSubtitleLanguage = "en",
                telemetryEnabled = false,
            ),
        )
        waitUntil("player builds") { controller.playerForTest != null }
        val selector = controller.trackSelectorForTest!!
        selector.parameters = selector.buildUponParameters()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .build()

        waitUntil("tracks announced with HTML text/vtt addon subtitle") {
            controller.uiState.value.tracks.text.isNotEmpty()
        }
        val textTrack = controller.uiState.value.tracks.text.single()
        controller.selectSubtitleTrack(textTrack.ref)

        waitUntil("playback reaches STATE_ENDED despite HTML-as-text/vtt subtitle") {
            controller.uiState.value.playbackState == Player.STATE_ENDED
        }
        assertNull("no fatal player error on HTML-as-text/vtt subtitle", controller.uiState.value.lastError)
    }

    @Test
    fun mergingMediaPeriodPrefixedAddonTracksKeepPureIdentityHashOffsetKeyAndRestoreAcrossFlippedOrder() {
        controller = VelvetPlayerController(
            context = context,
            resumeStore = PlaybackResumeStore(memoryDao),
        ).apply { passthroughCheck = { false } }
        val subA = ExternalSubtitle(
            id = "same-id",
            lang = "en",
            label = "English",
            url = "https://subs-a.invalid/en.srt",
            addonId = "addon.alpha",
            format = SubtitleFormat.SRT,
        )
        val subB = ExternalSubtitle(
            id = "same-id",
            lang = "en",
            label = "English",
            url = "https://subs-b.invalid/en.srt",
            addonId = "addon.beta",
            format = SubtitleFormat.SRT,
        )
        val expectedHashA = SubtitleOffsetKey.addonTrack(VelvetPlayerController.addonSubtitleIdentity(subA))
        val expectedHashB = SubtitleOffsetKey.addonTrack(VelvetPlayerController.addonSubtitleIdentity(subB))

        // Play 1: addon order [subA, subB]; MergingMediaPeriod prefixes period indices "1:" and "2:".
        controller.start(
            PlaybackRequest(
                fixtureId = "r2-addon-order-1",
                contentKey = "r2-addon-order-1",
                source = StreamSource.DirectHttp(server.url("/clip.mp4").toString()),
                externalSubtitles = listOf(subA, subB),
                trackPreferences = TrackPreferences(audioLanguages = listOf("en"), subtitleLanguage = "en"),
                telemetryEnabled = false,
            ),
        )
        waitUntil("player builds for play 1") { controller.playerForTest != null }

        val play1Tracks = Tracks(
            listOf(
                supportedGroup(
                    Format.Builder().setId("0:audio-ja").setSampleMimeType(MimeTypes.AUDIO_AAC).setLanguage("ja").setChannelCount(2).build(),
                    selected = true,
                ),
                supportedGroup(
                    Format.Builder()
                        .setId("1:addon:0:${expectedHashA.removePrefix("addon:")}")
                        .setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES)
                        .setCodecs(MimeTypes.APPLICATION_SUBRIP)
                        .setLanguage("en")
                        .setLabel("English")
                        .build(),
                    selected = false,
                ),
                supportedGroup(
                    Format.Builder()
                        .setId("2:addon:1:${expectedHashB.removePrefix("addon:")}")
                        .setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES)
                        .setCodecs(MimeTypes.APPLICATION_SUBRIP)
                        .setLanguage("en")
                        .setLabel("English")
                        .build(),
                    selected = false,
                ),
            ),
        )
        controller.playerListenerForTest.onTracksChanged(play1Tracks)
        val announced1 = controller.uiState.value.tracks.text
        assertEquals(2, announced1.size)
        assertTrue("MergingMediaPeriod-prefixed addon 0 must be marked external", announced1[0].candidate.external)
        assertTrue("MergingMediaPeriod-prefixed addon 1 must be marked external", announced1[1].candidate.external)
        assertEquals("offset key excludes period and list index for subA", expectedHashA, announced1[0].offsetTrackKey)
        assertEquals("offset key excludes period and list index for subB", expectedHashB, announced1[1].offsetTrackKey)

        // Viewer manually picks subB (index 1).
        val rememberedB = TrackSelectionEngine.rememberSubtitle(announced1.map { it.candidate }, announced1[1].candidate)

        // Play 2: addons arrive in reversed order [subB, subA] -> subB is now period 1, index 0.
        controller.start(
            PlaybackRequest(
                fixtureId = "r2-addon-order-2",
                contentKey = "r2-addon-order-2",
                source = StreamSource.DirectHttp(server.url("/clip.mp4").toString()),
                externalSubtitles = listOf(subB, subA),
                trackPreferences = TrackPreferences(audioLanguages = listOf("en"), subtitleLanguage = "en"),
                titleTrackMemory = TitleTrackMemory(subtitle = rememberedB),
                telemetryEnabled = false,
            ),
        )
        waitUntil("player builds for play 2") { controller.playerForTest != null }

        val play2Tracks = Tracks(
            listOf(
                supportedGroup(
                    Format.Builder().setId("0:audio-ja").setSampleMimeType(MimeTypes.AUDIO_AAC).setLanguage("ja").setChannelCount(2).build(),
                    selected = true,
                ),
                supportedGroup(
                    Format.Builder()
                        .setId("1:addon:0:${expectedHashB.removePrefix("addon:")}")
                        .setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES)
                        .setCodecs(MimeTypes.APPLICATION_SUBRIP)
                        .setLanguage("en")
                        .setLabel("English")
                        .build(),
                    selected = false,
                ),
                supportedGroup(
                    Format.Builder()
                        .setId("2:addon:1:${expectedHashA.removePrefix("addon:")}")
                        .setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES)
                        .setCodecs(MimeTypes.APPLICATION_SUBRIP)
                        .setLanguage("en")
                        .setLabel("English")
                        .build(),
                    selected = false,
                ),
            ),
        )
        controller.playerListenerForTest.onTracksChanged(play2Tracks)
        val selected2 = controller.uiState.value.tracks.selectedTextTrack
        assertNotNull(selected2)
        assertEquals("subB must be restored by addon identity hash even when it moved to index 0", expectedHashB, selected2!!.offsetTrackKey)
    }

    @Test
    fun manualAudioChangeToUnspokenLanguageAppliesSubtitleRuleWhenRememberedSubIsUnavailable() {
        controller = VelvetPlayerController(
            context = context,
            resumeStore = PlaybackResumeStore(memoryDao),
        ).apply { passthroughCheck = { false } }
        // Episode 1 remembered Polish subtitles; Episode 2 only has English subtitles.
        val missingPolishMemory = TitleTrackMemory(
            subtitle = SubtitleMemory.Track(language = "pl", forced = false, hearingImpaired = false, label = "Polish"),
        )
        controller.start(
            PlaybackRequest(
                fixtureId = "r2-missing-sub-audio-switch",
                contentKey = "r2-missing-sub-audio-switch",
                source = StreamSource.DirectHttp(server.url("/clip.mp4").toString()),
                trackPreferences = TrackPreferences(audioLanguages = listOf("en"), subtitleLanguage = "en"),
                titleTrackMemory = missingPolishMemory,
                telemetryEnabled = false,
            ),
        )
        waitUntil("player builds") { controller.playerForTest != null }

        val tracks = Tracks(
            listOf(
                supportedGroup(
                    Format.Builder().setId("en-audio").setSampleMimeType(MimeTypes.AUDIO_AAC).setLanguage("en").setChannelCount(6).build(),
                    selected = true,
                ),
                supportedGroup(
                    Format.Builder().setId("ja-audio").setSampleMimeType(MimeTypes.AUDIO_AAC).setLanguage("ja").setChannelCount(6).build(),
                    selected = false,
                ),
                supportedGroup(
                    Format.Builder()
                        .setId("en-sub")
                        .setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES)
                        .setCodecs(MimeTypes.APPLICATION_SUBRIP)
                        .setLanguage("en")
                        .setLabel("English")
                        .build(),
                    selected = false,
                ),
            ),
        )
        controller.playerListenerForTest.onTracksChanged(tracks)
        assertEquals("starts on English audio", "en", controller.uiState.value.tracks.selectedAudioTrack?.candidate?.language)
        assertNull("starts with subtitles off for spoken English audio", controller.uiState.value.tracks.selectedTextTrack)
        assertFalse(controller.uiState.value.subtitlesEnabled)

        // Manually switch audio to unspoken Japanese -> rule must turn English subtitles ON.
        val jaTrack = controller.uiState.value.tracks.audio.first { it.candidate.language == "ja" }
        controller.selectAudioTrack(jaTrack.ref)

        assertEquals("ja", controller.uiState.value.tracks.selectedAudioTrack?.candidate?.language)
        assertEquals(
            "English subtitles must turn on when switching to unspoken Japanese audio with unavailable remembered sub",
            "en",
            controller.uiState.value.tracks.selectedTextTrack?.candidate?.language,
        )
        assertTrue(controller.uiState.value.subtitlesEnabled)
        val params = controller.trackSelectorForTest!!.parameters
        assertFalse("text track type must be enabled on selector", params.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT))
    }

    private fun supportedGroup(format: Format, selected: Boolean): Tracks.Group =
        Tracks.Group(
            TrackGroup(format),
            false,
            intArrayOf(C.FORMAT_HANDLED),
            booleanArrayOf(selected),
        )
}
