package com.velvet.player

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.RenderersFactory
import androidx.test.core.app.ApplicationProvider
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
 * Replace-mode subtitles (here tx3g in an FFmpeg-made MP4: A 1-3 s, B 4-6 s, C 10-12 s) go through
 * Media3's stock text renderer in Velvet too (decision D-e on Issue #7): a real ExoPlayer built with
 * [VelvetRenderersFactory] shows the same cues at the same times as one built with Media3's
 * [DefaultRenderersFactory], and a subtitle offset changes nothing for them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReplaceModeSubtitlesTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val dir = File(context.cacheDir, "replace-mode-test").apply { mkdirs() }
    private val players = mutableListOf<ExoPlayer>()

    @After
    fun tearDown() {
        players.forEach { it.release() }
        dir.deleteRecursively()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000L
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
            idle()
            Thread.sleep(5)
        }
    }

    private class Screen {
        @Volatile var cues: List<String> = emptyList()
    }

    private fun player(renderers: RenderersFactory, clip: File): Pair<ExoPlayer, Screen> {
        val screen = Screen()
        val player = ExoPlayer.Builder(context, renderers).build().also { players += it }
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .setPreferredTextLanguage("en")
            .setSelectUndeterminedTextLanguage(true)
            .build()
        player.addListener(
            object : Player.Listener {
                override fun onCues(cueGroup: CueGroup) {
                    screen.cues = cueGroup.cues.map { it.text.toString() }
                }
            },
        )
        player.setMediaItem(MediaItem.fromUri(Uri.fromFile(clip)))
        player.prepare()
        waitUntil("ready") { player.playbackState == Player.STATE_READY }
        return player to screen
    }

    /** What is on screen after seeking (paused) to each position and letting the player settle. */
    private fun screenAt(player: ExoPlayer, screen: Screen, positionsMs: List<Long>): List<List<String>> =
        positionsMs.map { ms ->
            player.seekTo(ms)
            waitUntil("seek to $ms") { player.playbackState == Player.STATE_READY && player.currentPosition == ms }
            repeat(20) { idle() }
            screen.cues
        }

    @Test
    fun aReplaceModeTrackRendersLikeStockAndIgnoresTheOffset() {
        val clip = File(dir, "tx3g.mp4").apply {
            writeBytes(this@ReplaceModeSubtitlesTest.javaClass.getResourceAsStream("/media/tx3g-16x16-15s.mp4")!!.readBytes())
        }
        val positions = listOf(1_500L, 3_500L, 4_500L, 7_000L, 10_500L, 12_500L)

        val (stock, stockScreen) = player(DefaultRenderersFactory(context), clip)
        val expected = screenAt(stock, stockScreen, positions)
        assertEquals(listOf(listOf("A"), emptyList(), listOf("B"), emptyList(), listOf("C"), emptyList()), expected)

        val (velvet, velvetScreen) = player(VelvetRenderersFactory(context, ObservingMediaCodecAdapterFactory(context, { _, _ -> })), clip)
        val text = velvet.currentTracks.groups.single { it.type == C.TRACK_TYPE_TEXT }
        assertTrue("tx3g is not adjustable", !ShiftedTextRenderer.isOffsetAdjustable(text.getTrackFormat(0)))
        val shifted = (0 until velvet.rendererCount).map { velvet.getRenderer(it) }.single { it is ShiftedTextRenderer }
        assertEquals("the shifted renderer is not enabled for it", androidx.media3.exoplayer.Renderer.STATE_DISABLED, shifted.state)
        assertEquals(expected, screenAt(velvet, velvetScreen, positions))

        // An offset sent anyway changes nothing on screen.
        ShiftedTextRenderer.setSubtitleOffsetMs(velvet, 2_000)
        assertEquals(expected, screenAt(velvet, velvetScreen, positions))
    }
}
