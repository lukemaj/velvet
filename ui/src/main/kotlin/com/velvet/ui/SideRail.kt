package com.velvet.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer

enum class Tab(val label: String, val icon: VIcon) {
    Search("Search", VIcon.Search), Home("Home", VIcon.Home), Movies("Movies", VIcon.Movies), Series("Series", VIcon.Series),
    Library("Library", VIcon.Library), Addons("Addons", VIcon.Addons), Settings("Settings", VIcon.Settings),
}

/** The side rail's zone. Every browsing screen has one; Left from the start of a row and Back reach it. */
const val TABS_ZONE = "tabs"

/** The zone the screen's content is showing: the zone focus left for the rail while the rail is open. */
val ZoneFocus.contentZone: String get() = if (zoneId == TABS_ZONE) cameFrom ?: zoneId else zoneId

/**
 * The rail as a [Zone]: it opens on the active tab, Up and Down walk it, Right goes back to where focus came
 * from ([fallback] when it came from nowhere), and OK opens a tab; OK on the active tab goes back the same way.
 */
fun railZone(active: Tab, focus: () -> ZoneFocus, fallback: () -> String?, onPick: (Tab) -> Unit) = Zone(
    id = TABS_ZONE, count = { Tab.entries.size }, columns = 1, fresh = true, enter = { active.ordinal },
    neighbors = { if (it == RemoteKey.Right) listOfNotNull(focus().cameFrom?.takeIf { z -> z != TABS_ZONE }, fallback()) else emptyList() },
    onAct = { if (it == active.ordinal) focus().move(RemoteKey.Right) else onPick(Tab.entries[it]) },
)

/**
 * Back on a browsing screen: first to the start of the row focus is on, then to the rail.
 * Returns false on the rail, so the screen's own Back (leave the section, or the app) still happens.
 */
fun ZoneFocus.backTowardsRail(isRow: (String) -> Boolean): Boolean {
    val zone = zoneId
    if (zone == TABS_ZONE) return false
    if (isRow(zone) && index > 0) return focus(zone, 0)
    return focus(TABS_ZONE)
}

private const val RAIL_ICON = 30
private const val RAIL_ITEM = 56

/** Where content on a screen with the rail starts, clear of the rail's icons. */
const val RAIL_CLEAR = 80

/** How far the expanded rail's scrim reaches across the page. */
private const val OPEN_SCRIM = 1400

/** A rail on the left edge: icons at rest, a dark panel with names while it has focus. */
@Composable
fun SideRail(active: Tab, focus: ZoneFocus, modifier: Modifier = Modifier) {
    val open by remember(focus) { derivedStateOf { focus.zoneId == TABS_ZONE } }
    val openness by animateFloatAsState(if (open) 1f else 0f, Motion.focus(), label = "rail")
    Box(
        modifier
            .fillMaxSize()
            .drawBehind {
                val p = openness
                if (p < 0.99f) {
                    val rest = Brush.horizontalGradient(0f to Color.Black.copy(alpha = 0.55f), 1f to Color.Transparent, endX = RAIL_CLEAR.px.toPx())
                    drawRect(rest, alpha = 1f - p)
                }
                if (p > 0.01f) {
                    // Expanded: a dark scrim from the left edge, opaque behind the names, so the page under them dims.
                    val open = Brush.horizontalGradient(
                        0f to Color.Black.copy(alpha = 0.97f),
                        0.35f to Color.Black.copy(alpha = 0.93f),
                        0.65f to Color.Black.copy(alpha = 0.6f),
                        1f to Color.Transparent,
                        endX = OPEN_SCRIM.px.toPx(),
                    )
                    drawRect(open, alpha = p)
                }
            },
    ) {
        Column(
            Modifier.align(Alignment.CenterStart).padding(start = 16.px),
            verticalArrangement = Arrangement.spacedBy(10.px),
        ) {
            Tab.entries.forEachIndexed { i, tab ->
                val focused by focus.focusedState(TABS_ZONE, i)
                val current = tab == active
                GlassButton(
                    focused,
                    Modifier
                        .graphicsLayer { alpha = if (current || openness > 0.5f) 1f else 0.6f }
                        .zoneItem(focus, TABS_ZONE, i, tab.label, if (current) "Selected" else null),
                    height = RAIL_ITEM, scale = 1.05f, edged = false,
                    rest = if (current && open) VelvetColors.white(0.16f) else Color.Transparent,
                    padding = PaddingValues(start = ((RAIL_ITEM - RAIL_ICON) / 2).px, end = if (open) 30.px else ((RAIL_ITEM - RAIL_ICON) / 2).px),
                    gap = 20,
                ) { ink ->
                    VelvetIcon(tab.icon, RAIL_ICON, stroke = 2f, tint = ink)
                    if (open) VText(tab.label, 28, Modifier.widthIn(min = 180.px), weight = 600, color = ink, maxLines = 1)
                }
            }
        }
    }
}
