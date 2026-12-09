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
        org.junit.Assert.assertTrue("bold/italics kept (TvCues strips the rest)", field<Boolean>(subtitles, "applyEmbeddedStyles"))
        assertFalse(field<Boolean>(subtitles, "applyEmbeddedFontSizes"))
        val size = field<Float>(subtitles, "defaultTextSize")
        org.junit.Assert.assertTrue("10-foot size: 5-8% of the view height, was $size", size in 0.05f..0.08f)
    }

    private fun bitmapCue(canvasW: Int, canvasH: Int): androidx.media3.common.text.Cue {
        // A 400x60 px bitmap, centred near the bottom of a canvasW x canvasH canvas (as PgsDecoder builds it).
        val bitmap = android.graphics.Bitmap.createBitmap(400, 60, android.graphics.Bitmap.Config.ARGB_8888).apply { setPixel(10, 10, Color.WHITE) }
        return androidx.media3.common.text.Cue.Builder()
            .setBitmap(bitmap)
            .setPosition(0.4f).setPositionAnchor(androidx.media3.common.text.Cue.ANCHOR_TYPE_START)
            .setLine(0.85f, androidx.media3.common.text.Cue.LINE_TYPE_FRACTION).setLineAnchor(androidx.media3.common.text.Cue.ANCHOR_TYPE_START)
            .setSize(400f / canvasW).setBitmapHeight(60f / canvasH)
            .build()
    }

    @Test
    fun aBitmapCueAuthoredForAPillarboxed4x3FrameIsDrawnInsideIt() {
        val cue = bitmapCue(1440, 1080) // 4:3 canvas = the 4:3 video
        val placed = TvCues.placeBitmap(cue, videoAspect = 4f / 3f, viewAspect = 16f / 9f)
        // The 4:3 frame is 75% of a 16:9 screen's width, starting at 12.5%.
        assertEquals(cue.size * 0.75f, placed.size, 0.0001f)
        assertEquals(0.125f + 0.4f * 0.75f, placed.position, 0.0001f)
        assertEquals(cue.bitmapHeight, placed.bitmapHeight, 0.0001f)
        assertEquals(0.85f, placed.line, 0.0001f)
    }

    @Test
    fun aFullFrameCanvasOverCroppedScopeVideoStaysFullScreen() {
        val cue = bitmapCue(1920, 1080) // the usual 16:9 canvas over a 2.39:1 cropped encode
        val placed = TvCues.placeBitmap(cue, videoAspect = 3840f / 1606f, viewAspect = 16f / 9f)
        assertEquals(cue.size, placed.size, 0f)
        assertEquals(cue.position, placed.position, 0f)
        assertEquals(cue.line, placed.line, 0f)
        // A scope canvas over scope video goes into the letterboxed frame instead.
        val scope = TvCues.placeBitmap(bitmapCue(1920, 803), videoAspect = 1920f / 803f, viewAspect = 16f / 9f)
        assertEquals(0.85f * (1080f * 1920f / 803f / 1920f).let { 1f / it } + (1f - 803f / 1080f) / 2f, scope.line, 0.002f)
    }

    @Test
    fun theControllerPlacesBitmapCuesAndCleansTextCues() {
        val subtitles = SubtitleView(context)
        controller.attachViews(SurfaceView(context), subtitles)
        subtitles.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY))
        subtitles.layout(0, 0, 1920, 1080)
        val shown = mutableListOf<List<androidx.media3.common.text.Cue>>()
        controller.cueDisplay = { shown += it }
        controller.playerListenerForTest.onVideoSizeChanged(VideoSize(1440, 1080))

        val text = android.text.SpannableString("Bold italic")
        text.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD_ITALIC), 0, 4, 0)
        text.setSpan(android.text.style.BackgroundColorSpan(Color.BLACK), 0, 4, 0)
        val textCue = androidx.media3.common.text.Cue.Builder().setText(text).setWindowColor(Color.BLACK).build()
        controller.playerListenerForTest.onCues(androidx.media3.common.text.CueGroup(listOf(bitmapCue(1440, 1080), textCue), 0L))

        val (bitmap, cleaned) = shown.last()
        assertEquals(400f / 1440f * 0.75f, bitmap.size, 0.0001f)
        assertFalse(cleaned.windowColorSet)
        assertEquals(0, (cleaned.text as android.text.Spanned).getSpans(0, 4, android.text.style.BackgroundColorSpan::class.java).size)
    }

    @Test
    fun cleaningKeepsBoldAndItalicsAndStripsBackgroundsFontsAndSizes() {
        val text = android.text.SpannableString("Bold italic plain")
        text.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, 4, 0)
        text.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.ITALIC), 5, 11, 0)
        text.setSpan(android.text.style.BackgroundColorSpan(Color.BLACK), 0, 17, 0)
        text.setSpan(android.text.style.AbsoluteSizeSpan(40), 0, 17, 0)
        text.setSpan(android.text.style.RelativeSizeSpan(2f), 0, 4, 0)
        text.setSpan(android.text.style.TypefaceSpan("serif"), 0, 17, 0)
        text.setSpan(android.text.style.UnderlineSpan(), 12, 17, 0)
        text.setSpan(android.text.style.ScaleXSpan(1.5f), 0, 17, 0)
        val cue = androidx.media3.common.text.Cue.Builder().setText(text).setWindowColor(Color.BLACK)
            .setTextSize(0.1f, androidx.media3.common.text.Cue.TEXT_SIZE_TYPE_FRACTIONAL).build()

        val cleaned = TvCues.clean(cue)
        val spans = (cleaned.text as android.text.Spanned).getSpans(0, 17, Any::class.java).map { it::class.java.simpleName }
        assertEquals(listOf("StyleSpan", "StyleSpan", "UnderlineSpan"), spans)
        assertFalse(cleaned.windowColorSet)
        assertEquals(androidx.media3.common.text.Cue.TYPE_UNSET, cleaned.textSizeType)
    }

    @Test
    fun aStreamTextColorIsKeptOnlyWhenOpaqueAndLight() {
        val table = mapOf(
            Color.BLACK to false,
            Color.rgb(0x1A, 0x23, 0x7E) to false, // dark navy
            Color.argb(0x80, 0xFF, 0xFF, 0xFF) to false, // translucent white
            Color.YELLOW to true,
            Color.rgb(0xD3, 0xD3, 0xD3) to true, // light gray
        )
        for ((color, kept) in table) {
            val text = android.text.SpannableString("Line")
            text.setSpan(android.text.style.ForegroundColorSpan(color), 0, 4, 0)
            val cleaned = TvCues.clean(androidx.media3.common.text.Cue.Builder().setText(text).build())
            val colors = (cleaned.text as android.text.Spanned).getSpans(0, 4, android.text.style.ForegroundColorSpan::class.java)
            assertEquals("color %08x".format(color), kept, colors.isNotEmpty())
        }
    }

    @Test
    fun theCueCountUsesWhatIsDrawnAfterCleaning() {
        val subtitles = SubtitleView(context)
        controller.attachViews(SurfaceView(context), subtitles)
        controller.cueDisplay = {}
        // Fully transparent text: invisible as authored, drawn white after cleaning.
        val text = android.text.SpannableString("Hidden in the stream")
        text.setSpan(android.text.style.ForegroundColorSpan(Color.TRANSPARENT), 0, text.length, 0)
        assertFalse(TvCues.isVisible(androidx.media3.common.text.Cue.Builder().setText(text).build()))
        controller.playerListenerForTest.onCues(androidx.media3.common.text.CueGroup(listOf(androidx.media3.common.text.Cue.Builder().setText(text).build()), 0L))
        assertEquals(1, controller.subtitleCuesObservedForTest)
        // A bitmap cue with no area draws nothing and is not counted.
        val bitmap = android.graphics.Bitmap.createBitmap(10, 10, android.graphics.Bitmap.Config.ARGB_8888)
        controller.playerListenerForTest.onCues(androidx.media3.common.text.CueGroup(listOf(androidx.media3.common.text.Cue.Builder().setBitmap(bitmap).setSize(0f).setBitmapHeight(0f).build()), 0L))
        assertEquals(1, controller.subtitleCuesObservedForTest)
    }

    @Test
    fun aDvbCanvasOnAnamorphicPalVideoLandsInsideThePicture() {
        // 720x576 storage with 16:15 pixels is 4:3 on screen; DVB authors against the 720x576 canvas.
        val cue = bitmapCue(720, 576)
        val placed = TvCues.placeBitmap(cue, videoAspect = 720f * 16f / 15f / 576f, viewAspect = 16f / 9f, storageAspect = 720f / 576f)
        assertEquals(cue.size * 0.75f, placed.size, 0.0001f)
        // The same canvas against the display shape alone is 6% off and would stay full screen.
        assertEquals(cue.size, TvCues.placeBitmap(cue, videoAspect = 720f * 16f / 15f / 576f, viewAspect = 16f / 9f).size, 0f)
    }

    @Test
    fun onlyCuesThatDrawSomethingAreVisible() {
        fun text(s: String) = androidx.media3.common.text.Cue.Builder().setText(s).build()
        assertFalse("zero-width only", TvCues.isVisible(text("\u200B\u200D\uFEFF \u2060")))
        org.junit.Assert.assertTrue(TvCues.isVisible(text("\u200BHi")))
        val empty = android.graphics.Bitmap.createBitmap(20, 10, android.graphics.Bitmap.Config.ARGB_8888) // an empty DVB region
        assertFalse(TvCues.isVisible(androidx.media3.common.text.Cue.Builder().setBitmap(empty).setSize(0.1f).setBitmapHeight(0.05f).build()))
        val drawn = android.graphics.Bitmap.createBitmap(20, 10, android.graphics.Bitmap.Config.ARGB_8888).apply { setPixel(7, 3, Color.WHITE) }
        org.junit.Assert.assertTrue(TvCues.isVisible(androidx.media3.common.text.Cue.Builder().setBitmap(drawn).setSize(0.1f).setBitmapHeight(0.05f).build()))
    }

    @Test
    fun theControllerPlacesADvbCueOnAnamorphicPalVideoInsideThePicture() {
        val subtitles = SubtitleView(context)
        controller.attachViews(SurfaceView(context), subtitles)
        subtitles.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY))
        subtitles.layout(0, 0, 1920, 1080)
        val shown = mutableListOf<List<androidx.media3.common.text.Cue>>()
        controller.cueDisplay = { shown += it }
        controller.playerListenerForTest.onVideoSizeChanged(VideoSize(720, 576, 16f / 15f)) // 4:3 on screen
        val cue = bitmapCue(720, 576)
        controller.playerListenerForTest.onCues(androidx.media3.common.text.CueGroup(listOf(cue), 0L))
        assertEquals(cue.size * 0.75f, shown.last().single().size, 0.0001f)
    }

    @Test
    fun textIsVisibleOnlyWithALetterNumberPunctuationOrSymbol() {
        fun visible(s: String) = TvCues.isVisible(androidx.media3.common.text.Cue.Builder().setText(s).build())
        assertFalse("variation selector", visible("\uFE0F"))
        assertFalse("zero-width space", visible("\u200B"))
        assertFalse("no-break space", visible("\u00A0\u00A0"))
        assertFalse("lone combining mark", visible("\u0301"))
        org.junit.Assert.assertTrue("letter + combining mark", visible("e\u0301"))
        org.junit.Assert.assertTrue("punctuation", visible("\u00A0..."))
        org.junit.Assert.assertTrue("emoji (symbol)", visible("\uD83D\uDE00"))
    }
}
