package com.velvet.player

import android.graphics.Color
import androidx.annotation.OptIn
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView

/** How the video plane and subtitles are presented on a TV. */
@OptIn(UnstableApi::class)
internal object VideoPresentation {
    /**
     * The stream's display aspect ratio: width x pixelWidthHeightRatio / height. Media3 reports the
     * decoder-cropped size with rotation already applied (its unapplied rotation is always 0).
     * 0 when unknown.
     */
    fun displayAspectRatio(size: VideoSize): Float {
        if (size.width <= 0 || size.height <= 0) return 0f
        val par = if (size.pixelWidthHeightRatio > 0f) size.pixelWidthHeightRatio else 1f
        return size.width * par / size.height
    }

    /**
     * White text with a black outline, no background box or window. Embedded bold/italics are kept
     * (TvCues strips the stream's backgrounds, window color, fonts and sizes); embedded sizes are off.
     */
    val SUBTITLE_STYLE = CaptionStyleCompat(
        Color.WHITE,
        Color.TRANSPARENT,
        Color.TRANSPARENT,
        CaptionStyleCompat.EDGE_TYPE_OUTLINE,
        Color.BLACK,
        null,
    )

    /** Text height as a fraction of the subtitle view height, sized for viewing from a sofa. */
    const val SUBTITLE_TEXT_SIZE_FRACTION = 0.06f

    fun styleSubtitles(view: SubtitleView) {
        view.setStyle(SUBTITLE_STYLE)
        view.setApplyEmbeddedStyles(true)
        view.setApplyEmbeddedFontSizes(false)
        view.setFractionalTextSize(SUBTITLE_TEXT_SIZE_FRACTION)
    }
}
