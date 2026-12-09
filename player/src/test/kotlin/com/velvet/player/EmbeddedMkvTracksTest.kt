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
    fun atmosAndAudioDescriptionAreKnownWhenTheTracksAreFirstAnnounced() {
        // FFmpeg-made MKV: E-AC-3 5.1 whose first frame header was patched to a JOC (Atmos) header,
        // TrueHD whose first major sync has the 16-channel presentation bit set, and an AAC track
        // flagged FlagVisualImpaired. No label mentions Atmos or description.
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
        val audioFormats = announced.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.map { it.getTrackFormat(0) }
        assertEquals(MimeTypes.AUDIO_E_AC3_JOC, audioFormats[0].sampleMimeType)
        assertTrue("TrueHD Atmos marked", TrueHdAtmos.isMarked(audioFormats[1]))
        assertTrue(!TrueHdAtmos.isMarked(audioFormats[0]))

        val tracks = Tracks(announced.groups.map { g -> Tracks.Group(g.mediaTrackGroup, false, IntArray(g.length) { C.FORMAT_HANDLED }, BooleanArray(g.length)) })
        val candidates = Media3TrackSelection.candidates(tracks, isPassthrough = { it.sampleMimeType == MimeTypes.AUDIO_TRUEHD })
        assertEquals(listOf(true, true, false), candidates.audio.map { it.isAtmos })
        assertTrue("FlagVisualImpaired read", candidates.audio[2].flaggedDescribesVideo)
        // Passthrough Atmos first: the 2-channel TrueHD Atmos beats the 6-channel E-AC-3 decoded here.
        val selection = TrackSelectionEngine.select(candidates.audio, candidates.text, TrackPreferences())
        assertEquals(AudioChoice.Track(candidates.audio[1].ref), selection.audio)
    }
}
