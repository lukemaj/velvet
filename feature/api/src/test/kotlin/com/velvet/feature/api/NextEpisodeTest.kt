package com.velvet.feature.api

import com.velvet.core.model.StreamSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NextEpisodeTest {
    private fun source(id: String, group: String?) = SourceOption(
        id = id, quality = "4K", dynamicRange = "HDR10", audio = "E-AC-3 5.1", sizeLabel = "1 GB", addonName = "Relay",
        stream = StreamSource.DirectHttp(url = "https://example.invalid/$id", bingeGroup = group),
    )

    @Test
    fun nextEpisodeStaysInSeasonUntilItsLastEpisode() {
        assertEquals(EpisodeRef(2, 5), nextEpisode(EpisodeRef(2, 4), episodesInSeason = 6, seasons = listOf(1, 2, 3)))
    }

    @Test
    fun nextEpisodeCrossesToTheNextSeason() {
        assertEquals(EpisodeRef(3, 1), nextEpisode(EpisodeRef(2, 6), episodesInSeason = 6, seasons = listOf(3, 1, 2)))
    }

    @Test
    fun nextEpisodeEndsAfterTheLastSeason() {
        assertNull(nextEpisode(EpisodeRef(3, 8), episodesInSeason = 8, seasons = listOf(1, 2, 3)))
    }

    @Test
    fun autoplayKeepsTheBingeGroupEvenWhenAnotherSourceIsListedFirst() {
        val previous = source("a", "relay-4k-dv")
        val picked = autoplaySource(previous, listOf(source("x", "harbor-1080"), source("y", "relay-4k-dv")))
        assertEquals("y", picked?.id)
    }

    @Test
    fun autoplayDoesNotGuessWithoutAGroupOrAMatch() {
        assertNull(autoplaySource(source("a", null), listOf(source("x", null))))
        assertNull(autoplaySource(source("a", "relay-4k-dv"), listOf(source("x", "harbor-1080"))))
    }

    @Test
    fun runtimeAndRemainingLabels() {
        assertEquals("52 min", formatRuntime(52))
        assertEquals("2 h 02 min", formatRuntime(122))
        assertEquals("1 h 40 min left", formatRemaining(100))
        assertEquals("9 min left", formatRemaining(9))
    }

    @Test
    fun metaLineLeavesOutWhatATitleDoesNotHave() {
        val bare = Title(id = "movie:x", name = "Fixture", kind = TitleKind.Movie)
        assertEquals("Movie", bare.metaLine(null))
        assertEquals("Movie", bare.metaLine("  "))
        val full = bare.copy(genres = listOf("Sci-Fi", "Adventure"))
        assertEquals("Movie · Sci-Fi · Adventure · 2 h 24 min", full.metaLine(formatRuntime(144)))
    }
}
