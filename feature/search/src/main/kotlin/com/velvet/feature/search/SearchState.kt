package com.velvet.feature.search

import androidx.compose.runtime.*
import com.velvet.feature.api.HomeRow
import com.velvet.feature.api.SearchResults
import com.velvet.feature.api.Section
import com.velvet.feature.api.VelvetData
import com.velvet.feature.api.searchMatch
import com.velvet.ui.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

interface SearchNavigator {
    fun openDetails(titleId: String)
    fun openTab(tab: Tab)
}

internal const val QUERY = "query"
internal const val CHIPS = "chips"
/** The query zone: the field, then the mic to its right when voice search is available. */
internal const val FIELD_INDEX = 0
internal const val MIC_INDEX = 1
internal const val TOP = "top"
internal const val MORE = "more"
private const val SEARCH_DEBOUNCE_MS = 250L
private const val SUGGESTION_COUNT = 5
private const val VOICE_PICK_WAIT_MS = 2_000L
private const val BIAS_LIMIT = 100

enum class VoicePhase { Idle, Starting, Listening }

/** What the speech recognizer reports during one voice search. */
interface VoiceEvents {
    /** The microphone is open: only now may the screen say it is listening. */
    fun ready()
    fun partial(text: String)
    /** The recognizer's hypotheses, most likely first. */
    fun results(hypotheses: List<String>)
    /** Heard nothing, or the listening was cancelled. */
    fun nothing()
    /** This recognizer failed: try the next voice route for the same listening. */
    fun broken()
}

/**
 * Picks the hypothesis whose top search result best matches it as a title, so "the witcher" wins over
 * "the wit share" when only the former names a real title. Ties keep the recognizer's order.
 */
suspend fun pickHypothesis(hypotheses: List<String>, topMatch: suspend (String) -> String?): String = coroutineScope {
    val tops = hypotheses.map { h -> async { topMatch(h) } }.awaitAll()
    val worst = com.velvet.feature.api.SearchMatch.entries.size
    hypotheses[hypotheses.indices.minBy { i -> tops[i]?.let { searchMatch(hypotheses[i], it).ordinal } ?: worst }]
}

