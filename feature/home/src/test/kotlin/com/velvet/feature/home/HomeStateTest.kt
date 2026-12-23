package com.velvet.feature.home

import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.CompletableDeferred
import com.velvet.feature.api.Episode
import com.velvet.feature.api.HomeRepository
import com.velvet.feature.api.HomeRow
import com.velvet.feature.api.PlaybackItem
import com.velvet.feature.api.SearchRepository
import com.velvet.feature.api.SearchResults
import com.velvet.feature.api.Section
import com.velvet.feature.api.SourceOption
import com.velvet.feature.api.Title
import com.velvet.feature.api.TitleDetails
import com.velvet.feature.api.TitleKind
import com.velvet.feature.api.TitleRepository
import com.velvet.feature.api.TitleWatch
import com.velvet.feature.api.VelvetData
import com.velvet.feature.api.WatchStateRepository
import com.velvet.feature.api.WriteOutcome
import com.velvet.ui.RemoteKey
import com.velvet.ui.TABS_ZONE
import com.velvet.ui.Tab
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Home hero's buttons, over stand-in data. */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeStateTest {
    // Two featured catalog titles. Neither is in the account's library.
    private val first = Title("movie:one", "One", TitleKind.Movie)
    private val second = Title("movie:two", "Two", TitleKind.Movie)

    /** The watched flag the account has saved, per title, library member or not. */
    private val savedWatched = MutableStateFlow(setOf(second.id))
    private val calls = mutableListOf<Pair<String, Boolean>>()

    /** A title whose saved flag takes a while to read: its lookup waits here. */
    private val lookupTakes = mutableMapOf<String, CompletableDeferred<Unit>>()

    private val data = VelvetData(
        home = object : HomeRepository {
            override val featured: Flow<List<Title>> = flowOf(listOf(first, second))
            override fun rows(section: Section): Flow<List<HomeRow>> = flowOf(emptyList())
        },
        watchState = object : WatchStateRepository {
            override val watchlist: StateFlow<Set<String>> = MutableStateFlow(emptySet())
            // The library's set of watched titles: it holds neither, because neither is in the library.
            override val watched: StateFlow<Set<String>> = MutableStateFlow(emptySet())
            override suspend fun setOnWatchlist(titleId: String, on: Boolean) = WriteOutcome.Saved
            override suspend fun setWatched(titleId: String, watched: Boolean): WriteOutcome {
                calls += titleId to watched
                savedWatched.value = if (watched) savedWatched.value + titleId else savedWatched.value - titleId
                return WriteOutcome.Saved
            }
        },
        titles = object : TitleRepository {
            override suspend fun details(titleId: String): TitleDetails? = null
            override suspend fun episodes(titleId: String, season: Int): List<Episode> = emptyList()
            override suspend fun sources(titleId: String, season: Int?, episode: Int?): List<SourceOption> = emptyList()
            override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem? = null
            override fun watch(titleId: String): Flow<TitleWatch> =
                savedWatched.map { TitleWatch(watched = titleId in it) }.onStart { lookupTakes[titleId]?.await() }
        },
        search = object : SearchRepository {
            override suspend fun trending() = SearchResults("", emptyList(), emptyList())
            override fun search(query: String) = kotlinx.coroutines.flow.flowOf(SearchResults(query, emptyList(), emptyList()))
        },
    )

    private val nav = object : HomeNavigator {
        override fun openDetails(titleId: String) = Unit
        override fun play(title: Title) = Unit
        override fun openTab(tab: Tab) = Unit
        override fun message(text: String) = Unit
    }

    @Test
    fun heroEdgesOpenTheRailOrStopWithoutChangingSlides() = runTest {
        val state = HomeState(data, nav, backgroundScope)
        runCurrent()
        assertTrue(state.focus.isFocused(HERO, 0))
        state.onRemoteKey(RemoteKey.Left)
        assertTrue(state.focus.isFocused(TABS_ZONE, Tab.Home.ordinal))
        assertEquals(0, state.featuredIndex)
        state.onRemoteKey(RemoteKey.Right)
        assertTrue(state.focus.isFocused(HERO, 0))
        repeat(4) { state.onRemoteKey(RemoteKey.Right) }
        assertTrue(state.focus.isFocused(HERO, 3))
        assertEquals(0, state.featuredIndex)
    }

    @Test
    fun rotationRestartsOnHeroMovementPausesOnRailAndWraps() = runTest {
        val state = HomeState(data, nav, backgroundScope)
        val rotation = backgroundScope.launch { state.rotateFeatured() }
        runCurrent()

        fun press(key: RemoteKey) {
            state.onRemoteKey(key)
            Snapshot.sendApplyNotifications()
            runCurrent()
        }

        advanceTimeBy(7_000)
        press(RemoteKey.Right)
        advanceTimeBy(7_999)
        runCurrent()
        assertEquals(0, state.featuredIndex)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, state.featuredIndex)
        assertTrue(state.heroWatched)

        press(RemoteKey.Left)
        press(RemoteKey.Left)
        advanceTimeBy(9_000)
        runCurrent()
        assertEquals(1, state.featuredIndex)
        press(RemoteKey.Right)
        advanceTimeBy(8_000)
        runCurrent()
        assertEquals(0, state.featuredIndex)
        rotation.cancel()
        advanceTimeBy(9_000)
        runCurrent()
        assertEquals(0, state.featuredIndex)
    }

    @Test
    fun theHeroWatchedButtonShowsAndChangesTheSavedFlagOfTheTitleItFeatures() = runTest {
        val state = HomeState(data, nav, backgroundScope)
        runCurrent()
        assertEquals(first, state.currentFeatured)
        assertEquals(false, state.heroWatched)

        // Play, Watchlist, Watched: two to the right, then OK.
        state.onRemoteKey(RemoteKey.Right)
        state.onRemoteKey(RemoteKey.Right)
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertEquals("a title outside the library still shows its mark", true, state.heroWatched)

        // Pressed again, the mark is taken back: the button sends the opposite of what it shows.
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertEquals(listOf(first.id to true, first.id to false), calls)
        assertEquals(false, state.heroWatched)

        // The next featured title has its own flag.
        state.advanceFeatured()
        runCurrent()
        assertEquals(second, state.currentFeatured)
        assertEquals(true, state.heroWatched)
    }


    @Test
    fun aPressBeforeTheFocusedTitlesFlagHasArrivedChangesNothing() = runTest {
        // The first title is not watched; the second is, and its flag is slow to read.
        val slow = CompletableDeferred<Unit>()
        lookupTakes[second.id] = slow
        val state = HomeState(data, nav, backgroundScope)
        runCurrent()
        assertEquals(false, state.heroWatched)

        // Rotate while Watched is focused.
        repeat(2) { state.onRemoteKey(RemoteKey.Right) }
        state.advanceFeatured()
        runCurrent()
        assertEquals(second, state.currentFeatured)
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        // What is held is the first title's flag, not watched. Acting on it would mark the
        // second watched, which it already is, or worse: nothing is sent.
        assertEquals(emptyList<Pair<String, Boolean>>(), calls)

        // With its own flag read, the button shows it and the press takes the mark back.
        slow.complete(Unit)
        runCurrent()
        assertEquals(true, state.heroWatched)
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertEquals(listOf(second.id to false), calls)
    }

    @Test
    fun heroRatingsLoadAsynchronouslyInPreferredOrderAndHideWhenMissing() = runTest {
        val gate = CompletableDeferred<com.velvet.feature.api.TitleRatings?>()
        val ratedHero = first.copy(ratings = com.velvet.feature.api.TitleRatings(imdb = "9.3"))
        val unratedHero = second.copy(ratings = com.velvet.feature.api.TitleRatings())
        val customData = VelvetData(
            home = object : HomeRepository {
                override val featured: Flow<List<Title>> = flowOf(listOf(ratedHero, unratedHero))
                override fun rows(section: Section): Flow<List<HomeRow>> = flowOf(emptyList())
            },
            watchState = data.watchState,
            titles = object : TitleRepository by data.titles {
                override suspend fun ratings(titleId: String): com.velvet.feature.api.TitleRatings? =
                    if (titleId == ratedHero.id) gate.await() else null
            },
            search = data.search,
        )

        val state = HomeState(customData, nav, backgroundScope, heroRatingsDebounceMs = 0L)
        runCurrent()

        // Hero is available immediately with IMDb chip while remote ratings are still pending.
        assertEquals(ratedHero, state.currentFeatured)
        assertEquals(listOf("IMDb 9.3"), state.ratingsFor(ratedHero).chips())

        gate.complete(
            com.velvet.feature.api.TitleRatings(
                trakt = "8.7",
                traktVotes = 9200,
                rtCritics = 96,
                rtAudience = 90,
                imdb = "9.3",
                metacritic = 85,
            ),
        )
        runCurrent()
        assertEquals(
            listOf("Trakt 8.7", "Tomatometer 96%", "Popcornmeter 90%", "IMDb 9.3", "Metacritic 85"),
            state.ratingsFor(ratedHero).chips(),
        )

        // Second hero has no IMDb or remote ratings -> chips stay hidden.
        state.advanceFeatured()
        runCurrent()
        assertEquals(unratedHero, state.currentFeatured)
        assertEquals(emptyList<String>(), state.ratingsFor(unratedHero).chips())
    }

    @Test
    fun rapidlyChangingHomeHeroDebouncesRatingsToOnlyTheFocusedSlide() = runTest {
        val third = Title("movie:third", "Third", TitleKind.Movie)
        val asked = mutableListOf<String>()
        val customData = VelvetData(
            home = object : HomeRepository {
                override val featured: Flow<List<Title>> = flowOf(listOf(first, second, third))
                override fun rows(section: Section): Flow<List<HomeRow>> = flowOf(emptyList())
            },
            watchState = data.watchState,
            titles = object : TitleRepository by data.titles {
                override suspend fun ratings(titleId: String): com.velvet.feature.api.TitleRatings? {
                    asked += titleId
                    return com.velvet.feature.api.TitleRatings(trakt = "8.5", traktVotes = 100)
                }
            },
            search = data.search,
        )

        val state = HomeState(customData, nav, backgroundScope, heroRatingsDebounceMs = HomeState.HERO_RATINGS_DEBOUNCE_MS)
        runCurrent()
        assertEquals("no rating call before debounce dwell", emptyList<String>(), asked)

        // Rotate quickly from slide 0 -> slide 1 -> slide 2 within 100 ms each.
        advanceTimeBy(100L)
        state.advanceFeatured()
        runCurrent()
        advanceTimeBy(100L)
        state.advanceFeatured()
        runCurrent()
        assertEquals("intermediate slides skipped during quick changes", emptyList<String>(), asked)

        // Dwell on slide 2 past debounce -> only slide 2 is queried.
        advanceTimeBy(HomeState.HERO_RATINGS_DEBOUNCE_MS + 10L)
        runCurrent()
        assertEquals(listOf(third.id), asked)
        assertEquals(listOf("Trakt 8.5"), state.ratingsFor(third).chips())
    }

    @Test
    fun cancelledHeroRatingsLookupRetriesWhenSlideIsRevisited() = runTest {
        val firstLookupStarted = CompletableDeferred<Unit>()
        val firstLookupGate = CompletableDeferred<com.velvet.feature.api.TitleRatings?>()
        var firstAttempts = 0
        val customData = VelvetData(
            home = object : HomeRepository {
                override val featured: Flow<List<Title>> = flowOf(listOf(first, second))
                override fun rows(section: Section): Flow<List<HomeRow>> = flowOf(emptyList())
            },
            watchState = data.watchState,
            titles = object : TitleRepository by data.titles {
                override suspend fun ratings(titleId: String): com.velvet.feature.api.TitleRatings? {
                    if (titleId == first.id) {
                        firstAttempts++
                        if (firstAttempts == 1) {
                            firstLookupStarted.complete(Unit)
                            return firstLookupGate.await()
                        }
                        return com.velvet.feature.api.TitleRatings(trakt = "8.9", traktVotes = 500)
                    }
                    return com.velvet.feature.api.TitleRatings(imdb = "7.4")
                }
            },
            search = data.search,
        )

        val state = HomeState(customData, nav, backgroundScope, heroRatingsDebounceMs = 0L)
        runCurrent()
        assertTrue("first slide lookup started", firstLookupStarted.isCompleted)
        assertEquals(1, firstAttempts)

        // Move to second slide while first slide's lookup is still in flight -> cancels first lookup.
        state.advanceFeatured()
        runCurrent()
        assertEquals(second, state.currentFeatured)

        // Move back to first slide -> cancelled lookup must retry.
        state.advanceFeatured()
        runCurrent()
        assertEquals(first, state.currentFeatured)
        assertEquals("cancelled lookup must retry when revisiting slide", 2, firstAttempts)
        assertEquals(listOf("Trakt 8.9"), state.ratingsFor(first).chips())
    }

    @Test
    fun heroRatingsRefreshesAfterTtlExpiresWhenSlideIsRevisited() = runTest {
        var nowMs = 1_000_000L
        var providerTrakt = "7.0"
        var firstCalls = 0
        val customData = VelvetData(
            home = object : HomeRepository {
                override val featured: Flow<List<Title>> = flowOf(listOf(first, second))
                override fun rows(section: Section): Flow<List<HomeRow>> = flowOf(emptyList())
            },
            watchState = data.watchState,
            titles = object : TitleRepository by data.titles {
                override suspend fun ratings(titleId: String): com.velvet.feature.api.TitleRatings? =
                    if (titleId == first.id) {
                        firstCalls++
                        com.velvet.feature.api.TitleRatings(trakt = providerTrakt, traktVotes = 1000)
                    } else {
                        null
                    }
            },
            search = data.search,
        )

        val state = HomeState(
            customData,
            nav,
            backgroundScope,
            heroRatingsDebounceMs = 0L,
            clockMs = { nowMs },
        )
        runCurrent()
        assertEquals(listOf("Trakt 7.0"), state.ratingsFor(first).chips())
        assertEquals(1, firstCalls)

        // Move away and revisit BEFORE TTL expires -> cached score reused, no re-request.
        state.advanceFeatured()
        runCurrent()
        nowMs += HomeState.HERO_RATINGS_TTL_MS - 1_000L
        providerTrakt = "8.9"
        state.advanceFeatured()
        runCurrent()
        assertEquals(1, firstCalls)
        assertEquals(listOf("Trakt 7.0"), state.ratingsFor(first).chips())

        // Move away, advance clock past 24 h TTL, and revisit -> re-requests and displays 8.9.
        state.advanceFeatured()
        runCurrent()
        nowMs += 2_000L
        state.advanceFeatured()
        runCurrent()
        assertEquals(2, firstCalls)
        assertEquals(listOf("Trakt 8.9"), state.ratingsFor(first).chips())
    }

    @Test
    fun heroRatingsExpiresFromOriginalFetchTimeNotHomeReadTime() = runTest {
        val hourMs = 60L * 60L * 1000L
        val originalFetchAt = 1_000_000L
        // Home opens at hour 23 and reads a 23-hour-old cached Trakt 7.0 (fetchedAtMs = originalFetchAt).
        var nowMs = originalFetchAt + 23L * hourMs
        var calls = 0
        val customData = VelvetData(
            home = object : HomeRepository {
                override val featured: Flow<List<Title>> = flowOf(listOf(first, second))
                override fun rows(section: Section): Flow<List<HomeRow>> = flowOf(emptyList())
            },
            watchState = data.watchState,
            titles = object : TitleRepository by data.titles {
                override suspend fun ratings(titleId: String): com.velvet.feature.api.TitleRatings? {
                    if (titleId != first.id) return null
                    calls++
                    return if (nowMs - originalFetchAt < HomeState.HERO_RATINGS_TTL_MS) {
                        com.velvet.feature.api.TitleRatings(trakt = "7.0", traktVotes = 500, fetchedAtMs = originalFetchAt)
                    } else {
                        com.velvet.feature.api.TitleRatings(trakt = "8.9", traktVotes = 900, fetchedAtMs = nowMs)
                    }
                }
            },
            search = data.search,
        )

        val state = HomeState(
            customData,
            nav,
            backgroundScope,
            heroRatingsDebounceMs = 0L,
            clockMs = { nowMs },
        )
        runCurrent()
        assertEquals(1, calls)
        assertEquals(listOf("Trakt 7.0"), state.ratingsFor(first).chips())

        // At hour 25 (only 2 hours after Home read it, but 25 hours after original fetch), revisit slide 0.
        state.advanceFeatured()
        runCurrent()
        nowMs = originalFetchAt + 25L * hourMs
        state.advanceFeatured()
        runCurrent()
        assertEquals("must re-request at hour 25 based on original fetch time", 2, calls)
        assertEquals(listOf("Trakt 8.9"), state.ratingsFor(first).chips())
    }
}
