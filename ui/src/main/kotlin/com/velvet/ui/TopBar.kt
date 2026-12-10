package com.velvet.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class Tab(val label: String?, val icon: VIcon?) {
    Search(null, VIcon.Search), Home("Home", null), Movies("Movies", null), Series("Series", null),
    Library("Library", null), Addons("Addons", null), Settings(null, VIcon.Settings),
}

const val TABS_ZONE = "tabs"

fun tabsZone(active: Tab, below: String, onPick: (Tab) -> Unit) = Zone(
    id = TABS_ZONE, count = { Tab.entries.size }, fresh = true, enter = { active.ordinal },
    neighbors = { if (it == RemoteKey.Down) listOf(below) else emptyList() },
    onAct = { onPick(Tab.entries[it]) },
)

@Composable
fun TopBar(active: Tab, focus: ZoneFocus, modifier: Modifier = Modifier) {
    Row(
        modifier
            .fillMaxWidth()
            .padding(start = 80.px, end = 80.px, top = 48.px)
            .height(76.px)
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen },
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        VText("Velvet", 40, Modifier.width(200.px), weight = 600, family = VelvetFonts.FrauncesWordmark, letterSpacingEm = -0.02f)
        Row(
            Modifier
                .height(76.px)
                .drawBehind { val r = size.height / 2f; drawRoundRect(VelvetColors.Glass, cornerRadius = CornerRadius(r, r)); insetLine(r) }
                .padding(8.px),
            horizontalArrangement = Arrangement.spacedBy(4.px),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Tab.entries.forEachIndexed { i, tab ->
                val focused by focus.focusedState(TABS_ZONE, i)
                GlassButton(
                    focused, Modifier.zoneItem(focus, TABS_ZONE, i, tab.label ?: tab.name, if (tab == active) "Selected" else null),
                    height = 60, scale = 1.06f, edged = false,
                    rest = if (tab == active) VelvetColors.white(0.24f) else Color.Transparent,
                    padding = PaddingValues(horizontal = (if (tab.icon != null) 18 else 28).px),
                ) { ink ->
                    if (tab.icon != null) VelvetIcon(tab.icon, 30, stroke = 2.2f, tint = ink)
                    else VText(tab.label.orEmpty(), 26, weight = 600, color = ink, maxLines = 1)
                }
            }
        }
        Box(Modifier.width(200.px), contentAlignment = Alignment.CenterEnd) { Clock() }
    }
}

@Composable
private fun Clock() {
    val time by produceState(initialValue = now()) {
        while (true) { delay(60_000L - System.currentTimeMillis() % 60_000L); value = now() }
    }
    VText(time, 28, weight = 600, color = VelvetColors.Dim, tabularNumbers = true)
}

private fun now(): String = SimpleDateFormat("H:mm", Locale.getDefault()).format(Date())
