package com.velvet.feature.home

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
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
import com.velvet.ui.Tab
import com.velvet.ui.px
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 1080p Robolectric Compose render tests verifying that showing all five rating chips on the Home
 * hero never pushes [TitleLogo] into [TopBar] or pushes hero buttons into the first row, for both
 * short titles (128f wordmark / logo) and long multi-line titles.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-xhdpi")
class HomeScreenRenderTest {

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
        "Line one of the synopsis describes the premise.\n" +
            "Line two adds the stakes and turning point.\n" +
            "Line three should be clamped so the hero never overflows."

    @Test
    fun shortTitleWithRatingsStaysBelowTopBarAndAboveFirstRowAt1080p() {
        val shortImageTitle = Title(
            id = "movie:short-img",
            name = "Dune",
            kind = TitleKind.Movie,
            year = "2021",
            genres = listOf("Sci-Fi", "Adventure"),
            runtimeMinutes = 155,
            ageRating = "PG-13",
            badges = listOf("4K", "HDR"),
            synopsis = multiLineSynopsis,
            ratings = allFiveRatings,
            logoUrl = "https://example.invalid/logo.png",
            logoStyle = LogoStyle.Serif,
        )
        assertHeroLayoutNoOverlap(shortImageTitle, "short title with image logo (logoSize 128f)")
    }

    @Test
    fun shortTextFallbackTitleWithRatingsStaysBelowTopBarAt1080p() {
        val shortTextTitle = Title(
            id = "movie:short-text",
            name = "The Matrix",
            kind = TitleKind.Movie,
            year = "1999",
            genres = listOf("Sci-Fi", "Action"),
            runtimeMinutes = 136,
            ageRating = "R",
            synopsis = multiLineSynopsis,
            ratings = allFiveRatings,
            logoUrl = null,
            logoStyle = LogoStyle.Condensed,
        )
        assertHeroLayoutNoOverlap(shortTextTitle, "short condensed text title (logoSize 128f)")
    }

    @Test
    fun longTwoLineTitleWithRatingsStaysBelowTopBarAndAboveFirstRowAt1080p() {
        val longTitle = Title(
            id = "movie:long-text",
            name = "The Lord of the Rings:\nThe Fellowship of the Ring",
            kind = TitleKind.Movie,
            year = "2001",
            genres = listOf("Fantasy", "Adventure"),
            runtimeMinutes = 178,
            ageRating = "PG-13",
            synopsis = multiLineSynopsis,
            ratings = allFiveRatings,
            logoUrl = null,
            logoStyle = LogoStyle.Serif,
        )
        assertHeroLayoutNoOverlap(longTitle, "long 2-line serif text title")
    }

    @Test
    fun seventeenCharTwoLineCondensedTitleWithRatingsStaysBelowTopBarAt1080p() {
        val seventeenCharCondensed = Title(
            id = "movie:medium-17",
            name = "Blade Runner\n2049",
            kind = TitleKind.Movie,
            year = "2017",
            genres = listOf("Sci-Fi", "Thriller"),
            runtimeMinutes = 164,
            ageRating = "R",
            synopsis = multiLineSynopsis,
            ratings = allFiveRatings,
            logoUrl = null,
            logoStyle = LogoStyle.Condensed,
        )
        assertHeroLayoutNoOverlap(seventeenCharCondensed, "17-char 2-line condensed text title")
    }

    @Test
    fun twentySixCharTwoLineCondensedTitleWithRatingsStaysBelowTopBarAt1080p() {
        val twentySixCharCondensed = Title(
            id = "movie:medium-26",
            name = "The Fellowship\nof the Ring",
            kind = TitleKind.Movie,
            year = "2001",
            genres = listOf("Fantasy", "Adventure"),
            runtimeMinutes = 178,
            ageRating = "PG-13",
            synopsis = multiLineSynopsis,
            ratings = allFiveRatings,
            logoUrl = null,
            logoStyle = LogoStyle.Condensed,
        )
        assertHeroLayoutNoOverlap(twentySixCharCondensed, "26-char 2-line condensed text title")
    }

    private fun assertHeroLayoutNoOverlap(heroTitle: Title, label: String) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val rowPoster = Title(id = "movie:row1", name = "Row Item", kind = TitleKind.Movie)
        val watchState = object : WatchStateRepository {
            override val watchlist: StateFlow<Set<String>> = MutableStateFlow(emptySet())
            override val watched: StateFlow<Set<String>> = MutableStateFlow(emptySet())
            override suspend fun setOnWatchlist(titleId: String, on: Boolean) = WriteOutcome.Saved
            override suspend fun setWatched(titleId: String, watched: Boolean) = WriteOutcome.Saved
        }
        val data = VelvetData(
            home = object : HomeRepository {
                override val featured: Flow<List<Title>> = flowOf(listOf(heroTitle))
                override fun rows(section: Section): Flow<List<HomeRow>> = flowOf(
                    listOf(HomeRow.Posters("popular", "Popular Movies", listOf(rowPoster))),
                )
            },
            watchState = watchState,
            titles = object : TitleRepository {
                override suspend fun details(titleId: String): TitleDetails? = null
                override suspend fun episodes(titleId: String, season: Int) = emptyList<com.velvet.feature.api.Episode>()
                override suspend fun sources(titleId: String, season: Int?, episode: Int?) = emptyList<com.velvet.feature.api.SourceOption>()
                override suspend fun playback(titleId: String, season: Int?, episode: Int?) = null
                override fun watch(titleId: String): Flow<TitleWatch> = flowOf(TitleWatch())
            },
            search = object : SearchRepository {
                override suspend fun trending() = SearchResults("", emptyList(), emptyList())
                override fun search(query: String) = kotlinx.coroutines.flow.flowOf(SearchResults(query, emptyList(), emptyList()))
            },
        )
        val nav = object : HomeNavigator {
            override fun openDetails(titleId: String) = Unit
            override fun play(title: Title) = Unit
            override fun openTab(tab: Tab) = Unit
            override fun message(text: String) = Unit
        }
        val state = HomeState(data, nav, scope, heroRatingsDebounceMs = 0L)
        try {
            composeRule.setContent {
                CompositionLocalProvider(LocalDensity provides Density(2f, 1f)) {
                    Box(Modifier.size(1920.px, 1080.px)) {
                        HomeScreen(state, watchState)
                    }
                }
            }
            composeRule.waitForIdle()

            // All 5 rating chips render visibly.
            allFiveRatings.chips().forEach { chip ->
                composeRule.onNodeWithText(chip).assertIsDisplayed()
            }

            val topBar = composeRule.onNodeWithTag(HOME_TOP_BAR_TEST_TAG).getBoundsInRoot()
            val logo = composeRule.onNodeWithTag(HOME_HERO_LOGO_TEST_TAG).getBoundsInRoot()
            val buttons = composeRule.onNodeWithTag(HOME_HERO_BUTTONS_TEST_TAG).getBoundsInRoot()
            val firstRow = composeRule.onNodeWithTag(HOME_FIRST_ROW_TEST_TAG).getBoundsInRoot()

            assertTrue(
                "$label: TitleLogo top (${logo.top}) must stay below TopBar bottom (${topBar.bottom})",
                logo.top >= topBar.bottom,
            )
            assertTrue(
                "$label: Hero buttons bottom (${buttons.bottom}) must stay above first row top (${firstRow.top})",
                buttons.bottom <= firstRow.top,
            )
        } finally {
            scope.cancel()
        }
    }
}
