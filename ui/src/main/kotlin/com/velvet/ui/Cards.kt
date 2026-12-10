package com.velvet.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.zIndex
import com.velvet.feature.api.ContinueItem
import com.velvet.feature.api.Title
import com.velvet.feature.api.WatchProgress
import com.velvet.feature.api.formatRemaining
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged

@Composable
fun <T> CardRow(
    items: List<T>,
    focus: ZoneFocus,
    zone: String,
    state: LazyListState,
    itemWidth: Int,
    key: (T) -> Any,
    label: (T) -> String,
    modifier: Modifier = Modifier,
    gap: Int = 28,
    stateDescription: (T) -> String? = { null },
    afterShift: Int = 0,
    card: @Composable (item: T, index: Int, focused: Boolean, after: Boolean) -> Unit,
) {
    RowScroll(focus, zone, state, itemWidth + gap)
    LazyRow(
        modifier = modifier.fillMaxWidth(),
        state = state,
        contentPadding = PaddingValues(horizontal = 80.px),
        horizontalArrangement = Arrangement.spacedBy(gap.px),
        userScrollEnabled = false,
    ) {
        itemsIndexed(items, key = { _, item -> key(item) }) { index, item ->
            val focused by focus.focusedState(zone, index)
            val baseMod = cardRowItemModifier(focus, zone, index, label(item), focused, stateDescription(item))
            if (afterShift != 0) {
                Box(baseMod.cardAfterShift(focus, zone, index, afterShift)) { card(item, index, focused, false) }
            } else {
                val after by remember(focus, zone, index) { derivedStateOf { focus.zoneId == zone && focus.index < index } }
                Box(baseMod) { card(item, index, focused, after) }
            }
        }
    }
}

@Composable
private fun Modifier.cardAfterShift(focus: ZoneFocus, zone: String, index: Int, shift: Int): Modifier {
    val progress = remember(zone, index) { Animatable(if (focus.zoneId == zone && focus.index < index) 1f else 0f) }
    LaunchedEffect(focus, zone, index) {
        snapshotFlow { focus.zoneId == zone && focus.index < index }.distinctUntilChanged().collectLatest { shifted ->
            progress.animateTo(if (shifted) 1f else 0f, Motion.focus())
        }
    }
    return graphicsLayer { translationX = shift.px.toPx() * progress.value }
}

internal fun cardRowItemModifier(
    focus: ZoneFocus,
    zone: String,
    index: Int,
    label: String,
    focused: Boolean,
    state: String? = null,
): Modifier = Modifier.zIndex(if (focused) 1f else 0f).zoneItem(focus, zone, index, label, state)

@Composable
private fun RowScroll(focus: ZoneFocus, zone: String, state: LazyListState, pitch: Int) {
    val pitchPx = with(LocalDensity.current) { pitch.px.toPx() }
    LaunchedEffect(focus, zone, state, pitchPx) {
        snapshotFlow { focus.selected(zone) }.collectLatest { selected ->
            val delta = selected * pitchPx - (state.firstVisibleItemIndex * pitchPx + state.firstVisibleItemScrollOffset)
            if (delta != 0f) state.animateScrollBy(delta, Motion.page())
        }
    }
}

@Composable
fun ColumnScroll(focus: ZoneFocus, zone: String, state: LazyListState, pitch: Int, visible: Int) {
    val pitchPx = with(LocalDensity.current) { pitch.px.toPx() }
    LaunchedEffect(focus, zone, state, pitchPx, visible) {
        snapshotFlow { focus.selected(zone) }.collectLatest { selected ->
            val first = (selected - visible / 2).coerceAtLeast(0)
            val delta = first * pitchPx - (state.firstVisibleItemIndex * pitchPx + state.firstVisibleItemScrollOffset)
            if (delta != 0f) state.animateScrollBy(delta, Motion.page())
        }
    }
}

@Composable
private fun Modifier.cardLift(focused: Boolean, after: Boolean, scale: Float, shift: Int, afterShift: Int, corner: Int): Modifier {
    val p by focusProgress(focused)
    val a = animateFloatAsState(if (after) 1f else 0f, Motion.focus(), label = "after")
    return this
        .graphicsLayer {
            val s = 1f + (scale - 1f) * p
            scaleX = s
            scaleY = s
            translationX = shift.px.toPx() * p + afterShift.px.toPx() * a.value
        }
        .focusHalo({ p }, corner.px, 4.px)
}

