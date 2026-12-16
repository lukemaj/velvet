package com.velvet.feature.search

import com.velvet.feature.api.HomeRepository
import com.velvet.feature.api.HomeRow
import com.velvet.feature.api.InMemoryRecentSearches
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
class SearchChipsTest {
    private fun title(name: String) = Title(id = name.lowercase().replace(' ', '-'), name = name, kind = TitleKind.Movie)

    private val catalog = listOf("Harbor Lights", "Harbor Lights II", "Hollow Peak", "Midnight Harbor")
    private val recents = InMemoryRecentSearches()
    private val opened = mutableListOf<String>()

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
            override suspend fun trending() = SearchResults("", listOf(title("Trending One")), emptyList())
            override fun search(query: String): Flow<SearchResults> = flowOf(
                SearchResults(query, catalog.filter { it.contains(query, ignoreCase = true) }.map(::title), emptyList()),
            )
        },
        recentSearches = recents,
    )

    private fun state(scope: kotlinx.coroutines.CoroutineScope) = SearchState(data(), object : SearchNavigator {
        override fun openDetails(titleId: String) { opened += titleId }
        override fun openTab(tab: Tab) = Unit
    }, scope)

    @Test
    fun typingShowsTitleSuggestionsAndPickingOneSearchesItAndGoesToItsResults() = runTest {
        val state = state(backgroundScope)
        runCurrent()
        state.typed("harb")
        advanceTimeBy(400L); runCurrent()
        assertEquals(listOf("Harbor Lights", "Harbor Lights II", "Midnight Harbor"), state.chips)

        state.onRemoteKey(RemoteKey.Down)
        assertEquals(CHIPS to 0, state.focus.zoneId to state.focus.index)
        state.onRemoteKey(RemoteKey.Right); state.onRemoteKey(RemoteKey.Right)
        state.onRemoteKey(RemoteKey.Enter) // Midnight Harbor
        advanceTimeBy(400L); runCurrent()

        assertEquals("Midnight Harbor", state.query)
        assertEquals(listOf("Midnight Harbor"), state.results!!.top.map { it.name })
        assertEquals(TOP to 0, state.focus.zoneId to state.focus.index)
        assertEquals("the picked search is remembered", listOf("Midnight Harbor"), state.recents)
    }

    @Test
    fun anEmptyFieldShowsRecentSearchesNewestFirstAndOneRunsAgain() = runTest {
        recents.remember("hollow")
        recents.remember("harbor")
        val state = state(backgroundScope)
        runCurrent()
        assertEquals(listOf("harbor", "hollow"), state.chips)

        state.onRemoteKey(RemoteKey.Down); state.onRemoteKey(RemoteKey.Right)
        state.onRemoteKey(RemoteKey.Enter) // hollow
        advanceTimeBy(400L); runCurrent()
        assertEquals(listOf("Hollow Peak"), state.results!!.top.map { it.name })
        assertEquals(TOP to 0, state.focus.zoneId to state.focus.index)
        assertEquals(listOf("hollow", "harbor"), recents.recent())
    }

    @Test
    fun theKeyboardsSearchKeyAndOpeningAResultRememberTheQuery() = runTest {
        val state = state(backgroundScope)
        runCurrent()
        state.typed("peak")
        advanceTimeBy(400L); runCurrent()
        state.keyboardSearch()
        assertEquals(listOf("peak"), recents.recent())
        state.typed("lights")
        advanceTimeBy(400L); runCurrent()
        state.onRemoteKey(RemoteKey.Down); state.onRemoteKey(RemoteKey.Down) // past the chips to the results
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(listOf("harbor-lights"), opened)
        assertEquals(listOf("lights", "peak"), recents.recent())
    }

    @Test
    fun theMicSitsRightOfTheField() = runTest {
        val state = state(backgroundScope)
        state.micAvailability(true)
        runCurrent()
        assertEquals(QUERY to FIELD_INDEX, state.focus.zoneId to state.focus.index)
        state.onRemoteKey(RemoteKey.Right)
        assertEquals(QUERY to MIC_INDEX, state.focus.zoneId to state.focus.index)
        state.micAvailability(false)
        assertEquals(QUERY to FIELD_INDEX, state.focus.zoneId to state.focus.index)
    }
}
