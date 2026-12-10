package com.velvet.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import coil3.request.ImageRequest
import coil3.request.allowRgb565
import coil3.request.transformations
import coil3.size.Precision
import coil3.size.Size as CoilSize
import coil3.toBitmap
import coil3.transform.Transformation
import kotlin.math.max
import kotlin.math.roundToInt

sealed interface ArtScrim {
    data object Hero : ArtScrim
    data class Details(val heightFraction: Float = 1f) : ArtScrim
    data class CardBottom(val fromFraction: Float, val alpha: Float) : ArtScrim
}

/**
 * A picture decoded at [width] x [height] design pixels: the size it is drawn
 * at (or smaller, for backdrops), so the image cache never holds more than the
 * screen shows. When [scrim] is supplied, the artwork and scrim gradients are
 * pre-composited once off-main-thread into an opaque RGB_565 hardware bitmap
 * and drawn with [BlendMode.Src].
 */
@Composable
fun Art(
    model: String?,
    width: Int,
    height: Int,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    alignment: Alignment = Alignment.Center,
    opaque: Boolean = true,
    scrim: ArtScrim? = null,
    placeholderColor: Color? = null,
    onError: (() -> Unit)? = null,
) {
    if (model == null) {
        if (placeholderColor != null) Spacer(modifier.drawBehind { drawRect(placeholderColor) })
        return
    }
    val context = LocalContext.current
    val density = LocalDensity.current
    val request = remember(model, width, height, density, opaque, scrim) {
        val w = with(density) { width.px.roundToPx() }.coerceAtLeast(1)
        val h = with(density) { height.px.roundToPx() }.coerceAtLeast(1)
        ImageRequest.Builder(context)
            .data(model)
            .size(w, h)
            .precision(Precision.INEXACT)
            .allowRgb565(opaque)
            .apply {
                if (scrim != null) {
                    transformations(ScrimTransformation(model, scrim, w, h))
                }
            }
            .build()
    }
    val placeholderPainter = remember(placeholderColor) { placeholderColor?.let(::ColorPainter) }
    val useSrcBlend = opaque && (scrim is ArtScrim.Hero || scrim is ArtScrim.Details)
    val transform = remember(useSrcBlend, placeholderPainter) {
        { state: AsyncImagePainter.State ->
            when (state) {
                is AsyncImagePainter.State.Success -> {
                    if (useSrcBlend) {
                        val bmp = state.result.image.toBitmap()
                        if (!bmp.hasAlpha()) state.copy(painter = OpaqueSrcPainter(bmp.asImageBitmap())) else state
                    } else {
                        state
                    }
                }
                is AsyncImagePainter.State.Loading -> if (placeholderPainter != null) state.copy(painter = placeholderPainter) else state
                is AsyncImagePainter.State.Error -> if (placeholderPainter != null) state.copy(painter = placeholderPainter) else state
                is AsyncImagePainter.State.Empty -> state
            }
        }
    }
    AsyncImage(
        model = request,
        contentDescription = null,
        modifier = modifier,
        transform = transform,
        onState = if (onError != null) { s -> if (s is AsyncImagePainter.State.Error) onError() } else null,
        contentScale = contentScale,
        alignment = alignment,
    )
}

private class OpaqueSrcPainter(private val image: ImageBitmap) : Painter() {
    private var alpha = 1f
    private var colorFilter: ColorFilter? = null
    override val intrinsicSize = Size(image.width.toFloat(), image.height.toFloat())
    override fun applyAlpha(alpha: Float): Boolean {
        this.alpha = alpha
        return true
    }
    override fun applyColorFilter(colorFilter: ColorFilter?): Boolean {
        this.colorFilter = colorFilter
        return true
    }
    override fun DrawScope.onDraw() {
        drawImage(
            image = image,
            dstSize = IntSize(size.width.roundToInt().coerceAtLeast(1), size.height.roundToInt().coerceAtLeast(1)),
            alpha = alpha,
            colorFilter = colorFilter,
            blendMode = if (alpha >= 1f && colorFilter == null) BlendMode.Src else BlendMode.SrcOver,
        )
    }
}

