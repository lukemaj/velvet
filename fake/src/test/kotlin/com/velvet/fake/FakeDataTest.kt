package com.velvet.fake

import com.velvet.feature.api.HomeRow
import com.velvet.feature.api.Section
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FakeDataTest {
    @Test
    fun searchPutsTitleMatchesBeforeTopicMatches() {
        val names = FakeCatalog.search("tide").top.map { it.name }
        assertEquals(listOf("Tidewake", "Saltwater Meridian", "The Ninth Lighthouse", "Sable Harbor"), names)
    }

    @Test
    fun searchWithNoMatchIsEmpty() {
        assertTrue(FakeCatalog.search("zzzz").isEmpty)
    }

    @Test
    fun blankQueryShowsTrending() {
        assertEquals("Hollow Sun", FakeCatalog.search("  ").top.first().name)
    }

    @Test
    fun watchlistToggleUpdatesTheHomeRowAtOnce() = runTest {
        val watch = FakeWatchState(initialWatchlist = setOf("orchard"))
        val home = FakeHome(watch)
        fun List<HomeRow>.watchlist() = filterIsInstance<HomeRow.Posters>().firstOrNull { it.id == "watchlist" }

        assertEquals(listOf("orchard"), home.rows(Section.Home).first().watchlist()?.items?.map { it.id })
        watch.setOnWatchlist("hollow", true)
        assertEquals(listOf("hollow", "orchard"), home.rows(Section.Home).first().watchlist()?.items?.map { it.id })
        watch.setOnWatchlist("hollow", false)
        watch.setOnWatchlist("orchard", false)
        assertEquals(null, home.rows(Section.Home).first().watchlist())
    }

    @Test
    fun watchlistAndWatchedAreIndependentFacts() = runTest {
        val watch = FakeWatchState(initialWatchlist = emptySet())
        watch.setWatched("hollow", true)
        assertFalse("hollow" in watch.watchlist.value)
        assertTrue("hollow" in watch.watched.value)
    }

    @Test
    fun demoLibraryShowsTheChosenCatalogsInsteadOfItsOwnGridsAndGoesBackWhenNoneIsChosen() = runTest {
        val data = fakeVelvetData()
        suspend fun headings() = data.home.rows(Section.Library).first().map { it.heading }
        val catalogs = data.libraryCatalogs.catalogs.first()
        assertTrue(catalogs.none { it.chosen })
        assertEquals(listOf("Continue Watching", "Series", "Movies"), headings())

        data.libraryCatalogs.setChosen(catalogs.first().key, true)
        assertEquals(listOf("Continue Watching", "Downloads · Movies"), headings())
        assertTrue(catalogs.all { FakeCatalog.titlesOf(it).isNotEmpty() == it.available })

        data.libraryCatalogs.setChosen(catalogs.first().key, false)
        assertEquals(listOf("Continue Watching", "Series", "Movies"), headings())
    }

    @Test
    fun playbackResumesOnlyTheEpisodeInProgress() {
        val resumed = FakeCatalog.playback("meridian", 2, 4)!!
        assertEquals(52 * 60_000L, resumed.durationMs)
        assertEquals((52 * 60_000L * 0.41f).toLong(), resumed.startPositionMs)
        assertEquals(0L, FakeCatalog.playback("meridian", 2, 5)!!.startPositionMs)
    }

    @Test
    fun artUriRoundTrips() {
        val spec = ArtSpec("sea", "0b1730,27477a,e08a5b,ffb37a,07101f", 11, 0.7f, 3, 800, 450)
        assertEquals(spec, ArtSpec.parse(spec.toUri().substringAfter('?')))
    }
}
