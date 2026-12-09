package com.velvet.feature.search

import com.velvet.feature.api.HomeRepository
import com.velvet.feature.api.HomeRow
import com.velvet.feature.api.PlaybackItem
import com.velvet.feature.api.SearchRepository
import com.velvet.feature.api.SearchResults
import com.velvet.feature.api.Section
import com.velvet.feature.api.Title
import com.velvet.feature.api.TitleKind
import com.velvet.feature.api.TitleRepository
import com.velvet.feature.api.TitleWatch
import com.velvet.feature.api.VelvetData
import com.velvet.feature.api.WatchStateRepository
import com.velvet.feature.api.WriteOutcome
import com.velvet.ui.RemoteKey
import com.velvet.ui.Tab
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SearchFocusTest {
    private fun title(id: String) = Title(id = id, name = id, kind = TitleKind.Movie)

    private val trendingResults = SearchResults(
        query = "",
        top = (1..4).map { title("top$it") },
        more = (1..6).map { title("more$it") },
    )

    private var nextSearchResults: SearchResults = SearchResults("a", emptyList(), emptyList())
    private var searchGate: CompletableDeferred<Unit>? = null

    private fun data() = VelvetData(
        home = object : HomeRepository {
            override val featured: Flow<List<Title>> = flowOf(emptyList())
            override fun rows(section: Section): Flow<List<HomeRow>> = flowOf(emptyList())
        },
        watchState = object : WatchStateRepository {
            override val watchlist: StateFlow<Set<String>> = MutableStateFlow(emptySet())
            override val watched: StateFlow<Set<String>> = MutableStateFlow(emptySet())
            override suspend fun setOnWatchlist(titleId: String, on: Boolean) = WriteOutcome.Saved
            override suspend fun setWatched(titleId: String, watched: Boolean) = WriteOutcome.Saved
        },
        titles = object : TitleRepository {
            override suspend fun details(titleId: String) = null
            override suspend fun episodes(titleId: String, season: Int) = emptyList<com.velvet.feature.api.Episode>()
            override suspend fun sources(titleId: String, season: Int?, episode: Int?) = emptyList<com.velvet.feature.api.SourceOption>()
            override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem? = null
            override fun watch(titleId: String): Flow<TitleWatch> = flowOf(TitleWatch())
        },
        search = object : SearchRepository {
            override suspend fun trending() = trendingResults
            override suspend fun search(query: String): SearchResults {
                searchGate?.await()
                return nextSearchResults
            }
        },
    )

    @Test
    fun focusInMoreMovesToTopWhenNewResultsHaveNoMoreRow() = runTest {
        val opened = mutableListOf<String>()
        val nav = object : SearchNavigator {
            override fun openDetails(titleId: String) { opened += titleId }
            override fun openTab(tab: Tab) = Unit
        }
        val state = SearchState(data(), nav, backgroundScope)
        runCurrent()

        // Type 'a' (debounce pending) and move down into MORE on the old trending results.
        nextSearchResults = SearchResults("a", top = listOf(title("hit1"), title("hit2")), more = emptyList())
        searchGate = CompletableDeferred()
        state.onRemoteKey(RemoteKey.Enter) // types 'a'
        state.onRemoteKey(RemoteKey.Down) // TOP
        state.onRemoteKey(RemoteKey.Down) // MORE
        state.onRemoteKey(RemoteKey.Right) // MORE index 1
        assertEquals(MORE, state.focus.zoneId)

        // New results arrive with only TOP (no MORE row): focus must move to TOP[0] so Top Results is visible and OK works.
        advanceTimeBy(300L)
        searchGate!!.complete(Unit)
        runCurrent()

        assertEquals(TOP, state.focus.zoneId)
        assertEquals(0, state.focus.index)
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(listOf("hit1"), opened)
    }

    @Test
    fun focusInShrunkTopClampsAndEmptyResultsReturnToKeyboard() = runTest {
        val opened = mutableListOf<String>()
        val nav = object : SearchNavigator {
            override fun openDetails(titleId: String) { opened += titleId }
            override fun openTab(tab: Tab) = Unit
        }
        val state = SearchState(data(), nav, backgroundScope)
        runCurrent()

        // Move to TOP index 3 while a search with only 1 top hit is pending.
        nextSearchResults = SearchResults("a", top = listOf(title("only")), more = emptyList())
        searchGate = CompletableDeferred()
        state.onRemoteKey(RemoteKey.Enter) // types 'a'
        state.onRemoteKey(RemoteKey.Down) // TOP[0]
        repeat(3) { state.onRemoteKey(RemoteKey.Right) } // TOP[3]
        assertEquals(3, state.focus.index)

        advanceTimeBy(300L)
        searchGate!!.complete(Unit)
        runCurrent()

        assertEquals(TOP, state.focus.zoneId)
        assertEquals(0, state.focus.index)
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(listOf("only"), opened)

        // Now move to keyboard, type another char, go back to TOP, and get empty results -> focus returns to KEYBOARD.
        state.onRemoteKey(RemoteKey.Up)
        nextSearchResults = SearchResults("aa", top = emptyList(), more = emptyList())
        searchGate = CompletableDeferred()
        state.onRemoteKey(RemoteKey.Enter) // types 'a'
        state.onRemoteKey(RemoteKey.Down) // TOP[0]
        assertEquals(TOP, state.focus.zoneId)

        advanceTimeBy(300L)
        searchGate!!.complete(Unit)
        runCurrent()

        assertEquals(KEYBOARD, state.focus.zoneId)
    }
}
