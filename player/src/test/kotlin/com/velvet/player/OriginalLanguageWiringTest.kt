package com.velvet.player

import android.content.Context
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.StreamSource
import com.velvet.core.model.tracks.AudioMemory
import com.velvet.core.model.tracks.AudioRole
import com.velvet.core.model.tracks.TitleTrackMemory
import com.velvet.core.model.tracks.TrackPreferences
import com.velvet.core.storage.PlaybackResumeDao
import com.velvet.core.storage.PlaybackResumeEntity
import com.velvet.core.storage.PlaybackResumeStore
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Verifies Issue #26 through the real [VelvetPlayerController]:
 * - Original-language audio track (e.g. Japanese) is picked over English in a multi-audio file,
 *   and English subtitles turn on by the existing subtitle rule.
 * - A remembered manual audio pick still wins over originalLanguage.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OriginalLanguageWiringTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var controller: VelvetPlayerController

    private val memoryDao = object : PlaybackResumeDao {
        private val map = LinkedHashMap<String, PlaybackResumeEntity>()
        override suspend fun upsert(entity: PlaybackResumeEntity) { map[entity.contentKey] = entity }
        override suspend fun getByContentKey(contentKey: String): PlaybackResumeEntity? = map[contentKey]
        override suspend fun getMostRecent(): PlaybackResumeEntity? = map.values.lastOrNull()
        override suspend fun deleteByContentKey(contentKey: String) { map.remove(contentKey) }
    }

    @After
    fun tearDown() {
        if (::controller.isInitialized) controller.release()
    }

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
            Thread.sleep(10)
        }
    }

    private fun multiAudioTracks(): Tracks = Tracks(
        listOf(
            supportedGroup(
                Format.Builder()
                    .setId("en-atmos")
                    .setSampleMimeType(MimeTypes.AUDIO_E_AC3_JOC)
                    .setLanguage("en")
                    .setChannelCount(6)
                    .build(),
                selected = true,
            ),
            supportedGroup(
                Format.Builder()
                    .setId("ja-51")
                    .setSampleMimeType(MimeTypes.AUDIO_E_AC3)
                    .setLanguage("ja")
                    .setChannelCount(6)
                    .build(),
                selected = false,
            ),
            supportedGroup(
                Format.Builder()
                    .setId("ru-51")
                    .setSampleMimeType(MimeTypes.AUDIO_E_AC3)
                    .setLanguage("ru")
                    .setChannelCount(6)
                    .build(),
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

    @Test
    fun controllerPicksOriginalJapaneseAudioOverEnglishAtmosAndEnablesEnglishSubtitles() {
        controller = VelvetPlayerController(context, PlaybackResumeStore(memoryDao)).apply {
            passthroughCheck = { true }
        }
        controller.start(
            PlaybackRequest(
                fixtureId = "orig-lang-ja",
                contentKey = "orig-lang-ja",
                source = StreamSource.DirectHttp("https://example.invalid/anime.mkv"),
                trackPreferences = TrackPreferences(audioLanguages = listOf("en", "pl"), subtitleLanguage = "en"),
                originalLanguage = "ja",
                telemetryEnabled = false,
            ),
        )
        waitUntil("player builds") { controller.playerForTest != null }

        controller.playerListenerForTest.onTracksChanged(multiAudioTracks())
        val ui = controller.uiState.value
        assertEquals("ja", ui.tracks.selectedAudioTrack?.candidate?.language)
        assertEquals("en", ui.tracks.selectedTextTrack?.candidate?.language)
        assertTrue(ui.subtitlesEnabled)
    }

    @Test
    fun controllerHonorsRememberedEnglishAudioPickOverOriginalLanguage() {
        controller = VelvetPlayerController(context, PlaybackResumeStore(memoryDao)).apply {
            passthroughCheck = { true }
        }
        val rememberedEn = TitleTrackMemory(
            audio = AudioMemory(
                language = "en",
                codec = MimeTypes.AUDIO_E_AC3_JOC,
                channelCount = 6,
                label = null,
                role = AudioRole.STANDARD,
                ordinal = 0,
            ),
        )
        controller.start(
            PlaybackRequest(
                fixtureId = "orig-lang-remembered",
                contentKey = "orig-lang-remembered",
                source = StreamSource.DirectHttp("https://example.invalid/anime.mkv"),
                trackPreferences = TrackPreferences(audioLanguages = listOf("en", "pl"), subtitleLanguage = "en"),
                titleTrackMemory = rememberedEn,
                originalLanguage = "ja",
                telemetryEnabled = false,
            ),
        )
        waitUntil("player builds") { controller.playerForTest != null }

        controller.playerListenerForTest.onTracksChanged(multiAudioTracks())
        val ui = controller.uiState.value
        assertEquals("en", ui.tracks.selectedAudioTrack?.candidate?.language)
        assertNull("spoken English audio keeps subtitles off", ui.tracks.selectedTextTrack)
        assertFalse(ui.subtitlesEnabled)
    }

    private fun supportedGroup(format: Format, selected: Boolean): Tracks.Group =
        Tracks.Group(
            TrackGroup(format),
            false,
            intArrayOf(C.FORMAT_HANDLED),
            booleanArrayOf(selected),
        )
}
