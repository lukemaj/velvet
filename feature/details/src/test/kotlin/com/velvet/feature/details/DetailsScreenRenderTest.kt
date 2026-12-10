package com.velvet.feature.details

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import com.velvet.feature.api.Episode
import com.velvet.feature.api.HomeRepository
import com.velvet.feature.api.HomeRow
import com.velvet.feature.api.LogoStyle
import com.velvet.feature.api.SearchRepository
import com.velvet.feature.api.SearchResults
import com.velvet.feature.api.Section
import com.velvet.feature.api.Title
import com.velvet.feature.api.TitleDetails
import com.velvet.feature.api.TitleKind
import com.velvet.feature.api.TitleRatings
import com.velvet.feature.api.TitleRepository
import com.velvet.feature.api.TitleWatch
import com.velvet.feature.api.VelvetData
import com.velvet.feature.api.WatchStateRepository
import com.velvet.feature.api.WriteOutcome
import com.velvet.ui.KeyTarget
import com.velvet.ui.px
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 1080p Robolectric Compose render tests verifying that Details Hero (with all five rating chips
 * and a multi-line synopsis) stays completely above [BottomRow] and its overhanging Season pill
 * for both short titles and long 2-line text-fallback titles.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-xhdpi")
class DetailsScreenRenderTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val allFiveRatings = TitleRatings(
        trakt = "8.7",
        traktVotes = 63034,
        rtCritics = 83,
        rtAudience = 85,
        imdb = "8.7",
        metacritic = 73,
    )

    // Explicit line breaks force real multi-line layout under Robolectric (whose glyph advance is ~0.5dp).
    private val multiLineSynopsis =
        "Line one of the synopsis sets the world.\n" +
            "Line two introduces the central conflict.\n" +
            "Line three raises the stakes for the protagonist.\n" +
            "Line four ensures maxLines is actually exercised."

    @Test
    fun shortTitleWithRatingsStaysAboveBottomRowAt1080p() {
        val shortSeries = Title(
            id = "series:short",
            name = "Dark",
            kind = TitleKind.Series,
            year = "2017",
            genres = listOf("Sci-Fi", "Mystery"),
            ageRating = "TV-MA",
            badges = listOf("4K", "Dolby Vision"),
            synopsis = multiLineSynopsis,
            ratings = allFiveRatings,
            logoUrl = null,
            logoStyle = LogoStyle.Serif,
        )
        assertDetailsLayoutNoOverlap(shortSeries, "short series title")
    }

    @Test
    fun longTwoLineTextFallbackTitleWithRatingsStaysAboveBottomRowAt1080p() {
        val longSeries = Title(
            id = "series:long",
            name = "The Lord of the Rings:\nThe Rings of Power",
            kind = TitleKind.Series,
            year = "2022",
            genres = listOf("Fantasy", "Adventure"),
            ageRating = "TV-14",
            badges = listOf("4K", "HDR"),
            synopsis = multiLineSynopsis,
            ratings = allFiveRatings,
            logoUrl = null,
            logoStyle = LogoStyle.Condensed,
        )
        assertDetailsLayoutNoOverlap(longSeries, "long 2-line condensed text-fallback title")
    }

    @Test
    fun shortTwoLineTextFallbackTitleWithRatingsStaysAboveBottomRowAt1080p() {
        // <= 16 chars still uses 120f; 2 forced lines + multi-line synopsis + ratings is the tightest case.
        val shortTwoLine = Title(
            id = "series:short2",
            name = "Blade\nRunner",
            kind = TitleKind.Series,
            year = "1982",
            genres = listOf("Sci-Fi", "Noir"),
            ageRating = "R",
            synopsis = multiLineSynopsis,
            ratings = allFiveRatings,
            logoUrl = null,
            logoStyle = LogoStyle.Serif,
        )
        assertDetailsLayoutNoOverlap(shortTwoLine, "short 2-line serif 120f title")
    }

    @Test
    fun shortTwoLineCondensedTitleWithRatingsStaysAboveBottomRowAt1080p() {
        val shortCondensedTwoLine = Title(
            id = "series:short2-cond",
            name = "Blade\nRunner",
            kind = TitleKind.Series,
            year = "1982",
            genres = listOf("Sci-Fi", "Noir"),
            ageRating = "R",
            synopsis = multiLineSynopsis,
            ratings = allFiveRatings,
            logoUrl = null,
            logoStyle = LogoStyle.Condensed,
        )
        assertDetailsLayoutNoOverlap(shortCondensedTwoLine, "short 2-line condensed <=16-char title")
    }

    @Test
    fun mediumTwoLineTextFallbackTitleWithRatingsStaysAboveBottomRowAt1080p() {
        val mediumSeries = Title(
            id = "series:medium",
            name = "The Godfather\nPart II",
            kind = TitleKind.Series,
            year = "1974",
            genres = listOf("Crime", "Drama"),
            ageRating = "R",
            synopsis = multiLineSynopsis,
            ratings = allFiveRatings,
            logoUrl = null,
            logoStyle = LogoStyle.Condensed,
        )
        assertDetailsLayoutNoOverlap(mediumSeries, "medium 2-line condensed text-fallback title")
    }

    private fun assertDetailsLayoutNoOverlap(title: Title, label: String) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val ep1 = Episode(season = 1, number = 1, name = "Secrets", runtimeMinutes = 52)
        val watchState = object : WatchStateRepository {
            override val watchlist: StateFlow<Set<String>> = MutableStateFlow(emptySet())
            override val watched: StateFlow<Set<String>> = MutableStateFlow(emptySet())
            override suspend fun setOnWatchlist(titleId: String, on: Boolean) = WriteOutcome.Saved
            override suspend fun setWatched(titleId: String, watched: Boolean) = WriteOutcome.Saved
        }
        val data = VelvetData(
            home = object : HomeRepository {
                override val featured: Flow<List<Title>> = emptyFlow()
                override fun rows(section: Section): Flow<List<HomeRow>> = emptyFlow()
            },
            watchState = watchState,
            titles = object : TitleRepository {
                override suspend fun details(titleId: String) = TitleDetails(
                    title = title,
                    seasons = listOf(1, 2),
                    progress = null,
                    related = emptyList(),
                )
                override suspend fun episodes(titleId: String, season: Int) = listOf(ep1)
                override suspend fun sources(titleId: String, season: Int?, episode: Int?) = emptyList<com.velvet.feature.api.SourceOption>()
                override suspend fun playback(titleId: String, season: Int?, episode: Int?) = null
                override fun watch(titleId: String): Flow<TitleWatch> = flowOf(TitleWatch())
            },
            search = object : SearchRepository {
                override suspend fun trending() = SearchResults("", emptyList(), emptyList())
                override fun search(query: String) = kotlinx.coroutines.flow.flowOf(SearchResults(query, emptyList(), emptyList()))
            },
        )
        val nav = object : DetailsNavigator {
            override fun openDetails(titleId: String) = Unit
            override fun close(screen: KeyTarget) = Unit
            override fun play(
                titleId: String,
                season: Int?,
                episode: Int?,
                selectedSource: com.velvet.feature.api.SourceOption?,
                sourceChosen: Boolean,
                previousSources: List<com.velvet.feature.api.SourceOption>,
            ) = Unit
            override fun message(text: String) = Unit
        }
        val state = DetailsState(title.id, data, nav, scope)
        try {
            composeRule.setContent {
                CompositionLocalProvider(LocalDensity provides Density(2f, 1f)) {
                    Box(Modifier.size(1920.px, 1080.px)) {
                        DetailsScreen(state, watchState)
                    }
                }
            }
            composeRule.waitForIdle()

            // All 5 rating chips render visibly.
            allFiveRatings.chips().forEach { chip ->
                composeRule.onNodeWithText(chip).assertIsDisplayed()
            }

            val hero = composeRule.onNodeWithTag(DETAILS_HERO_TEST_TAG).getBoundsInRoot()
            val buttons = composeRule.onNodeWithTag(DETAILS_BUTTONS_TEST_TAG).getBoundsInRoot()
            val bottomRow = composeRule.onNodeWithTag(DETAILS_BOTTOM_ROW_TEST_TAG).getBoundsInRoot()
            val seasonPill = composeRule.onNodeWithContentDescription("Season 1").getBoundsInRoot()

            assertTrue(
                "$label: Details Hero bottom (${hero.bottom}) must stay above BottomRow top (${bottomRow.top})",
                hero.bottom <= bottomRow.top,
            )
            assertTrue(
                "$label: Details buttons bottom (${buttons.bottom}) must stay above Season pill top (${seasonPill.top})",
                buttons.bottom <= seasonPill.top,
            )
        } finally {
            scope.cancel()
        }
    }
}