internal class ScrimTransformation(
    private val model: String,
    private val scrim: ArtScrim,
    private val fullWidthPx: Int,
    private val fullHeightPx: Int,
) : Transformation() {
    override val cacheKey: String = when (scrim) {
        ArtScrim.Hero -> "$model|scrim:hero:${fullWidthPx}x${fullHeightPx}"
        is ArtScrim.Details -> "$model|scrim:details:${fullWidthPx}x${fullHeightPx}:${scrim.heightFraction}"
        is ArtScrim.CardBottom -> "$model|scrim:card:${fullWidthPx}x${fullHeightPx}:${scrim.fromFraction}:${scrim.alpha}"
    }

    override suspend fun transform(input: Bitmap, size: CoilSize): Bitmap =
        precompositeScrim(input, scrim, fullWidthPx, fullHeightPx, allowHardware = true)
}

fun precompositeScrim(
    input: Bitmap,
    scrim: ArtScrim,
    fullWidthPx: Int,
    fullHeightPx: Int,
    allowHardware: Boolean = true,
): Bitmap {
    val outW = fullWidthPx.coerceAtLeast(1)
    val fullH = fullHeightPx.coerceAtLeast(1)
    val outH = when (scrim) {
        is ArtScrim.Details -> (fullH * scrim.heightFraction).roundToInt().coerceIn(1, fullH)
        else -> fullH
    }
    val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.RGB_565)
    val canvas = Canvas(out)
    val drawPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    val scale = max(outW / input.width.toFloat(), fullH / input.height.toFloat())
    val dx = (outW - input.width * scale) / 2f
    val dy = (fullH - input.height * scale) / 2f
    canvas.save()
    canvas.translate(dx, dy)
    canvas.scale(scale, scale)
    canvas.drawBitmap(input, 0f, 0f, drawPaint)
    canvas.restore()

    val scrimPaint = Paint(Paint.DITHER_FLAG)
    val w = outW.toFloat()
    val fh = fullH.toFloat()
    val oh = outH.toFloat()
    when (scrim) {
        ArtScrim.Hero -> {
            scrimPaint.shader = LinearGradient(
                0f, 0f, w, 0f,
                intArrayOf(blackAlpha(0.82f), blackAlpha(0.5f), AndroidColor.TRANSPARENT),
                floatArrayOf(0f, 0.3f, 0.62f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawRect(0f, 0f, w, oh, scrimPaint)
            scrimPaint.shader = LinearGradient(
                0f, 0f, 0f, fh,
                intArrayOf(AndroidColor.TRANSPARENT, blackAlpha(0.72f), AndroidColor.BLACK),
                floatArrayOf(0.44f, 0.78f, 1f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawRect(0f, 0f, w, oh, scrimPaint)
            scrimPaint.shader = LinearGradient(
                0f, 0f, 0f, fh,
                intArrayOf(blackAlpha(0.55f), AndroidColor.TRANSPARENT),
                floatArrayOf(0f, 0.22f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawRect(0f, 0f, w, oh, scrimPaint)
        }
        is ArtScrim.Details -> {
            scrimPaint.shader = LinearGradient(
                0f, 0f, w, 0f,
                intArrayOf(blackAlpha(0.92f), blackAlpha(0.8f), blackAlpha(0.35f), AndroidColor.TRANSPARENT),
                floatArrayOf(0f, 0.34f, 0.56f, 0.74f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawRect(0f, 0f, w, oh, scrimPaint)
            scrimPaint.shader = LinearGradient(
                0f, 0f, 0f, fh,
                intArrayOf(AndroidColor.TRANSPARENT, blackAlpha(0.6f), AndroidColor.BLACK, AndroidColor.BLACK),
                floatArrayOf(0.38f, 0.6f, 0.78f, 1f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawRect(0f, 0f, w, oh, scrimPaint)
        }
        is ArtScrim.CardBottom -> {
            val top = oh * scrim.fromFraction
            scrimPaint.shader = LinearGradient(
                0f, top, 0f, oh,
                AndroidColor.TRANSPARENT, blackAlpha(scrim.alpha),
                Shader.TileMode.CLAMP,
            )
            canvas.drawRect(0f, top, w, oh, scrimPaint)
        }
    }
    if (!allowHardware) return out
    val hardware = out.copy(Bitmap.Config.HARDWARE, false)
    return if (hardware != null) hardware.also { out.recycle() } else out
}

private fun blackAlpha(alpha: Float): Int = AndroidColor.argb((alpha * 255f).roundToInt().coerceIn(0, 255), 0, 0, 0)
