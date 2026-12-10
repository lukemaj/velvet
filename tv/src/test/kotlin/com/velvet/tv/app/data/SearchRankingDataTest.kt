package com.velvet.tv.app.data

import com.velvet.core.model.LibraryItemState
import com.velvet.core.model.MetaPreview
import com.velvet.core.model.StremioLibraryItem
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SearchRankingDataTest {
    @Test
    fun aTitleOnlyInContinueWatchingRanksAheadOfAnEquallyNamedOne() = runTest {
        val f = Fixture(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        f.searchAnswer = listOf(MetaPreview("tt7100001", "movie", "Heat"), MetaPreview("tt7100002", "movie", "Heat"))
        // Watched once but never added to the library: Continue Watching holds it, the library does not.
        f.library.continuing.value = listOf(
            StremioLibraryItem(
                id = "tt7100002", name = "Heat", type = "movie", removed = true, temp = true, mtimeEpochMs = 5L,
                state = LibraryItemState(timeOffsetMs = 90_000L, durationMs = 6_000_000L),
            ),
        )
        val found = f.real.data.search.search("heat").last()
        assertEquals(
            listOf(ContentKey("movie", "tt7100002").titleId, ContentKey("movie", "tt7100001").titleId),
            found.top.map { it.id },
        )
    }

    @Test
    fun aSearchNoAddonAnswersEndsWithNoResultsForThatQuery() = runTest {
        val f = Fixture(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        f.searchAnswer = emptyList()
        val found = f.real.data.search.search("nothing").last()
        assertEquals("nothing", found.query)
        assertEquals(true, found.isEmpty)
    }

    @Test
    fun aSlowLibraryReadNeitherHoldsBackResultsNorDropsAContinueWatchingPrior() = runTest {
        val f = Fixture(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        f.library.arrives.value = false // the library read never finishes
        f.searchAnswer = listOf(MetaPreview("tt7100001", "movie", "Heat"), MetaPreview("tt7100002", "movie", "Heat"))
        f.library.continuing.value = listOf(
            StremioLibraryItem(
                id = "tt7100002", name = "Heat", type = "movie", removed = true, temp = true, mtimeEpochMs = 5L,
                state = LibraryItemState(timeOffsetMs = 90_000L, durationMs = 6_000_000L),
            ),
        )
        val shownAt = mutableListOf<Long>()
        val emitted = f.real.data.search.search("heat").onEach { shownAt += testScheduler.currentTime }.toList()
        assertTrue("results showed at ${shownAt.first()} ms, before the library read gave up", shownAt.first() < 500L)
        assertEquals(ContentKey("movie", "tt7100002").titleId, emitted.last().top.first().id)
    }

    @Test
    fun detailsFallsBackOnTheVersionOfATitleTheResultsShow() = runTest {
        val f = Fixture(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        f.noDetails = true
        // The second installed catalog answers first; the first installed catalog's version wins in the end.
        f.searchSnapshots = listOf(
            listOf(MetaPreview("tt7200001", "movie", "Second Catalog Name")),
            listOf(MetaPreview("tt7200001", "movie", "First Catalog Name")),
        )
        val shown = f.real.data.search.search("name").last().top.single()
        assertEquals("First Catalog Name", shown.name)
        assertEquals("First Catalog Name", f.real.data.titles.details(shown.id)?.title?.name)
    }
}
