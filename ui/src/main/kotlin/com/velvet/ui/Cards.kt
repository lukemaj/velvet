package com.velvet.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.zIndex
import com.velvet.feature.api.ContinueItem
import com.velvet.feature.api.Title
import com.velvet.feature.api.WatchProgress
import com.velvet.feature.api.formatRemaining
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.collectLatest

private const val ROW_CONTENT_PAD = 80
private const val ROW_VIEWPORT_WIDTH = 1920
private const val ROW_BUFFER_BEHIND = 4
private const val ROW_BUFFER_AHEAD = 12
private const val ROW_TRICKLE_STEP = 1
private const val ROW_EXPAND_MARGIN = 3
private const val ROW_SHRINK_MARGIN = 6

@Stable
class CardRowState(initialIndex: Int = 0) {
    internal var initialized by mutableStateOf(false)
    internal var prewarmed = false
    internal val scrollX = Animatable(0f)
    val currentScrollX: Float get() = scrollX.value
    internal var slideStartScrollX by mutableFloatStateOf(0f)
    internal var targetScrollX by mutableFloatStateOf(0f)
    internal var settledScrollX by mutableFloatStateOf(0f)
    internal var settledIndex by mutableIntStateOf(initialIndex.coerceAtLeast(0))
    internal var windowStart by mutableIntStateOf(initialIndex.coerceAtLeast(0))
    internal var windowEnd by mutableIntStateOf(-1)

    suspend fun scrollToItem(index: Int) {
        val clamped = index.coerceAtLeast(0)
        initialized = false
        prewarmed = false
        scrollX.snapTo(0f)
        slideStartScrollX = 0f
        targetScrollX = 0f
        settledScrollX = 0f
        settledIndex = clamped
        windowStart = clamped
        windowEnd = -1
    }
}

private fun visibleRowRange(offsetPx: Float, pitch: Int, count: Int, pad: Int): IntRange {
    if (count <= 0) return IntRange.EMPTY
    val first = floor((offsetPx - pad).coerceAtLeast(0f) / pitch).toInt().coerceIn(0, count - 1)
    val last = ceil((offsetPx + ROW_VIEWPORT_WIDTH - pad) / pitch).toInt().coerceIn(first, count - 1)
    return first..last
}

private fun bufferedRowRange(offsetPx: Float, pitch: Int, count: Int, pad: Int, ahead: Int = ROW_BUFFER_AHEAD): IntRange {
    if (count <= 0) return IntRange.EMPTY
    val vis = visibleRowRange(offsetPx, pitch, count, pad)
    return (vis.first - ROW_BUFFER_BEHIND).coerceAtLeast(0)..(vis.last + ahead).coerceAtMost(count - 1)
}

