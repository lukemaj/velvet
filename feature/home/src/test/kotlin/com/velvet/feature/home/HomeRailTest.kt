package com.velvet.feature.home

import com.velvet.feature.api.*
import com.velvet.ui.RemoteKey
import com.velvet.ui.TABS_ZONE
import com.velvet.ui.Tab
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The side rail, Back, and the Library's wrapping grids, driven by remote keys over stand-in rows. */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeRailTest {
    private fun titles(prefix: String, n: Int) = (1..n).map { Title("$prefix:$it", "$prefix $it", TitleKind.Movie) }

    // Continue Watching, ten series (a full line of eight and a line of two), three movies.
    private val library = listOf(
        HomeRow.Posters("continue", "Continue Watching", titles("cw", 4)),
        HomeRow.Grid("library:series", "Series", titles("series", 10)),
        HomeRow.Grid("library:movie", "Movies", titles("movie", 3)),
    )
    private val opened = mutableListOf<Tab>()

    private fun state(scope: kotlinx.coroutines.CoroutineScope, section: Section = Section.Library) = HomeState(
        VelvetData(
            home = object : HomeRepository {
                override val featured: Flow<List<Title>> = flowOf(emptyList())
                override fun rows(section: Section): Flow<List<HomeRow>> = flowOf(library)
            },
            watchState = object : WatchStateRepository {
                override val watchlist: StateFlow<Set<String>> = MutableStateFlow(emptySet())
                override val watched: StateFlow<Set<String>> = MutableStateFlow(emptySet())
                override suspend fun setOnWatchlist(titleId: String, on: Boolean) = WriteOutcome.Saved
                override suspend fun setWatched(titleId: String, watched: Boolean) = WriteOutcome.Saved
            },
            titles = object : TitleRepository {
                override suspend fun details(titleId: String): TitleDetails? = null
                override suspend fun episodes(titleId: String, season: Int): List<Episode> = emptyList()
                override suspend fun sources(titleId: String, season: Int?, episode: Int?): List<SourceOption> = emptyList()
                override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem? = null
                override fun watch(titleId: String): Flow<TitleWatch> = flowOf(TitleWatch())
            },
            search = object : SearchRepository {
                override suspend fun trending() = SearchResults("", emptyList(), emptyList())
                override fun search(query: String) = flowOf(SearchResults(query, emptyList(), emptyList()))
            },
        ),
        object : HomeNavigator {
            override fun openDetails(titleId: String) = Unit
            override fun play(title: Title) = Unit
            override fun openTab(tab: Tab) { opened += tab }
            override fun message(text: String) = Unit
        },
        scope, section,
    )

    private fun HomeState.at(): Pair<String, Int> = focus.zoneId to focus.index
    private fun HomeState.press(vararg keys: RemoteKey) = keys.forEach { onRemoteKey(it) }

    @Test
    fun aGridWrapsIntoLinesOfEightAndOnlyItsFirstLineHasAHeading() = runTest {
        val state = state(backgroundScope)
        runCurrent()
        assertEquals(listOf("continue", "library:series", "library:series#1", "library:movie"), state.rows.map { it.id })
        assertEquals(listOf("Continue Watching", "Series", "", "Movies"), state.rows.map { it.heading })
        assertEquals(listOf(4, 8, 2, 3), state.rows.map { it.size })
    }

    @Test
    fun upAndDownInsideTheGridsKeepTheColumn() = runTest {
        val state = state(backgroundScope)
        runCurrent()
        state.press(RemoteKey.Down, RemoteKey.Right) // Series, second poster
        assertEquals(rowZone("library:series") to 1, state.at())
        state.press(RemoteKey.Down)
        assertEquals("same column on the grid's next line", rowZone("library:series#1") to 1, state.at())
        state.press(RemoteKey.Down)
        assertEquals("and on into the Movies grid", rowZone("library:movie") to 1, state.at())
        state.press(RemoteKey.Up, RemoteKey.Up, RemoteKey.Right, RemoteKey.Right, RemoteKey.Right, RemoteKey.Right, RemoteKey.Right)
        assertEquals(rowZone("library:series") to 6, state.at())
        state.press(RemoteKey.Down)
        assertEquals("a short line takes its last poster", rowZone("library:series#1") to 1, state.at())
    }

    @Test
    fun leftAtTheFirstPosterOpensTheRailAndRightComesBack() = runTest {
        val state = state(backgroundScope)
        runCurrent()
        state.press(RemoteKey.Down, RemoteKey.Down, RemoteKey.Right)
        assertEquals(rowZone("library:series#1") to 1, state.at())
        state.press(RemoteKey.Left)
        assertEquals("one Left walks the row", rowZone("library:series#1") to 0, state.at())
        state.press(RemoteKey.Left)
        assertEquals("the rail opens on the active tab", TABS_ZONE to Tab.Library.ordinal, state.at())
        assertEquals("the page stays on the row focus left", 2, state.focusedRow)
        state.press(RemoteKey.Right)
        assertEquals(rowZone("library:series#1") to 0, state.at())
    }

    @Test
    fun backGoesToTheStartOfTheRowThenToTheRailThenLeaves() = runTest {
        val state = state(backgroundScope)
        runCurrent()
        state.press(RemoteKey.Right, RemoteKey.Right, RemoteKey.Right)
        assertEquals(rowZone("continue") to 3, state.at())
        assertTrue(state.onRemoteKey(RemoteKey.Back))
        assertEquals(rowZone("continue") to 0, state.at())
        assertTrue(state.onRemoteKey(RemoteKey.Back))
        assertEquals(TABS_ZONE, state.focus.zoneId)
        assertFalse("Back on the rail is the screen's own Back", state.onRemoteKey(RemoteKey.Back))
    }

    @Test
    fun okOnTheRailOpensAnotherTabOrReturnsFromTheActiveOne() = runTest {
        val state = state(backgroundScope)
        runCurrent()
        state.press(RemoteKey.Back)
        assertEquals(TABS_ZONE to Tab.Library.ordinal, state.at())
        state.press(RemoteKey.Enter)
        assertEquals(emptyList<Tab>(), opened)
        assertEquals(rowZone("continue") to 0, state.at())
        state.press(RemoteKey.Back, RemoteKey.Up, RemoteKey.Up, RemoteKey.Enter)
        assertEquals(listOf(Tab.Movies), opened)
    }
}
