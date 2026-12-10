package com.velvet.player

import android.graphics.Bitmap
import android.graphics.Color
import android.text.SpannableString
import android.text.Spanned
import android.text.style.AbsoluteSizeSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.ScaleXSpan
import android.text.style.TypefaceSpan
import androidx.annotation.OptIn
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/** Prepares text and bitmap cues for TV subtitle presentation and bench visibility counting. */
@OptIn(UnstableApi::class)
internal object TvCues {
    private const val SAME_ASPECT_TOLERANCE = 0.02f
    private const val MIN_KEPT_LUMINANCE = 0.5
    internal val pixelScans = AtomicInteger()

    fun forDisplay(cues: List<Cue>, videoAspect: Float, viewAspect: Float, storageAspect: Float = 0f): List<Cue> =
        cues.map { cue -> if (cue.bitmap != null) placeBitmap(cue, videoAspect, viewAspect, storageAspect) else clean(cue) }

    fun keepsTextColor(color: Int): Boolean = Color.alpha(color) == 255 && relativeLuminance(color) >= MIN_KEPT_LUMINANCE

    private fun relativeLuminance(color: Int): Double {
        fun ch(c: Int): Double = (c / 255.0).let { if (it <= 0.03928) it / 12.92 else Math.pow((it + 0.055) / 1.055, 2.4) }
        return 0.2126 * ch(Color.red(color)) + 0.7152 * ch(Color.green(color)) + 0.0722 * ch(Color.blue(color))
    }

    private fun hasOpaquePixel(bitmap: Bitmap): Boolean {
        pixelScans.incrementAndGet()
        val row = IntArray(bitmap.width)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
            if (row.any { Color.alpha(it) != 0 }) return true
        }
        return false
    }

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
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            if (isVisibleCategory(cp) && hidden.none { (text as Spanned).getSpanStart(it) <= i && i < text.getSpanEnd(it) }) return true
            i += Character.charCount(cp)
        }
        return false
    }

    private fun isVisibleCategory(cp: Int): Boolean = when (Character.getType(cp).toByte()) {
        Character.UPPERCASE_LETTER, Character.LOWERCASE_LETTER, Character.TITLECASE_LETTER, Character.MODIFIER_LETTER, Character.OTHER_LETTER,
        Character.DECIMAL_DIGIT_NUMBER, Character.LETTER_NUMBER, Character.OTHER_NUMBER,
        Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION, Character.END_PUNCTUATION,
        Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION, Character.OTHER_PUNCTUATION,
        Character.MATH_SYMBOL, Character.CURRENCY_SYMBOL, Character.MODIFIER_SYMBOL, Character.OTHER_SYMBOL,
        -> true
        else -> false
    }

    fun clean(cue: Cue): Cue {
        val builder = cue.buildUpon().clearWindowColor().setTextSize(Cue.DIMEN_UNSET, Cue.TYPE_UNSET)
        val text = cue.text
        if (text is Spanned) {
            val kept = SpannableString(text)
            kept.getSpans(0, kept.length, Any::class.java).forEach { span ->
                if (span is BackgroundColorSpan || span is AbsoluteSizeSpan || span is RelativeSizeSpan ||
                    span is TypefaceSpan || span is ScaleXSpan || (span is ForegroundColorSpan && !keepsTextColor(span.foregroundColor))
                ) kept.removeSpan(span)
            }
            builder.setText(kept)
        }
        return builder.build()
    }

    fun canvasAspect(cue: Cue): Float {
        val bitmap = cue.bitmap ?: return 0f
        if (cue.size <= 0f || cue.bitmapHeight <= 0f || cue.size == Cue.DIMEN_UNSET || cue.bitmapHeight == Cue.DIMEN_UNSET) return 0f
        return (bitmap.width / cue.size) / (bitmap.height / cue.bitmapHeight)
    }

    fun placeBitmap(cue: Cue, videoAspect: Float, viewAspect: Float, storageAspect: Float = 0f): Cue {
        val canvas = canvasAspect(cue)
        if (canvas <= 0f || videoAspect <= 0f || viewAspect <= 0f) return cue
        fun same(a: Float) = a > 0f && abs(canvas - a) / a <= SAME_ASPECT_TOLERANCE
        if (!same(videoAspect) && !same(storageAspect)) return cue
        val wide = videoAspect >= viewAspect
        val frameW = if (wide) 1f else videoAspect / viewAspect
        val frameH = if (wide) viewAspect / videoAspect else 1f
        val builder = cue.buildUpon().setSize(cue.size * frameW).setBitmapHeight(cue.bitmapHeight * frameH)
        if (cue.position != Cue.DIMEN_UNSET) builder.setPosition((1f - frameW) / 2f + cue.position * frameW)
        if (cue.line != Cue.DIMEN_UNSET && cue.lineType == Cue.LINE_TYPE_FRACTION) {
            builder.setLine((1f - frameH) / 2f + cue.line * frameH, Cue.LINE_TYPE_FRACTION)
        }
        return builder.build()
    }
}
