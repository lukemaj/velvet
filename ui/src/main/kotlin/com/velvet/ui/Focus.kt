package com.velvet.ui

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.NinePatch
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.view.accessibility.AccessibilityManager
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Color as AndroidColor
import android.graphics.Paint as AndroidPaint
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

@Composable
fun ZoneFocus.focusedState(zone: String, index: Int): State<Boolean> =
    remember(this, zone, index) { derivedStateOf { isFocused(zone, index) } }

fun Modifier.zoneItem(
    focus: ZoneFocus,
    zone: String,
    index: Int,
    label: String,
    state: String? = null,
    hidden: (() -> Boolean)? = null,
): Modifier = this then ZoneItemElement(focus, zone, index, label, state, hidden)

private data class ZoneItemElement(
    val focus: ZoneFocus,
    val zone: String,
    val index: Int,
    val label: String,
    val state: String?,
    val hidden: (() -> Boolean)?,
) : ModifierNodeElement<ZoneItemNode>() {
    override fun create() = ZoneItemNode(focus, zone, index, label, state, hidden)
    override fun update(node: ZoneItemNode) {
        val textChanged = node.label != label || node.state != state
        val targetChanged = node.focus !== focus || node.zone != zone || node.index != index || node.hidden !== hidden
        node.focus = focus; node.zone = zone; node.index = index; node.label = label; node.state = state; node.hidden = hidden
        if (targetChanged) node.watchFocus(immediate = false)
        if (textChanged) node.invalidateSemantics()
    }
}

private object AccessibilitySemanticsPolicy {
    private val lock = Any()
    @Volatile private var cachedManager: AccessibilityManager? = null
    @Volatile private var cachedSpokenService: Boolean? = null

    fun shouldInvalidate(context: Context): Boolean {
        val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager ?: return true
        if (!am.isEnabled) return true
        if (am.isTouchExplorationEnabled) return true
        if (cachedManager === am) {
            cachedSpokenService?.let { return it }
        }
        return queryAndCache(am)
    }

    private fun queryAndCache(am: AccessibilityManager): Boolean {
        val feedbackMask = AccessibilityServiceInfo.FEEDBACK_SPOKEN or
            AccessibilityServiceInfo.FEEDBACK_BRAILLE or
            AccessibilityServiceInfo.FEEDBACK_AUDIBLE
        val hasSpoken = am.getEnabledAccessibilityServiceList(feedbackMask).isNotEmpty()
        synchronized(lock) {
            if (cachedManager !== am) {
                cachedManager = am
                val clear = { cachedSpokenService = null }
                am.addAccessibilityStateChangeListener { clear() }
                am.addTouchExplorationStateChangeListener { clear() }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    am.addAccessibilityServicesStateChangeListener { clear() }
                }
            }
            cachedSpokenService = hasSpoken
        }
        return hasSpoken
    }
}

fun shouldInvalidateAccessibilitySemantics(context: Context): Boolean =
    AccessibilitySemanticsPolicy.shouldInvalidate(context)

