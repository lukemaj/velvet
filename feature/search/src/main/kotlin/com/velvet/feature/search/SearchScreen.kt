package com.velvet.feature.search

import androidx.compose.animation.core.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorProducer
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.zIndex
import com.velvet.ui.*

// The TV keyboard covers the screen from about y=617: the field, the chips and the first results row stay above it.
private const val FIELD_TOP = 36
private const val FIELD_HEIGHT = 84
private const val FIELD_WIDTH = 1180
private const val CHIPS_TOP = 144
private const val CHIP_HEIGHT = 56
private const val RESULTS_TOP = 226

@Composable
fun SearchScreen(state: SearchState, modifier: Modifier = Modifier, scribeApiKey: String = "") {
    VoiceBinding(state, scribeApiKey)
    Box(modifier.fillMaxSize()) {
        Results(state)
        Box(Modifier.fillMaxWidth().height((RESULTS_TOP - 14).px).drawBehind { drawRect(Color.Black) })
        Query(state)
        Chips(state)
        SideRail(Tab.Search, state.focus)
    }
}

@Composable
private fun Query(state: SearchState) {
    val focus = state.focus
    Row(
        Modifier.padding(start = RAIL_CLEAR.px, top = FIELD_TOP.px).height(FIELD_HEIGHT.px),
        horizontalArrangement = Arrangement.spacedBy(20.px),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val fieldFocused by focus.focusedState(QUERY, FIELD_INDEX)
        val p = focusProgress(fieldFocused)
        Box(
            Modifier.width(FIELD_WIDTH.px).fillMaxHeight()
                .zoneItem(focus, QUERY, FIELD_INDEX, "Search", state.query.ifEmpty { null })
                .drawBehind {
                    val r = size.height / 2f
                    drawRoundRect(VelvetColors.Glass, cornerRadius = CornerRadius(r, r))
                    val w = 3.px.toPx()
                    drawRoundRect(
                        Color.White.copy(alpha = 0.22f + 0.68f * p.value), Offset(w / 2, w / 2), Size(size.width - w, size.height - w),
                        CornerRadius(r - w / 2, r - w / 2), style = Stroke(w),
                    )
                },
        ) {
            KeyboardField(state, Modifier.matchParentSize())
            Row(Modifier.align(Alignment.CenterStart).padding(start = 30.px, end = 36.px), verticalAlignment = Alignment.CenterVertically) {
                VelvetIcon(VIcon.Search, 34, stroke = 2f, tint = VelvetColors.Dim)
                Spacer(Modifier.width(18.px))
                if (state.voice == VoicePhase.Listening && !state.heardSomething) {
                    VText("Listening…", 38, weight = 600, color = VelvetColors.Dim, maxLines = 1)
                } else {
                    if (state.query.isNotEmpty()) VText(state.query, 38, Modifier.weight(1f, fill = false), weight = 600, maxLines = 1)
                    if (fieldFocused) Box(Modifier.padding(horizontal = 4.px).size(4.px, 42.px).drawBehind { drawRoundRect(Color.White.copy(alpha = 0.9f), cornerRadius = CornerRadius(2.px.toPx())) })
                    if (state.query.isEmpty()) VText("Movies, series, cast", 38, color = VelvetColors.Dim, maxLines = 1)
                }
            }
        }
        if (state.micAvailable) {
            val focused by focus.focusedState(QUERY, MIC_INDEX)
            Mic(focused, state.voice == VoicePhase.Listening, Modifier.zoneItem(focus, QUERY, MIC_INDEX, "Voice search", if (state.voice == VoicePhase.Listening) "Listening" else null))
        }
    }
}

