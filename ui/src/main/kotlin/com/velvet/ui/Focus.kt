package com.velvet.ui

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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.ObserverModifierNode
import androidx.compose.ui.node.SemanticsModifierNode
import androidx.compose.ui.node.invalidateSemantics
import androidx.compose.ui.node.observeReads
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.focused
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp

/** Whether one item has focus. Only the two items that change are recomposed. */
@Composable
fun ZoneFocus.focusedState(zone: String, index: Int): State<Boolean> =
    remember(this, zone, index) { derivedStateOf { isFocused(zone, index) } }

/**
 * What assistive services need to know about an item of a focus zone: its
 * name, that it is a button, whether the remote is on it, and how to press it.
 * Focus here is plain state, so without this TalkBack would see nothing move.
 */
fun Modifier.zoneItem(focus: ZoneFocus, zone: String, index: Int, label: String, state: String? = null): Modifier =
    this then ZoneItemElement(focus, zone, index, label, state)

private data class ZoneItemElement(
    val focus: ZoneFocus,
    val zone: String,
    val index: Int,
    val label: String,
    val state: String?,
) : ModifierNodeElement<ZoneItemNode>() {
    override fun create() = ZoneItemNode(focus, zone, index, label, state)

    override fun update(node: ZoneItemNode) {
        node.focus = focus
        node.zone = zone
        node.index = index
        node.label = label
        node.state = state
        node.watchFocus()
        node.invalidateSemantics()
    }
}

/**
 * One node per item and nothing composed. It watches whether the remote is on
 * its item and asks for new semantics only when that changes, so moving focus
 * touches the two items involved and no others.
 */
private class ZoneItemNode(
    var focus: ZoneFocus,
    var zone: String,
    var index: Int,
    var label: String,
    var state: String?,
) : Modifier.Node(), SemanticsModifierNode, ObserverModifierNode {
    private var isFocused = false

    override val shouldMergeDescendantSemantics: Boolean get() = true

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
 * The ring and drop shadow of a focused item, drawn behind it with flat shapes:
 * no blur, no offscreen layer.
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

/** A stepped stand-in for `0 26px 44px rgba(0,0,0,.85)`: four flat rounded rects. */
fun DrawScope.softShadow(corner: Float, strength: Float) {
    val drop = 13.px.toPx()
    val steps = 4
    for (i in steps downTo 1) {
        val grow = 5.px.toPx() * i
        drawRoundRect(
            color = Color.Black.copy(alpha = 0.22f * strength),
            topLeft = Offset(-grow, drop - grow * 0.6f),
            size = Size(size.width + grow * 2f, size.height + grow * 1.2f),
            cornerRadius = CornerRadius(corner + grow, corner + grow),
        )
    }
}

fun focusFill(from: Color, progress: Float): Color = lerp(from, Color.White, progress)
fun focusInk(progress: Float): Color = lerp(Color.White, Color.Black, progress)
