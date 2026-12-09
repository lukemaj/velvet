package com.velvet.feature.details

import com.velvet.core.model.StreamSource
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
import com.velvet.feature.api.VelvetData
import com.velvet.feature.api.WatchStateRepository
import com.velvet.feature.api.WriteOutcome
import com.velvet.feature.api.pick
import com.velvet.ui.KeyTarget
import com.velvet.ui.RemoteKey
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** The title screen's state, over stand-in data. */
@OptIn(ExperimentalCoroutinesApi::class)
class DetailsStateTest {
    private val film = Title("movie:fixture", "Fixture", TitleKind.Movie)

    private fun source(id: String, quality: String, hash: Char) =
        SourceOption(id, quality, "", "", "", "Relay", stream = StreamSource.RemoteTorrent(infoHash = hash.toString().repeat(40), fileIdx = 0))

    // The first is the better picture and so the default; the second is what the viewer ends up choosing.
    private val offered = listOf(source("s0", "4K", 'a'), source("s1", "1080p", 'b'))

    private val data = VelvetData(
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
            override suspend fun details(titleId: String) = TitleDetails(film, emptyList(), null, emptyList())
            override suspend fun episodes(titleId: String, season: Int): List<Episode> = emptyList()
            override suspend fun sources(titleId: String, season: Int?, episode: Int?) = offered
            override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem? = null
        },
        search = object : SearchRepository {
            override suspend fun trending() = SearchResults("", emptyList(), emptyList())
            override suspend fun search(query: String) = SearchResults(query, emptyList(), emptyList())
        },
    )

    private class Plays : DetailsNavigator {
        val startedWith = mutableListOf<Int?>()
        override fun openDetails(titleId: String) = Unit
        override fun play(titleId: String, season: Int?, episode: Int?, sourceIndex: Int?) {
            startedWith += sourceIndex
        }
        override fun close(screen: KeyTarget) = Unit
        override fun message(text: String) = Unit
    }

    @Test
    fun afterASourceSwitchInThePlayerTheLabelNamesTheSourcePlayWillUse() = runTest {
        val nav = Plays()
        val state = DetailsState(film.id, data, nav, backgroundScope)
        runCurrent()
        assertEquals("the default is the better picture", 0, state.sourceIndex)

        // Play starts the default, which does not work. In the player the viewer switches to
        // the other source; the player remembers that, and the viewer comes back to this screen.
        state.onRemoteKey(RemoteKey.Enter)
        data.sourcePicks.remember(film.id, offered[1].pick)
        runCurrent()

        // Before anything is pressed, the screen already names the source just chosen.
        assertEquals("the Source label", offered[1], state.sources[state.sourceIndex])

        state.onRemoteKey(RemoteKey.Enter)
        assertEquals("and Play starts that same source", listOf<Int?>(0, 1), nav.startedWith)
    }

    @Test
    fun aChoiceMadeForAnotherTitleChangesNothingHere() = runTest {
        val state = DetailsState(film.id, data, Plays(), backgroundScope)
        runCurrent()
        data.sourcePicks.remember("movie:other", offered[1].pick)
        runCurrent()
        assertEquals(0, state.sourceIndex)
    }
}
