package com.velvet.feature.account

import com.velvet.feature.api.LibraryCatalog
import com.velvet.feature.api.LibraryCatalogsRepository
import com.velvet.ui.RemoteKey
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** Settings' Library page, driven with the remote. */
@OptIn(ExperimentalCoroutinesApi::class)
class LibraryCatalogsStateTest {
    private val all = MutableStateFlow<List<LibraryCatalog>?>(null)
    private val repository = object : LibraryCatalogsRepository {
        override val catalogs = all.filterNotNull()
        override fun setChosen(key: String, chosen: Boolean) =
            all.update { list -> list?.map { if (it.key == key) it.copy(chosen = chosen) else it } }
    }
    private val three = listOf(
        LibraryCatalog("a", "Films · Movies", "Shelf"), LibraryCatalog("b", "Shows · Series", "Shelf"), LibraryCatalog("c", "Films · Movies", "Other"),
    )

    @Test
    fun okSwitchesTheFocusedCatalogOnAndOffAndLeavesTheOthers() = runTest {
        val state = LibraryCatalogsState(repository, backgroundScope)
        runCurrent()
        assertNull("still loading", state.catalogs)
        all.value = three
        runCurrent()
        assertEquals(
            listOf("Films · Movies|Shelf|Off", "Shows · Series|Shelf|Off", "Films · Movies|Other|Off"),
            state.rows.map { "${it.label}|${it.value}|${it.action}" },
        )

        state.onRemoteKey(RemoteKey.Down)
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertEquals(listOf("Off", "On", "Off"), state.rows.map { it.action })
        assertEquals("focus stays on the row", 1, state.focus.index)

        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertEquals(listOf("Off", "Off", "Off"), state.rows.map { it.action })
        assertFalse("Back leaves the page", state.onRemoteKey(RemoteKey.Back))
    }

    @Test
    fun aCatalogLibraryCannotShowSaysSoAndOkLeavesItOff() = runTest {
        all.value = listOf(LibraryCatalog("s", "Find · Movies", "Shelf", available = false))
        val state = LibraryCatalogsState(repository, backgroundScope)
        runCurrent()
        assertEquals("Unavailable", state.rows.single().action)
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertFalse(all.value!!.single().chosen)
        assertEquals("Unavailable", state.rows.single().action)
    }

    @Test
    fun whenAnAddonGoesAwayFocusMovesOntoTheLastCatalogLeft() = runTest {
        all.value = three
        val state = LibraryCatalogsState(repository, backgroundScope)
        runCurrent()
        repeat(2) { state.onRemoteKey(RemoteKey.Down) }
        all.value = three.take(1)
        runCurrent()
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertEquals(listOf("On"), state.rows.map { it.action })
    }
}
