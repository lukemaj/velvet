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

@Composable
fun SearchScreen(state: SearchState, modifier: Modifier = Modifier) {
    VoiceBinding(state)
    Box(modifier.fillMaxSize()) {
        Results(state)
        Box(Modifier.fillMaxWidth().height(410.px).drawBehind { drawRect(Color.Black) })
        TopBar(Tab.Search, state.focus)
        Query(state)
        KeyboardLine(state)
    }
}

@Composable
private fun Query(state: SearchState) {
    Row(
        Modifier.fillMaxWidth().padding(start = 80.px, end = 80.px, top = 168.px).height(92.px),
        horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (state.listening) {
                VText("Listening…", 76, weight = 700, color = VelvetColors.Dim, letterSpacingEm = -0.02f, maxLines = 1)
            } else {
                VText(state.query, 76, weight = 700, letterSpacingEm = -0.02f, maxLines = 1)
                Box(Modifier.padding(start = 8.px).size(5.px, 76.px).drawBehind { drawRoundRect(Color.White.copy(alpha = 0.9f), cornerRadius = CornerRadius(3.px.toPx())) })
            }
        }
        VText("Movies, series, cast", 26, Modifier.padding(top = 30.px), color = VelvetColors.Dim, maxLines = 1)
    }
}

private const val SLOT = 48
private const val SLOT_GAP = 4

@Composable
private fun KeyboardLine(state: SearchState) {
    val focus = state.focus
    val line = state.line
    val micOffset = if (state.micAvailable) 1 else 0
    val keyCount = state.mode.keys.length
    Box(Modifier.fillMaxWidth().padding(start = 80.px, end = 80.px, top = 296.px).height(92.px)) {
        if (state.micAvailable) {
            val focused by focus.focusedState(KEYBOARD, 0)
            Mic(focused, state.listening, Modifier.align(Alignment.CenterStart).zoneItem(focus, KEYBOARD, 0, "Voice search", if (state.listening) "Listening" else null))
        }
        Row(Modifier.align(Alignment.Center).offset(x = (-92).px), horizontalArrangement = Arrangement.spacedBy(SLOT_GAP.px), verticalAlignment = Alignment.CenterVertically) {
            for (i in 0 until keyCount) LetterKey(state, micOffset + i, micOffset, micOffset + keyCount - 1)
        }
        Row(Modifier.align(Alignment.CenterEnd), horizontalArrangement = Arrangement.spacedBy(8.px)) {
            val base = micOffset + keyCount
            for (n in 0 until 3) {
                val focused by focus.focusedState(KEYBOARD, base + n)
                val key = line.getOrNull(base + n)
                val name = when (key) {
                    KeyboardKey.SwitchMode -> if (state.mode == KeyMode.Letters) "Numbers and symbols" else "Letters"
                    KeyboardKey.Space -> "Space"
                    else -> "Backspace"
                }
                GlassButton(focused, Modifier.width(84.px).zoneItem(focus, KEYBOARD, base + n, name), height = 76, corner = 20.px, padding = PaddingValues(0.px)) { ink ->
                    Box(Modifier.size(84.px, 76.px), contentAlignment = Alignment.Center) {
                        when (key) {
                            KeyboardKey.SwitchMode -> VText(state.mode.switchLabel, 26, weight = 600, color = ink)
                            KeyboardKey.Space -> VelvetIcon(VIcon.Space, 32, stroke = 2.2f, tint = ink)
                            else -> VelvetIcon(VIcon.Backspace, 32, tint = ink)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LetterKey(state: SearchState, index: Int, first: Int, last: Int) {
    val focus = state.focus
    val focused by focus.focusedState(KEYBOARD, index)
    val side by remember(focus, index, first, last) {
        derivedStateOf {
            val f = focus.index
            if (focus.zoneId != KEYBOARD || f !in first..last || f == index) 0 else if (index < f) -1 else 1
        }
    }
    val p by focusProgress(focused)
    val shift by animateFloatAsState(side * 19f, tween(160), label = "key")
    val ink = remember { ColorProducer { lerp(VelvetColors.white(0.82f), Color.Black, p) } }
    val char = (state.line.getOrNull(index) as? KeyboardKey.Character)?.char ?: return
    Box(
        Modifier
            .size(SLOT.px, 76.px)
            .zoneItem(focus, KEYBOARD, index, char.toString())
            .zIndex(if (focused) 1f else 0f)
            .graphicsLayer { translationX = shift.px.toPx() }
            .drawBehind {
                if (p <= 0.01f) return@drawBehind
                val w = (SLOT + (76 - SLOT) * p).px.toPx()
                val h = (76 + 16 * p).px.toPx()
                val left = (size.width - w) / 2f
                val top = (size.height - h) / 2f
                val r = 20.px.toPx()
                val ring = 6.px.toPx()
                softShadow(r, p, Offset(left, top), Size(w, h))
                drawRoundRect(Color.White.copy(alpha = 0.28f * p), Offset(left - ring, top - ring), Size(w + ring * 2, h + ring * 2), CornerRadius(r + ring))
                drawRoundRect(Color.White.copy(alpha = p), Offset(left, top), Size(w, h), CornerRadius(r))
            },
        contentAlignment = Alignment.Center,
    ) {
        VText(char.toString(), 36, Modifier.graphicsLayer { val s = 1f + p / 3f; scaleX = s; scaleY = s }, weight = if (focused) 700 else 500, color = ink)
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
    val onMore by remember(focus) { derivedStateOf { focus.zoneId == MORE } }
    val slide by animateFloatAsState(if (onMore) 418f else 0f, Motion.page(), label = "rows")
    val topAlpha by animateFloatAsState(if (onMore) 0f else 1f, Motion.fade(), label = "top")
    Box(Modifier.fillMaxSize().graphicsLayer { translationY = -slide.px.toPx() }) {
        if (results.isEmpty) {
            VText("No results for “${results.query}”", 30, Modifier.padding(start = 80.px, top = 440.px), weight = 700, letterSpacingEm = -0.01f)
            return@Box
        }
        Column(Modifier.offset(y = 440.px).graphicsLayer { alpha = topAlpha; compositingStrategy = CompositingStrategy.ModulateAlpha }) {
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
            Column(Modifier.offset(y = 858.px)) {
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
