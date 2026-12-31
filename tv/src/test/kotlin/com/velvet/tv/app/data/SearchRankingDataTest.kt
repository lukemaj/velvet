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
    fun titlesWhosePosterIsMissingComeAfterEveryTitleWithOne() = runTest {
        val f = Fixture(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        f.searchAnswer = listOf(
            MetaPreview("tt7400001", "movie", "Quest", poster = "https://posters.test/fan1"),
            MetaPreview("tt7400002", "movie", "Quest Begins", poster = "https://posters.test/fan2"),
            MetaPreview("tt7400003", "movie", "Quest Returns", poster = "https://posters.test/real1"),
            MetaPreview("tt7400004", "movie", "Another Tale", poster = "https://posters.test/real2"),
        )
        f.missingImages += listOf("https://posters.test/fan1", "https://posters.test/fan2")
        val found = f.real.data.search.search("quest").last()
        assertEquals(
            listOf("tt7400003", "tt7400004", "tt7400001", "tt7400002").map { ContentKey("movie", it).titleId },
            (found.top + found.more).map { it.id },
        )
        assertEquals("voice picks by the name ranking, not the card order", "Quest", found.matchedNames.first())
    }

    @Test
    fun aTitleWithNoPosterAtAllComesAfterEveryTitleWithOne() = runTest {
        val f = Fixture(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        f.searchAnswer = listOf(
            MetaPreview("velvettest:1", "movie", "Quest", poster = null),
            MetaPreview("tt7400003", "movie", "Quest Returns", poster = "https://posters.test/real1"),
        )
        val found = f.real.data.search.search("quest").last()
        assertEquals(listOf(ContentKey("movie", "tt7400003").titleId, ContentKey("movie", "velvettest:1").titleId), (found.top + found.more).map { it.id })
    }

    @Test
    fun aStalledPosterCheckDoesNotHoldBackALaterCatalogsResults() = runTest {
        val f = Fixture(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val first = MetaPreview("tt7400001", "movie", "Quest", poster = "https://posters.test/slow")
        val second = MetaPreview("tt7400003", "movie", "Quest Returns", poster = "https://posters.test/real1")
        f.searchSnapshots = listOf(listOf(first), listOf(first, second))
        f.stalledImages += "https://posters.test/slow"
        val arrived = mutableListOf<Long>()
        f.real.data.search.search("quest").collect { if ((it.top + it.more).size == 2) arrived += testScheduler.currentTime }
        assertEquals("the second catalog results show as they arrive", 0L, arrived.first())
    }

    @Test
    fun posterChecksThatCannotTellLeaveTheRankingAlone() = runTest {
        val f = Fixture(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        f.searchAnswer = listOf(
            MetaPreview("tt7400001", "movie", "Quest", poster = "https://posters.test/fan1"),
            MetaPreview("tt7400004", "movie", "Another Tale", poster = "https://posters.test/real2"),
        )
        f.posterChecksFail = true
        val found = f.real.data.search.search("quest").last()
        assertEquals(listOf("tt7400001", "tt7400004").map { ContentKey("movie", it).titleId }, (found.top + found.more).map { it.id })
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
    fun theCardAndItsDetailsShowTheSameVersionWhicheverCatalogAnsweredFirst() = runTest {
        val f = Fixture(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        f.noDetails = true
        f.searchSnapshots = listOf(
            listOf(MetaPreview("tt7200001", "movie", "Second Catalog Name")),
            listOf(MetaPreview("tt7200001", "movie", "First Catalog Name")),
        )
        val shown = f.real.data.search.search("name").last().top.single()
        assertEquals(shown.name, f.real.data.titles.details(shown.id)?.title?.name)
    }

    @Test
    fun aSeriesAndAShowWithOneIdShowOneVersionOnTheCardAndInDetails() = runTest {
        val f = Fixture(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        f.noDetails = true
        f.searchSnapshots = listOf(listOf(MetaPreview("tt7300001", "series", "Series Name"), MetaPreview("tt7300001", "show", "Show Name")))
        val shown = f.real.data.search.search("name").last().let { it.top + it.more }.single()
        assertEquals(shown.name, f.real.data.titles.details(shown.id)?.title?.name)
    }

    @Test
    fun aLaterSearchNeverReplacesThePreviewAnEarlierCardOpens() = runTest {
        val f = Fixture(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        f.noDetails = true
        f.searchSnapshots = listOf(listOf(MetaPreview("tt7400001", "movie", "Name From Before")))
        val first = f.real.data.search.search("name").last().top.single()
        f.searchSnapshots = listOf(listOf(MetaPreview("tt7400001", "movie", "Another Catalog's Name")))
        val again = f.real.data.search.search("name").last().top.single()
        assertEquals("Name From Before", again.name)
        assertEquals("Name From Before", f.real.data.titles.details(first.id)?.title?.name)
    }

    @Test
    fun rankingAndSuggestionsUseTheMatchedNameWhicheverCatalogAnsweredFirst() = runTest {
        val exact = MetaPreview("tt7500001", "movie", "Moon Harbor")
        val sequel = MetaPreview("tt7500002", "movie", "Moon Harbor Returns")
        val otherName = MetaPreview("tt7500001", "movie", "Port of Dreams") // the second catalog's name for the same title
        for (secondAnswersFirst in listOf(false, true)) {
            val f = Fixture(backgroundScope, UnconfinedTestDispatcher(testScheduler))
            f.searchSnapshots = if (secondAnswersFirst) listOf(listOf(otherName), listOf(exact, sequel)) else listOf(listOf(exact, sequel), listOf(exact, sequel))
            val found = f.real.data.search.search("moon harbor").last()
            assertEquals("second answers first: $secondAnswersFirst", listOf("Moon Harbor", "Moon Harbor Returns"), found.matchedNames)
            assertEquals(listOf(ContentKey("movie", "tt7500001").titleId, ContentKey("movie", "tt7500002").titleId), found.top.map { it.id })
        }
    }
}