/** Recent searches while the field is empty, title suggestions while typing. Slides sideways to keep the focused chip in view. */
@Composable
private fun Chips(state: SearchState) {
    val chips = state.chips
    if (chips.isEmpty()) return
    val focus = state.focus
    val recent = state.query.isBlank()
    val bounds = remember { mutableStateMapOf<Int, Float>() }
    val viewport = with(LocalDensity.current) { (1920 - RAIL_CLEAR - 80).px.toPx() }
    val selected by remember(focus) { derivedStateOf { if (focus.zoneId == CHIPS) focus.index else 0 } }
    val shift by animateFloatAsState(((bounds[selected] ?: 0f) - viewport).coerceAtLeast(0f), Motion.page(), label = "chips")
    // Clipped a little left of the content edge, so a focused chip's lift still shows but scrolled-away chips stay off the rail.
    Box(Modifier.padding(start = (RAIL_CLEAR - 24).px, top = (CHIPS_TOP - 8).px).fillMaxWidth().height((CHIP_HEIGHT + 16).px).clipToBounds()) {
        Row(
            Modifier.padding(start = 24.px, top = 8.px).wrapContentWidth(Alignment.Start, unbounded = true).graphicsLayer { translationX = -shift },
            horizontalArrangement = Arrangement.spacedBy(14.px),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (recent) VText("Recent", 24, Modifier.padding(end = 6.px), weight = 600, color = VelvetColors.Dim, maxLines = 1)
            chips.forEachIndexed { i, text ->
                val focused by focus.focusedState(CHIPS, i)
                GlassButton(
                    focused,
                    Modifier
                        .onPlaced { bounds[i] = it.positionInParent().x + it.size.width }
                        .zoneItem(focus, CHIPS, i, text, if (recent) "Recent search" else "Suggestion"),
                    height = CHIP_HEIGHT, scale = 1.06f, padding = PaddingValues(horizontal = 26.px),
                ) { ink ->
                    VText(text, 26, Modifier.widthIn(max = 520.px), weight = 600, color = ink, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun Mic(focused: Boolean, listening: Boolean, modifier: Modifier = Modifier) {
    Box(modifier.size(80.px), contentAlignment = Alignment.Center) {
        if (listening) {
            val pulse by rememberInfiniteTransition(label = "mic").animateFloat(0f, 1f, infiniteRepeatable(tween(900), RepeatMode.Restart), label = "pulse")
            Box(Modifier.fillMaxSize().drawBehind {
                drawCircle(Color.White.copy(alpha = 0.7f * 0.9f * (1f - pulse)), radius = size.minDimension / 2f * (1f + 0.75f * pulse), style = Stroke(4.px.toPx()))
            })
        }
        GlassButton(focused || listening, Modifier.size(80.px), height = 80, padding = PaddingValues(0.px), scale = if (focused) 1.08f else 1f) { ink ->
            Box(Modifier.size(80.px), contentAlignment = Alignment.Center) { VelvetIcon(VIcon.Mic, 38, stroke = 2f, tint = ink) }
        }
    }
}

@Composable
private fun Results(state: SearchState) {
    val results = state.results ?: return
    val focus = state.focus
    val onMore by remember(focus) { derivedStateOf { focus.contentZone == MORE } }
    val slide by animateFloatAsState(if (onMore) 418f else 0f, Motion.page(), label = "rows")
    val topAlpha by animateFloatAsState(if (onMore) 0f else 1f, Motion.fade(), label = "top")
    Box(Modifier.fillMaxSize().graphicsLayer { translationY = -slide.px.toPx() }) {
        if (results.isEmpty) {
            VText("No results for “${results.query}”", 30, Modifier.padding(start = RAIL_CLEAR.px, top = RESULTS_TOP.px), weight = 700, letterSpacingEm = -0.01f)
            return@Box
        }
        Column(Modifier.offset(y = RESULTS_TOP.px).graphicsLayer { alpha = topAlpha; compositingStrategy = CompositingStrategy.ModulateAlpha }) {
            Heading(if (results.query.isBlank()) "Trending Now" else "Top Results")
            CardRow(
                results.top, focus, TOP, state.topState, itemWidth = 419, key = { it.id }, label = { it.name }, modifier = Modifier.padding(top = 22.px), start = RAIL_CLEAR,
                stateDescription = { t -> listOfNotNull(t.year, t.kind.label, t.genres.firstOrNull()).joinToString(" · ").ifEmpty { null } },
            ) { t, _, focused, _ ->
                WideCard(t.landscape, 419, 20, focused) {
                    VText(t.name, 28, Modifier.padding(top = 14.px), weight = 700, maxLines = 1)
                    VText(listOfNotNull(t.year, t.kind.label, t.genres.firstOrNull()).joinToString(" · "), 23, Modifier.padding(top = 4.px), color = VelvetColors.Dim, maxLines = 1)
                }
            }
        }
        if (results.more.isNotEmpty()) {
            Column(Modifier.offset(y = (RESULTS_TOP + 418).px)) {
                Heading("Movies & Series")
                CardRow(results.more, focus, MORE, state.moreState, itemWidth = 190, key = { it.id }, label = { it.name }, modifier = Modifier.padding(top = 22.px), afterShift = 16, start = RAIL_CLEAR) { t, _, focused, after ->
                    PosterCard(t, focused, after)
                }
            }
        }
    }
}

@Composable
private fun Heading(text: String) {
    VText(text, 30, Modifier.padding(start = RAIL_CLEAR.px).height(36.px).zIndex(1f), weight = 700, letterSpacingEm = -0.01f, maxLines = 1)
}
