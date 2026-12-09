package com.velvet.player

import android.text.SpannableString
import android.text.Spanned
import android.graphics.Color
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.text.style.BackgroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.ScaleXSpan
import android.text.style.TypefaceSpan
import androidx.annotation.OptIn
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import kotlin.math.abs

/** Prepares cues for the TV subtitle style before they reach the SubtitleView. */
@OptIn(UnstableApi::class)
internal object TvCues {
    /** Canvas and video aspects within this fraction are treated as the same frame. */
    private const val SAME_ASPECT_TOLERANCE = 0.02f

    fun forDisplay(cues: List<Cue>, videoAspect: Float, viewAspect: Float, storageAspect: Float = 0f): List<Cue> =
        cues.map { cue -> if (cue.bitmap != null) placeBitmap(cue, videoAspect, viewAspect, storageAspect) else clean(cue) }

    /** Relative luminance (sRGB, 0..1) at or above which a stream text color is kept. */
    private const val MIN_KEPT_LUMINANCE = 0.5

    /** A stream text color is kept only when opaque and light; dark or translucent text becomes white. */
    fun keepsTextColor(color: Int): Boolean = Color.alpha(color) == 255 && relativeLuminance(color) >= MIN_KEPT_LUMINANCE

    private fun relativeLuminance(color: Int): Double {
        fun channel(c: Int): Double {
            val s = c / 255.0
            return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * channel(Color.red(color)) + 0.7152 * channel(Color.green(color)) + 0.0722 * channel(Color.blue(color))
    }

    /** At least one pixel that is not fully transparent (an empty DVB region has none). */
    private fun hasOpaquePixel(bitmap: android.graphics.Bitmap): Boolean {
        pixelScans.incrementAndGet()
        val row = IntArray(bitmap.width)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
            if (row.any { Color.alpha(it) != 0 }) return true
        }
        return false
    }

    /** Whether the cue will draw something the viewer can see (used for the bench's cue count). */
    fun isVisible(cue: Cue, scanPixels: Boolean = true): Boolean {
        val bitmap = cue.bitmap
        if (bitmap != null) {
            return bitmap.width > 0 && bitmap.height > 0 &&
                (cue.size == Cue.DIMEN_UNSET || cue.size > 0f) && (cue.bitmapHeight == Cue.DIMEN_UNSET || cue.bitmapHeight > 0f) &&
                (!scanPixels || hasOpaquePixel(bitmap))
        }
        val text = cue.text ?: return false
        val hidden = (text as? Spanned)?.getSpans(0, text.length, ForegroundColorSpan::class.java)
            ?.filter { Color.alpha(it.foregroundColor) == 0 }.orEmpty()
        // Visible when at least one code point is a letter, number, punctuation or symbol (L/N/P/S)
        // not covered by a fully transparent text color. Spaces (incl. U+00A0), zero-width and
        // format characters, variation selectors and lone combining marks draw nothing on their own.
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            if (isVisibleCategory(cp) && hidden.none { (text as Spanned).getSpanStart(it) <= i && i < text.getSpanEnd(it) }) return true
            i += Character.charCount(cp)
        }
        return false
    }

    private fun isVisibleCategory(codePoint: Int): Boolean = when (Character.getType(codePoint).toByte()) {
        Character.UPPERCASE_LETTER, Character.LOWERCASE_LETTER, Character.TITLECASE_LETTER, Character.MODIFIER_LETTER, Character.OTHER_LETTER,
        Character.DECIMAL_DIGIT_NUMBER, Character.LETTER_NUMBER, Character.OTHER_NUMBER,
        Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION, Character.END_PUNCTUATION,
        Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION, Character.OTHER_PUNCTUATION,
        Character.MATH_SYMBOL, Character.CURRENCY_SYMBOL, Character.MODIFIER_SYMBOL, Character.OTHER_SYMBOL,
        -> true
        else -> false
    }

    /** Pixel scans performed (tests check that none happen outside a scored window). */
    internal val pixelScans = java.util.concurrent.atomic.AtomicInteger()

    /**
     * Keeps bold, italics, underline and light opaque text colors; strips what fights the TV style:
     * background spans, the window color, typefaces, sizes (span and cue level) and dark or
     * translucent text colors (those fall back to the style's white).
     */
    fun clean(cue: Cue): Cue {
        val builder = cue.buildUpon().clearWindowColor().setTextSize(Cue.DIMEN_UNSET, Cue.TYPE_UNSET)
        val text = cue.text
        if (text is Spanned) {
            val kept = SpannableString(text)
            kept.getSpans(0, kept.length, Any::class.java)
                .filter {
                    it is BackgroundColorSpan || it is AbsoluteSizeSpan || it is RelativeSizeSpan || it is TypefaceSpan ||
                        it is ScaleXSpan || (it is ForegroundColorSpan && !keepsTextColor(it.foregroundColor))
                }
                .forEach { kept.removeSpan(it) }
            builder.setText(kept)
        }
        return builder.build()
    }

    /**
     * The aspect ratio of the canvas a bitmap cue (PGS/DVB) was authored on, from its pixel size and
     * its size as a fraction of that canvas. 0 when unknown.
     */
    fun canvasAspect(cue: Cue): Float {
        val bitmap = cue.bitmap ?: return 0f
        if (cue.size <= 0f || cue.bitmapHeight <= 0f || cue.size == Cue.DIMEN_UNSET || cue.bitmapHeight == Cue.DIMEN_UNSET) return 0f
        return (bitmap.width / cue.size) / (bitmap.height / cue.bitmapHeight)
    }

    /**
     * A bitmap cue whose canvas has the video's display aspect, or its storage aspect (720x576 or
     * 720x480 with non-square pixels, as DVB and VobSub author against), is placed inside the
     * letterboxed or pillarboxed video frame; any other canvas (the usual full-frame 16:9 canvas
     * over cropped scope video) keeps its full-screen placement.
     */
    fun placeBitmap(cue: Cue, videoAspect: Float, viewAspect: Float, storageAspect: Float = 0f): Cue {
        val canvas = canvasAspect(cue)
        if (canvas <= 0f || videoAspect <= 0f || viewAspect <= 0f) return cue
        fun same(a: Float) = a > 0f && abs(canvas - a) / a <= SAME_ASPECT_TOLERANCE
        if (!same(videoAspect) && !same(storageAspect)) return cue
        val wide = videoAspect >= viewAspect
        val frameW = if (wide) 1f else videoAspect / viewAspect
        val frameH = if (wide) viewAspect / videoAspect else 1f
        val left = (1f - frameW) / 2f
        val top = (1f - frameH) / 2f
        val builder = cue.buildUpon().setSize(cue.size * frameW).setBitmapHeight(cue.bitmapHeight * frameH)
        if (cue.position != Cue.DIMEN_UNSET) builder.setPosition(left + cue.position * frameW)
        if (cue.line != Cue.DIMEN_UNSET && cue.lineType == Cue.LINE_TYPE_FRACTION) {
            builder.setLine(top + cue.line * frameH, Cue.LINE_TYPE_FRACTION)
        }
        return builder.build()
    }
}
