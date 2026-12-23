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
import androidx.compose.ui.geometry.CornerRadius

enum class Tab(val label: String, val icon: VIcon) {
    Search("Search", VIcon.Search), Home("Home", VIcon.Home), Movies("Movies", VIcon.Movies), Series("Series", VIcon.Series),
    Library("Library", VIcon.Library), Lists("Lists", VIcon.Lists), Addons("Addons", VIcon.Addons), Settings("Settings", VIcon.Settings),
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
    onEdge = {
        when (it) {
            RemoteKey.Up -> focus().focus(TABS_ZONE, Tab.entries.lastIndex)
            RemoteKey.Down -> focus().focus(TABS_ZONE, 0)
            else -> false
        }
    },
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

/** The rail's items match the round icon buttons on the hero and Details ([CircleButton]). */
private const val RAIL_ITEM = 76
private const val RAIL_ICON = 34

/** The collapsed rail's column; its buttons sit in the middle of it. */
const val RAIL_WIDTH = 170
private const val RAIL_INSET = (RAIL_WIDTH - RAIL_ITEM) / 2

/** Where content on a screen with the rail starts, with clear space after the rail's column. */
const val RAIL_CLEAR = 240

/** How far the expanded rail's scrim reaches across the page. */
private const val OPEN_SCRIM = 1400

/** A rail on the left edge: round icon buttons at rest, a dark panel with names while it has focus. */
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
                    // At rest: the rail's column stays dark, so cards scrolled under it do not compete with its buttons.
                    val rest = Brush.horizontalGradient(
                        0f to Color.Black.copy(alpha = 0.7f),
                        RAIL_WIDTH.toFloat() / RAIL_CLEAR to Color.Black.copy(alpha = 0.5f),
                        1f to Color.Transparent,
                        endX = RAIL_CLEAR.px.toPx(),
                    )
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
            Modifier.align(Alignment.CenterStart).padding(start = RAIL_INSET.px),
            verticalArrangement = Arrangement.spacedBy(14.px),
        ) {
            Tab.entries.forEachIndexed { i, tab ->
                val focused by focus.focusedState(TABS_ZONE, i)
                val current = tab == active
                Box(contentAlignment = Alignment.CenterStart) {
                    // The current tab: a short white bar left of its button.
                    if (current) Spacer(
                        Modifier.offset(x = (-22).px).size(6.px, 30.px)
                            .drawBehind { drawRoundRect(Color.White, cornerRadius = CornerRadius(size.width / 2f)) },
                    )
                    GlassButton(
                        focused,
                        Modifier.zoneItem(focus, TABS_ZONE, i, tab.label, if (current) "Selected" else null),
                        height = RAIL_ITEM, scale = 1.08f,
                        rest = if (current) VelvetColors.white(0.2f) else VelvetColors.Glass,
                        padding = PaddingValues(start = ((RAIL_ITEM - RAIL_ICON) / 2).px, end = if (open) 34.px else ((RAIL_ITEM - RAIL_ICON) / 2).px),
                        gap = 20,
                    ) { ink ->
                        VelvetIcon(tab.icon, RAIL_ICON, stroke = 2f, tint = ink)
                        if (open) VText(tab.label, 28, Modifier.widthIn(min = 180.px), weight = 600, color = ink, maxLines = 1)
                    }
                }
            }
        }
    }
}
