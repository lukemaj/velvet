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
import com.velvet.feature.api.rankSearch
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
    private var libraryTitles = listOf(title("Mine"))
    /** Names a card shows instead of the matched one, as when the app already knew the title under another name. */
    private var cardNames = emptyMap<String, String>()
    private val homeRows = MutableStateFlow<List<HomeRow>>((1..3).map { row -> HomeRow.Posters("row$row", "Row $row", (1..50).map { title("Home $row $it") }) })
    private val cancelled = mutableListOf<String>()

    private fun data() = VelvetData(
        home = object : HomeRepository {
            override val featured: Flow<List<Title>> = flowOf(emptyList())
            override fun rows(section: Section): Flow<List<HomeRow>> =
                if (section == Section.Library) flowOf(listOf(HomeRow.Posters("lib", "Movies", libraryTitles))) else homeRows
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
                        val ranked = rankSearch(query, found)
                        val cards = ranked.map { t -> cardNames[t.name]?.let { t.copy(name = it) } ?: t }
                        emit(SearchResults(query, cards.take(4), cards.drop(4), ranked.map { it.name }))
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
        var starts = 0
        val retried = mutableListOf<VoiceEvents>()
    }

    private fun stateWithVoice(scope: kotlinx.coroutines.CoroutineScope): Pair<SearchState, Recognizer> {
        val rec = Recognizer()
        val state = SearchState(data(), nav, scope)
        state.startVoice = { bias, events -> rec.bias = bias; rec.events = events; rec.starts++ }
        state.retryVoice = { events -> rec.retried += events }
        state.micAvailability(true)
        return state to rec
    }

    private fun SearchState.pressMic() { focus.focus(QUERY, MIC_INDEX); onRemoteKey(RemoteKey.Enter) }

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
        assertEquals("Mine", rec.bias.first())
        assertEquals(100, rec.bias.size)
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
    fun focusFollowsTheSameTitleWhenALaterAddonRanksAheadOfIt() = runTest {
        answers = { listOf(100L to listOf(title("A x"), title("B x")), 1_000L to listOf(title("X"))) }
        val opened = mutableListOf<String>()
        val state = SearchState(data(), object : SearchNavigator {
            override fun openDetails(titleId: String) { opened += titleId }
            override fun openTab(tab: Tab) = Unit
        }, backgroundScope)
        runCurrent()
        state.typed("x")
        advanceTimeBy(400L); runCurrent()
        state.onRemoteKey(RemoteKey.Down); state.onRemoteKey(RemoteKey.Down); state.onRemoteKey(RemoteKey.Right) // past the suggestion chips
        assertEquals(TOP to 1, state.focus.zoneId to state.focus.index)
        advanceTimeBy(10_000L); runCurrent()
        assertEquals(listOf("X", "A x", "B x"), state.results!!.top.map { it.name })
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(listOf("b-x"), opened)
    }

    @Test
    fun theVoicePickWaitsForEveryAddonWithinItsDeadlineBeforeJudging() = runTest {
        answers = { q ->
            when (q) {
                "the wit share" -> listOf(0L to listOf(title("Share the Wit Club")))
                "the witcher" -> listOf(50L to listOf(title("Witches")), 100L to listOf(title("The Witcher")))
                else -> emptyList()
            }
        }
        val (state, rec) = stateWithVoice(backgroundScope)
        runCurrent()
        state.pressMic(); rec.events!!.ready()
        rec.events!!.results(listOf("the wit share", "the witcher"))
        advanceTimeBy(10_000L); runCurrent()
        assertEquals("the witcher", state.query)
    }

    @Test
    fun aFullTitleBeatsTheRecognizersShorterFirstGuess() = runTest {
        answers = { listOf(0L to listOf(title("Dune: Part Two"))) }
        val (state, rec) = stateWithVoice(backgroundScope)
        runCurrent()
        state.pressMic(); rec.events!!.ready()
        rec.events!!.results(listOf("dune part", "dune part two"))
        advanceTimeBy(10_000L); runCurrent()
        assertEquals("dune part two", state.query)
    }

    @Test
    fun aBrokenRecognizerTriesTheNextRouteOnlyWhileItsListeningIsLive() = runTest {
        val (state, rec) = stateWithVoice(backgroundScope)
        runCurrent()
        state.pressMic()
        val first = rec.events!!
        first.broken()
        assertEquals(listOf(first), rec.retried)

        state.onRemoteKey(RemoteKey.Back)
        first.broken()
        assertEquals(1, rec.retried.size)
        assertTrue(state.micAvailable)
    }

    @Test
    fun aBrokenRecognizerWithNoOtherRouteTurnsTheMicOff() = runTest {
        val (state, rec) = stateWithVoice(backgroundScope)
        state.retryVoice = null
        runCurrent()
        state.pressMic()
        rec.events!!.broken()
        assertFalse(state.listening)
        assertFalse(state.micAvailable)
    }

    @Test
    fun leavingSearchWhileListeningLetsTheMicStartAgainOnReturn() = runTest {
        val (state, rec) = stateWithVoice(backgroundScope)
        runCurrent()
        state.pressMic(); rec.events!!.ready()
        val old = rec.events!!
        state.voiceDetached()
        assertFalse(state.listening)
        old.partial("stale")
        assertEquals("", state.query)
        state.pressMic()
        assertEquals(2, rec.starts)
        assertEquals(VoicePhase.Starting, state.voice)
    }

    @Test
    fun keyboardSearchDuringTheDebounceWaitsForTheNewQuerysResults() = runTest {
        answers = { q -> listOf(100L to listOf(title("$q hit"))) }
        val opened = mutableListOf<String>()
        val state = SearchState(data(), object : SearchNavigator {
            override fun openDetails(titleId: String) { opened += titleId }
            override fun openTab(tab: Tab) = Unit
        }, backgroundScope)
        runCurrent()
        state.typed("old")
        advanceTimeBy(1_000L); runCurrent()
        assertEquals(listOf("old hit"), state.results!!.top.map { it.name })

        state.typed("new")
        state.keyboardSearch()
        assertEquals(QUERY, state.focus.zoneId)
        advanceTimeBy(1_000L); runCurrent()
        assertEquals(TOP to 0, state.focus.zoneId to state.focus.index)
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(listOf("new-hit"), opened)
    }

    @Test
    fun keyboardSearchFromEmptyResultsMovesToTheResultsOnceTheyArrive() = runTest {
        answers = { q -> if (q == "none") emptyList() else listOf(100L to listOf(title("Found"))) }
        val state = SearchState(data(), nav, backgroundScope)
        runCurrent()
        state.typed("none")
        advanceTimeBy(1_000L); runCurrent()
        assertTrue(state.results!!.isEmpty)
        state.typed("found")
        state.keyboardSearch()
        advanceTimeBy(1_000L); runCurrent()
        assertEquals(TOP to 0, state.focus.zoneId to state.focus.index)
    }

    @Test
    fun aFullLibraryLeavesRoomForHomeTitlesInTheVoiceBias() = runTest {
        libraryTitles = (1..120).map { title("Library $it") }
        val (state, rec) = stateWithVoice(backgroundScope)
        runCurrent()
        state.pressMic()
        assertEquals(100, rec.bias.size)
        assertTrue("Library 1" in rec.bias)
        assertTrue("Home 1 1" in rec.bias)
    }

    @Test
    fun anAbandonedSubmitDoesNotMoveFocusWhenTheSameTextIsTypedAgain() = runTest {
        answers = { q -> listOf(100L to listOf(title("$q hit"))) }
        val state = SearchState(data(), nav, backgroundScope)
        runCurrent()
        state.typed("ab")
        state.keyboardSearch() // before any answer: waits for "ab"
        state.typed("abc")
        state.typed("ab")
        advanceTimeBy(1_000L); runCurrent()
        assertEquals("ab", state.results!!.query)
        assertEquals(QUERY, state.focus.zoneId)
    }

    @Test
    fun homeTitlesThatArriveBeforeTheMicPressAreInTheBias() = runTest {
        homeRows.value = emptyList()
        val (state, rec) = stateWithVoice(backgroundScope)
        runCurrent()
        advanceTimeBy(120L)
        homeRows.value = listOf(HomeRow.Posters("late", "Late", listOf(title("Arrived Late"))))
        runCurrent()
        state.pressMic()
        assertTrue("Arrived Late" in rec.bias)
    }

    @Test
    fun switchingToTheMicDropsAPendingKeyboardSubmit() = runTest {
        answers = { q -> listOf(1_000L to listOf(title("$q hit"))) }
        val (state, rec) = stateWithVoice(backgroundScope)
        runCurrent()
        state.typed("ab")
        state.keyboardSearch() // waits for "ab"
        state.pressMic(); rec.events!!.ready()
        rec.events!!.partial("a")
        rec.events!!.results(listOf("ab"))
        advanceTimeBy(5_000L); runCurrent()
        assertEquals("ab", state.results!!.query)
        assertEquals(QUERY, state.focus.zoneId)
    }

    @Test
    fun suggestionsAndTheVoicePickUseMatchedNamesNotWhatTheCardsShow() = runTest {
        cardNames = mapOf("The Witcher" to "Wiedzmin")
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
        rec.events!!.results(listOf("the wit share", "the witcher"))
        advanceTimeBy(10_000L); runCurrent()
        assertEquals("the witcher", state.query)
        assertEquals(listOf("Wiedzmin"), state.results!!.top.map { it.name })
        assertEquals(listOf("The Witcher"), state.suggestions)
    }
}