class SearchState(
    private val data: VelvetData,
    private val nav: SearchNavigator,
    private val scope: CoroutineScope,
) : KeyTarget {
    /** The languages the viewer speaks, which voice search listens for alongside the TV's own. */
    val spokenLanguages: List<String> get() = data.trackPreferences.preferences.value.spoken

    var query by mutableStateOf("")
        private set
    var voice by mutableStateOf(VoicePhase.Idle)
        private set
    /** True once a partial transcript replaced "Listening…" with what the recognizer hears. */
    var heardSomething by mutableStateOf(false)
        private set
    val listening: Boolean get() = voice != VoicePhase.Idle
    var micAvailable by mutableStateOf(false)
        private set
    var results by mutableStateOf<SearchResults?>(null)
        private set

    /** Titles offered to the TV keyboard as completions: the current results for what was typed. */
    val suggestions: List<String>
        get() = results?.takeIf { query.isNotBlank() && it.query == query }
            ?.let { r -> r.matchedNames.distinct().take(SUGGESTION_COUNT) }.orEmpty()

    /** The viewer's recent searches on this TV, newest first. */
    var recents by mutableStateOf(data.recentSearches.recent())
        private set

    /**
     * The chips under the field: recent searches while it is empty, title suggestions while typing. While a new
     * search is still on its way the titles of the one before stay, so the chips do not blink at every letter.
     */
    val chips: List<String>
        get() = if (query.isBlank()) recents
        else results?.takeIf { it.query.isNotBlank() }?.matchedNames?.distinct()?.filterNot { it.equals(query, ignoreCase = true) }?.take(SUGGESTION_COUNT).orEmpty()

    var startVoice: ((bias: List<String>, events: VoiceEvents) -> Unit)? = null
    /** The next voice route after the recognizer broke; null when there is none. */
    var retryVoice: ((events: VoiceEvents) -> Unit)? = null
    var cancelVoice: (() -> Unit)? = null
    /** Opens the TV's own keyboard on the query field. */
    var openKeyboard: (() -> Unit)? = null
    var closeKeyboard: (() -> Unit)? = null

    val topState = CardRowState()
    val moreState = CardRowState()
    private var searchJob: Job? = null
    private var pickJob: Job? = null
    private var voiceSession = 0
    private var biasTitles: List<String> = emptyList()
    private var biasLoad: Job? = null
    /** The query whose results the keyboard's Search key asked to go to, until they arrive. */
    private var submitted: String? = null

    val focus: ZoneFocus = ZoneFocus(
        listOf(
            railZone(Tab.Search, { focus }, { QUERY }) { nav.openTab(it) },
            Zone(
                QUERY, count = { if (micAvailable) 2 else 1 }, enter = { FIELD_INDEX },
                neighbors = { when (it) { RemoteKey.Down -> listOf(CHIPS, TOP, MORE); RemoteKey.Left -> listOf(TABS_ZONE); else -> emptyList() } },
                onAct = { if (it == MIC_INDEX) listen() else openKeyboard?.invoke() },
            ),
            Zone(
                CHIPS, count = { chips.size }, fresh = true,
                neighbors = { when (it) { RemoteKey.Up -> listOf(QUERY); RemoteKey.Down -> listOf(TOP, MORE); RemoteKey.Left -> listOf(TABS_ZONE); else -> emptyList() } },
                onAct = { i -> chips.getOrNull(i)?.let(::pick) },
            ),
            Zone(
                TOP, count = { results?.top?.size ?: 0 },
                neighbors = { when (it) { RemoteKey.Up -> listOf(CHIPS, QUERY); RemoteKey.Down -> listOf(MORE); RemoteKey.Left -> listOf(TABS_ZONE); else -> emptyList() } },
                onAct = { i -> results?.top?.getOrNull(i)?.let { open(it.id) } },
            ),
            Zone(
                MORE, count = { results?.more?.size ?: 0 },
                neighbors = { when (it) { RemoteKey.Up -> listOf(TOP, CHIPS, QUERY); RemoteKey.Left -> listOf(TABS_ZONE); else -> emptyList() } },
                onAct = { i -> results?.more?.getOrNull(i)?.let { open(it.id) } },
            ),
        ),
        start = QUERY,
    )

    init { runSearch() }

    fun micAvailability(available: Boolean) {
        if (available) loadBias()
        if (available == micAvailable) return
        micAvailable = available
        if (!available && focus.selected(QUERY) == MIC_INDEX) {
            if (focus.zoneId == QUERY) focus.focus(QUERY, FIELD_INDEX) else {
                val z = focus.zoneId; val i = focus.index; focus.focus(QUERY, FIELD_INDEX); focus.focus(z, i)
            }
        }
    }

    /** A chip: run that search, put the keyboard away and go to its results. */
    fun pick(text: String) {
        if (listening) { cancelVoice?.invoke(); stopVoice() }
        pickJob?.cancel()
        closeKeyboard?.invoke()
        remember(text)
        updateQuery(text)
        val r = results
        if (r != null && r.query == query && !r.isEmpty) { submitted = null; focusFirstResult(r) } else submitted = query
    }

    private fun open(titleId: String) {
        remember(query)
        nav.openDetails(titleId)
    }

    private fun remember(text: String) {
        if (text.isBlank()) return
        data.recentSearches.remember(text.trim())
        recents = data.recentSearches.recent()
    }

    /** Text the TV keyboard typed into the query field, or a completion it picked. */
    fun typed(text: String) {
        if (text == query) return
        if (listening) { cancelVoice?.invoke(); stopVoice() }
        pickJob?.cancel()
        submitted = null
        updateQuery(text)
    }

    /** The keyboard's Search key: put the keyboard away and go to the results. */
    fun keyboardSearch() {
        closeKeyboard?.invoke()
        remember(query)
        val r = results
        if (r != null && r.query == query && !r.isEmpty) { submitted = null; focusFirstResult(r) } else submitted = query
    }

    private fun focusFirstResult(r: SearchResults) =
        if (r.top.isNotEmpty()) focus.focus(TOP, 0) else if (r.more.isNotEmpty()) focus.focus(MORE, 0) else false

    private fun updateQuery(text: String) {
        if (text == query) return
        query = text
        runSearch()
    }

    private fun runSearch() {
        searchJob?.cancel()
        val q = query
        searchJob = scope.launch {
            if (q.isBlank()) { show(data.search.trending(), first = true); return@launch }
            delay(SEARCH_DEBOUNCE_MS)
            var first = true
            data.search.search(q).collect { show(it, first); first = false }
        }
    }

    private suspend fun show(found: SearchResults, first: Boolean) {
        showResults(found, first)
        // The chips under the field went away (a picked chip's search found no titles to suggest): back to the field.
        if (focus.zoneId == CHIPS && chips.isEmpty()) focus.focus(QUERY)
    }

    private suspend fun showResults(found: SearchResults, first: Boolean) {
        val keep = if (first) null else focusedTitle()
        results = found
        if (submitted != null && submitted == found.query && !found.isEmpty) {
            submitted = null
            focus.forget(TOP); focus.forget(MORE)
            focusFirstResult(found)
            topState.scrollToItem(0); moreState.scrollToItem(0)
            return
        }
        if (keep != null) {
            val top = found.top.indexOfFirst { it.id == keep }
            val more = found.more.indexOfFirst { it.id == keep }
            if (top >= 0 && focus.focus(TOP, top)) return
            if (more >= 0 && focus.focus(MORE, more)) return
        }
        focus.forget(TOP); focus.forget(MORE)
        reconcileResultsFocus(found)
        topState.scrollToItem(0); moreState.scrollToItem(0)
    }

    private fun focusedTitle(): String? = when (focus.zoneId) {
        TOP -> results?.top?.getOrNull(focus.index)?.id
        MORE -> results?.more?.getOrNull(focus.index)?.id
        else -> null
    }

    private fun reconcileResultsFocus(found: SearchResults) = when (focus.zoneId) {
        TOP -> when { found.top.isNotEmpty() -> focus.focus(TOP, 0); found.more.isNotEmpty() -> focus.focus(MORE, 0); else -> focus.focus(QUERY) }
        MORE -> when { found.more.isNotEmpty() -> focus.focus(MORE, 0); found.top.isNotEmpty() -> focus.focus(TOP, 0); else -> focus.focus(QUERY) }
        else -> false
    }

    /** Keeps [biasTitles] current while Search is open, so the mic uses the Home and library titles known when it is pressed. */
    private fun loadBias() {
        if (biasLoad != null) return
        fun names(rows: List<HomeRow>) = rows.flatMap { row ->
            when (row) {
                is HomeRow.ContinueWatching -> row.items.map { it.title.name }
                is HomeRow.Posters -> row.items.map { it.name }
                is HomeRow.Grid -> row.items.map { it.name }
            }
        }
        biasLoad = scope.launch {
            combine(data.home.rows(Section.Library), data.home.rows(Section.Home)) { library, home ->
                val mine = names(library)
                // Half the room for the library, the rest for Home, so neither can crowd the other out.
                (mine.take(BIAS_LIMIT / 2) + names(home) + mine.drop(BIAS_LIMIT / 2)).distinct().take(BIAS_LIMIT)
            }.collect { biasTitles = it }
        }
    }

    private fun listen() {
        val start = startVoice ?: return
        if (listening) return
        closeKeyboard?.invoke()
        pickJob?.cancel()
        submitted = null // the viewer moved on from the keyboard's Search key to the mic
        val session = ++voiceSession
        voice = VoicePhase.Starting
        heardSomething = false
        start(biasTitles, object : VoiceEvents {
            private val live get() = session == voiceSession && listening
            override fun ready() { if (live && voice == VoicePhase.Starting) voice = VoicePhase.Listening }
            override fun partial(text: String) {
                if (!live || text.isBlank()) return
                heardSomething = true
                updateQuery(text.trim())
            }
            override fun results(hypotheses: List<String>) {
                if (!live) return
                stopVoice()
                val heard = hypotheses.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                if (heard.isEmpty()) return
                updateQuery(heard.first())
                if (heard.size > 1) pickJob = scope.launch {
                    val best = pickHypothesis(heard, ::topResultFor)
                    if (query == heard.first()) updateQuery(best)
                }
            }
            override fun nothing() { if (live) stopVoice() }
            override fun broken() {
                if (!live) return
                val retry = retryVoice
                if (retry != null) retry(this) else voiceUnavailable()
            }
        })
    }

    /** The name of the best-ranked match once every addon answered, or of whatever had arrived when the wait ran out. */
    private suspend fun topResultFor(hypothesis: String): String? {
        var latest: SearchResults? = null
        withTimeoutOrNull(VOICE_PICK_WAIT_MS) { data.search.search(hypothesis).collect { latest = it } }
        return latest?.matchedNames?.firstOrNull()
    }

    private fun stopVoice() { voiceSession++; voice = VoicePhase.Idle; heardSomething = false }

    fun voiceUnavailable() { stopVoice(); micAvailability(false) }

    /** The screen's voice binding went away (another screen opened): whatever was listening is gone. */
    fun voiceDetached() { if (listening) stopVoice() }

    /** The app went to the background (e.g. Home pressed): cancel any active voice listening. */
    fun onStop() { if (listening) { cancelVoice?.invoke(); stopVoice() } }

    override fun onRemoteKey(key: RemoteKey): Boolean {
        if (key == RemoteKey.Back) {
            if (listening) { cancelVoice?.invoke(); stopVoice(); return true }
            return focus.backTowardsRail { it == TOP || it == MORE }
        }
        return focus.handle(key)
    }
}
