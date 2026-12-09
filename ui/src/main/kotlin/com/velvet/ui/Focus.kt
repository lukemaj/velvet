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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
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
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.ObserverModifierNode
import androidx.compose.ui.node.SemanticsModifierNode
import androidx.compose.ui.node.invalidateSemantics
import androidx.compose.ui.node.observeReads
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.focused
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** Whether one item has focus. Only the two items that change are recomposed. */
@Composable
fun ZoneFocus.focusedState(zone: String, index: Int): State<Boolean> =
    remember(this, zone, index) { derivedStateOf { isFocused(zone, index) } }

/**
 * What assistive services need to know about an item of a focus zone: its
 * name, that it is a button, whether the remote is on it, and how to press it.
 * Focus here is plain state, so without this TalkBack would see nothing move.
 */
fun Modifier.zoneItem(
    focus: ZoneFocus,
    zone: String,
    index: Int,
    label: String,
    state: String? = null,
    progress: Float? = null,
): Modifier = this then ZoneItemElement(focus, zone, index, label, state, progress)

private data class ZoneItemElement(
    val focus: ZoneFocus,
    val zone: String,
    val index: Int,
    val label: String,
    val state: String?,
    val progress: Float?,
) : ModifierNodeElement<ZoneItemNode>() {
    override fun create() = ZoneItemNode(focus, zone, index, label, state, progress)

    override fun update(node: ZoneItemNode) {
        node.focus = focus
        node.zone = zone
        node.index = index
        node.label = label
        node.state = state
        node.progress = progress
        node.watchFocus()
        node.invalidateSemantics()
    }
}

/**
 * One node per item and nothing composed. It watches whether the remote is on
 * its item and asks for new semantics only when that changes, so moving focus
 * touches the two items involved and no others.
 *
 * Clears descendant semantics instead of merging them: Compose's Android
 * accessibility delegate reads the unmerged tree and splits a merging node that
 * has semantic descendants (such as BasicText) into non-clickable, non-focusable
 * fake child nodes for role and contentDescription. Clearing descendants makes
 * every zone item a single clickable, focusable Button node with its label.
 */
private class ZoneItemNode(
    var focus: ZoneFocus,
    var zone: String,
    var index: Int,
    var label: String,
    var state: String?,
    var progress: Float?,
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
        progress?.let { progressBarRangeInfo = ProgressBarRangeInfo(it.coerceIn(0f, 1f), 0f..1f) }
        onClick {
            focus.focus(zone, index)
            focus.act()
            true
        }
    }
}

/** 0 to 1 over the focus transition; read it in draw or layer blocks. */
@Composable
fun focusProgress(focused: Boolean): State<Float> =
    animateFloatAsState(if (focused) 1f else 0f, Motion.focus(), label = "focus")

/**
 * The lift a focused item makes toward the viewer: a scale on one layer, so
 * nothing is measured again.
 */
fun Modifier.lift(
    progress: () -> Float,
    scale: Float,
    shiftX: Dp = Dp.Unspecified,
    origin: TransformOrigin = TransformOrigin.Center,
): Modifier = graphicsLayer {
    val p = progress()
    val s = 1f + (scale - 1f) * p
    scaleX = s
    scaleY = s
    if (shiftX != Dp.Unspecified) translationX = shiftX.toPx() * p
    transformOrigin = origin
}

/**
 * The ring and shadow of a focused item, drawn behind it once with a pre-blurred
 * cached nine-patch: no per-frame blur, no offscreen layer.
 */
fun Modifier.focusHalo(
    progress: () -> Float,
    corner: Dp,
    ring: Dp,
    ringColor: Color = Color.White,
    shadow: Boolean = true,
): Modifier = drawBehind {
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
    val cornerPx: Int,
    val blurPx: Int,
    val pad: Int,
    val sliceX: Int,
    val sliceY: Int,
    val width: Int,
    val height: Int,
)

internal fun shadowPatchSpec(
    widthPx: Float,
    heightPx: Float,
    cornerPx: Float,
    blurPx: Int,
): ShadowPatchSpec {
    val safeBlur = blurPx.coerceAtLeast(1)
    val pad = (safeBlur * 2).coerceAtLeast(2)
    val maxCorner = (minOf(widthPx, heightPx) / 2f).toInt().coerceAtLeast(0)
    val clampedCorner = cornerPx.roundToInt().coerceIn(0, maxCorner)
    val straightX = widthPx >= (clampedCorner + safeBlur) * 2 + NINE_PATCH_STRETCH
    val straightY = heightPx >= (clampedCorner + safeBlur) * 2 + NINE_PATCH_STRETCH
    val sliceX = pad + clampedCorner + if (straightX) safeBlur else 0
    val sliceY = pad + clampedCorner + if (straightY) safeBlur else 0
    return ShadowPatchSpec(
        cornerPx = clampedCorner,
        blurPx = safeBlur,
        pad = pad,
        sliceX = sliceX,
        sliceY = sliceY,
        width = sliceX * 2 + NINE_PATCH_STRETCH,
        height = sliceY * 2 + NINE_PATCH_STRETCH,
    )
}

