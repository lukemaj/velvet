package com.velvet.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ZoneFocusTest {
    @Test
    fun railWrapsBetweenSearchAndSettingsAndReturnsToContent() {
        lateinit var focus: ZoneFocus
        val rail = railZone(Tab.Search, { focus }, { null }) {}
        focus = ZoneFocus(listOf(rail, Zone("content", count = { 1 })), start = "content")
        focus.focus(TABS_ZONE)
        assertTrue(focus.isFocused(TABS_ZONE, Tab.Search.ordinal))
        focus.handle(RemoteKey.Up)
        assertTrue(focus.isFocused(TABS_ZONE, Tab.Settings.ordinal))
        focus.handle(RemoteKey.Down)
        assertTrue(focus.isFocused(TABS_ZONE, Tab.Search.ordinal))
        focus.handle(RemoteKey.Right)
        assertTrue(focus.isFocused("content", 0))
    }

    private val acted = mutableListOf<String>()
    private var featured = 0

    private fun home(rowSizes: List<Int> = listOf(5, 10)) = ZoneFocus(
        zones = listOf(
            Zone("tabs", count = { 7 }, fresh = true, enter = { 1 }, neighbors = { if (it == RemoteKey.Down) listOf("hero") else emptyList() }),
            Zone(
                "hero", count = { 3 },
                neighbors = { when (it) { RemoteKey.Up -> listOf("tabs"); RemoteKey.Down -> listOf("row0"); else -> emptyList() } },
                onEdge = { key ->
                    when (key) {
                        RemoteKey.Left -> { featured--; true }
                        RemoteKey.Right -> { featured++; true }
                        else -> false
                    }
                },
                onAct = { acted += "hero$it" },
            ),
        ) + rowSizes.mapIndexed { r, n ->
            Zone(
                "row$r", count = { n },
                neighbors = { when (it) { RemoteKey.Up -> listOf(if (r == 0) "hero" else "row${r - 1}"); RemoteKey.Down -> listOf("row${r + 1}"); else -> emptyList() } },
                onAct = { acted += "row$r:$it" },
            )
        },
        start = "hero",
    )

    @Test
    fun startsOnTheFirstHeroButton() {
        val f = home()
        assertTrue(f.isFocused("hero", 0))
    }

    @Test
    fun aRowRemembersItsItemWhenFocusReturns() {
        val f = home()
        f.move(RemoteKey.Down)
        repeat(3) { f.move(RemoteKey.Right) }
        f.move(RemoteKey.Down)
        assertTrue(f.isFocused("row1", 0))
        f.move(RemoteKey.Up)
        assertTrue(f.isFocused("row0", 3))
        assertEquals(3, f.selected("row0"))
    }

    @Test
    fun aRowStopsAtItsLastItem() {
        val f = home(rowSizes = listOf(2))
        f.move(RemoteKey.Down)
        repeat(5) { f.move(RemoteKey.Right) }
        assertTrue(f.isFocused("row0", 1))
        assertFalse(f.move(RemoteKey.Down))
    }

    @Test
    fun heroEdgesChangeTheFeaturedTitleOnlyAtTheEnds() {
        val f = home()
        f.move(RemoteKey.Left)
        assertEquals(-1, featured)
        f.move(RemoteKey.Right)
        assertEquals(-1, featured)
        assertTrue(f.isFocused("hero", 1))
        f.move(RemoteKey.Right)
        f.move(RemoteKey.Right)
        assertEquals(0, featured)
    }

    @Test
    fun aFreshZoneAlwaysEntersAtItsMarkedItem() {
        val f = home()
        f.move(RemoteKey.Up)
        assertTrue(f.isFocused("tabs", 1))
        f.move(RemoteKey.Right)
        f.move(RemoteKey.Down)
        f.move(RemoteKey.Up)
        assertTrue(f.isFocused("tabs", 1))
    }

    @Test
    fun enterActsOnTheFocusedItem() {
        val f = home()
        f.handle(RemoteKey.Down)
        f.handle(RemoteKey.Right)
        f.handle(RemoteKey.Enter)
        assertEquals(listOf("row0:1"), acted)
    }

    @Test
    fun aTrapKeepsFocusInsideAColumnMenu() {
        val f = ZoneFocus(
            listOf(
                Zone("btns", count = { 4 }, neighbors = { if (it == RemoteKey.Down) listOf("eps") else emptyList() }),
                Zone("eps", count = { 6 }),
                Zone("sheet", count = { 4 }, columns = 1, neighbors = { listOf("btns") }),
            ),
            start = "btns",
        )
        f.trap = setOf("sheet")
        f.focus("sheet", 1)
        f.move(RemoteKey.Down)
        f.move(RemoteKey.Down)
        f.move(RemoteKey.Down)
        assertTrue(f.isFocused("sheet", 3))
        f.move(RemoteKey.Left)
        assertTrue(f.isFocused("sheet", 3))
        f.move(RemoteKey.Up)
        assertTrue(f.isFocused("sheet", 2))
    }

    @Test
    fun replacingZonesMovesFocusOffARowThatDisappeared() {
        val f = home(rowSizes = listOf(5, 3))
        f.focus("row1", 2)
        f.setZones(listOf(Zone("hero", count = { 3 }), Zone("row0", count = { 5 })), fallback = "hero")
        assertTrue(f.isFocused("hero", 0))
    }

    @Test
    fun replacingZonesClampsFocusInAShorterRow() {
        val f = home(rowSizes = listOf(5))
        f.focus("row0", 4)
        f.setZones(listOf(Zone("hero", count = { 3 }), Zone("row0", count = { 2 })), fallback = "hero")
        assertTrue(f.isFocused("row0", 1))
    }
}
