package com.velvet.feature.search

import com.velvet.feature.api.Episode
import com.velvet.feature.api.HomeRepository
import com.velvet.feature.api.HomeRow
import com.velvet.feature.api.PlaybackItem
import com.velvet.feature.api.SearchRepository
import com.velvet.feature.api.SearchResults
import com.velvet.feature.api.Section
import com.velvet.feature.api.SourceOption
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SearchVoiceTest {
    private fun title(name: String) = Title(id = name.lowercase().replace(' ', '-'), name = name, kind = TitleKind.Movie)

    /** Per query: the batches each addon answers with, and after how long. */
    private var answers: (String) -> List<Pair<Long, List<Title>>> = { emptyList() }
    private val asked = mutableListOf<String>()
    private val cancelled = mutableListOf<String>()

    private fun data() = VelvetData(
        home = object : HomeRepository {
            override val featured: Flow<List<Title>> = flowOf(emptyList())
            override fun rows(section: Section): Flow<List<HomeRow>> =
                flowOf(if (section == Section.Library) listOf(HomeRow.Posters("lib", "Movies", listOf(title("Mine")))) else emptyList())
        },
        watchState = object : WatchStateRepository {
            override val watchlist: StateFlow<Set<String>> = MutableStateFlow(emptySet())
            override val watched: StateFlow<Set<String>> = MutableStateFlow(emptySet())
            override suspend fun setOnWatchlist(titleId: String, on: Boolean) = WriteOutcome.Saved
            override suspend fun setWatched(titleId: String, watched: Boolean) = WriteOutcome.Saved
        },
        titles = object : TitleRepository {
            override suspend fun details(titleId: String) = null
            override suspend fun episodes(titleId: String, season: Int) = emptyList<Episode>()
            override suspend fun sources(titleId: String, season: Int?, episode: Int?) = emptyList<SourceOption>()
            override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem? = null
            override fun watch(titleId: String): Flow<TitleWatch> = flowOf(TitleWatch())
        },
        search = object : SearchRepository {
            override suspend fun trending() = SearchResults("", emptyList(), emptyList())
            override fun search(query: String): Flow<SearchResults> = flow {
                asked += query
                val found = mutableListOf<Title>()
                try {
                    var at = 0L
                    for ((after, batch) in answers(query).sortedBy { it.first }) {
                        delay(after - at); at = after
                        found += batch
                        emit(SearchResults(query, found.take(4), found.drop(4)))
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    cancelled += query; throw e
                }
            }
        },
    )

    private val nav = object : SearchNavigator {
        override fun openDetails(titleId: String) = Unit
        override fun openTab(tab: Tab) = Unit
    }

    private class Recognizer {
        var events: VoiceEvents? = null
        var bias: List<String> = emptyList()
    }

    private fun stateWithVoice(scope: kotlinx.coroutines.CoroutineScope): Pair<SearchState, Recognizer> {
        val rec = Recognizer()
        val state = SearchState(data(), nav, scope)
        state.startVoice = { bias, events -> rec.bias = bias; rec.events = events }
        state.micAvailability(true)
        return state to rec
    }

    private fun SearchState.pressMic() { focus.focus(QUERY, 0); onRemoteKey(RemoteKey.Enter) }

    @Test
    fun listeningShowsOnlyOnceTheMicrophoneIsReady() = runTest {
        val (state, rec) = stateWithVoice(backgroundScope)
        runCurrent()
        state.pressMic()
        assertEquals(VoicePhase.Starting, state.voice)
        assertTrue(state.listening)
        rec.events!!.ready()
        assertEquals(VoicePhase.Listening, state.voice)
        rec.events!!.nothing()
        assertEquals(VoicePhase.Idle, state.voice)
    }

    @Test
    fun partialTranscriptsDriveTheLiveSearchWhileTheUserSpeaks() = runTest {
        answers = { q -> listOf(0L to listOf(title(q.replaceFirstChar { it.uppercase() }))) }
        val (state, rec) = stateWithVoice(backgroundScope)
        runCurrent()
        state.pressMic(); rec.events!!.ready()
        rec.events!!.partial("dun")
        assertEquals("dun", state.query)
        assertTrue(state.heardSomething)
        assertEquals(VoicePhase.Listening, state.voice)
        rec.events!!.partial("dune part")
        advanceTimeBy(300L); runCurrent()
        assertEquals("dune part", state.query)
        assertEquals("dune part", state.results?.query)
        assertEquals(listOf("dune part"), asked)
    }

    @Test
    fun theFinalPickIsTheHypothesisWhoseTopResultIsARealTitle() = runTest {
        answers = { q ->
            when (q) {
                "the wit share" -> listOf(0L to listOf(title("Share the Wit Club")))
                "the witcher" -> listOf(0L to listOf(title("The Witcher")))
                else -> emptyList()
            }
        }
        val (state, rec) = stateWithVoice(backgroundScope)
        runCurrent()
        state.pressMic(); rec.events!!.ready()
        rec.events!!.results(listOf("the wit share", "the witcher", "the wit share"))
        assertEquals(VoicePhase.Idle, state.voice)
        assertEquals("the wit share", state.query)
        advanceTimeBy(10_000L); runCurrent()
        assertEquals("the witcher", state.query)
        assertEquals("The Witcher", state.results?.top?.first()?.name)
    }

    @Test
    fun whenEveryHypothesisMatchesEquallyTheRecognizersFirstChoiceStays() = runTest {
        answers = { q -> listOf(0L to listOf(title(q))) }
        val (state, rec) = stateWithVoice(backgroundScope)
        runCurrent()
        state.pressMic(); rec.events!!.ready()
        rec.events!!.results(listOf("heat", "heath"))
        advanceTimeBy(10_000L); runCurrent()
        assertEquals("heat", state.query)
    }

    @Test
    fun aLateCallbackFromACancelledListeningIsIgnored() = runTest {
        val (state, rec) = stateWithVoice(backgroundScope)
        runCurrent()
        state.pressMic()
        val old = rec.events!!
        state.onRemoteKey(RemoteKey.Back)
        assertFalse(state.listening)
        old.ready(); old.partial("stale")
        assertEquals(VoicePhase.Idle, state.voice)
        assertEquals("", state.query)
    }

    @Test
    fun voiceIsBiasedTowardsTheUsersLibraryTitles() = runTest {
        val (state, rec) = stateWithVoice(backgroundScope)
        runCurrent()
        state.pressMic()
        assertEquals(listOf("Mine"), rec.bias)
    }

    @Test
    fun aFastAddonShowsBeforeASlowOneAnswers() = runTest {
        answers = { listOf(100L to listOf(title("Fast Hit")), 5_000L to listOf(title("Slow Hit"))) }
        val state = SearchState(data(), nav, backgroundScope)
        runCurrent()
        state.typed("hit")
        advanceTimeBy(250L + 150L); runCurrent()
        assertEquals(listOf("Fast Hit"), state.results!!.top.map { it.name })
        assertEquals(listOf("Fast Hit"), state.suggestions)
        advanceTimeBy(5_000L); runCurrent()
        assertEquals(listOf("Fast Hit", "Slow Hit"), state.results!!.top.map { it.name })
    }

    @Test
    fun aNewKeystrokeCancelsTheSearchStillWaitingForSlowAddons() = runTest {
        answers = { q -> listOf(100L to listOf(title("$q fast")), 5_000L to listOf(title("$q slow"))) }
        val state = SearchState(data(), nav, backgroundScope)
        runCurrent()
        state.typed("he")
        advanceTimeBy(400L); runCurrent()
        state.typed("hea")
        advanceTimeBy(400L); runCurrent()
        assertEquals(listOf("he"), cancelled)
        advanceTimeBy(10_000L); runCurrent()
        assertEquals(listOf("hea fast", "hea slow"), state.results!!.top.map { it.name })
    }

    @Test
    fun focusStaysOnTheSameTitleWhenALaterAddonAddsResults() = runTest {
        answers = { listOf(100L to listOf(title("A"), title("B")), 1_000L to listOf(title("C"))) }
        val state = SearchState(data(), nav, backgroundScope)
        runCurrent()
        state.typed("x")
        advanceTimeBy(400L); runCurrent()
        state.onRemoteKey(RemoteKey.Down); state.onRemoteKey(RemoteKey.Right)
        assertEquals(TOP to 1, state.focus.zoneId to state.focus.index)
        advanceTimeBy(10_000L); runCurrent()
        assertEquals(TOP to 1, state.focus.zoneId to state.focus.index)
    }
}
