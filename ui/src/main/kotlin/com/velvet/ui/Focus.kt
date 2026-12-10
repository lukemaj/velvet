package com.velvet.ui

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.NinePatch
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Color as AndroidColor
import android.graphics.Paint as AndroidPaint
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.node.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Dp
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

@Composable
fun ZoneFocus.focusedState(zone: String, index: Int): State<Boolean> =
    remember(this, zone, index) { derivedStateOf { isFocused(zone, index) } }

fun Modifier.zoneItem(focus: ZoneFocus, zone: String, index: Int, label: String, state: String? = null): Modifier =
    this then ZoneItemElement(focus, zone, index, label, state)

private data class ZoneItemElement(
    val focus: ZoneFocus, val zone: String, val index: Int, val label: String, val state: String?,
) : ModifierNodeElement<ZoneItemNode>() {
    override fun create() = ZoneItemNode(focus, zone, index, label, state)
    override fun update(node: ZoneItemNode) {
        node.focus = focus; node.zone = zone; node.index = index; node.label = label; node.state = state
        node.watchFocus()
        node.invalidateSemantics()
    }
}

private class ZoneItemNode(
    var focus: ZoneFocus, var zone: String, var index: Int, var label: String, var state: String?,
) : Modifier.Node(), SemanticsModifierNode, ObserverModifierNode {
    private var isFocused = false
    override val shouldClearDescendantSemantics: Boolean get() = true
    override val shouldMergeDescendantSemantics: Boolean get() = false
    override fun onAttach() = watchFocus()
    override fun onObservedReadsChanged() = watchFocus()

    fun watchFocus() {
        if (!isAttached) return
        val before = isFocused
        observeReads { isFocused = focus.isFocused(zone, index) }
        if (before != isFocused) invalidateSemantics()
    }

    override fun SemanticsPropertyReceiver.applySemantics() {
        contentDescription = label
        role = Role.Button
        focused = isFocused
        selected = isFocused
        state?.let { stateDescription = it }
        onClick { focus.focus(zone, index); focus.act(); true }
    }
}

@Composable
fun focusProgress(focused: Boolean): State<Float> = animateFloatAsState(if (focused) 1f else 0f, Motion.focus(), label = "focus")

fun Modifier.lift(progress: () -> Float, scale: Float, shiftX: Dp = Dp.Unspecified, origin: TransformOrigin = TransformOrigin.Center): Modifier =
    graphicsLayer {
        val p = progress()
        val s = 1f + (scale - 1f) * p
        scaleX = s; scaleY = s
        if (shiftX != Dp.Unspecified) translationX = shiftX.toPx() * p
        transformOrigin = origin
    }

fun Modifier.focusHalo(progress: () -> Float, corner: Dp, ring: Dp, ringColor: Color = Color.White, shadow: Boolean = true): Modifier =
    drawBehind {
        val p = progress()
        if (p <= 0.01f) return@drawBehind
        if (shadow) softShadow(corner.toPx(), p)
        val w = ring.toPx()
        val r = corner.toPx() + w / 2f
        drawRoundRect(
            color = ringColor.copy(alpha = ringColor.alpha * p),
            topLeft = Offset(-w / 2f, -w / 2f),
            size = Size(size.width + w, size.height + w),
            cornerRadius = CornerRadius(r, r),
            style = Stroke(w),
        )
    }

private const val SHADOW_BLUR_PX = 16
private const val SHADOW_ALPHA = 0.80f
private const val NINE_PATCH_STRETCH = 2

internal data class ShadowPatchSpec(
    val cornerPx: Int, val blurPx: Int, val pad: Int, val sliceX: Int, val sliceY: Int, val width: Int, val height: Int,
)

