package com.velvet.tv.app

import com.velvet.feature.api.ContinueItem
import com.velvet.feature.api.LogoStyle
import com.velvet.feature.api.Title
import com.velvet.feature.api.TitleKind
import com.velvet.feature.api.WatchProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchNextCardTest {
    private fun title(kind: TitleKind, landscape: String) = Title(
        id = "fixture", name = "Fixture", kind = kind, year = "2026", genres = listOf("Drama"), runtimeMinutes = 60,
        ageRating = "12+", synopsis = "A fixture.", badges = emptyList(), poster = "p", landscape = landscape, backdrop = "b",
        logoStyle = LogoStyle.Serif,
    )

    @Test
    fun positionAndDurationFollowFromWhatIsLeft() {
        // Three quarters watched with 15 minutes left is a 60 minute title at minute 45.
        val card = watchNextCard(ContinueItem(title(TitleKind.Movie, "x"), WatchProgress(fraction = 0.75f, remainingMinutes = 15)))
        assertEquals(60 * 60_000L, card.durationMs)
        assertEquals(45 * 60_000L, card.positionMs)
        assertFalse(card.isEpisode)
        assertNull(card.link.season)
        assertNull(card.lastWatchedEpochMs)
    }

    @Test
    fun anEpisodeCardResumesThatEpisode() {
        val card = watchNextCard(ContinueItem(title(TitleKind.Series, "x"), WatchProgress(2, 4, 0.5f, 26)))
        assertTrue(card.isEpisode)
        assertEquals(PlayLink("fixture", 2, 4), card.link)
    }

    @Test
    fun aCardKeepsTheTimeItsTitleWasLastWatched() {
        val card = watchNextCard(ContinueItem(title(TitleKind.Movie, "x"), WatchProgress(fraction = 0.5f, remainingMinutes = 30, lastWatchedEpochMs = 1_700_000_000_000L)))
        assertEquals(1_700_000_000_000L, card.lastWatchedEpochMs)
    }

    @Test
    fun onlyWebArtworkIsHandedToTheLauncher() {
        val progress = WatchProgress(fraction = 0.5f, remainingMinutes = 30)
        assertNull(watchNextCard(ContinueItem(title(TitleKind.Movie, "velvetart://art?scene=sea"), progress)).posterUrl)
        assertEquals(
            "https://example.invalid/still.jpg",
            watchNextCard(ContinueItem(title(TitleKind.Movie, "https://example.invalid/still.jpg"), progress)).posterUrl,
        )
    }

    @Test
    fun anEpisodeKnownOnlyByItsIdKeepsThatIdInItsLink() {
        val progress = WatchProgress(fraction = 0.5f, remainingMinutes = 12, videoId = "kitsu:55:12")
        val card = watchNextCard(ContinueItem(title(TitleKind.Series, "x"), progress))
        assertEquals(PlayLink("fixture", null, null, "kitsu:55:12"), card.link)
        // When season and episode are known they are the link, and the id is not repeated.
        val numbered = watchNextCard(ContinueItem(title(TitleKind.Series, "x"), progress.copy(season = 1, episode = 12)))
        assertEquals(PlayLink("fixture", 1, 12), numbered.link)
    }


    @Test
    fun aTitleOfUnknownLengthGetsACardWithItsPlaceAndNoMadeUpLength() {
        val card = watchNextCard(ContinueItem(title(TitleKind.Movie, "x"), WatchProgress(fraction = 0f, remainingMinutes = null, positionMs = 90_000L)))
        assertEquals(90_000L, card.positionMs)
        assertEquals(0L, card.durationMs)
    }

    @Test
    fun exactSavedPositionAndDurationTakePrecedenceOverRoundedMinutes() {
        val card = watchNextCard(
            ContinueItem(
                title(TitleKind.Movie, "x"),
                WatchProgress(
                    fraction = 0.34f,
                    remainingMinutes = 40,
                    positionMs = 1_234_567L,
                    durationMs = 3_600_000L,
                ),
            ),
        )
        assertEquals(1_234_567L, card.positionMs)
        assertEquals(3_600_000L, card.durationMs)
    }
}
