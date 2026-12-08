package com.velvet.feature.player

import android.view.SurfaceView
import android.widget.FrameLayout
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.ui.SubtitleView
import com.velvet.feature.api.PlaybackItem
import com.velvet.feature.api.formatRuntime
import com.velvet.ui.Art
import com.velvet.ui.Chip
import com.velvet.ui.GlassButton
import com.velvet.ui.PopupMenu
import com.velvet.ui.VIcon
import com.velvet.ui.VText
import com.velvet.ui.VelvetColors
import com.velvet.ui.VelvetIcon
import com.velvet.ui.WhitePill
import com.velvet.ui.focusProgress
import com.velvet.ui.focusedState
import com.velvet.ui.px
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun PlayerScreen(state: PlayerState, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().drawBehind { drawRect(Color.Black) }) {
        val item = state.item ?: return@Box
        val problem = state.problem ?: state.engine?.error?.let { "This source could not be played. Choose another source.\n$it" }
        if (problem != null) {
            Message(item.title.name, problem)
            return@Box
        }
        val engine = state.engine ?: return@Box
        val video = engine.video
        if (video != null) {
            VideoSurface(video)
        } else {
            // No stream behind this source: a still stands in for the picture.
            Art(item.title.backdrop, 1280, 720, Modifier.fillMaxSize())
        }

        // Once the HUD has faded out, nothing of it stays composed. A slow poll
        // keeps watch for the end of playback and for skip segments.
        if (!state.hudVisible) {
            LaunchedEffect(engine) {
                while (true) delay(state.hiddenPoll())
            }
        }
        AnimatedVisibility(state.hudVisible, enter = fadeIn(tween(250)), exit = fadeOut(tween(250))) {
            Hud(state, item, engine)
        }
    }
}

/** Playback cannot start or has failed: say why. Back leaves. */
@Composable
private fun Message(title: String, text: String) {
    Column(Modifier.fillMaxSize().padding(horizontal = 80.px), verticalArrangement = Arrangement.Center) {
        VText(title, 36, weight = 700, maxLines = 1)
        VText(text, 28, Modifier.padding(top = 16.px), color = VelvetColors.white(0.82f), lineHeight = 1.4f, maxLines = 4)
    }
}

/** Video on its own SurfaceView under the UI, so frames never pass through Compose. */
@Composable
private fun VideoSurface(video: VideoOutput) {
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { context ->
            val surface = SurfaceView(context)
            val subtitles = SubtitleView(context)
            FrameLayout(context).apply {
                addView(surface, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                addView(subtitles, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                video.attach(surface, subtitles)
            }
        },
    )
    DisposableEffect(video) { onDispose { video.detach() } }
}

@Composable
private fun Hud(state: PlayerState, item: PlaybackItem, engine: PlayerEngine) {
    LaunchedEffect(engine) {
        while (true) {
            state.refresh()
            delay(1000L)
        }
    }
    val focus = state.focus
    Box(
        Modifier.fillMaxSize().drawBehind {
            drawRect(
                Brush.verticalGradient(
                    0f to Color.Black.copy(alpha = 0.8f), 0.24f to Color.Black.copy(alpha = 0.16f),
                    0.55f to Color.Black.copy(alpha = 0.2f), 1f to Color.Black.copy(alpha = 0.92f),
                ),
            )
        },
    ) {
        TopLine(state, item, engine)

        val segment = state.segment
        val skipAlpha = animateFloatAsState(if (segment != null && !state.menu.isOpen) 1f else 0f, tween(200), label = "skip")
        val skipPresent by remember { derivedStateOf { skipAlpha.value > 0f } }
        if (segment != null || skipPresent) {
            val skipFocused by focus.focusedState(SKIP, 0)
            WhitePill(
                segment?.label ?: "Skip", VIcon.Skip, skipFocused,
                Modifier.align(Alignment.BottomEnd).padding(end = 80.px, bottom = 312.px).graphicsLayer { alpha = skipAlpha.value },
                height = 84, textSize = 32, iconSize = 32, padding = PaddingValues(start = 32.px, end = 40.px),
                scale = 1.08f, origin = TransformOrigin(1f, 0.5f),
            )
        }

        Row(Modifier.align(Alignment.BottomEnd).padding(end = 80.px, bottom = 196.px), horizontalArrangement = Arrangement.spacedBy(14.px)) {
            Option("Audio", VIcon.Audio, 0, state)
            Option("Subtitles", VIcon.Subtitles, 1, state)
            Option("Source", VIcon.Source, 2, state)
            Option("Cast", VIcon.Cast, 3, state)
        }

        val remaining = (engine.durationMs - state.shownPositionMs).coerceAtLeast(0L)
        Row(
            Modifier.align(Alignment.BottomStart).padding(start = 80.px, bottom = 206.px),
            horizontalArrangement = Arrangement.spacedBy(18.px), verticalAlignment = Alignment.CenterVertically,
        ) {
            VelvetIcon(if (engine.playing) VIcon.Pause else VIcon.Play, 40, tint = VelvetColors.white(0.8f))
            VText(
                when {
                    !engine.playing -> "Paused"
                    engine.buffering -> "Loading…"
                    else -> "Ends at ${endsAt(remaining)}"
                }, 26, weight = 500,
                color = VelvetColors.white(0.8f), maxLines = 1, tabularNumbers = true,
            )
        }

        Timeline(state, item, engine, remaining)
        PopupMenu(state.menu, focus, width = 620, Modifier.align(Alignment.BottomEnd).padding(end = 80.px, bottom = 292.px))
    }
}

@Composable
private fun TopLine(state: PlayerState, item: PlaybackItem, engine: PlayerEngine) {
    Row(
        Modifier.fillMaxWidth().padding(start = 80.px, end = 80.px, top = 60.px),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column {
            VText(item.title.name, 36, weight = 700, maxLines = 1)
            val ep = item.episode
            VText(
                if (ep != null) "S${ep.season}, E${ep.number} · ${ep.name}" else listOfNotNull(item.title.year, item.title.runtimeMinutes?.let(::formatRuntime)).joinToString(" · "),
                26, Modifier.padding(top = 6.px), color = VelvetColors.white(0.76f), maxLines = 1,
            )
        }
        val source = state.source
        if (source != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.px)) {
                if (source.quality.isNotBlank()) Chip(source.quality, large = true)
                if (source.dynamicRange.isNotBlank()) Chip(source.dynamicRange, large = true)
                // The badge warns that a lossless track the TV cannot pass through is being
                // decoded. Formats that are always decoded, such as AAC, get no warning.
                val pcm = source.decodesToPcm && (engine.decodingToPcm ?: (state.audioIndex == 0))
                if (pcm) {
                    val (label, why) = pcmBadge(source)
                    Chip("", large = true, borderColor = VelvetColors.Amber) {
                        Box(Modifier.size(12.px).drawBehind { drawCircle(VelvetColors.Amber) })
                        VText(label, 22, weight = 700, color = VelvetColors.Amber, letterSpacingEm = 0.03f, maxLines = 1)
                        VText(why, 22, weight = 500, color = VelvetColors.AmberText, maxLines = 1)
                    }
                }
            }
        }
    }
}

