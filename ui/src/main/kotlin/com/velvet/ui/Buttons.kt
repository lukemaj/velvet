package com.velvet.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorProducer
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.zIndex

fun DrawScope.insetLine(corner: Float, alpha: Float = 1f) {
    val w = 1.px.toPx()
    drawRoundRect(
        color = VelvetColors.Line.copy(alpha = VelvetColors.Line.alpha * alpha),
        topLeft = Offset(w / 2f, w / 2f),
        size = Size(size.width - w, size.height - w),
        cornerRadius = CornerRadius(corner - w / 2f, corner - w / 2f),
        style = Stroke(w),
    )
}

@Composable
fun WhitePill(
    label: String,
    icon: VIcon,
    focused: Boolean,
    modifier: Modifier = Modifier,
    height: Int = 76,
    textSize: Int = 30,
    iconSize: Int = 30,
    padding: PaddingValues = PaddingValues(start = 30.px, end = 38.px),
    scale: Float = 1.07f,
    origin: TransformOrigin = TransformOrigin.Center,
) {
    val p = focusProgress(focused)
    Row(
        modifier
            .zIndex(if (focused) 1f else 0f)
            .lift({ p.value }, scale, origin = origin)
            .height(height.px)
            .drawBehind {
                val pv = p.value
                val r = size.height / 2f
                if (pv > 0.01f) {
                    softShadow(r, pv)
                    val ring = 6.px.toPx()
                    drawRoundRect(Color.White.copy(alpha = 0.32f * pv), Offset(-ring, -ring), Size(size.width + ring * 2, size.height + ring * 2), CornerRadius(r + ring, r + ring))
                }
                drawRoundRect(Color.White, cornerRadius = CornerRadius(r, r))
            }
            .padding(padding),
        horizontalArrangement = Arrangement.spacedBy(14.px),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        VelvetIcon(icon, iconSize, tint = Color.Black)
        VText(label, textSize, weight = 700, color = Color.Black, maxLines = 1)
    }
}

@Composable
fun GlassButton(
    focused: Boolean,
    modifier: Modifier = Modifier,
    height: Int = 76,
    corner: Dp = (height / 2).px,
    padding: PaddingValues = PaddingValues(start = 28.px, end = 26.px),
    scale: Float = 1.08f,
    rest: Color = VelvetColors.Glass,
    edged: Boolean = true,
    gap: Int = 12,
    content: @Composable RowScope.(ink: ColorProducer) -> Unit,
) {
    val p = focusProgress(focused)
    val ink = remember { ColorProducer { focusInk(p.value) } }
    Row(
        modifier
            .zIndex(if (focused) 1f else 0f)
            .lift({ p.value }, scale)
            .height(height.px)
            .drawBehind {
                val pv = p.value
                val r = corner.toPx()
                if (pv > 0.01f) softShadow(r, pv)
                drawRoundRect(focusFill(rest, pv), cornerRadius = CornerRadius(r, r))
                if (edged && pv < 0.99f) insetLine(r, 1f - pv)
            }
            .padding(padding),
        horizontalArrangement = Arrangement.spacedBy(gap.px),
        verticalAlignment = Alignment.CenterVertically,
        content = { content(ink) },
    )
}

@Composable
fun CircleButton(icon: VIcon, focused: Boolean, modifier: Modifier = Modifier, size: Int = 76, iconSize: Int = 34, stroke: Float = 2f) {
    GlassButton(focused, modifier.size(size.px), height = size, padding = PaddingValues(0.px)) { ink ->
        Box(Modifier.size(size.px), contentAlignment = Alignment.Center) { VelvetIcon(icon, iconSize, stroke = stroke, tint = ink) }
    }
}

enum class TitleAction(val offIcon: VIcon, val onIcon: VIcon, val offLabel: String, val onLabel: String) {
    Watchlist(VIcon.Bookmark, VIcon.BookmarkFilled, "Add to Watchlist", "On Watchlist"),
    Watched(VIcon.Check, VIcon.Check, "Mark Watched", "Watched");

    fun label(on: Boolean): String = if (on) onLabel else offLabel
}

@Composable
fun ActionButton(action: TitleAction, on: Boolean, focused: Boolean, modifier: Modifier = Modifier) {
    GlassButton(focused, modifier.defaultMinSize(minWidth = 76.px), padding = PaddingValues(horizontal = 21.px), gap = 0) { ink ->
        val disc = action == TitleAction.Watched && on
        Box(Modifier.size(34.px).drawBehind { if (disc) drawCircle(ink(), radius = 23.px.toPx()) }) {
            val p = focusProgress(focused)
            val iconInk = remember(disc) { ColorProducer { if (disc) focusFill(Color.Black, p.value) else ink() } }
            VelvetIcon(if (on) action.onIcon else action.offIcon, 34, stroke = 2.2f, tint = iconInk)
        }
        AnimatedVisibility(
            visible = focused,
            enter = expandHorizontally(Motion.focus()) + fadeIn(tween(180)),
            exit = shrinkHorizontally(Motion.focus()) + fadeOut(tween(180)),
        ) {
            VText(if (on) action.onLabel else action.offLabel, 26, Modifier.padding(start = 12.px, end = 7.px), weight = 600, color = ink, lineHeight = 1.4f, maxLines = 1)
        }
    }
}

@Composable
fun Chip(
    label: String,
    modifier: Modifier = Modifier,
    large: Boolean = false,
    color: Color = Color.White,
    borderColor: Color = VelvetColors.white(0.55f),
    content: (@Composable RowScope.() -> Unit)? = null,
) {
    val corner = if (large) 10 else 7
    Row(
        modifier
            .height((if (large) 46 else 34).px)
            .drawBehind {
                val w = 2.px.toPx()
                val r = corner.px.toPx()
                if (large) drawRoundRect(VelvetColors.black(0.35f), cornerRadius = CornerRadius(r, r))
                drawRoundRect(borderColor, Offset(w / 2, w / 2), Size(size.width - w, size.height - w), CornerRadius(r - w / 2, r - w / 2), style = Stroke(w))
            }
            .padding(horizontal = (if (large) 16 else 10).px),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.px),
    ) {
        if (content != null) content() else VText(label, if (large) 22 else 20, weight = 700, color = color, letterSpacingEm = 0.03f, maxLines = 1)
    }
}

@Composable
fun RatingChip(label: String, modifier: Modifier = Modifier) {
    Chip(label, modifier, color = VelvetColors.white(0.86f), borderColor = VelvetColors.white(0.34f)) {
        VText(label, 20, weight = 600, color = VelvetColors.white(0.86f), letterSpacingEm = 0.02f, maxLines = 1, tabularNumbers = true)
    }
}

@Composable
fun ProgressBar(fraction: Float, modifier: Modifier = Modifier, widthScale: () -> Float = { 1f }) {
    val clamped = fraction.coerceIn(0f, 1f)
    Box(
        modifier
            .height(6.px)
            .semantics { progressBarRangeInfo = ProgressBarRangeInfo(clamped, 0f..1f) }
            .drawBehind {
                val w = size.width * widthScale()
                val r = size.height / 2f
                drawRoundRect(VelvetColors.white(0.3f), size = Size(w, size.height), cornerRadius = CornerRadius(r, r))
                drawRoundRect(Color.White, size = Size(w * clamped, size.height), cornerRadius = CornerRadius(r, r))
            },
    )
}
