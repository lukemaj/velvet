package com.velvet.feature.api

import com.velvet.core.model.StreamSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NextEpisodeTest {
    private fun source(id: String, group: String?) = SourceOption(
        id = id, quality = "4K", dynamicRange = "HDR10", audio = "E-AC-3 5.1", sizeBytes = parseSizeBytes("1 GB"), addonName = "Relay",
        stream = StreamSource.DirectHttp(url = "https://example.invalid/$id", bingeGroup = group),
    )

    @Test
    fun theNextEpisodeIsTheNextNumberThatExists() {
        assertEquals(EpisodeRef(2, 5), nextInSeason(EpisodeRef(2, 4), listOf(1, 2, 3, 4, 5, 6)))
        // Episode 5 is missing from the season: 6 follows 4.
        assertEquals(EpisodeRef(2, 6), nextInSeason(EpisodeRef(2, 4), listOf(6, 1, 2, 4)))
        assertNull(nextInSeason(EpisodeRef(2, 6), listOf(1, 2, 4, 6)))
    }

    @Test
    fun theNextSeasonIsTheNextNumberedOneAndStartsAtItsLowestEpisode() {
        assertEquals(3, seasonAfter(EpisodeRef(1, 9), listOf(3, 1, 0)))
        assertNull(seasonAfter(EpisodeRef(3, 8), listOf(0, 1, 3)))
        // Specials never follow the last numbered season.
        assertNull(seasonAfter(EpisodeRef(0, 2), listOf(0)))
        assertEquals(EpisodeRef(3, 2), firstEpisodeOf(3, listOf(4, 2, 3)))
        assertNull(firstEpisodeOf(3, emptyList()))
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
    fun autoplayRanksSameBingeGroupCandidatesByOriginalLanguageBeforeTakingFirst() {
        val previous = source("ep1", "anime-pack")
        val rusDubSameGroup = source("ep2-rus", "anime-pack").copy(languages = setOf("ru"))
        val unmarkedSameGroup = source("ep2-unmarked", "anime-pack")
        val jpnSameGroup = source("ep2-jpn", "anime-pack").copy(languages = setOf("ja"))
        val jpnOtherGroup = source("ep2-other", "other-pack").copy(languages = setOf("ja"))

        assertEquals(
            "Japanese candidate in same binge group beats earlier Russian dub and unmarked",
            "ep2-jpn",
            autoplaySource(previous, listOf(jpnOtherGroup, rusDubSameGroup, unmarkedSameGroup, jpnSameGroup), originalLanguage = "ja")?.id,
        )
        assertEquals(
            "without Japanese candidate, unmarked in same group beats Russian dub",
            "ep2-unmarked",
            autoplaySource(previous, listOf(rusDubSameGroup, unmarkedSameGroup), originalLanguage = "ja")?.id,
        )
        assertEquals(
            "unknown originalLanguage preserves first match in binge group",
            "ep2-rus",
            autoplaySource(previous, listOf(rusDubSameGroup, jpnSameGroup), originalLanguage = null)?.id,
        )
    }

    @Test
    fun autoplayPrefersOriginalLanguageToPlayabilityGates() {
        fun torrent(
            id: String,
            group: String?,
            size: String = "4 GB",
            seeders: Int? = null,
            languages: Set<String> = emptySet(),
        ) = SourceOption(
            id = id,
            quality = "1080p",
            dynamicRange = "",
            audio = "E-AC-3 5.1",
            sizeBytes = parseSizeBytes(size),
            addonName = "Relay",
            stream = StreamSource.RemoteTorrent(
                infoHash = "0000000000000000000000000000000000000000",
                fileIdx = 0,
                bingeGroup = group,
            ),
            bingeGroup = group,
            seeders = seeders,
            languages = languages,
        )

        val previous = torrent("ep1", "anime-pack", seeders = 50, languages = setOf("ja"))

        // Original language wins even when the torrent is poorly seeded.
        val jpnDead = torrent("ep2-jpn-dead", "anime-pack", seeders = 1, languages = setOf("ja"))
        val unmarkedHealthy = torrent("ep2-unmarked", "anime-pack", seeders = 50)
        val rusHealthy = torrent("ep2-rus", "anime-pack", seeders = 50, languages = setOf("ru"))
        assertEquals(
            "original language beats a healthy unmarked torrent",
            "ep2-jpn-dead",
            autoplaySource(previous, listOf(jpnDead, unmarkedHealthy), originalLanguage = "ja")?.id,
        )
        assertEquals(
            "original language beats a healthy dub",
            "ep2-jpn-dead",
            autoplaySource(previous, listOf(jpnDead, rusHealthy), originalLanguage = "ja")?.id,
        )

        // Original language wins even when its bitrate exceeds the cap.
        val episodeRuntimeMs = 50 * 60_000L
        val jpnOverCap = torrent("ep2-jpn-overcap", "anime-pack", size = "30 GB", seeders = 50, languages = setOf("ja"))
        val withinCap = torrent("ep2-within-cap", "anime-pack", size = "4 GB", seeders = 50)
        assertEquals(
            "original language beats an unmarked torrent within the cap",
            "ep2-jpn-overcap",
            autoplaySource(previous, listOf(jpnOverCap, withinCap), runtimeMs = episodeRuntimeMs, originalLanguage = "ja")?.id,
        )

        assertEquals(
            "original language beats a dub within the bitrate cap",
            "ep2-jpn-overcap",
            autoplaySource(previous, listOf(rusHealthy, jpnOverCap), runtimeMs = episodeRuntimeMs, originalLanguage = "ja")?.id,
        )
        assertEquals(
            "unknown original language retains the seeding preference",
            "ep2-rus",
            autoplaySource(previous, listOf(jpnDead, rusHealthy), originalLanguage = null)?.id,
        )
        assertEquals(
            "unknown original language retains the bitrate preference",
            "ep2-rus",
            autoplaySource(previous, listOf(jpnOverCap, rusHealthy), runtimeMs = episodeRuntimeMs, originalLanguage = null)?.id,
        )

        // When both pass playability gates, original language still wins.
        val jpnHealthy = torrent("ep2-jpn-healthy", "anime-pack", size = "4 GB", seeders = 10, languages = setOf("ja"))
        assertEquals(
            "healthy within-cap Japanese torrent beats healthy unmarked torrent",
            "ep2-jpn-healthy",
            autoplaySource(previous, listOf(withinCap, jpnHealthy), runtimeMs = episodeRuntimeMs, originalLanguage = "ja")?.id,
        )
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
