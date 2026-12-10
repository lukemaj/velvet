package com.velvet.feature.player

import android.content.Context
import android.graphics.Color as AndroidColor
import android.view.Gravity
import android.view.SurfaceView
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.compose.animation.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.SubtitleView
import com.velvet.feature.api.CastInfo
import com.velvet.feature.api.CastPerson
import com.velvet.feature.api.PlaybackItem
import com.velvet.feature.api.formatRuntime
import com.velvet.ui.*
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun PlayerScreen(state: PlayerState, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().drawBehind { drawRect(Color.Black) }) {
        val item = state.item ?: return@Box VText("Loading…", 30, Modifier.padding(start = 80.px, top = 60.px), weight = 700, color = VelvetColors.Dim)
        state.failure?.let { return@Box Failure(state, item.title.name, it) }
        val engine = state.engine ?: return@Box
        KeepScreenOn(engine.playing)
        LaunchedEffect(engine, engine.tracks, engine.measuredDurationMs, engine.chapters) { state.syncPlaybackMetadata() }
        engine.video?.let { VideoSurface(it) } ?: Art(item.title.backdrop, 1280, 720, Modifier.fillMaxSize())

        // Hidden HUD composes nothing; slow poll watches end-of-playback and skip segments.
        if (!state.hudVisible) LaunchedEffect(engine) { while (true) delay(state.hiddenPoll()) }
        AnimatedVisibility(state.hudVisible, enter = fadeIn(tween(250)), exit = fadeOut(tween(250))) { Hud(state, item, engine) }

        val standalone = state.segment
        AnimatedVisibility(
            visible = !state.hudVisible && state.skipPromptVisible && standalone != null,
            modifier = Modifier.align(Alignment.BottomEnd).padding(end = 80.px, bottom = 96.px).zIndex(30f),
            enter = fadeIn(tween(200)), exit = fadeOut(tween(200)),
        ) {
            val label = standalone?.label ?: "Skip"
            if (state.skipPromptFocused) {
                WhitePill(label, VIcon.Skip, focused = true, height = 84, textSize = 32, iconSize = 32, padding = PaddingValues(start = 32.px, end = 40.px), scale = 1.08f, origin = TransformOrigin(1f, 0.5f))
            } else {
                GlassButton(focused = false, height = 84, padding = PaddingValues(start = 32.px, end = 40.px), rest = VelvetColors.Menu) { ink ->
                    VelvetIcon(VIcon.Skip, 32, tint = ink)
                    VText(label, 30, weight = 700, color = ink, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun Failure(state: PlayerState, title: String, text: String) {
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().padding(horizontal = 80.px), verticalArrangement = Arrangement.Center) {
            VText(title, 36, weight = 700, maxLines = 1)
            VText(text, 28, Modifier.padding(top = 16.px), color = VelvetColors.white(0.82f), lineHeight = 1.4f, maxLines = 4)
            if (state.canChooseSource) {
                Row(Modifier.padding(top = 36.px)) {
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

@Composable
private fun VideoSurface(video: VideoOutput) {
    val context = LocalContext.current
    val views = remember { PlayerViews(context) }
    AndroidView(modifier = Modifier.fillMaxSize(), factory = { views.container })
    DisposableEffect(video) { video.attach(views.surface, views.subtitles); onDispose { video.detach() } }
}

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
        addView(videoFrame, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        addView(subtitles, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }
}

@Composable
private fun KeepScreenOn(on: Boolean) {
    val view = LocalView.current
    DisposableEffect(view, on) { view.keepScreenOn = on; onDispose { view.keepScreenOn = false } }
}

@Composable
private fun Hud(state: PlayerState, item: PlaybackItem, engine: PlayerEngine) {
    LaunchedEffect(engine) { while (true) { state.refresh(); delay(1000L) } }
    val focus = state.focus
    Box(
        Modifier.fillMaxSize().drawBehind {
            drawRect(Brush.verticalGradient(0f to Color.Black.copy(alpha = 0.8f), 0.24f to Color.Black.copy(alpha = 0.16f), 0.55f to Color.Black.copy(alpha = 0.2f), 1f to Color.Black.copy(alpha = 0.92f)))
        },
    ) {
        TopLine(state, item, engine)
        val segment = state.segment
        val skipAlpha = animateFloatAsState(if (segment != null && !state.menu.isOpen && !state.timingOpen && !state.castOpen) 1f else 0f, tween(200), label = "skip")
        val skipPresent by remember { derivedStateOf { skipAlpha.value > 0f } }
        if (segment != null || skipPresent) {
            val skipFocused by focus.focusedState(SKIP, 0)
            WhitePill(
                segment?.label ?: "Skip", VIcon.Skip, skipFocused,
                Modifier.align(Alignment.BottomEnd).padding(end = 80.px, bottom = 312.px).graphicsLayer { alpha = skipAlpha.value }.zoneItem(focus, SKIP, 0, segment?.label ?: "Skip"),
                height = 84, textSize = 32, iconSize = 32, padding = PaddingValues(start = 32.px, end = 40.px), scale = 1.08f, origin = TransformOrigin(1f, 0.5f),
            )
        }
        if (!state.castOpen) {
            Row(Modifier.align(Alignment.BottomEnd).padding(end = 80.px, bottom = 196.px), horizontalArrangement = Arrangement.spacedBy(14.px)) {
                Option("Audio", VIcon.Audio, 0, state)
                Option("Subtitles", VIcon.Subtitles, 1, state)
                Option("Source", VIcon.Source, 2, state)
                if (state.cast != null) Option("Cast", VIcon.Cast, CAST_OPTION, state)
            }
            PlayState(state, engine, Modifier.align(Alignment.BottomStart).padding(start = 80.px, bottom = 206.px))
            Timeline(state, engine)
        }
        CastOverlay(state, item, Modifier.align(Alignment.BottomStart).padding(bottom = 72.px))
        PopupMenu(state.menu, focus, width = 620, Modifier.align(Alignment.BottomEnd).padding(end = 80.px, bottom = 292.px))
        SubtitleTimingPanel(state, Modifier.align(Alignment.BottomEnd).padding(end = 80.px, bottom = 292.px))
    }
}

@Composable
private fun SubtitleTimingPanel(state: PlayerState, modifier: Modifier = Modifier) {
    AnimatedVisibility(
        visible = state.timingOpen, modifier = modifier.zIndex(40f),
        enter = fadeIn(tween(180)) + slideInVertically(tween(180, easing = Motion.Ease)) { it / 12 },
        exit = fadeOut(tween(180)) + slideOutVertically(tween(180, easing = Motion.Ease)) { it / 12 },
    ) {
        val offset = state.subtitleOffsetMs
        val hint = when { offset > 0L -> "Subtitles later"; offset < 0L -> "Subtitles earlier"; else -> "In sync" }
        Column(
            Modifier.width(620.px).drawBehind {
                val r = 30.px.toPx(); drawRoundRect(VelvetColors.Menu, cornerRadius = CornerRadius(r, r)); insetLine(r)
            }.padding(start = 14.px, end = 14.px, top = 26.px, bottom = 18.px),
        ) {
            VText("Subtitle timing", 28, Modifier.padding(start = 20.px, end = 20.px, bottom = 6.px), weight = 700)
            VText(hint, 21, Modifier.padding(start = 20.px, end = 20.px, bottom = 14.px), color = VelvetColors.Dim, maxLines = 1)
            val stepperFocused by state.focus.focusedState(TIMING, 0)
            ListRow(stepperFocused, minHeight = 96, corner = 20, scale = 1.03f, paddingH = 24, modifier = Modifier.zoneItem(state.focus, TIMING, 0, "Offset", formatSubtitleOffset(offset))) { ink, dim, _ ->
                VText("− 100 ms", 24, weight = 600, color = dim, maxLines = 1)
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { VText(formatSubtitleOffset(offset), 36, weight = 700, color = ink, tabularNumbers = true, maxLines = 1) }
                VText("+ 100 ms", 24, weight = 600, color = dim, maxLines = 1)
            }
            val resetFocused by state.focus.focusedState(TIMING, 1)
            ListRow(resetFocused, minHeight = 80, corner = 20, scale = 1.03f, paddingH = 24, modifier = Modifier.padding(top = 8.px).zoneItem(state.focus, TIMING, 1, "Reset timing")) { ink, dim, _ ->
                VText("Reset", 26, Modifier.weight(1f), weight = 700, color = ink, maxLines = 1)
                VText("0.0 s", 22, weight = 600, color = dim, tabularNumbers = true, maxLines = 1)
            }
            VText("Left / Right to adjust · Hold for faster · Back to close", 19, Modifier.padding(start = 20.px, end = 20.px, top = 12.px), color = VelvetColors.Dim, maxLines = 1)
        }
    }
}

@Composable
private fun PlayState(state: PlayerState, engine: PlayerEngine, modifier: Modifier = Modifier) {
    val remaining = (state.durationMs - state.shownPositionMs).coerceAtLeast(0L)
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(18.px), verticalAlignment = Alignment.CenterVertically) {
        VelvetIcon(if (engine.playing) VIcon.Pause else VIcon.Play, 40, tint = VelvetColors.white(0.8f))
        VText(when { !engine.playing -> "Paused"; engine.buffering -> "Loading…"; else -> "Ends at ${endsAt(remaining)}" }, 26, weight = 500, color = VelvetColors.white(0.8f), maxLines = 1, tabularNumbers = true)
    }
}

@Composable
private fun TopLine(state: PlayerState, item: PlaybackItem, engine: PlayerEngine) {
    Row(Modifier.fillMaxWidth().padding(start = 80.px, end = 80.px, top = 60.px), horizontalArrangement = Arrangement.SpaceBetween) {
        Column {
            VText(item.title.name, 36, weight = 700, maxLines = 1)
            val ep = item.episode
            VText(
                if (ep != null) "S${ep.season}, E${ep.number} · ${ep.name}" else listOfNotNull(item.title.year, item.title.runtimeMinutes?.let(::formatRuntime)).joinToString(" · "),
                26, Modifier.padding(top = 6.px), color = VelvetColors.white(0.76f), maxLines = 1,
            )
        }
        val source = state.source ?: return
        Row(horizontalArrangement = Arrangement.spacedBy(12.px)) {
            if (source.quality.isNotBlank()) Chip(source.quality, large = true)
            if (source.dynamicRange.isNotBlank()) Chip(source.dynamicRange, large = true)
            if (showPcmBadge(source, engine.decodingToPcm, engine.tracks)) {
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

@Composable
private fun Option(label: String, icon: VIcon, index: Int, state: PlayerState) {
    val focused by state.focus.focusedState(OPTIONS, index)
    GlassButton(focused, Modifier.zoneItem(state.focus, OPTIONS, index, label), height = 72, padding = PaddingValues(start = 22.px, end = 28.px)) { ink ->
        VelvetIcon(icon, 32, tint = ink); VText(label, 26, weight = 600, color = ink, maxLines = 1)
    }
}

@Composable
private fun BoxScope.Timeline(state: PlayerState, engine: PlayerEngine) {
    val remaining = (state.durationMs - state.shownPositionMs).coerceAtLeast(0L)
    val focused by state.focus.focusedState(TIMELINE, 0)
    val p by focusProgress(focused)
    val duration = state.durationMs.coerceAtLeast(1L).toFloat()
    val played by animateFloatAsState(state.shownPositionMs / duration, tween(200), label = "played")
    Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(start = 80.px, end = 80.px, bottom = 96.px).zoneItem(state.focus, TIMELINE, 0, "Timeline", "${clock(state.shownPositionMs)} of ${clock(state.durationMs)}")) {
        Box(
            Modifier.fillMaxWidth().height(8.px).drawBehind {
                val r = CornerRadius(size.height / 2)
                drawRoundRect(VelvetColors.white(0.26f), cornerRadius = r)
                engine.bufferedMs()?.let { drawRoundRect(VelvetColors.white(0.3f), size = Size(size.width * (it / duration).coerceIn(0f, 1f), size.height), cornerRadius = r) }
                state.skipSegments.forEach { s ->
                    drawRoundRect(VelvetColors.white(0.5f), Offset(size.width * (s.startMs / duration).coerceIn(0f, 1f), -4.px.toPx()), Size(size.width * ((s.endMs - s.startMs) / duration).coerceIn(0f, 1f), 16.px.toPx()), r)
                }
                val x = size.width * played.coerceIn(0f, 1f)
                drawRoundRect(Color.White, size = Size(x, size.height), cornerRadius = r)
                val s = 1f + 0.4f * p; val tw = 10.px.toPx() * s; val th = 36.px.toPx() * s; val cy = size.height / 2
                if (p > 0.01f) {
                    val ring = 7.px.toPx()
                    drawRoundRect(Color.White.copy(alpha = 0.28f * p), Offset(x - tw / 2 - ring, cy - th / 2 - ring), Size(tw + ring * 2, th + ring * 2), CornerRadius(tw / 2 + ring))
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

private fun endsAt(remainingMs: Long): String = SimpleDateFormat("H:mm", Locale.getDefault()).format(Date(System.currentTimeMillis() + remainingMs))

/** The pause cast overlay: who is in this film or episode, from metadata only, never from the picture. */
@Composable
private fun CastOverlay(state: PlayerState, item: PlaybackItem, modifier: Modifier = Modifier) {
    AnimatedVisibility(
        visible = state.castOpen, modifier = modifier.fillMaxWidth(),
        enter = fadeIn(tween(200)) + slideInVertically(tween(220, easing = Motion.Ease)) { it / 10 },
        exit = fadeOut(tween(180)),
    ) {
        val cast = state.cast ?: return@AnimatedVisibility
        val rowState = remember(cast) { CardRowState() }
        Column(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(start = 80.px, end = 80.px, bottom = 28.px)) {
                VText("Cast", 40, weight = 700, maxLines = 1)
                VText(castSubtitle(cast, item), 24, Modifier.padding(top = 6.px), color = VelvetColors.Dim, maxLines = 1)
            }
            when (cast) {
                is CastInfo.Credited -> CardRow(
                    remember(cast) { cast.people.withIndex().toList() }, state.focus, CAST, rowState, itemWidth = CAST_CARD_W,
                    key = { it.index }, label = { it.value.name },
                    stateDescription = { (_, p) -> listOfNotNull(p.character, "Guest star".takeIf { p.guestStar }).joinToString(", ").ifEmpty { null } },
                    gap = 32,
                ) { person, _, focused, _ -> CreditedCard(person.value, focused) }
                is CastInfo.NamesOnly -> CardRow(
                    remember(cast) { cast.names.withIndex().toList() }, state.focus, CAST, rowState, itemWidth = NAME_CARD_W,
                    key = { it.index }, label = { it.value }, gap = 24,
                ) { name, _, focused, _ -> NameCard(name.value, focused) }
            }
            val credit = if (cast is CastInfo.Credited) "Cast and photos from TMDB · " else ""
            VText("${credit}Back returns to the video", 20, Modifier.padding(start = 80.px, end = 80.px, top = 30.px), color = VelvetColors.Dim, maxLines = 1)
        }
    }
}

internal fun castSubtitle(cast: CastInfo, item: PlaybackItem): String {
    val ep = item.episode
    val where = if (ep != null) "S${ep.season}, E${ep.number}" else item.title.name
    val guests = (cast as? CastInfo.Credited)?.people?.count { it.guestStar } ?: 0
    val count = when (guests) { 0 -> null; 1 -> "1 guest star"; else -> "$guests guest stars" }
    return listOfNotNull(where, count, "Playback paused").joinToString(" · ")
}

private const val CAST_CARD_W = 210
private const val CAST_PHOTO_H = 280
private const val NAME_CARD_W = 340

@Composable
private fun CreditedCard(person: CastPerson, focused: Boolean) {
    val p = focusProgress(focused)
    val corner = 18.px
    Column(Modifier.width(CAST_CARD_W.px)) {
        Box(
            Modifier.size(CAST_CARD_W.px, CAST_PHOTO_H.px)
                .focusHalo({ p.value }, corner, 4.px)
                .lift({ p.value }, 1.06f)
                .drawBehind { drawRoundRect(VelvetColors.Glass, cornerRadius = CornerRadius(corner.toPx())) },
            contentAlignment = Alignment.Center,
        ) {
            val photo = person.photo
            if (photo != null) {
                Art(photo, CAST_CARD_W, CAST_PHOTO_H, Modifier.fillMaxSize().clip(RoundedCornerShape(corner)), opaque = false)
            } else {
                VText(initials(person.name), 64, weight = 700, color = VelvetColors.white(0.7f), maxLines = 1)
            }
        }
        VText(person.name, 24, Modifier.padding(top = 16.px), weight = 700, maxLines = 2)
        person.character?.let { VText(it, 20, Modifier.padding(top = 4.px), color = VelvetColors.Dim, maxLines = 2) }
        if (person.guestStar) VText("Guest star", 18, Modifier.padding(top = 6.px), weight = 700, color = VelvetColors.Amber, letterSpacingEm = 0.03f, maxLines = 1)
    }
}

@Composable
private fun NameCard(name: String, focused: Boolean) {
    val p = focusProgress(focused)
    val corner = 22.px
    Box(
        Modifier.size(NAME_CARD_W.px, 120.px)
            .focusHalo({ p.value }, corner, 4.px)
            .lift({ p.value }, 1.05f)
            .drawBehind { drawRoundRect(focusFill(VelvetColors.Glass, p.value), cornerRadius = CornerRadius(corner.toPx())) }
            .padding(horizontal = 26.px),
        contentAlignment = Alignment.CenterStart,
    ) {
        VText(name, 28f, weight = 700, color = { focusInk(p.value) }, maxLines = 2)
    }
}

internal fun initials(name: String): String =
    name.split(' ').filter { it.isNotBlank() }.let { parts -> listOfNotNull(parts.firstOrNull(), parts.drop(1).lastOrNull()) }
        .joinToString("") { it.take(1).uppercase() }
