package com.velvet.tv.app.data

import com.velvet.core.model.CatalogRef
import com.velvet.core.model.LibraryItemState
import com.velvet.core.model.MetaPreview
import com.velvet.core.model.StremioLibraryItem
import com.velvet.feature.api.HomeRow
import com.velvet.feature.api.LibraryCatalog
import com.velvet.feature.api.Section
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Library with and without addon catalogs chosen in Settings. */
@OptIn(ExperimentalCoroutinesApi::class)
class LibraryCatalogsTest {
    /** Stands in for an addon address, which can hold credentials. */
    private val secretUrl = "addon-address-with-secret-token"
    private val films = CatalogRef("shelf", "Shelf", secretUrl, "movie", "films", "Films")
    private val shows = CatalogRef("shelf", "Shelf", secretUrl, "show", "shows", "Shows")
    private val otherFilms = films.copy(transportUrl = "other-addon-address", addonName = "Other")

    private fun movies(range: IntRange) = range.map { MetaPreview(id = "tt%07d".format(it), type = "movie", name = "Film $it") }

    private fun TestScope.fixture(choices: LibraryCatalogChoices = InMemoryLibraryCatalogChoices()): Fixture {
        val f = Fixture(backgroundScope, UnconfinedTestDispatcher(testScheduler), libraryChoices = choices)
        f.catalogRefs.value = listOf(films, shows, otherFilms)
        f.library.continuing.value = listOf(
            StremioLibraryItem(id = "tt9000001", name = "Orbital Horizon", type = "movie", mtimeEpochMs = 1L, state = LibraryItemState(timeOffsetMs = 1_000L, durationMs = 9_000L)),
        )
        return f
    }

    private fun TestScope.library(f: Fixture): List<List<HomeRow>> {
        val shown = mutableListOf<List<HomeRow>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { f.real.data.home.rows(Section.Library).collect { shown += it } }
        runCurrent()
        return shown
    }

    private suspend fun Fixture.choose(ref: CatalogRef, on: Boolean = true) {
        val listed = real.data.libraryCatalogs.catalogs.first { it.isNotEmpty() }
        real.data.libraryCatalogs.setChosen(listed.single { it.heading.startsWith(ref.name) && it.addonName == ref.addonName }.key, on)
    }

    private fun List<HomeRow>.headings() = map { it.heading }
    private fun List<HomeRow>.grid(heading: String) = filterIsInstance<HomeRow.Grid>().single { it.heading == heading }.items.map { it.id }

    @Test
    fun settingsListsEveryMovieAndSeriesCatalogWithoutTheAddonsAddress() = runTest {
        val f = fixture()
        f.catalogRefs.value = listOf(films, shows, otherFilms, films.copy(type = "channel"))
        f.choose(otherFilms)
        val listed = f.real.data.libraryCatalogs.catalogs.first { it.isNotEmpty() }
        assertEquals(
            listOf(LibraryCatalog("", "Films · Movies", "Shelf"), LibraryCatalog("", "Shows · Series", "Shelf"), LibraryCatalog("", "Films · Movies", "Other", chosen = true)),
            listed.map { it.copy(key = "") },
        )
        assertEquals(3, listed.map { it.key }.toSet().size)
        assertTrue(listed.none { "address" in it.key || "secret-token" in it.key })
    }

    @Test
    fun aCatalogLibraryCannotBrowseIsListedAsUnavailableAndAnEarlierChoiceOfItDoesNotEmptyLibrary() = runTest {
        val f = fixture()
        f.catalogPages = { _, skip -> if (skip > 0) emptyList() else movies(1..2) }
        f.choose(films)
        val shown = library(f)
        assertEquals(listOf("Continue Watching", "Films · Movies", "4K Reference Cinema"), shown.last().headings())

        // The addon's update makes the chosen catalog need a search.
        f.catalogRefs.value = listOf(films.copy(requiredExtras = setOf("search")), shows)
        runCurrent()
        val listed = f.real.data.libraryCatalogs.catalogs.first { it.isNotEmpty() }
        assertEquals(listOf("Films · Movies" to false, "Shows · Series" to true), listed.map { it.heading to it.available })
        assertTrue(listed.none { it.chosen })
        assertEquals(listOf("Continue Watching", "Movies", "4K Reference Cinema"), shown.last().headings())
    }

    @Test
    fun withNoneChosenLibraryShowsTheStremioLibraryAndDoesNotWaitForTheCatalogs() = runTest {
        val f = fixture()
        f.catalogsArrived.value = false
        assertEquals(listOf("Continue Watching", "Movies", "4K Reference Cinema"), library(f).last().headings())
    }

