package com.velvet.tv.app.data

import com.velvet.core.model.LibraryItemState
import com.velvet.core.model.MetaPreview
import com.velvet.core.model.StremioLibraryItem
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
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
}