private fun Modifier.bottomScrim(fromFraction: Float, alpha: Float) = drawWithCache {
    val top = size.height * fromFraction
    val brush = Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = alpha)), startY = top, endY = size.height)
    val topLeft = Offset(0f, top)
    val rectSize = Size(size.width, size.height - top)
    onDrawWithContent {
        drawContent()
        drawRect(brush, topLeft = topLeft, size = rectSize)
    }
}

@Composable
fun PosterCard(title: Title, focused: Boolean, after: Boolean, modifier: Modifier = Modifier) {
    Box(modifier.size(190.px, 285.px).cardLift(focused, after, 1.1f, 6, 16, 16)) {
        Box(Modifier.fillMaxSize().clip(RoundedCornerShape(16.px)).drawBehind { drawRect(VelvetColors.Placeholder) }) {
            if (title.poster != null && title.posterShowsName) {
                Art(title.poster, 190, 285, Modifier.fillMaxSize())
            } else {
                Art(title.poster, 190, 285, Modifier.fillMaxSize().bottomScrim(0.45f, 0.78f))
                TitleLogo(
                    title.name, title.logoStyle, 25.65f,
                    Modifier.align(Alignment.BottomStart).padding(start = 15.px, end = 15.px, bottom = 17.px), compact = true,
                )
            }
        }
    }
}

fun continueLine(p: WatchProgress): String = listOfNotNull(
    if (p.season != null && p.episode != null) "S${p.season} · E${p.episode}" else null,
    p.remainingMinutes?.let(::formatRemaining),
).joinToString(" · ")

fun continueStateDescription(p: WatchProgress): String? = buildList {
    val line = continueLine(p)
    if (line.isNotEmpty()) add(line)
    if (p.remainingMinutes != null) add("${(p.fraction.coerceIn(0f, 1f) * 100f).roundToInt()}% watched")
}.takeIf { it.isNotEmpty() }?.joinToString(", ")

@Composable
fun ContinueCard(item: ContinueItem, focused: Boolean, after: Boolean, modifier: Modifier = Modifier) {
    Box(modifier.size(400.px, 225.px).cardLift(focused, after, 1.11f, 4, 32, 20)) {
        Box(Modifier.fillMaxSize().clip(RoundedCornerShape(20.px)).drawBehind { drawRect(VelvetColors.Placeholder) }) {
            Art(item.title.landscape, 400, 225, Modifier.fillMaxSize().bottomScrim(0.3f, 0.86f))
            Column(Modifier.align(Alignment.BottomStart).padding(start = 22.px, end = 22.px, bottom = 20.px)) {
                TitleLogo(item.title, 32f, maxWidth = 300, maxLines = 2)
                val p = item.progress
                val line = continueLine(p)
                if (line.isNotEmpty()) VText(line, 22, Modifier.padding(top = 6.px, bottom = 12.px), weight = 500, color = VelvetColors.white(0.86f), maxLines = 1)
                if (p.remainingMinutes != null) ProgressBar(p.fraction, Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
fun WideCard(
    image: String?,
    width: Int,
    corner: Int,
    focused: Boolean,
    modifier: Modifier = Modifier,
    restRing: Boolean = false,
    overlay: @Composable BoxScope.() -> Unit = {},
    text: @Composable ColumnScope.() -> Unit,
) {
    val p by focusProgress(focused)
    val height = width * 9 / 16
    Column(modifier.width(width.px)) {
        Box(
            Modifier
                .size(width.px, height.px)
                .lift({ p }, 1.08f)
                .drawBehind {
                    if (restRing && p < 0.99f) {
                        val w = 3.px.toPx()
                        val r = corner.px.toPx() + w / 2
                        drawRoundRect(
                            Color.White.copy(alpha = 0.7f * (1f - p)), Offset(-w / 2, -w / 2), Size(size.width + w, size.height + w),
                            CornerRadius(r, r), style = Stroke(w),
                        )
                    }
                }
                .focusHalo({ p }, corner.px, 4.px),
        ) {
            Box(Modifier.fillMaxSize().clip(RoundedCornerShape(corner.px)).drawBehind { drawRect(VelvetColors.Placeholder) }) {
                Art(image, width, height, Modifier.fillMaxSize())
                overlay()
            }
        }
        Column(Modifier.graphicsLayer { translationY = 10.px.toPx() * p }, content = text)
    }
}