    @Test
    fun chosenCatalogsReplaceTheStremioLibraryAndTurningThemOffBringsItBack() = runTest {
        val f = fixture()
        f.catalogPages = { ref, skip -> if (skip > 0) emptyList() else if (ref == films) movies(1..3) else listOf(MetaPreview("tt0000900", "show", "A Show")) }
        val shown = library(f)
        // Chosen last to first; Library keeps the addons' order.
        f.choose(shows)
        f.choose(films)
        runCurrent()
        assertEquals(listOf("Continue Watching", "Films · Movies", "Shows · Series", "4K Reference Cinema"), shown.last().headings())
        assertEquals(listOf("movie:tt0000001", "movie:tt0000002", "movie:tt0000003"), shown.last().grid("Films · Movies"))
        assertEquals(listOf("series:tt0000900"), shown.last().grid("Shows · Series"))

        f.choose(shows, on = false)
        f.choose(films, on = false)
        runCurrent()
        assertEquals(listOf("Continue Watching", "Movies", "4K Reference Cinema"), shown.last().headings())
    }

    @Test
    fun watchedMarksOfCatalogTitlesComeFromTheStremioLibrary() = runTest {
        val f = fixture()
        f.catalogPages = { _, skip -> if (skip > 0) emptyList() else movies(1..2) }
        f.library.alsoInLibrary.value = listOf(StremioLibraryItem(id = "tt0000002", name = "Film 2", type = "movie", mtimeEpochMs = 1L, state = LibraryItemState(flaggedWatched = 1, timesWatched = 1)))
        f.choose(films)
        val ids = library(f).last().grid("Films · Movies")
        assertEquals(listOf("movie:tt0000002"), ids.filter { it in f.real.data.watchState.watched.value })
    }

    @Test
    fun aGridHoldsEveryPageOnceAndShowsTheFirstWhileTheNextIsOnItsWay() = runTest {
        val f = fixture()
        val asked = mutableListOf<Int>()
        val second = CompletableDeferred<Unit>()
        f.catalogPages = { _, skip ->
            asked += skip
            if (skip == 100) second.await()
            // The second page repeats a title of the first, as when the addon's list moved between the two.
            when (skip) { 0 -> movies(1..100); 100 -> movies(100..149); else -> emptyList() }
        }
        f.choose(films)
        val shown = library(f)
        assertEquals(100, shown.last().grid("Films · Movies").size)
        second.complete(Unit)
        runCurrent()
        assertEquals(movies(1..149).map { "movie:${it.id}" }, shown.last().grid("Films · Movies"))
        assertEquals(listOf(0, 100, 150), asked)
    }

    @Test
    fun pagingStopsAtTheBoundAndAtAnAddonThatIgnoresSkip() = runTest {
        val f = fixture()
        val asked = mutableListOf<String>()
        f.catalogPages = { ref, skip ->
            asked += "${ref.addonName} $skip"
            if (ref == films) movies(skip + 1..skip + 300) else movies(1..30)
        }
        f.choose(films)
        f.choose(otherFilms)
        val rows = library(f).last().filterIsInstance<HomeRow.Grid>()
        assertEquals(listOf(1_000, 30), rows.map { it.items.size })
        assertEquals(listOf("Shelf 0", "Shelf 300", "Shelf 600", "Shelf 900"), asked.filter { it.startsWith("Shelf") })
        assertEquals(listOf("Other 0", "Other 30"), asked.filter { it.startsWith("Other") })
    }

    @Test
    fun allChosenCatalogsTogetherStayWithinLibrarysBound() {
        assertEquals(listOf(1_000, 1_000, 750, 100), listOf(1, 3, 4, 30).map(::titlesPerLibraryCatalog))
    }

    @Test
    fun aFailingCatalogDropsOutAndALaterFailingPageKeepsWhatArrived() = runTest {
        val f = fixture()
        f.catalogPages = { ref, skip ->
            if (ref == shows || skip > 0) throw java.io.IOException("offline")
            movies(1..40)
        }
        f.choose(films)
        f.choose(shows)
        val last = library(f).last()
        assertEquals(listOf("Continue Watching", "Films · Movies", "4K Reference Cinema"), last.headings())
        assertEquals(40, last.grid("Films · Movies").size)

        // Every chosen catalog fails: still no Stremio library in its place.
        f.catalogPages = { _, _ -> throw java.io.IOException("offline") }
        assertEquals(listOf("Continue Watching", "4K Reference Cinema"), library(f).last().headings())
    }

    @Test
    fun aCatalogRemovedFromTheAccountDropsOutAndWithNoneLeftTheStremioLibraryIsBack() = runTest {
        val f = fixture()
        f.catalogPages = { ref, skip -> if (skip > 0) emptyList() else if (ref == films) movies(1..2) else movies(5..6) }
        f.choose(films)
        f.choose(otherFilms)
        val shown = library(f)
        f.catalogRefs.value = listOf(shows, otherFilms)
        runCurrent()
        assertEquals(listOf("movie:tt0000005", "movie:tt0000006"), shown.last().filterIsInstance<HomeRow.Grid>().single().items.map { it.id })
        f.catalogRefs.value = listOf(shows)
        runCurrent()
        assertEquals(listOf("Continue Watching", "Movies", "4K Reference Cinema"), shown.last().headings())
        assertFalse(f.real.data.libraryCatalogs.catalogs.first { it.isNotEmpty() }.any { it.chosen })
    }
}