internal fun shadowPatchSpec(widthPx: Float, heightPx: Float, cornerPx: Float, blurPx: Int): ShadowPatchSpec {
    val safeBlur = blurPx.coerceAtLeast(1)
    val pad = (safeBlur * 2).coerceAtLeast(2)
    val clampedCorner = cornerPx.roundToInt().coerceIn(0, (minOf(widthPx, heightPx) / 2f).toInt().coerceAtLeast(0))
    val sliceX = pad + clampedCorner + if (widthPx >= (clampedCorner + safeBlur) * 2 + NINE_PATCH_STRETCH) safeBlur else 0
    val sliceY = pad + clampedCorner + if (heightPx >= (clampedCorner + safeBlur) * 2 + NINE_PATCH_STRETCH) safeBlur else 0
    return ShadowPatchSpec(clampedCorner, safeBlur, pad, sliceX, sliceY, sliceX * 2 + NINE_PATCH_STRETCH, sliceY * 2 + NINE_PATCH_STRETCH)
}

internal fun ninePatchChunk(xDivStart: Int, xDivEnd: Int, yDivStart: Int, yDivEnd: Int): ByteArray =
    ByteBuffer.allocate(84).order(ByteOrder.nativeOrder()).apply {
        put(1); put(2); put(2); put(9)
        repeat(7) { putInt(0) }
        putInt(xDivStart); putInt(xDivEnd); putInt(yDivStart); putInt(yDivEnd)
        repeat(9) { putInt(0x00000001) }
    }.array()

private object ShadowCache {
    private const val MAX_ENTRIES = 16
    private val lock = Any()
    private val entries = object : LinkedHashMap<ShadowPatchSpec, NinePatch>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ShadowPatchSpec, NinePatch>?): Boolean = size > MAX_ENTRIES
    }
    val paint: ThreadLocal<AndroidPaint> = ThreadLocal.withInitial { AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG or AndroidPaint.FILTER_BITMAP_FLAG) }
    val rect: ThreadLocal<Rect> = ThreadLocal.withInitial { Rect() }

    fun get(spec: ShadowPatchSpec): NinePatch {
        synchronized(lock) { entries[spec]?.let { return it } }
        val created = build(spec)
        synchronized(lock) { return entries.getOrPut(spec) { created } }
    }

    private fun build(spec: ShadowPatchSpec): NinePatch {
        val bitmap = Bitmap.createBitmap(spec.width, spec.height, Bitmap.Config.ARGB_8888)
        val p = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
            color = AndroidColor.BLACK
            maskFilter = BlurMaskFilter(spec.blurPx.toFloat(), BlurMaskFilter.Blur.NORMAL)
        }
        val pad = spec.pad.toFloat()
        AndroidCanvas(bitmap).drawRoundRect(RectF(pad, pad, spec.width - pad, spec.height - pad), spec.cornerPx.toFloat(), spec.cornerPx.toFloat(), p)
        return NinePatch(bitmap, ninePatchChunk(spec.sliceX, spec.sliceX + NINE_PATCH_STRETCH, spec.sliceY, spec.sliceY + NINE_PATCH_STRETCH))
    }
}

fun DrawScope.softShadow(corner: Float, strength: Float, topLeft: Offset = Offset.Zero, rectSize: Size = size) {
    val alpha = (strength.coerceIn(0f, 1f) * SHADOW_ALPHA * 255f).roundToInt()
    if (alpha <= 0 || rectSize.width <= 0f || rectSize.height <= 0f) return
    val spec = shadowPatchSpec(rectSize.width, rectSize.height, corner, SHADOW_BLUR_PX.px.toPx().roundToInt().coerceAtLeast(1))
    val patch = ShadowCache.get(spec)
    val pad = spec.pad.toFloat()
    drawIntoCanvas { canvas ->
        val dst = ShadowCache.rect.get()!!
        dst.set((topLeft.x - pad).roundToInt(), (topLeft.y - pad).roundToInt(), (topLeft.x + rectSize.width + pad).roundToInt(), (topLeft.y + rectSize.height + pad).roundToInt())
        val paint = ShadowCache.paint.get()!!
        paint.alpha = alpha
        patch.draw(canvas.nativeCanvas, dst, paint)
    }
}

fun focusFill(from: Color, progress: Float): Color = lerp(from, Color.White, progress)
fun focusInk(progress: Float): Color = lerp(Color.White, Color.Black, progress)