@Composable
fun <T> CardRow(
    items: List<T>,
    focus: ZoneFocus,
    zone: String,
    state: CardRowState,
    itemWidth: Int,
    key: (T) -> Any,
    label: (T) -> String,
    modifier: Modifier = Modifier,
    gap: Int = 28,
    stateDescription: (T) -> String? = { null },
    afterShift: Int = 0,
    initiallyOffscreen: Boolean = false,
    prewarmAhead: Int = ROW_BUFFER_AHEAD,
    start: Int = ROW_CONTENT_PAD,
    card: @Composable (item: T, index: Int, focused: Boolean, after: Boolean) -> Unit,
) {
    val pitch = itemWidth + gap
    val contentWidth = if (items.isEmpty()) 0 else start + ROW_CONTENT_PAD + items.size * pitch - gap
    val maxScroll = (contentWidth - ROW_VIEWPORT_WIDTH).coerceAtLeast(0).toFloat()

    LaunchedEffect(focus, zone, state, items.size, pitch, maxScroll, start) {
        if (items.isEmpty()) {
            state.windowStart = 0
            state.windowEnd = -1
            state.scrollX.snapTo(0f)
            state.slideStartScrollX = 0f
            state.targetScrollX = 0f
            state.settledScrollX = 0f
            state.initialized = true
            return@LaunchedEffect
        }
        snapshotFlow { focus.selected(zone) }.collectLatest { rawSelected ->
            val selected = rawSelected.coerceIn(0, items.lastIndex)
            val target = (selected * pitch).toFloat().coerceIn(0f, maxScroll)
            if (!state.initialized) {
                state.scrollX.snapTo(target)
                state.slideStartScrollX = target
                state.targetScrollX = target
                state.settledScrollX = target
                state.settledIndex = selected
                val vis = visibleRowRange(target, pitch, items.size, start)
                if (initiallyOffscreen) {
                    state.windowStart = vis.first
                    state.windowEnd = vis.first - 1
                } else {
                    state.windowStart = vis.first
                    state.windowEnd = vis.last
                }
                state.initialized = true
            } else {
                // Keep only the current slide path plus bounded margins mounted so sustained key
                // repeat slides the window and disposes off-screen cards instead of growing it;
                // snap on long jumps (e.g. resuming episode 500 of 510).
                val visTarget = visibleRowRange(target, pitch, items.size, start)
                val visCurrent = visibleRowRange(state.scrollX.value, pitch, items.size, start)
                val needStart = minOf(visCurrent.first, visTarget.first)
                val needEnd = maxOf(visCurrent.last, visTarget.last)
                val longJump = state.windowEnd < state.windowStart ||
                    visTarget.first > state.windowEnd + ROW_BUFFER_AHEAD ||
                    visTarget.last < state.windowStart - ROW_BUFFER_BEHIND ||
                    (needEnd - needStart) > (visTarget.last - visTarget.first) + ROW_BUFFER_AHEAD
                if (longJump) {
                    state.windowStart = visTarget.first
                    state.windowEnd = visTarget.last
                    state.scrollX.snapTo(target)
                    state.slideStartScrollX = target
                } else {
                    val minStart = (needStart - ROW_BUFFER_BEHIND).coerceAtLeast(0)
                    val maxEnd = (needEnd + maxOf(ROW_BUFFER_AHEAD, prewarmAhead)).coerceAtMost(items.lastIndex)
                    state.windowStart = minOf(state.windowStart, needStart).coerceAtLeast(minStart)
                    state.windowEnd = maxOf(state.windowEnd, needEnd).coerceAtMost(maxEnd)
                    state.slideStartScrollX = state.scrollX.value
                }
                state.targetScrollX = target
                if (state.scrollX.value != target) {
                    state.scrollX.animateTo(target, Motion.page())
                }
                state.slideStartScrollX = target
                state.settledScrollX = target
                state.settledIndex = selected
            }
            // Trickle buffer expansion and far-off disposal 1 card per idle frame with hysteresis
            // so normal stepped/burst moves inside the mounted window never trigger layout/a11y churn.
            val vis = visibleRowRange(target, pitch, items.size, start)
            val ahead = if (!state.prewarmed) prewarmAhead else ROW_BUFFER_AHEAD
            val want = bufferedRowRange(target, pitch, items.size, start, ahead)
            val finalStart = when {
                state.windowStart > vis.first - ROW_EXPAND_MARGIN -> want.first
                state.windowStart < (want.first - ROW_SHRINK_MARGIN).coerceAtLeast(0) -> want.first
                else -> state.windowStart.coerceIn(0, items.lastIndex)
            }
            val finalEnd = when {
                !state.prewarmed && state.windowEnd < want.last -> want.last
                state.windowEnd < vis.last + ROW_EXPAND_MARGIN -> want.last
                state.windowEnd > (want.last + ROW_SHRINK_MARGIN).coerceAtMost(items.lastIndex) -> want.last
                else -> state.windowEnd.coerceIn(finalStart, items.lastIndex)
            }
            while (state.windowStart != finalStart || state.windowEnd != finalEnd) {
                withFrameNanos { }
                when {
                    state.windowEnd < finalEnd -> state.windowEnd = (state.windowEnd + ROW_TRICKLE_STEP).coerceAtMost(finalEnd)
                    state.windowStart > finalStart -> state.windowStart = (state.windowStart - ROW_TRICKLE_STEP).coerceAtLeast(finalStart)
                    state.windowStart < finalStart -> state.windowStart = (state.windowStart + ROW_TRICKLE_STEP).coerceAtMost(finalStart)
                    state.windowEnd > finalEnd -> state.windowEnd = (state.windowEnd - ROW_TRICKLE_STEP).coerceAtLeast(finalEnd)
                }
            }
            state.prewarmed = true
        }
    }

    if (items.isEmpty()) {
        Box(modifier.fillMaxWidth())
        return
    }

    val initialOffset = remember(state, items.size, pitch, maxScroll) {
        val sel = Snapshot.withoutReadObservation { focus.selected(zone) }.coerceIn(0, items.lastIndex)
        (sel * pitch).toFloat().coerceIn(0f, maxScroll)
    }
    val initialVis = remember(items.size, pitch, initialOffset, start) { visibleRowRange(initialOffset, pitch, items.size, start) }
    val first: Int
    val last: Int
    if (state.initialized) {
        if (state.windowEnd < state.windowStart) {
            Box(modifier.fillMaxWidth())
            return
        }
        first = state.windowStart.coerceIn(0, items.lastIndex)
        last = state.windowEnd.coerceIn(first, items.lastIndex)
    } else if (initiallyOffscreen) {
        Box(modifier.fillMaxWidth())
        return
    } else {
        first = initialVis.first
        last = initialVis.last
    }

    val density = LocalDensity.current
    val padPx = with(density) { start.px.roundToPx() }
    val pitchPx = with(density) { pitch.px.roundToPx() }

    Layout(
        content = {
            for (index in first..last) {
                val item = items[index]
                key(key(item)) {
                    CardRowItem(
                        item = item,
                        index = index,
                        focus = focus,
                        zone = zone,
                        state = state,
                        itemX = start + index * pitch,
                        itemWidth = itemWidth,
                        pitch = pitch,
                        label = label(item),
                        stateDesc = stateDescription(item),
                        afterShift = afterShift,
                        card = card,
                    )
                }
            }
        },
        modifier = modifier
            .fillMaxWidth()
            .graphicsLayer { translationX = -state.scrollX.value.px.toPx() },
    ) { measurables, constraints ->
        val childConstraints = Constraints(
            minWidth = 0,
            maxWidth = Constraints.Infinity,
            minHeight = 0,
            maxHeight = constraints.maxHeight,
        )
        val placeables = ArrayList<androidx.compose.ui.layout.Placeable>(measurables.size)
        var maxH = 0
        for (i in measurables.indices) {
            val p = measurables[i].measure(childConstraints)
            placeables.add(p)
            if (p.height > maxH) maxH = p.height
        }
        val width = if (constraints.hasBoundedWidth) constraints.maxWidth else (padPx + with(density) { ROW_CONTENT_PAD.px.roundToPx() } + items.size * pitchPx)
        layout(width, maxH) {
            for (i in placeables.indices) {
                placeables[i].place(padPx + (first + i) * pitchPx, 0)
            }
        }
    }
}

