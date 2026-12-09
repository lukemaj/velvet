package com.velvet.tv.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.SubtitleView
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.storage.PlaybackResumeStore
import com.velvet.core.storage.VelvetDatabase
import com.velvet.feature.player.PlayerViews
import com.velvet.player.VelvetPlayerController
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Verifies the product player's view tree wires aspect ratio and full-screen subtitles. */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlayerViewsPresentationTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: VelvetDatabase
    private lateinit var controller: VelvetPlayerController

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, VelvetDatabase::class.java).allowMainThreadQueries().build()
        controller = VelvetPlayerController(context, PlaybackResumeStore(db.playbackResumeDao()))
    }

    @After
    fun tearDown() {
        controller.release()
        db.close()
    }

    private fun layOut(root: View) {
        root.measure(
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, 1920, 1080)
    }

    private fun playerListener(controller: VelvetPlayerController): Player.Listener {
        val f = VelvetPlayerController::class.java.getDeclaredField("playerListener").apply { isAccessible = true }
        return f.get(controller) as Player.Listener
    }

    @Suppress("UNCHECKED_CAST")
    private fun shownCues(view: SubtitleView): List<Cue> {
        val f = SubtitleView::class.java.getDeclaredField("cues").apply { isAccessible = true }
        return f.get(view) as List<Cue>
    }

    private fun bitmapCue(canvasW: Int, canvasH: Int): Cue {
        val bitmap = Bitmap.createBitmap(400, 60, Bitmap.Config.ARGB_8888).apply { setPixel(10, 10, Color.WHITE) }
        return Cue.Builder()
            .setBitmap(bitmap)
            .setPosition(0.4f).setPositionAnchor(Cue.ANCHOR_TYPE_START)
            .setLine(0.85f, Cue.LINE_TYPE_FRACTION).setLineAnchor(Cue.ANCHOR_TYPE_START)
            .setSize(400f / canvasW).setBitmapHeight(60f / canvasH)
            .build()
    }

    @Test
    fun playerViewsWireControllerVideoAspectAndFullScreenSubtitlesWithBitmapCuePlacement() {
        val views = PlayerViews(context)
        assertTrue("surface parent must be AspectRatioFrameLayout for VelvetPlayerController.applyVideoAspect", views.surface.parent is AspectRatioFrameLayout)
        assertSame(views.videoFrame, views.surface.parent)
        assertEquals(AspectRatioFrameLayout.RESIZE_MODE_FIT, views.videoFrame.resizeMode)
        val frameLp = views.videoFrame.layoutParams as FrameLayout.LayoutParams
        assertEquals(Gravity.CENTER, frameLp.gravity)
        assertSame("subtitles stay full-screen in the outer container", views.container, views.subtitles.parent)

        controller.attachViews(views.surface, views.subtitles)
        val listener = playerListener(controller)

        // 16:9 stream fills the 1920x1080 container with zero bars.
        listener.onVideoSizeChanged(VideoSize(1920, 1080))
        layOut(views.container)
        assertEquals(1920, views.surface.measuredWidth)
        assertEquals(1080, views.surface.measuredHeight)
        assertEquals(0, views.videoFrame.left)
        assertEquals(0, views.videoFrame.top)
        assertEquals(1920, views.videoFrame.right)
        assertEquals(1080, views.videoFrame.bottom)
        assertEquals(1920, views.subtitles.width)
        assertEquals(1080, views.subtitles.height)

        // 2.39:1 scope stream letterboxes centered inside 1920x1080 instead of stretching to 1080 tall.
        listener.onVideoSizeChanged(VideoSize(3840, 1606))
        layOut(views.container)
        assertEquals(1920, views.surface.measuredWidth)
        assertEquals(803f, views.surface.measuredHeight.toFloat(), 1f)
        assertEquals(0, views.videoFrame.left)
        assertEquals(1920, views.videoFrame.right)
        val expectedLetterboxTop = (1080 - views.videoFrame.height) / 2
        assertEquals("2.39:1 frame is vertically centered", expectedLetterboxTop, views.videoFrame.top)
        assertEquals(expectedLetterboxTop + views.videoFrame.height, views.videoFrame.bottom)
        assertEquals(1920, views.subtitles.width)
        assertEquals(1080, views.subtitles.height)

        // 4:3 stream pillarboxes centered inside 1920x1080 while subtitles remain 1920x1080 and bitmap cues map into the 4:3 video frame.
        listener.onVideoSizeChanged(VideoSize(1440, 1080))
        layOut(views.container)
        assertEquals(1440f, views.surface.measuredWidth.toFloat(), 1f)
        assertEquals(1080, views.surface.measuredHeight)
        assertEquals("4:3 frame is horizontally centered", 240, views.videoFrame.left)
        assertEquals(1680, views.videoFrame.right)
        assertEquals(0, views.videoFrame.top)
        assertEquals(1080, views.videoFrame.bottom)
        assertEquals(1920, views.subtitles.width)
        assertEquals(1080, views.subtitles.height)

        listener.onCues(CueGroup(listOf(bitmapCue(1440, 1080)), 0L))
        val placed = shownCues(views.subtitles).single()
        assertEquals(400f / 1440f * 0.75f, placed.size, 0.0001f)
        assertEquals(0.125f + 0.4f * 0.75f, placed.position, 0.0001f)
    }
}