internal fun ninePatchChunk(xDivStart: Int, xDivEnd: Int, yDivStart: Int, yDivEnd: Int): ByteArray {
    // Android Res_png_9patch binary header: 32-byte header, 2 X divs, 2 Y divs, 9 NO_COLOR entries.
    val buf = ByteBuffer.allocate(84).order(ByteOrder.nativeOrder())
    buf.put(1) // wasDeserialized
    buf.put(2) // numXDivs
    buf.put(2) // numYDivs
    buf.put(9) // numColors
    buf.putInt(0) // xDivsOffset
    buf.putInt(0) // yDivsOffset
    buf.putInt(0) // paddingLeft
    buf.putInt(0) // paddingRight
    buf.putInt(0) // paddingTop
    buf.putInt(0) // paddingBottom
    buf.putInt(0) // colorsOffset
    buf.putInt(xDivStart)
    buf.putInt(xDivEnd)
    buf.putInt(yDivStart)
    buf.putInt(yDivEnd)
    repeat(9) { buf.putInt(0x00000001) } // NO_COLOR
    return buf.array()
}

private object ShadowCache {
    private const val MAX_ENTRIES = 16
    private val lock = Any()
    private val entries = object : LinkedHashMap<ShadowPatchSpec, NinePatch>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ShadowPatchSpec, NinePatch>?): Boolean =
            size > MAX_ENTRIES
    }
    val paint: ThreadLocal<AndroidPaint> = ThreadLocal.withInitial {
        AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG or AndroidPaint.FILTER_BITMAP_FLAG)
    }
    val rect: ThreadLocal<Rect> = ThreadLocal.withInitial { Rect() }

    fun get(spec: ShadowPatchSpec): NinePatch {
        synchronized(lock) {
            entries[spec]?.let { return it }
        }
        val created = build(spec)
        synchronized(lock) {
            return entries.getOrPut(spec) { created }
        }
    }

    private fun build(spec: ShadowPatchSpec): NinePatch {
        val bitmap = Bitmap.createBitmap(spec.width, spec.height, Bitmap.Config.ARGB_8888)
        val paint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
            color = AndroidColor.BLACK
            maskFilter = BlurMaskFilter(spec.blurPx.toFloat(), BlurMaskFilter.Blur.NORMAL)
        }
        val shapeRect = RectF(
            spec.pad.toFloat(),
            spec.pad.toFloat(),
            (spec.width - spec.pad).toFloat(),
            (spec.height - spec.pad).toFloat(),
        )
        AndroidCanvas(bitmap).drawRoundRect(shapeRect, spec.cornerPx.toFloat(), spec.cornerPx.toFloat(), paint)
        val chunk = ninePatchChunk(
            xDivStart = spec.sliceX,
            xDivEnd = spec.sliceX + NINE_PATCH_STRETCH,
            yDivStart = spec.sliceY,
            yDivEnd = spec.sliceY + NINE_PATCH_STRETCH,
        )
        return NinePatch(bitmap, chunk)
    }
}

/**
 * One soft, even shadow around the focused shape (equal on all four sides),
 * drawn once from a tiny pre-blurred nine-patch cached by corner and blur size.
 */
fun DrawScope.softShadow(
    corner: Float,
    strength: Float,
    topLeft: Offset = Offset.Zero,
    rectSize: Size = size,
) {
    val alpha = (strength.coerceIn(0f, 1f) * SHADOW_ALPHA * 255f).roundToInt()
    if (alpha <= 0 || rectSize.width <= 0f || rectSize.height <= 0f) return
    val blurPx = SHADOW_BLUR_PX.px.toPx().roundToInt().coerceAtLeast(1)
    val spec = shadowPatchSpec(rectSize.width, rectSize.height, corner, blurPx)
    val patch = ShadowCache.get(spec)
    val pad = spec.pad.toFloat()
    drawIntoCanvas { canvas ->
        val dst = ShadowCache.rect.get()!!
        dst.set(
            (topLeft.x - pad).roundToInt(),
            (topLeft.y - pad).roundToInt(),
            (topLeft.x + rectSize.width + pad).roundToInt(),
            (topLeft.y + rectSize.height + pad).roundToInt(),
        )
        val paint = ShadowCache.paint.get()!!
        paint.alpha = alpha
        patch.draw(canvas.nativeCanvas, dst, paint)
    }
}

fun focusFill(from: Color, progress: Float): Color = lerp(from, Color.White, progress)
fun focusInk(progress: Float): Color = lerp(Color.White, Color.Black, progress)
