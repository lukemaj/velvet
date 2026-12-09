package com.velvet.player

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A real ExoPlayer built with [VelvetRenderersFactory] plays a clip with an addon-style SRT file
 * loaded beside it: Media3 parses the file during extraction and the cues reach the screen through
 * [ShiftedTextRenderer], shifted by the offset set while paused and kept across a seek.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SubtitleOffsetPlaybackTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val dir = File(context.cacheDir, "subtitle-offset-test").apply { mkdirs() }
    private lateinit var player: ExoPlayer
    @Volatile private var onScreen: List<String> = emptyList()

    @After
    fun tearDown() {
        if (::player.isInitialized) player.release()
        dir.deleteRecursively()
    }

    // Robolectric's clock only moves when the main looper is idled forward; the player's delayed
    // work (its render loop) needs that.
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
    fun addonSubtitleIsShiftedLiveAndAfterSeeks() {
        val clip = File(dir, "clip.mp4").apply {
            writeBytes(this@SubtitleOffsetPlaybackTest.javaClass.getResourceAsStream("/media/black-16x16-60s.mp4")!!.readBytes())
        }
        val srt = File(dir, "addon.srt").apply {
            writeText(
                "1\n00:00:01,000 --> 00:00:03,000\nA\n\n" +
                    "2\n00:00:02,000 --> 00:00:04,000\nB\n\n" +
                    "3\n00:00:10,000 --> 00:00:12,000\nC\n",
            )
        }
        player = ExoPlayer.Builder(context, VelvetRenderersFactory(context, ObservingMediaCodecAdapterFactory(context, { _, _ -> }))).build()
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .setPreferredTextLanguage("en")
            .build()
        player.addListener(
            object : Player.Listener {
                override fun onCues(cueGroup: CueGroup) {
                    onScreen = cueGroup.cues.map { it.text.toString() }
                }
            },
        )
        val polishSrt = File(dir, "addon-pl.srt").apply {
            writeText("1\n00:00:05,000 --> 00:00:07,000\nP\n\n2\n00:00:13,000 --> 00:00:15,000\nQ\n")
        }
        player.setMediaItem(
            MediaItem.Builder()
                .setUri(Uri.fromFile(clip))
                .setSubtitleConfigurations(
                    listOf(
                        MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(srt))
                            .setMimeType(MimeTypes.APPLICATION_SUBRIP)
                            .setLanguage("en")
                            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                            .build(),
                        MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(polishSrt))
                            .setMimeType(MimeTypes.APPLICATION_SUBRIP)
                            .setLanguage("pl")
                            .build(),
                    ),
                )
                .build(),
        )
        player.prepare()
        waitUntil("ready") { player.playbackState == Player.STATE_READY }

        val textRenderers = (0 until player.rendererCount).map { player.getRenderer(it) }
            .filter { it.trackType == C.TRACK_TYPE_TEXT }
        assertTrue(textRenderers.first() is ShiftedTextRenderer)

        showsAt(1_500, listOf("A"))
        // Paused: the new offset reaches the screen without playing or seeking.
        ShiftedTextRenderer.setSubtitleOffsetMs(player, 1_000)
        waitUntil("A hidden by +1000 ms") { onScreen.isEmpty() }
        showsAt(3_500, listOf("A", "B"))
        ShiftedTextRenderer.setSubtitleOffsetMs(player, -250)
        waitUntil("B by -250 ms") { onScreen == listOf("B") }
        showsAt(9_800, listOf("C"))
        showsAt(11_800, emptyList())

        // Switch to the Polish addon file: the renderer keeps the offset until told otherwise
        // (the wiring sets the stored offset of the new track), and the new track shifts live too.
        val polish = player.currentTracks.groups.first { it.type == C.TRACK_TYPE_TEXT && it.getTrackFormat(0).language == "pl" }
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setOverrideForType(TrackSelectionOverride(polish.mediaTrackGroup, 0))
            .build()
        showsAt(5_100, listOf("P")) // -250 ms: P is on screen from 4.75 s
        showsAt(4_800, listOf("P"))
        ShiftedTextRenderer.setSubtitleOffsetMs(player, 2_000)
        waitUntil("P hidden by +2000 ms") { onScreen.isEmpty() }
        showsAt(7_500, listOf("P"))
        showsAt(14_500, emptyList())
        showsAt(15_500, listOf("Q"))
    }
}