private class ZoneItemNode(
    var focus: ZoneFocus,
    var zone: String,
    var index: Int,
    var label: String,
    var state: String?,
    var hidden: (() -> Boolean)? = null,
) : Modifier.Node(), SemanticsModifierNode, ObserverModifierNode, CompositionLocalConsumerModifierNode {
    private var isFocused = false
    private var announcedFocused = false
    private var isHidden = false
    private var settleJob: Job? = null
    override val shouldClearDescendantSemantics: Boolean get() = true
    override val shouldMergeDescendantSemantics: Boolean get() = false
    override fun onAttach() = watchFocus(immediate = true)
    override fun onDetach() {
        settleJob?.cancel()
        settleJob = null
    }
    override fun onObservedReadsChanged() = watchFocus(immediate = false)

    fun watchFocus(immediate: Boolean) {
        if (!isAttached) return
        val beforeHidden = isHidden
        observeReads {
            isFocused = focus.isFocused(zone, index)
            isHidden = !isFocused && (hidden?.invoke() == true)
        }
        if (immediate) {
            settleJob?.cancel()
            settleJob = null
            announcedFocused = isFocused
            return
        }
        if (beforeHidden != isHidden && shouldInvalidateAccessibilitySemantics(currentValueOf(LocalContext))) {
            invalidateSemantics()
        }
        settleJob?.cancel()
        settleJob = null
        if (announcedFocused == isFocused) return
        val target = isFocused
        if (!shouldInvalidateAccessibilitySemantics(currentValueOf(LocalContext))) {
            // No spoken/braille/touch-exploration screen reader is active (only generic TV
            // accessibility services such as launchers or key remappers). Keep the latest focus
            // state for on-demand queries without triggering a full semantics tree diff on every key.
            announcedFocused = target
            return
        }
        settleJob = coroutineScope.launch {
            val start = withFrameMillis { it }
            var now = start
            while (now - start < Motion.PAGE_MS + 32) {
                now = withFrameMillis { it }
            }
            if (isAttached && announcedFocused != target && isFocused == target) {
                announcedFocused = target
                invalidateSemantics()
            }
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    override fun SemanticsPropertyReceiver.applySemantics() {
        if (isHidden) {
            invisibleToUser()
            return
        }
        contentDescription = label
        role = Role.Button
        focused = announcedFocused
        selected = announcedFocused
        state?.let { stateDescription = it }
        onClick { focus.focus(zone, index); focus.act(); true }
    }
}

/**
 * Hides a subtree from accessibility when [hidden] returns true without adding or removing
 * modifier nodes from the chain (avoiding subtree layout/draw invalidation on scroll).
 */
fun Modifier.a11yHidden(hidden: () -> Boolean): Modifier = this then A11yHiddenElement(hidden)

private class A11yHiddenElement(val hidden: () -> Boolean) : ModifierNodeElement<A11yHiddenNode>() {
    override fun create() = A11yHiddenNode(hidden)
    override fun update(node: A11yHiddenNode) {
        node.hidden = hidden
        node.refresh(immediate = false)
    }
    override fun equals(other: Any?): Boolean = other is A11yHiddenElement
    override fun hashCode(): Int = 17
}

private class A11yHiddenNode(
    var hidden: () -> Boolean,
) : Modifier.Node(), SemanticsModifierNode, ObserverModifierNode, CompositionLocalConsumerModifierNode {
    private var isHidden = false
    override val shouldClearDescendantSemantics: Boolean get() = isHidden
    override val shouldMergeDescendantSemantics: Boolean get() = false
    override fun onAttach() = refresh(immediate = true)
    override fun onObservedReadsChanged() = refresh(immediate = false)

    fun refresh(immediate: Boolean) {
        if (!isAttached) return
        val before = isHidden
        observeReads { isHidden = hidden() }
        if (!immediate && before != isHidden && shouldInvalidateAccessibilitySemantics(currentValueOf(LocalContext))) {
            invalidateSemantics()
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    override fun SemanticsPropertyReceiver.applySemantics() {
        if (isHidden) invisibleToUser()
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
        drawScaledFocusHalo(p, scale = 1f, tx = 0f, corner = corner, ring = ring, ringColor = ringColor, shadow = shadow)
    }

internal fun DrawScope.drawScaledFocusHalo(
    p: Float,
    scale: Float,
    tx: Float,
    corner: Dp,
    ring: Dp,
    ringColor: Color = Color.White,
    shadow: Boolean = true,
) {
    if (p <= 0.01f) return
    val scaledW = size.width * scale
    val scaledH = size.height * scale
    val left = (size.width - scaledW) / 2f + tx
    val top = (size.height - scaledH) / 2f
    val scaledCorner = corner.toPx() * scale
    if (shadow) softShadow(corner.toPx(), p, Offset(left, top), Size(scaledW, scaledH), hollowCenter = true)
    val w = ring.toPx() * scale
    val r = scaledCorner + w / 2f
    drawRoundRect(
        color = ringColor.copy(alpha = ringColor.alpha * p),
        topLeft = Offset(left - w / 2f, top - w / 2f),
        size = Size(scaledW + w, scaledH + w),
        cornerRadius = CornerRadius(r, r),
        style = Stroke(w),
    )
}

private const val SHADOW_BLUR_PX = 16
private const val SHADOW_ALPHA = 0.80f
private const val NINE_PATCH_STRETCH = 2

internal data class ShadowPatchSpec(
    val cornerPx: Int, val blurPx: Int, val pad: Int, val sliceX: Int, val sliceY: Int, val width: Int, val height: Int,
    val hollowCenter: Boolean = false,
)

internal fun shadowPatchSpec(widthPx: Float, heightPx: Float, cornerPx: Float, blurPx: Int, hollowCenter: Boolean = false): ShadowPatchSpec {
    val safeBlur = blurPx.coerceAtLeast(1)
    val pad = (safeBlur * 2).coerceAtLeast(2)
    val clampedCorner = cornerPx.roundToInt().coerceIn(0, (minOf(widthPx, heightPx) / 2f).toInt().coerceAtLeast(0))
    val sliceX = pad + clampedCorner + if (widthPx >= (clampedCorner + safeBlur) * 2 + NINE_PATCH_STRETCH) safeBlur else 0
    val sliceY = pad + clampedCorner + if (heightPx >= (clampedCorner + safeBlur) * 2 + NINE_PATCH_STRETCH) safeBlur else 0
    return ShadowPatchSpec(clampedCorner, safeBlur, pad, sliceX, sliceY, sliceX * 2 + NINE_PATCH_STRETCH, sliceY * 2 + NINE_PATCH_STRETCH, hollowCenter)
}

internal fun ninePatchChunk(xDivStart: Int, xDivEnd: Int, yDivStart: Int, yDivEnd: Int, hollowCenter: Boolean = false): ByteArray =
    ByteBuffer.allocate(84).order(ByteOrder.nativeOrder()).apply {
        put(1); put(2); put(2); put(9)
        repeat(7) { putInt(0) }
        putInt(xDivStart); putInt(xDivEnd); putInt(yDivStart); putInt(yDivEnd)
        for (i in 0 until 9) putInt(if (hollowCenter && i == 4) 0x00000000 else 0x00000001)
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
        return NinePatch(bitmap, ninePatchChunk(spec.sliceX, spec.sliceX + NINE_PATCH_STRETCH, spec.sliceY, spec.sliceY + NINE_PATCH_STRETCH, spec.hollowCenter))
    }
}

fun DrawScope.softShadow(corner: Float, strength: Float, topLeft: Offset = Offset.Zero, rectSize: Size = size, hollowCenter: Boolean = false) {
    val alpha = (strength.coerceIn(0f, 1f) * SHADOW_ALPHA * 255f).roundToInt()
    if (alpha <= 0 || rectSize.width <= 0f || rectSize.height <= 0f) return
    val spec = shadowPatchSpec(rectSize.width, rectSize.height, corner, SHADOW_BLUR_PX.px.toPx().roundToInt().coerceAtLeast(1), hollowCenter)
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