@Composable
private fun Option(label: String, icon: VIcon, index: Int, state: PlayerState) {
    val focused by state.focus.focusedState(OPTIONS, index)
    GlassButton(focused, height = 72, padding = PaddingValues(start = 22.px, end = 28.px)) { ink ->
        VelvetIcon(icon, 32, tint = ink)
        VText(label, 26, weight = 600, color = ink, maxLines = 1)
    }
}

@Composable
private fun BoxScope.Timeline(state: PlayerState, item: PlaybackItem, engine: PlayerEngine, remaining: Long) {
    val focused by state.focus.focusedState(TIMELINE, 0)
    val p by focusProgress(focused)
    val duration = engine.durationMs.coerceAtLeast(1L).toFloat()
    val played by animateFloatAsState(state.shownPositionMs / duration, tween(200), label = "played")
    Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(start = 80.px, end = 80.px, bottom = 96.px)) {
        Box(
            Modifier.fillMaxWidth().height(8.px).drawBehind {
                val r = CornerRadius(size.height / 2)
                drawRoundRect(VelvetColors.white(0.26f), cornerRadius = r)
                engine.bufferedMs()?.let { drawRoundRect(VelvetColors.white(0.3f), size = Size(size.width * (it / duration).coerceIn(0f, 1f), size.height), cornerRadius = r) }
                item.skipSegments.forEach { s ->
                    val x = size.width * (s.startMs / duration).coerceIn(0f, 1f)
                    val w = size.width * ((s.endMs - s.startMs) / duration).coerceIn(0f, 1f)
                    drawRoundRect(VelvetColors.white(0.5f), Offset(x, -4.px.toPx()), Size(w, 16.px.toPx()), r)
                }
                val x = size.width * played.coerceIn(0f, 1f)
                drawRoundRect(Color.White, size = Size(x, size.height), cornerRadius = r)
                // Thumb: 10 x 36, growing with a soft ring on focus.
                val s = 1f + 0.4f * p
                val tw = 10.px.toPx() * s
                val th = 36.px.toPx() * s
                val cy = size.height / 2
                if (p > 0.01f) {
                    val ring = 7.px.toPx()
                    drawRoundRect(
                        Color.White.copy(alpha = 0.28f * p), Offset(x - tw / 2 - ring, cy - th / 2 - ring),
                        Size(tw + ring * 2, th + ring * 2), CornerRadius(tw / 2 + ring),
                    )
                }
                drawRoundRect(Color.White, Offset(x - tw / 2, cy - th / 2), Size(tw, th), CornerRadius(tw / 2))
            },
        )
        Row(Modifier.fillMaxWidth().padding(top = 20.px), horizontalArrangement = Arrangement.SpaceBetween) {
            VText(clock(state.shownPositionMs), 28, weight = 600, tabularNumbers = true, maxLines = 1)
            VText("−${clock(remaining)}", 28, weight = 600, tabularNumbers = true, maxLines = 1)
        }
    }
}

private fun endsAt(remainingMs: Long): String =
    SimpleDateFormat("H:mm", Locale.getDefault()).format(Date(System.currentTimeMillis() + remainingMs))
