package com.velvet.feature.player

import android.content.Context
import android.graphics.Color as AndroidColor
import android.view.Gravity
import android.view.SurfaceView
import android.widget.FrameLayout
import androidx.annotation.OptIn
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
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
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.SubtitleView
import androidx.compose.foundation.layout.width
import androidx.compose.ui.zIndex
import com.velvet.ui.ListRow
import com.velvet.ui.Motion
import com.velvet.ui.insetLine
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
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
import com.velvet.ui.zoneItem
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun PlayerScreen(state: PlayerState, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().drawBehind { drawRect(Color.Black) }) {
        val item = state.item
        if (item == null) {
            // Looking the title up, which asks the addons. Never a blank screen; Back leaves.
            VText("Loading…", 30, Modifier.padding(start = 80.px, top = 60.px), weight = 700, color = VelvetColors.Dim)
            return@Box
        }
        val failure = state.failure
        if (failure != null) {
            Failure(state, item.title.name, failure)
            return@Box
        }
        val engine = state.engine ?: return@Box
        KeepScreenOn(engine.playing)
        LaunchedEffect(engine, engine.tracks, engine.measuredDurationMs, engine.chapters) {
            state.syncPlaybackMetadata()
        }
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
        // Standalone Skip pill when the HUD is hidden: focusable with one press, auto-hides unless focused.
        val standaloneSegment = state.segment
        val showStandaloneSkip = !state.hudVisible && state.skipPromptVisible && standaloneSegment != null
        AnimatedVisibility(
            visible = showStandaloneSkip,
            modifier = Modifier.align(Alignment.BottomEnd).padding(end = 80.px, bottom = 96.px).zIndex(30f),
            enter = fadeIn(tween(200)),
            exit = fadeOut(tween(200)),
        ) {
            val label = standaloneSegment?.label ?: "Skip"
            if (state.skipPromptFocused) {
                WhitePill(
                    label, VIcon.Skip, focused = true,
                    height = 84, textSize = 32, iconSize = 32,
                    padding = PaddingValues(start = 32.px, end = 40.px),
                    scale = 1.08f, origin = TransformOrigin(1f, 0.5f),
                )
            } else {
                GlassButton(
                    focused = false, height = 84,
                    padding = PaddingValues(start = 32.px, end = 40.px),
                    rest = VelvetColors.Menu,
                ) { ink ->
                    VelvetIcon(VIcon.Skip, 32, tint = ink)
                    VText(label, 30, weight = 700, color = ink, maxLines = 1)
                }
            }
        }
    }
}

/**
 * Playback cannot start or has failed: say why, and offer the other sources
 * where there are any. Everything the remote can act on here is on screen.
 */
@Composable
private fun Failure(state: PlayerState, title: String, text: String) {
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().padding(horizontal = 80.px), verticalArrangement = Arrangement.Center) {
            VText(title, 36, weight = 700, maxLines = 1)
            VText(text, 28, Modifier.padding(top = 16.px), color = VelvetColors.white(0.82f), lineHeight = 1.4f, maxLines = 4)
            if (state.canChooseSource) {
                Row(Modifier.padding(top = 36.px)) {
                    // The one action here, so it always shows as focused.
                    GlassButton(focused = !state.menu.isOpen, modifier = Modifier.zoneItem(state.focus, OPTIONS, 2, state.chooseSourceLabel)) { ink ->
                        VelvetIcon(VIcon.Source, 32, tint = ink)
                        VText(state.chooseSourceLabel, 26, weight = 600, color = ink, maxLines = 1)
                    }
                }
            }
            VText("Back returns to the title", 24, Modifier.padding(top = 28.px), color = VelvetColors.Dim, maxLines = 1)
        }
        PopupMenu(state.menu, state.focus, width = 620, Modifier.align(Alignment.BottomEnd).padding(end = 80.px, bottom = 120.px))
    }
}

/**
 * Video on its own SurfaceView under the UI, so frames never pass through
 * Compose. The views live as long as the screen; whichever engine is current
 * is attached to them, so a new engine (another source, or the app coming
 * back) gets the same surface the old one gave up.
 */
@Composable
private fun VideoSurface(video: VideoOutput) {
    val context = LocalContext.current
    val views = remember { PlayerViews(context) }
    AndroidView(modifier = Modifier.fillMaxSize(), factory = { views.container })
    DisposableEffect(video) {
        video.attach(views.surface, views.subtitles)
        onDispose { video.detach() }
    }
}

/**
 * The video plane inside a centered [AspectRatioFrameLayout] so 2.39:1 and 4:3
 * streams letterbox or pillarbox on the black container instead of stretching,
 * with [subtitles] full-screen in the outer [container] so text sits in the bars
 * and bitmap cues place onto the video frame.
 */