@Composable
private fun <T> CardRowItem(
    item: T,
    index: Int,
    focus: ZoneFocus,
    zone: String,
    state: CardRowState,
    itemX: Int,
    itemWidth: Int,
    pitch: Int,
    label: String,
    stateDesc: String?,
    afterShift: Int,
    card: @Composable (item: T, index: Int, focused: Boolean, after: Boolean) -> Unit,
) {
    val focused by focus.focusedState(zone, index)
    val after = if (afterShift != 0) {
        val maxAfter = (ROW_VIEWPORT_WIDTH / pitch) + 1
        val afterState = remember(focus, zone, index, maxAfter) {
            derivedStateOf {
                focus.zoneId == zone && focus.index < index && index <= focus.index + maxAfter
            }
        }
        afterState.value
    } else {
        false
    }
    val raised by remember(state, index) { derivedStateOf { state.settledIndex == index } }
    val drawHidden by remember(state, itemX, itemWidth) {
        derivedStateOf {
            val minScroll = minOf(state.slideStartScrollX, state.targetScrollX)
            val maxScroll = maxOf(state.slideStartScrollX, state.targetScrollX)
            itemX + itemWidth + 80f <= minScroll || itemX - 80f >= maxScroll + ROW_VIEWPORT_WIDTH
        }
    }
    val offscreenA11y = remember(state, itemX, itemWidth) {
        {
            val left = itemX - state.settledScrollX
            left + itemWidth <= 0f || left >= ROW_VIEWPORT_WIDTH
        }
    }
    Box(
        cardRowItemModifier(focus, zone, index, label, raised, stateDesc, offscreenA11y)
            .drawWithContent { if (!drawHidden) drawContent() },
    ) {
        card(item, index, focused, after)
    }
}

