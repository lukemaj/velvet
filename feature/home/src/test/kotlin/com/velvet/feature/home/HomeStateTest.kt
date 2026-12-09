package com.velvet.feature.home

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
import com.velvet.ui.Tab
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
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
            override fun watch(titleId: String): Flow<TitleWatch> = savedWatched.map { TitleWatch(watched = titleId in it) }
        },
        search = object : SearchRepository {
            override suspend fun trending() = SearchResults("", emptyList(), emptyList())
            override suspend fun search(query: String) = SearchResults(query, emptyList(), emptyList())
        },
    )

    private val nav = object : HomeNavigator {
        override fun openDetails(titleId: String) = Unit
        override fun play(title: Title) = Unit
        override fun openTab(tab: Tab) = Unit
        override fun message(text: String) = Unit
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

        // The next featured title has its own flag: Info, then one more to the right moves on.
        state.onRemoteKey(RemoteKey.Right)
        state.onRemoteKey(RemoteKey.Right)
        runCurrent()
        assertEquals(second, state.currentFeatured)
        assertEquals(true, state.heroWatched)
    }
}
