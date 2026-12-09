package com.velvet.player

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.tracks.AudioChoice
import com.velvet.core.model.tracks.TextChoice
import com.velvet.core.model.tracks.TrackPreferences
import com.velvet.core.model.tracks.TrackSelectionEngine
import java.io.File
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A real ExoPlayer with Velvet's extractor and renderer factories on a small MKV made with FFmpeg
 * 9.0.2 (`flags-subs-16x16-15s.mkv`): audio 1 is flagged default and `FlagCommentary` with no telling
 * label, audio 2 is plain; subtitle 1 is plain SRT (A 1-3 s, B 2-4 s, C 10-12 s), subtitle 2 is
 * flagged `FlagHearingImpaired`. Proves the flags reach the track choice, and that an embedded
 * subtitle track is shifted live, also after a seek.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EmbeddedMkvTracksTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val dir = File(context.cacheDir, "embedded-mkv-test").apply { mkdirs() }
    private lateinit var player: ExoPlayer
    @Volatile private var onScreen: List<String> = emptyList()

    @After
    fun tearDown() {
        if (::player.isInitialized) player.release()
        dir.deleteRecursively()
    }

    // Robolectric's clock moves only when the main looper is idled forward.
    private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000L
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what; on screen $onScreen" }
            idle()
            Thread.sleep(10)
        }
    }

    private fun showsAt(positionMs: Long, expected: List<String>) {
        player.seekTo(positionMs)
        waitUntil("$expected at $positionMs ms") { player.playbackState == Player.STATE_READY && onScreen == expected }
    }

    @Test
    fun matroskaFlagsReachTheChoiceAndEmbeddedSubtitlesShift() {
        val clip = File(dir, "clip.mkv").apply {
            writeBytes(this@EmbeddedMkvTracksTest.javaClass.getResourceAsStream("/media/flags-subs-16x16-15s.mkv")!!.readBytes())
        }
        player = ExoPlayer.Builder(context, VelvetRenderersFactory(context, ObservingMediaCodecAdapterFactory(context, { _, _ -> })))
            .setMediaSourceFactory(DefaultMediaSourceFactory(context, VelvetExtractorsFactory()))
            .build()
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
            .build()
        player.addListener(
            object : Player.Listener {
                override fun onCues(cueGroup: CueGroup) {
                    onScreen = cueGroup.cues.map { it.text.toString() }
                }
            },
        )
        player.setMediaItem(MediaItem.fromUri(Uri.fromFile(clip)))
        player.prepare()
        waitUntil("ready") { player.playbackState == Player.STATE_READY }

        // Robolectric has no AAC decoder, so the player marks the audio tracks unsupported; the
        // groups are the extractor's, so treat every track as playable for the choice.
        val tracks = Tracks(
            player.currentTracks.groups.map { g ->
                Tracks.Group(g.mediaTrackGroup, false, IntArray(g.length) { C.FORMAT_HANDLED }, BooleanArray(g.length))
            },
        )
        val candidates = Media3TrackSelection.candidates(tracks, isPassthrough = { false })
        assertEquals(2, candidates.audio.size)
        assertTrue("FlagCommentary read", candidates.audio[0].flaggedCommentary && candidates.audio[0].isDefault)
        assertTrue(!candidates.audio[1].flaggedCommentary)
        assertEquals(2, candidates.text.size)
        assertTrue("FlagHearingImpaired read", candidates.text[1].flaggedHearingImpaired && !candidates.text[0].flaggedHearingImpaired)

        // English audio the viewer does not speak: the plain audio track, the plain English subtitles.
        val selection = TrackSelectionEngine.select(candidates.audio, candidates.text, TrackPreferences(spokenLanguages = listOf("pl")))
        assertEquals(AudioChoice.Track(candidates.audio[1].ref), selection.audio)
        assertEquals(TextChoice.Track(candidates.text[0].ref), selection.text)
        player.trackSelectionParameters = Media3TrackSelection.applyTo(player.trackSelectionParameters, tracks, selection)

        showsAt(1_500, listOf("A"))
        ShiftedTextRenderer.setSubtitleOffsetMs(player, 1_000)
        waitUntil("A hidden by +1000 ms") { onScreen.isEmpty() }
        showsAt(3_500, listOf("A", "B"))
        ShiftedTextRenderer.setSubtitleOffsetMs(player, -250)
        waitUntil("B by -250 ms") { onScreen == listOf("B") }
        showsAt(9_800, listOf("C"))
        showsAt(11_800, emptyList())
    }

    @Test
    fun croatianInMedia3sMacrolanguageFormMatchesAPreferredHr() {
        // FFmpeg-made 1 s files with an English and a Croatian AAC track, the Croatian one tagged
        // with the legacy ISO 639-2 code "hrv" (no Matroska LanguageBCP47). Media3 1.9.0 turns it
        // into "hbs-hrv"; the preference [hr, en] must still pick Croatian.
        for (name in listOf("lang-eng-hrv-1s.mkv", "lang-eng-hrv-1s.mp4")) {
            val clip = File(dir, name).apply {
                writeBytes(this@EmbeddedMkvTracksTest.javaClass.getResourceAsStream("/media/$name")!!.readBytes())
            }
            player = ExoPlayer.Builder(context, VelvetRenderersFactory(context, ObservingMediaCodecAdapterFactory(context, { _, _ -> })))
                .setMediaSourceFactory(DefaultMediaSourceFactory(context, VelvetExtractorsFactory()))
                .build()
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                .build()
            player.setMediaItem(MediaItem.fromUri(Uri.fromFile(clip)))
            player.prepare()
            waitUntil("$name tracks") { !player.currentTracks.isEmpty }
            val tracks = Tracks(player.currentTracks.groups.map { g -> Tracks.Group(g.mediaTrackGroup, false, IntArray(g.length) { C.FORMAT_HANDLED }, BooleanArray(g.length)) })
            val candidates = Media3TrackSelection.candidates(tracks, isPassthrough = { false })
            assertEquals(name, listOf("en", "hbs-hrv"), candidates.audio.map { it.language })
            val selection = TrackSelectionEngine.select(candidates.audio, candidates.text, TrackPreferences(audioLanguages = listOf("hr", "en")))
            assertEquals(name, AudioChoice.Track(candidates.audio[1].ref), selection.audio)
            player.release()
        }
    }

    @Test
    fun audioDescriptionIsKnownAtAnnouncementAndTheChoiceFollowsChannels() {
        // FFmpeg-made MKV: E-AC-3 5.1 whose first frame header was patched to a JOC (Atmos) header,
        // a 2-channel TrueHD track, and an AAC track flagged FlagVisualImpaired. No label mentions
        // Atmos or description. The tracks are announced as stock Media3 announces them.
        val clip = File(dir, "atmos.mkv").apply {
            writeBytes(this@EmbeddedMkvTracksTest.javaClass.getResourceAsStream("/media/atmos-flags-16x16-2s.mkv")!!.readBytes())
        }
        player = ExoPlayer.Builder(context, VelvetRenderersFactory(context, ObservingMediaCodecAdapterFactory(context, { _, _ -> })))
            .setMediaSourceFactory(DefaultMediaSourceFactory(context, VelvetExtractorsFactory()))
            .build()
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
            .build()
        var firstAnnounced: Tracks? = null
        player.addListener(
            object : Player.Listener {
                override fun onTracksChanged(tracks: Tracks) {
                    if (firstAnnounced == null && !tracks.isEmpty) firstAnnounced = tracks
                }
            },
        )
        player.setMediaItem(MediaItem.fromUri(Uri.fromFile(clip)))
        player.prepare()
        waitUntil("tracks") { firstAnnounced != null }

        val announced = firstAnnounced!!
        val tracks = Tracks(announced.groups.map { g -> Tracks.Group(g.mediaTrackGroup, false, IntArray(g.length) { C.FORMAT_HANDLED }, BooleanArray(g.length)) })
        val candidates = Media3TrackSelection.candidates(tracks, isPassthrough = { false })
        assertTrue("FlagVisualImpaired read", candidates.audio[2].flaggedDescribesVideo)
        // The JOC upgrade runs on the loading thread at the first E-AC-3 sample, while the playback
        // thread announces the tracks from each sample queue's latest format
        // (ProgressiveMediaPeriod.maybeFinishPrepare reads SampleQueue.getUpstreamFormat), so the
        // first announcement may carry either form. The choice must be the same for both.
        assertTrue(candidates.audio[0].codec, candidates.audio[0].codec in setOf(MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC))
        assertEquals(listOf(MimeTypes.AUDIO_TRUEHD, MimeTypes.AUDIO_AAC), candidates.audio.drop(1).map { it.codec })
        val eac3 = candidates.audio[0]
        for (announced in listOf(eac3.copy(codec = MimeTypes.AUDIO_E_AC3, isAtmos = false), eac3.copy(codec = MimeTypes.AUDIO_E_AC3_JOC, isAtmos = true))) {
            // Most channels first (Atmos or not, decoded here), so the 5.1 E-AC-3, not the description track.
            val audio = listOf(announced) + candidates.audio.drop(1)
            val selection = TrackSelectionEngine.select(audio, candidates.text, TrackPreferences())
            assertEquals(announced.codec, AudioChoice.Track(eac3.ref), selection.audio)
        }
    }
}
