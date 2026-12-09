package com.velvet.player

import android.text.SpannableString
import android.text.Spanned
import android.text.style.AbsoluteSizeSpan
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

    fun forDisplay(cues: List<Cue>, videoAspect: Float, viewAspect: Float): List<Cue> =
        cues.map { cue -> if (cue.bitmap != null) placeBitmap(cue, videoAspect, viewAspect) else clean(cue) }

    /**
     * Keeps bold, italics, underline and colors; strips what fights the TV style: background spans,
     * the window color, typefaces and sizes (span and cue level).
     */
    fun clean(cue: Cue): Cue {
        val builder = cue.buildUpon().clearWindowColor().setTextSize(Cue.DIMEN_UNSET, Cue.TYPE_UNSET)
        val text = cue.text
        if (text is Spanned) {
            val kept = SpannableString(text)
            kept.getSpans(0, kept.length, Any::class.java)
                .filter { it is BackgroundColorSpan || it is AbsoluteSizeSpan || it is RelativeSizeSpan || it is TypefaceSpan || it is ScaleXSpan }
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
     * A bitmap cue whose canvas has the video's display aspect is placed inside the letterboxed or
     * pillarboxed video frame; any other canvas (the usual full-frame 16:9 canvas over cropped scope
     * video) keeps its full-screen placement.
     */
    fun placeBitmap(cue: Cue, videoAspect: Float, viewAspect: Float): Cue {
        val canvas = canvasAspect(cue)
        if (canvas <= 0f || videoAspect <= 0f || viewAspect <= 0f) return cue
        if (abs(canvas - videoAspect) / videoAspect > SAME_ASPECT_TOLERANCE) return cue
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
