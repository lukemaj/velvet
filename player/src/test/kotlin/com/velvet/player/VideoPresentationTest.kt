package com.velvet.player

import android.content.Context
import android.graphics.Color
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import androidx.media3.common.VideoSize
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.storage.PlaybackResumeStore
import com.velvet.core.storage.VelvetDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VideoPresentationTest {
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

    @Test
    fun displayAspectRatioUsesThePixelRatio() {
        assertEquals(2.391f, VideoPresentation.displayAspectRatio(VideoSize(3840, 1606)), 0.001f)
        // Anamorphic: 1440x1080 with 4:3 pixels is 16:9 on screen.
        assertEquals(16f / 9f, VideoPresentation.displayAspectRatio(VideoSize(1440, 1080, 4f / 3f)), 0.001f)
        // Media3 reports a rotated stream's size already rotated (portrait stays portrait).
        assertEquals(9f / 16f, VideoPresentation.displayAspectRatio(VideoSize(1080, 1920)), 0.001f)
        assertEquals(0f, VideoPresentation.displayAspectRatio(VideoSize.UNKNOWN), 0f)
    }

    /** A 1920x1080 screen with the video plane inside an AspectRatioFrameLayout, as the app builds it. */
    private fun screen(surface: SurfaceView): View {
        val frame = AspectRatioFrameLayout(context).apply {
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            addView(surface, FrameLayout.LayoutParams(-1, -1))
        }
        return FrameLayout(context).apply { addView(frame, FrameLayout.LayoutParams(-1, -1, android.view.Gravity.CENTER)) }
    }

    private fun layOut(root: View) {
        root.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 1920, 1080)
    }

    @Test
    fun aScopeStreamIsLetterboxedNotStretched() {
        val surface = SurfaceView(context)
        val root = screen(surface)
        controller.attachViews(surface, SubtitleView(context))
        controller.playerListenerForTest.onVideoSizeChanged(VideoSize(3840, 1606))
        layOut(root)
        assertEquals(1920, surface.measuredWidth)
        assertEquals("2.39:1 inside 16:9 keeps its height ratio", 803f, surface.measuredHeight.toFloat(), 1f)
    }

    @Test
    fun aStreamSizeKnownBeforeTheViewsAttachIsStillApplied() {
        controller.playerListenerForTest.onVideoSizeChanged(VideoSize(3840, 1920)) // 2:1
        val surface = SurfaceView(context)
        val root = screen(surface)
        controller.attachViews(surface, SubtitleView(context))
        layOut(root)
        assertEquals(960f, surface.measuredHeight.toFloat(), 1f)
    }

    private fun <T> field(view: SubtitleView, name: String): T =
        SubtitleView::class.java.getDeclaredField(name).apply { isAccessible = true }.get(view) as T

    @Test
    fun attachedSubtitlesHaveNoBoxOutlinedWhiteTextAndIgnoreEmbeddedStyles() {
        val subtitles = SubtitleView(context)
        controller.attachViews(SurfaceView(context), subtitles)
        val style: CaptionStyleCompat = field(subtitles, "style")
        assertEquals(Color.WHITE, style.foregroundColor)
        assertEquals(Color.TRANSPARENT, style.backgroundColor)
        assertEquals(Color.TRANSPARENT, style.windowColor)
        assertEquals(CaptionStyleCompat.EDGE_TYPE_OUTLINE, style.edgeType)
        assertEquals(Color.BLACK, style.edgeColor)
        assertFalse(field<Boolean>(subtitles, "applyEmbeddedStyles"))
        assertFalse(field<Boolean>(subtitles, "applyEmbeddedFontSizes"))
        assertEquals(VideoPresentation.SUBTITLE_TEXT_SIZE_FRACTION, field<Float>(subtitles, "defaultTextSize"), 0f)
    }
}