internal fun cardRowItemModifier(
    focus: ZoneFocus,
    zone: String,
    index: Int,
    label: String,
    focused: Boolean,
    state: String? = null,
    hidden: (() -> Boolean)? = null,
): Modifier = Modifier
    .zIndex(if (focused) 1f else 0f)
    .zoneItem(focus, zone, index, label, state, hidden)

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
private fun Modifier.cardLayer(
    focused: Boolean,
    after: Boolean,
    scale: Float,
    shift: Int,
    afterShift: Int,
    corner: Int,
): Modifier {
    val p = focusProgress(focused)
    val a = if (afterShift != 0) animateFloatAsState(if (after) 1f else 0f, Motion.focus(), label = "after") else null
    val shape = remember(corner) { RoundedCornerShape(corner.px) }
    return this
        .drawBehind {
            val pv = p.value
            if (pv <= 0.01f) return@drawBehind
            val s = 1f + (scale - 1f) * pv
            val tx = shift.px.toPx() * pv + if (a != null) afterShift.px.toPx() * a.value else 0f
            drawScaledFocusHalo(pv, s, tx, corner.px, 4.px)
        }
        .graphicsLayer {
            val pv = p.value
            val s = 1f + (scale - 1f) * pv
            scaleX = s
            scaleY = s
            translationX = shift.px.toPx() * pv + if (a != null) afterShift.px.toPx() * a.value else 0f
            this.shape = shape
            clip = true
        }
}

private val POSTER_SCRIM = ArtScrim.CardBottom(0.45f, 0.78f)
private val CONTINUE_SCRIM = ArtScrim.CardBottom(0.3f, 0.86f)

@Composable
fun PosterCard(title: Title, focused: Boolean, after: Boolean, modifier: Modifier = Modifier) {
    Box(modifier.size(190.px, 285.px).cardLayer(focused, after, 1.1f, 6, 16, 16)) {
        PosterCardContent(title)
    }
}

