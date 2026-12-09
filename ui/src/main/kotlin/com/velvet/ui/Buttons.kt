package com.velvet.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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

/** The hairline that edges every glass surface: `inset 0 0 0 1px`. */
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

/** The solid white button: Play, Resume, Skip Intro. Focus adds a soft ring and a lift. */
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
    val p by focusProgress(focused)
    Row(
        modifier
            .zIndex(if (focused) 1f else 0f)
            .lift({ p }, scale, origin = origin)
            .height(height.px)
            .drawBehind {
                val r = size.height / 2f
                if (p > 0.01f) {
                    softShadow(r, p)
                    val ring = 6.px.toPx()
                    drawRoundRect(
                        Color.White.copy(alpha = 0.32f * p), Offset(-ring, -ring),
                        Size(size.width + ring * 2, size.height + ring * 2), CornerRadius(r + ring, r + ring),
                    )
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

/**
 * A translucent "glass" control that turns solid white with black ink on focus.
 * [content] gets the ink colour to draw with.
 */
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
    val p by focusProgress(focused)
    val ink = remember { ColorProducer { focusInk(p) } }
    Row(
        modifier
            .zIndex(if (focused) 1f else 0f)
            .lift({ p }, scale)
            .height(height.px)
            .drawBehind {
                val r = corner.toPx()
                if (p > 0.01f) softShadow(r, p)
                drawRoundRect(focusFill(rest, p), cornerRadius = CornerRadius(r, r))
                if (edged && p < 0.99f) insetLine(r, 1f - p)
            }
            .padding(padding),
        horizontalArrangement = Arrangement.spacedBy(gap.px),
        verticalAlignment = Alignment.CenterVertically,
        content = { content(ink) },
    )
}

/** A round glass button holding one icon. */
@Composable
fun CircleButton(icon: VIcon, focused: Boolean, modifier: Modifier = Modifier, size: Int = 76, iconSize: Int = 34, stroke: Float = 2f) {
    GlassButton(focused, modifier.size(size.px), height = size, padding = PaddingValues(0.px)) { ink ->
        Box(Modifier.size(size.px), contentAlignment = Alignment.Center) { VelvetIcon(icon, iconSize, stroke = stroke, tint = ink) }
    }
}

enum class TitleAction(val offIcon: VIcon, val onIcon: VIcon, val offLabel: String, val onLabel: String) {
    /** A bookmark, outline to filled. Never a checkmark. */
    Watchlist(VIcon.Bookmark, VIcon.BookmarkFilled, "Add to Watchlist", "On Watchlist"),

    /** A check, which gains a solid disc once watched. */
    Watched(VIcon.Check, VIcon.Check, "Mark Watched", "Watched"),
    ;

    fun label(on: Boolean): String = if (on) onLabel else offLabel
}

/**
 * Watchlist or Watched: a circle that names its state with its icon, and
 * opens into a labelled pill while it has focus.
 */
@Composable
fun ActionButton(action: TitleAction, on: Boolean, focused: Boolean, modifier: Modifier = Modifier) {
    GlassButton(
        focused, modifier.defaultMinSize(minWidth = 76.px), padding = PaddingValues(horizontal = 21.px), gap = 0,
    ) { ink ->
        val disc = action == TitleAction.Watched && on
        Box(
            Modifier.size(34.px).drawBehind {
                // Watched: the check sits on a disc in the ink colour.
                if (disc) drawCircle(ink(), radius = 23.px.toPx())
            },
        ) {
            val p by focusProgress(focused)
            val iconInk = remember(disc) { ColorProducer { if (disc) focusFill(Color.Black, p) else ink() } }
            VelvetIcon(if (on) action.onIcon else action.offIcon, 34, stroke = 2.2f, tint = iconInk)
        }
        AnimatedVisibility(
            visible = focused,
            enter = expandHorizontally(Motion.focus()) + fadeIn(tween(180)),
            exit = shrinkHorizontally(Motion.focus()) + fadeOut(tween(180)),
        ) {
            VText(
                if (on) action.onLabel else action.offLabel, 26,
                Modifier.padding(start = 12.px, end = 7.px), weight = 600, color = ink, lineHeight = 1.4f, maxLines = 1,
            )
        }
    }
}

/** A fact in a thin outlined box: 4K, Dolby Vision, 16+. */
@Composable
fun Chip(label: String, modifier: Modifier = Modifier, large: Boolean = false, color: Color = Color.White, borderColor: Color = VelvetColors.white(0.55f), content: (@Composable RowScope.() -> Unit)? = null) {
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

/** Small, quiet rating chip in Direction B's style ("IMDb 9.3", "Trakt 8.7"). */
@Composable
fun RatingChip(label: String, modifier: Modifier = Modifier) {
    Chip(
        label = label,
        modifier = modifier,
        color = VelvetColors.white(0.86f),
        borderColor = VelvetColors.white(0.34f),
    ) {
        VText(
            label,
            20,
            weight = 600,
            color = VelvetColors.white(0.86f),
            letterSpacingEm = 0.02f,
            maxLines = 1,
            tabularNumbers = true,
        )
    }
}

/** A thin progress track with a white fill. */
@Composable
fun ProgressBar(fraction: Float, modifier: Modifier = Modifier) {
    val clamped = fraction.coerceIn(0f, 1f)
    Box(
        modifier
            .height(6.px)
            .semantics { progressBarRangeInfo = ProgressBarRangeInfo(clamped, 0f..1f) }
            .drawBehind {
                val r = size.height / 2f
                drawRoundRect(VelvetColors.white(0.3f), cornerRadius = CornerRadius(r, r))
                drawRoundRect(Color.White, size = Size(size.width * clamped, size.height), cornerRadius = CornerRadius(r, r))
            },
    )
}
