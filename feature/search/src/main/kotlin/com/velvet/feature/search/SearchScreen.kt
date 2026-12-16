package com.velvet.feature.search

import androidx.compose.animation.core.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorProducer
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.zIndex
import com.velvet.ui.*

private const val RESULTS_TOP = 312

@Composable
fun SearchScreen(state: SearchState, modifier: Modifier = Modifier) {
    VoiceBinding(state)
    Box(modifier.fillMaxSize()) {
        Results(state)
        Box(Modifier.fillMaxWidth().height((RESULTS_TOP - 30).px).drawBehind { drawRect(Color.Black) })
        Query(state)
        SideRail(Tab.Search, state.focus)
    }
}

@Composable
private fun Query(state: SearchState) {
    val focus = state.focus
    Row(
        Modifier.fillMaxWidth().padding(start = 80.px, end = 80.px, top = 168.px).height(92.px),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (state.micAvailable) {
            val focused by focus.focusedState(QUERY, 0)
            Mic(focused, state.voice == VoicePhase.Listening, Modifier.zoneItem(focus, QUERY, 0, "Voice search", if (state.voice == VoicePhase.Listening) "Listening" else null))
            Spacer(Modifier.width(32.px))
        }
        val fieldFocused by focus.focusedState(QUERY, state.fieldIndex)
        Box(Modifier.weight(1f).fillMaxHeight().zoneItem(focus, QUERY, state.fieldIndex, "Search", state.query.ifEmpty { null })) {
            KeyboardField(state, Modifier.matchParentSize())
            Row(Modifier.align(Alignment.CenterStart).padding(end = 340.px), verticalAlignment = Alignment.CenterVertically) {
                if (state.voice == VoicePhase.Listening && !state.heardSomething) {
                    VText("Listening…", 76, weight = 700, color = VelvetColors.Dim, letterSpacingEm = -0.02f, maxLines = 1)
                } else {
                    VText(state.query, 76, Modifier.weight(1f, fill = false), weight = 700, letterSpacingEm = -0.02f, maxLines = 1)
                    if (fieldFocused) Box(Modifier.padding(start = 8.px).size(5.px, 76.px).drawBehind { drawRoundRect(Color.White.copy(alpha = 0.9f), cornerRadius = CornerRadius(3.px.toPx())) })
                }
            }
            VText("Movies, series, cast", 26, Modifier.align(Alignment.CenterEnd).padding(top = 30.px), color = VelvetColors.Dim, maxLines = 1)
            Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(3.px).drawBehind { drawRect(VelvetColors.white(if (fieldFocused) 0.9f else 0.22f)) })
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
            VText("No results for “${results.query}”", 30, Modifier.padding(start = 80.px, top = RESULTS_TOP.px), weight = 700, letterSpacingEm = -0.01f)
            return@Box
        }
        Column(Modifier.offset(y = RESULTS_TOP.px).graphicsLayer { alpha = topAlpha; compositingStrategy = CompositingStrategy.ModulateAlpha }) {
            Heading(if (results.query.isBlank()) "Trending Now" else "Top Results")
            CardRow(
                results.top, focus, TOP, state.topState, itemWidth = 419, key = { it.id }, label = { it.name }, modifier = Modifier.padding(top = 22.px),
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
                CardRow(results.more, focus, MORE, state.moreState, itemWidth = 190, key = { it.id }, label = { it.name }, modifier = Modifier.padding(top = 22.px), afterShift = 16) { t, _, focused, after ->
                    PosterCard(t, focused, after)
                }
            }
        }
    }
}

@Composable
private fun Heading(text: String) {
    VText(text, 30, Modifier.padding(start = 80.px).height(36.px).zIndex(1f), weight = 700, letterSpacingEm = -0.01f, maxLines = 1)
}