@Composable
private fun BoxScope.PosterCardContent(title: Title) {
    // A poster URL can point at nothing (metahub answers 404 for many obscure titles): the card then names the title.
    var failed by remember(title.poster) { mutableStateOf(false) }
    if (title.poster != null && title.posterShowsName && !failed) {
        Art(title.poster, 190, 285, Modifier.fillMaxSize(), placeholderColor = VelvetColors.Placeholder, onError = { failed = true })
    } else {
        Art(title.poster.takeUnless { failed }, 190, 285, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds, scrim = POSTER_SCRIM, placeholderColor = VelvetColors.Placeholder)
        TitleLogo(
            title.name, title.logoStyle, 25.65f,
            Modifier.align(Alignment.BottomStart).padding(start = 15.px, end = 15.px, bottom = 17.px), compact = true,
        )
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
    val p = focusProgress(focused)
    val a = animateFloatAsState(if (after) 1f else 0f, Motion.focus(), label = "after")
    val shape = remember { RoundedCornerShape(20.px) }
    Box(modifier.size(400.px, 225.px)) {
        Box(
            Modifier
                .fillMaxSize()
                .drawBehind {
                    val pv = p.value
                    if (pv <= 0.01f) return@drawBehind
                    val s = 1f + 0.11f * pv
                    val tx = 4.px.toPx() * pv + 32.px.toPx() * a.value
                    drawScaledFocusHalo(pv, s, tx, 20.px, 4.px)
                }
                .graphicsLayer {
                    val pv = p.value
                    val s = 1f + 0.11f * pv
                    scaleX = s
                    scaleY = s
                    translationX = 4.px.toPx() * pv + 32.px.toPx() * a.value
                    this.shape = shape
                    clip = true
                },
        ) {
            Art(item.title.landscape, 400, 225, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds, scrim = CONTINUE_SCRIM, placeholderColor = VelvetColors.Placeholder)
        }
        // Keep text and progress outside the scaling graphicsLayer so Skia never re-rasterizes
        // sub-pixel scaled glyphs or uploads glyph atlas textures during focus animation.
        ContinueCardOverlay(item, p, a)
    }
}

@Composable
private fun BoxScope.ContinueCardOverlay(item: ContinueItem, focusProgress: State<Float>, afterProgress: State<Float>) {
    Column(
        Modifier
            .align(Alignment.BottomStart)
            .fillMaxWidth()
            .graphicsLayer {
                val pv = focusProgress.value
                val s = 1f + 0.11f * pv
                translationX = 4.px.toPx() * pv + 32.px.toPx() * afterProgress.value - (400.px.toPx() * (s - 1f)) / 2f
                translationY = (225.px.toPx() * (s - 1f)) / 2f
            }
            .padding(start = 22.px, end = 22.px, bottom = 20.px),
    ) {
        TitleLogo(item.title, 32f, maxWidth = 300, maxLines = 2)
        val p = item.progress
        val line = continueLine(p)
        if (line.isNotEmpty()) VText(line, 22, Modifier.padding(top = 6.px, bottom = 12.px), weight = 500, color = VelvetColors.white(0.86f), maxLines = 1)
        if (p.remainingMinutes != null) {
            ProgressBar(p.fraction, Modifier.fillMaxWidth()) { 1f + 0.11f * focusProgress.value }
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
    val p = focusProgress(focused)
    val height = width * 9 / 16
    val shape = remember(corner) { RoundedCornerShape(corner.px) }
    Column(modifier.width(width.px)) {
        Box(
            Modifier
                .size(width.px, height.px)
                .drawBehind {
                    val pv = p.value
                    val s = 1f + 0.08f * pv
                    if (restRing && pv < 0.99f) {
                        val scaledW = size.width * s
                        val scaledH = size.height * s
                        val left = (size.width - scaledW) / 2f
                        val top = (size.height - scaledH) / 2f
                        val w = 3.px.toPx() * s
                        val r = corner.px.toPx() * s + w / 2f
                        drawRoundRect(
                            Color.White.copy(alpha = 0.7f * (1f - pv)),
                            Offset(left - w / 2f, top - w / 2f),
                            Size(scaledW + w, scaledH + w),
                            CornerRadius(r, r),
                            style = Stroke(w),
                        )
                    }
                    if (pv > 0.01f) drawScaledFocusHalo(pv, s, 0f, corner.px, 4.px)
                }
                .graphicsLayer {
                    val s = 1f + 0.08f * p.value
                    scaleX = s
                    scaleY = s
                    this.shape = shape
                    clip = true
                },
        ) {
            Art(image, width, height, Modifier.fillMaxSize(), placeholderColor = VelvetColors.Placeholder)
            overlay()
        }
        Column(Modifier.graphicsLayer { translationY = 10.px.toPx() * p.value }, content = text)
    }
}
