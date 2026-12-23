package com.velvet.ui

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorProducer
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser

/** One stroke or fill of an icon, as SVG path data on a 24 unit grid. */
class IconPart(val d: String, val filled: Boolean = false, val alpha: Float = 1f, val strokeWidth: Float? = null)

/** The prototype's own line icons (docs/design/visual-directions/src/shared/kit.js). */
enum class VIcon(vararg val parts: IconPart) {
    Search(IconPart("M4.5 11a6.5 6.5 0 1 0 13 0a6.5 6.5 0 1 0 -13 0M16 16l5 5")),
    Settings(IconPart("M18.70 13.67L20.91 14.98L19.04 18.23L16.79 16.96L13.90 18.63L13.87 21.21L10.13 21.21L10.10 18.63L7.21 16.96L4.96 18.23L3.09 14.98L5.30 13.67L5.30 10.33L3.09 9.02L4.96 5.77L7.21 7.04L10.10 5.37L10.13 2.79L13.87 2.79L13.90 5.37L16.79 7.04L19.04 5.77L20.91 9.02L18.70 10.33ZM8.90 12a3.10 3.10 0 1 0 6.20 0a3.10 3.10 0 1 0 -6.20 0")),
    Play(IconPart("M7 4.5v15l12.5-7.5z", filled = true), IconPart("M7 4.5v15l12.5-7.5z")),
    Pause(
        IconPart("M7 4.5h2a1 1 0 0 1 1 1v13a1 1 0 0 1 -1 1h-2a1 1 0 0 1 -1 -1v-13a1 1 0 0 1 1 -1zM15 4.5h2a1 1 0 0 1 1 1v13a1 1 0 0 1 -1 1h-2a1 1 0 0 1 -1 -1v-13a1 1 0 0 1 1 -1z", filled = true),
        IconPart("M7 4.5h2a1 1 0 0 1 1 1v13a1 1 0 0 1 -1 1h-2a1 1 0 0 1 -1 -1v-13a1 1 0 0 1 1 -1zM15 4.5h2a1 1 0 0 1 1 1v13a1 1 0 0 1 -1 1h-2a1 1 0 0 1 -1 -1v-13a1 1 0 0 1 1 -1z"),
    ),
    Check(IconPart("M4.5 12.5l5 5 10-11")),
    Bookmark(IconPart("M6.5 4h11v16.5L12 16.5l-5.5 4z")),
    BookmarkFilled(IconPart("M6.5 4h11v16.5L12 16.5l-5.5 4z", filled = true), IconPart("M6.5 4h11v16.5L12 16.5l-5.5 4z")),
    Info(IconPart("M3 12a9 9 0 1 0 18 0a9 9 0 1 0 -18 0M12 11v6M12 7.5v.5")),
    Mic(IconPart("M12 3a3 3 0 0 1 3 3v5a3 3 0 0 1 -6 0v-5a3 3 0 0 1 3 -3zM5.5 11a6.5 6.5 0 0 0 13 0M12 17.5V21M8.5 21h7")),
    Audio(IconPart("M4 10v4M8 6v12M12 3v18M16 7v10M20 10v4")),
    Subtitles(IconPart("M6 5h12a3 3 0 0 1 3 3v8a3 3 0 0 1 -3 3h-12a3 3 0 0 1 -3 -3v-8a3 3 0 0 1 3 -3zM7 11h4M13 11h4M7 15h7M16 15h1")),
    Source(IconPart("M12 3l9 5-9 5-9-5z"), IconPart("M3 12.5l9 5 9-5M3 17l9 5 9-5", alpha = 0.7f)),
    Cast(IconPart("M5.5 8a3.5 3.5 0 1 0 7 0a3.5 3.5 0 1 0 -7 0M2.5 20a6.5 6.5 0 0 1 13 0M15 9a2.5 2.5 0 1 0 5 0a2.5 2.5 0 1 0 -5 0M17 14.5a5 5 0 0 1 4.5 5.5")),
    Backspace(IconPart("M9 5h12v14H9l-6-7zM12.5 9.5l5 5M17.5 9.5l-5 5")),
    Space(IconPart("M5 10v4h14v-4")),
    ChevronRight(IconPart("M9 5l7 7-7 7")),
    ChevronDown(IconPart("M5 9l7 7 7-7")),
    Home(IconPart("M4 10.5L12 4l8 6.5V20h-5.5v-5.5h-5V20H4z")),
    Movies(IconPart("M4 6h16v12H4zM4 9.5h16M4 14.5h16M8 6v3.5M12 6v3.5M16 6v3.5M8 14.5V18M12 14.5V18M16 14.5V18")),
    Series(IconPart("M3.5 7h17v11h-17zM8 3.5l4 3.5 4-3.5M8 21h8")),
    Lists(IconPart("M3 5h1M8 5h13M3 12h1M8 12h13M3 19h1M8 19h13")),
    Library(IconPart("M5 4v16M9.5 4v16M14 4.5l4.5 15.2")),
    Addons(IconPart("M4 4h7v7H4zM13 4h7v7h-7zM4 13h7v7H4zM13 13h7v7h-7z")),
    Skip(IconPart("M5 5v14l9-7z", filled = true), IconPart("M5 5v14l9-7z"), IconPart("M17.5 5v14", strokeWidth = 2.6f)),
    ;

    internal val paths: List<Path> by lazy(LazyThreadSafetyMode.NONE) { parts.map { PathParser().parsePathString(it.d).toPath() } }
}

/** Draws an icon; [tint] is read when drawing. [stroke] is in grid units, as in the design. */
@Composable
fun VelvetIcon(icon: VIcon, size: Int, modifier: Modifier = Modifier, stroke: Float = 1.9f, tint: ColorProducer = White) {
    val paths = remember(icon) { icon.paths }
    Spacer(
        modifier.size(size.px).drawBehind {
            val color = tint()
            scale(this.size.width / 24f, this.size.height / 24f, pivot = Offset.Zero) {
                icon.parts.forEachIndexed { i, part ->
                    val c = if (part.alpha < 1f) color.copy(alpha = color.alpha * part.alpha) else color
                    if (part.filled) {
                        drawPath(paths[i], c)
                    } else {
                        drawPath(paths[i], c, style = Stroke(part.strokeWidth ?: stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
                    }
                }
            }
        },
    )
}

@Composable
fun VelvetIcon(icon: VIcon, size: Int, tint: Color, modifier: Modifier = Modifier, stroke: Float = 1.9f) =
    VelvetIcon(icon, size, modifier, stroke, remember(tint) { ColorProducer { tint } })