@OptIn(UnstableApi::class)
class PlayerViews(context: Context) {
    val surface = SurfaceView(context)
    val videoFrame = AspectRatioFrameLayout(context).apply {
        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        addView(surface, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }
    val subtitles = SubtitleView(context)
    val container = FrameLayout(context).apply {
        setBackgroundColor(AndroidColor.BLACK)
        addView(
            videoFrame,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            ),
        )
        addView(
            subtitles,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
    }
}

/** The TV must not dim or start its screensaver mid-film; a paused or closed player lets it. */
@Composable
private fun KeepScreenOn(on: Boolean) {
    val view = LocalView.current
    DisposableEffect(view, on) {
        view.keepScreenOn = on
        onDispose { view.keepScreenOn = false }
    }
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
        val skipAlpha = animateFloatAsState(if (segment != null && !state.menu.isOpen && !state.timingOpen) 1f else 0f, tween(200), label = "skip")
        val skipPresent by remember { derivedStateOf { skipAlpha.value > 0f } }
        if (segment != null || skipPresent) {
            val skipFocused by focus.focusedState(SKIP, 0)
            WhitePill(
                segment?.label ?: "Skip", VIcon.Skip, skipFocused,
                Modifier.align(Alignment.BottomEnd).padding(end = 80.px, bottom = 312.px).graphicsLayer { alpha = skipAlpha.value }
                    .zoneItem(focus, SKIP, 0, segment?.label ?: "Skip"),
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

        PlayState(state, engine, Modifier.align(Alignment.BottomStart).padding(start = 80.px, bottom = 206.px))

        Timeline(state, engine)
        PopupMenu(state.menu, focus, width = 620, Modifier.align(Alignment.BottomEnd).padding(end = 80.px, bottom = 292.px))
        SubtitleTimingPanel(state, Modifier.align(Alignment.BottomEnd).padding(end = 80.px, bottom = 292.px))
    }
}

@Composable
private fun SubtitleTimingPanel(state: PlayerState, modifier: Modifier = Modifier) {
    AnimatedVisibility(
        visible = state.timingOpen,
        modifier = modifier.zIndex(40f),
        enter = fadeIn(tween(180)) + slideInVertically(tween(180, easing = Motion.Ease)) { it / 12 },
        exit = fadeOut(tween(180)) + slideOutVertically(tween(180, easing = Motion.Ease)) { it / 12 },
    ) {
        val offset = state.subtitleOffsetMs
        val directionHint = when {
            offset > 0L -> "Subtitles later"
            offset < 0L -> "Subtitles earlier"
            else -> "In sync"
        }
        Column(
            Modifier
                .width(620.px)
                .drawBehind {
                    val r = 30.px.toPx()
                    drawRoundRect(VelvetColors.Menu, cornerRadius = CornerRadius(r, r))
                    insetLine(r)
                }
                .padding(start = 14.px, end = 14.px, top = 26.px, bottom = 18.px),
        ) {
            VText("Subtitle timing", 28, Modifier.padding(start = 20.px, end = 20.px, bottom = 6.px), weight = 700)
            VText(
                directionHint, 21,
                Modifier.padding(start = 20.px, end = 20.px, bottom = 14.px),
                color = VelvetColors.Dim, maxLines = 1,
            )

            val stepperFocused by state.focus.focusedState(TIMING, 0)
            ListRow(
                stepperFocused, minHeight = 96, corner = 20, scale = 1.03f, paddingH = 24,
                modifier = Modifier.zoneItem(state.focus, TIMING, 0, "Offset", formatSubtitleOffset(offset)),
            ) { ink, dim, _ ->
                VText("− 100 ms", 24, weight = 600, color = dim, maxLines = 1)
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    VText(formatSubtitleOffset(offset), 36, weight = 700, color = ink, tabularNumbers = true, maxLines = 1)
                }
                VText("+ 100 ms", 24, weight = 600, color = dim, maxLines = 1)
            }

            val resetFocused by state.focus.focusedState(TIMING, 1)
            ListRow(
                resetFocused, minHeight = 80, corner = 20, scale = 1.03f, paddingH = 24,
                modifier = Modifier.padding(top = 8.px).zoneItem(state.focus, TIMING, 1, "Reset timing"),
            ) { ink, dim, _ ->
                VText("Reset", 26, Modifier.weight(1f), weight = 700, color = ink, maxLines = 1)
                VText("0.0 s", 22, weight = 600, color = dim, tabularNumbers = true, maxLines = 1)
            }

            VText(
                "Left / Right to adjust · Hold for faster · Back to close", 19,
                Modifier.padding(start = 20.px, end = 20.px, top = 12.px),
                color = VelvetColors.Dim, maxLines = 1,
            )
        }
    }
}

/** Play or pause mark and when the film ends. It reads the ticking position, so only this line follows the clock. */
@Composable
private fun PlayState(state: PlayerState, engine: PlayerEngine, modifier: Modifier = Modifier) {
    val remaining = (state.durationMs - state.shownPositionMs).coerceAtLeast(0L)
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(18.px), verticalAlignment = Alignment.CenterVertically) {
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
                val pcm = showPcmBadge(source, engine.decodingToPcm, engine.tracks)
                if (pcm) {
                    val (label, why) = pcmBadge(source, engine.tracks.selectedAudioTrack)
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
    GlassButton(focused, Modifier.zoneItem(state.focus, OPTIONS, index, label), height = 72, padding = PaddingValues(start = 22.px, end = 28.px)) { ink ->
        VelvetIcon(icon, 32, tint = ink)
        VText(label, 26, weight = 600, color = ink, maxLines = 1)
    }
}

@Composable
private fun BoxScope.Timeline(state: PlayerState, engine: PlayerEngine) {
    val remaining = (state.durationMs - state.shownPositionMs).coerceAtLeast(0L)
    val focused by state.focus.focusedState(TIMELINE, 0)
    val p by focusProgress(focused)
    val duration = state.durationMs.coerceAtLeast(1L).toFloat()
    val played by animateFloatAsState(state.shownPositionMs / duration, tween(200), label = "played")
    Column(
        Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(start = 80.px, end = 80.px, bottom = 96.px)
            .zoneItem(state.focus, TIMELINE, 0, "Timeline", "${clock(state.shownPositionMs)} of ${clock(state.durationMs)}"),
    ) {
        Box(
            Modifier.fillMaxWidth().height(8.px).drawBehind {
                val r = CornerRadius(size.height / 2)
                drawRoundRect(VelvetColors.white(0.26f), cornerRadius = r)
                engine.bufferedMs()?.let { drawRoundRect(VelvetColors.white(0.3f), size = Size(size.width * (it / duration).coerceIn(0f, 1f), size.height), cornerRadius = r) }
                state.skipSegments.forEach { s ->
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
