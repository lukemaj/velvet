package com.velvet.ui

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
import androidx.compose.ui.draw.drawWithContent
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

/**
 * A row of equal cards. The focused card stays at the row's left edge and the
 * row slides under it, stopping when its last card reaches the right margin.
 */
@Composable
fun <T> CardRow(
    items: List<T>,
    focus: ZoneFocus,
    zone: String,
    state: LazyListState,
    itemWidth: Int,
    key: (T) -> Any,
    /** The card's name for assistive services. */
    label: (T) -> String,
    modifier: Modifier = Modifier,
    gap: Int = 28,
    /** Secondary state for assistive services (episode, time left, progress, year/kind). */
    stateDescription: (T) -> String? = { null },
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
            val after by remember(focus, zone, index) { derivedStateOf { focus.zoneId == zone && focus.index < index } }
            Box(cardRowItemModifier(focus, zone, index, label(item), focused, stateDescription(item))) { card(item, index, focused, after) }
        }
    }
}

/** Places [zIndex] on the LazyRow item container so a focused card's halo paints above its neighbours. */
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
    // The selection is watched from a coroutine, so moving along a row recomposes nothing here.
    LaunchedEffect(focus, zone, state, pitchPx) {
        snapshotFlow { focus.selected(zone) }.collectLatest { selected ->
            val current = state.firstVisibleItemIndex * pitchPx + state.firstVisibleItemScrollOffset
            val delta = selected * pitchPx - current
            if (delta != 0f) state.animateScrollBy(delta, Motion.page())
        }
    }
}

/**
 * Keeps the focused item of a column of equal rows in view: the list slides
 * so the focused row sits mid-window, and stops at either end.
 */
@Composable
fun ColumnScroll(focus: ZoneFocus, zone: String, state: LazyListState, pitch: Int, visible: Int) {
    val pitchPx = with(LocalDensity.current) { pitch.px.toPx() }
    LaunchedEffect(focus, zone, state, pitchPx, visible) {
        snapshotFlow { focus.selected(zone) }.collectLatest { selected ->
            val first = (selected - visible / 2).coerceAtLeast(0)
            val current = state.firstVisibleItemIndex * pitchPx + state.firstVisibleItemScrollOffset
            val delta = first * pitchPx - current
            if (delta != 0f) state.animateScrollBy(delta, Motion.page())
        }
    }
}

/** Shared lift of a card in a row: it grows, and the cards after it make room. */
@Composable
private fun Modifier.cardLift(focused: Boolean, after: Boolean, scale: Float, shift: Int, afterShift: Int, corner: Int): Modifier {
    val p by focusProgress(focused)
    val a by animateFloatAsState(if (after) 1f else 0f, Motion.focus(), label = "after")
    return this
        .zIndex(if (focused) 1f else 0f)
        .graphicsLayer {
            val s = 1f + (scale - 1f) * p
            scaleX = s
            scaleY = s
            translationX = shift.px.toPx() * p + afterShift.px.toPx() * a
        }
        .focusHalo({ p }, corner.px, 4.px)
}

private fun Modifier.bottomScrim(fromFraction: Float, alpha: Float) = drawWithContent {
    drawContent()
    val top = size.height * fromFraction
    drawRect(
        Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = alpha)), startY = top, endY = size.height),
        topLeft = Offset(0f, top), size = Size(size.width, size.height - top),
    )
}

/** A 2:3 poster with the title's wordmark over a scrim. */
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

/** What a Continue Watching card says under the name: the episode, and what is left when that is known. */
fun continueLine(p: WatchProgress): String = listOfNotNull(
    if (p.season != null && p.episode != null) "S${p.season} · E${p.episode}" else null,
    p.remainingMinutes?.let(::formatRemaining),
).joinToString(" · ")

/**
 * Accessible state for a Continue Watching card: episode, remaining time, and percent watched.
 * Kept on [stateDescription] rather than `ProgressBarRangeInfo` so Android accessibility preserves
 * the card's `android.widget.Button` role while still announcing progress details.
 */
fun continueStateDescription(p: WatchProgress): String? {
    val parts = buildList {
        val line = continueLine(p)
        if (line.isNotEmpty()) add(line)
        if (p.remainingMinutes != null) {
            add("${(p.fraction.coerceIn(0f, 1f) * 100f).roundToInt()}% watched")
        }
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(", ")
}

/** Continue Watching: a 16:9 card with the wordmark, what is left, and progress. */
@Composable
fun ContinueCard(item: ContinueItem, focused: Boolean, after: Boolean, modifier: Modifier = Modifier) {
    Box(modifier.size(400.px, 225.px).cardLift(focused, after, 1.11f, 4, 32, 20)) {
        Box(Modifier.fillMaxSize().clip(RoundedCornerShape(20.px)).drawBehind { drawRect(VelvetColors.Placeholder) }) {
            Art(item.title.landscape, 400, 225, Modifier.fillMaxSize().bottomScrim(0.3f, 0.86f))
            Column(Modifier.align(Alignment.BottomStart).padding(start = 22.px, end = 22.px, bottom = 20.px)) {
                TitleLogo(item.title, 32f, maxWidth = 300, maxLines = 2)
                val p = item.progress
                // A title whose length is not known has a place to resume and nothing to measure
                // it against: no time left and no bar.
                val line = continueLine(p)
                if (line.isNotEmpty()) {
                    VText(line, 22, Modifier.padding(top = 6.px, bottom = 12.px), weight = 500, color = VelvetColors.white(0.86f), maxLines = 1)
                }
                if (p.remainingMinutes != null) ProgressBar(p.fraction, Modifier.fillMaxWidth())
            }
        }
    }
}

/**
 * A 16:9 picture with text under it: an episode, a search result, a related
 * title. On focus the picture lifts with a white edge and the text steps down.
 */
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
    Column(modifier.width(width.px).zIndex(if (focused) 1f else 0f)) {
        Box(
            Modifier
                .size(width.px, height.px)
                .lift({ p }, 1.08f)
                .drawBehind {
                    // The episode in progress keeps a quiet ring while unfocused.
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
