package com.velvet.player

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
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
    }
}
