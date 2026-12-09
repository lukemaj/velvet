package com.velvet.feature.search

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.velvet.feature.api.SearchResults
import com.velvet.feature.api.VelvetData
import com.velvet.ui.KeyTarget
import com.velvet.ui.RemoteKey
import com.velvet.ui.TABS_ZONE
import com.velvet.ui.Tab
import com.velvet.ui.Zone
import com.velvet.ui.ZoneFocus
import com.velvet.ui.tabsZone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

interface SearchNavigator {
    fun openDetails(titleId: String)
    fun openTab(tab: Tab)
}

internal const val KEYBOARD = "kb"
internal const val TOP = "top"
internal const val MORE = "more"
private const val SEARCH_DEBOUNCE_MS = 250L

enum class KeyMode(val keys: String, val switchLabel: String) {
    Letters("abcdefghijklmnopqrstuvwxyz", "123"),
    Symbols("1234567890-'&:.!", "abc"),
}

/** What one position on the keyboard line does. */
sealed interface KeyboardKey {
    data object Mic : KeyboardKey
    data class Character(val char: Char) : KeyboardKey
    data object SwitchMode : KeyboardKey
    data object Space : KeyboardKey
    data object Backspace : KeyboardKey
}

/** The one-line keyboard, left to right. The mic leads when voice input exists. */
fun keyboardLine(mode: KeyMode, micAvailable: Boolean): List<KeyboardKey> = buildList {
    if (micAvailable) add(KeyboardKey.Mic)
    mode.keys.forEach { add(KeyboardKey.Character(it)) }
    add(KeyboardKey.SwitchMode)
    add(KeyboardKey.Space)
    add(KeyboardKey.Backspace)
}

/** The query after a key. Space never leads and never doubles. */
fun applyKey(query: String, key: KeyboardKey): String = when (key) {
    is KeyboardKey.Character -> query + key.char
    KeyboardKey.Space -> if (query.isNotEmpty() && !query.endsWith(' ')) "$query " else query
    KeyboardKey.Backspace -> query.dropLast(1)
    KeyboardKey.Mic, KeyboardKey.SwitchMode -> query
}

/** Search as state: the query, the keyboard line, results as they arrive. */
class SearchState(
    private val data: VelvetData,
    private val nav: SearchNavigator,
    private val scope: CoroutineScope,
) : KeyTarget {
    var query by mutableStateOf("")
        private set
    var mode by mutableStateOf(KeyMode.Letters)
        private set
    var listening by mutableStateOf(false)
        private set
    var micAvailable by mutableStateOf(false)
        private set
    var results by mutableStateOf<SearchResults?>(null)
        private set

    /** Set by the screen: starts voice input and reports the transcript, or null. */
    var startVoice: ((onResult: (String?) -> Unit) -> Unit)? = null
    var cancelVoice: (() -> Unit)? = null

    val line: List<KeyboardKey> get() = keyboardLine(mode, micAvailable)
    val topState = LazyListState()
    val moreState = LazyListState()
    private var searchJob: Job? = null

    val focus = ZoneFocus(
        listOf(
            tabsZone(Tab.Search, below = KEYBOARD) { if (it != Tab.Search) nav.openTab(it) },
            Zone(
                KEYBOARD, count = { line.size },
                // Start on the first letter, not the mic.
                enter = { if (micAvailable) 1 else 0 },
                neighbors = { when (it) { RemoteKey.Up -> listOf(TABS_ZONE); RemoteKey.Down -> listOf(TOP, MORE); else -> emptyList() } },
                onAct = { i -> press(line[i]) },
            ),
            Zone(
                TOP, count = { results?.top?.size ?: 0 },
                neighbors = { when (it) { RemoteKey.Up -> listOf(KEYBOARD); RemoteKey.Down -> listOf(MORE); else -> emptyList() } },
                onAct = { i -> results?.top?.getOrNull(i)?.let { nav.openDetails(it.id) } },
            ),
            Zone(
                MORE, count = { results?.more?.size ?: 0 },
                neighbors = { if (it == RemoteKey.Up) listOf(TOP, KEYBOARD) else emptyList() },
                onAct = { i -> results?.more?.getOrNull(i)?.let { nav.openDetails(it.id) } },
            ),
        ),
        start = KEYBOARD,
    )

    init {
        runSearch()
    }

    /** Called once the screen knows whether the device can recognise speech. */
    fun micAvailability(available: Boolean) {
        if (available == micAvailable) return
        val onKeyboard = focus.zoneId == KEYBOARD
        val shift = if (available) 1 else -1
        val index = focus.selected(KEYBOARD)
        micAvailable = available
        // Keep focus on the same key when the mic joins or leaves the line.
        if (focus.hasVisited(KEYBOARD)) {
            val target = (index + shift).coerceAtLeast(0)
            if (onKeyboard) focus.focus(KEYBOARD, target) else { val z = focus.zoneId; val i = focus.index; focus.focus(KEYBOARD, target); focus.focus(z, i) }
        }
    }

    private fun press(key: KeyboardKey) {
        when (key) {
            KeyboardKey.Mic -> listen()
            KeyboardKey.SwitchMode -> {
                mode = if (mode == KeyMode.Letters) KeyMode.Symbols else KeyMode.Letters
                // Stay on the switch key; the line changed length under it.
                focus.focus(KEYBOARD, line.indexOf(KeyboardKey.SwitchMode))
            }
            else -> updateQuery(applyKey(query, key))
        }
    }

    private fun updateQuery(text: String) {
        if (text == query) return
        query = text
        runSearch()
    }

    private fun runSearch() {
        searchJob?.cancel()
        val q = query
        searchJob = scope.launch {
            // Typing fast asks once, for the last query, instead of once per letter.
            if (q.isNotBlank()) delay(SEARCH_DEBOUNCE_MS)
            val found = if (q.isBlank()) data.search.trending() else data.search.search(q)
            results = found
            focus.forget(TOP)
            focus.forget(MORE)
            reconcileResultsFocus(found)
            topState.scrollToItem(0)
            moreState.scrollToItem(0)
        }
    }

    /**
     * When new results replace the old ones while focus sits in a results row,
     * move focus to a valid card in the new results (or back to the keyboard if empty)
     * so focus never points past the end or stays hidden in an emptied MORE row.
     */
    private fun reconcileResultsFocus(found: SearchResults) {
        when (focus.zoneId) {
            TOP -> when {
                found.top.isNotEmpty() -> focus.focus(TOP, 0)
                found.more.isNotEmpty() -> focus.focus(MORE, 0)
                else -> focus.focus(KEYBOARD)
            }
            MORE -> when {
                found.more.isNotEmpty() -> focus.focus(MORE, 0)
                found.top.isNotEmpty() -> focus.focus(TOP, 0)
                else -> focus.focus(KEYBOARD)
            }
        }
    }

    private fun listen() {
        val start = startVoice ?: return
        if (listening) return
        listening = true
        start { transcript ->
            listening = false
            if (!transcript.isNullOrBlank()) updateQuery(transcript.trim())
        }
    }

    /** Holding OK on backspace keeps deleting. */
    override val okRepeats: Boolean get() = focus.zoneId == KEYBOARD && line.getOrNull(focus.index) == KeyboardKey.Backspace

    /** The mic key failed for good on this device: take it off the line. */
    fun voiceUnavailable() {
        listening = false
        micAvailability(false)
    }

    override fun onRemoteKey(key: RemoteKey): Boolean {
        if (key == RemoteKey.Back) {
            if (listening) {
                cancelVoice?.invoke()
                listening = false
                return true
            }
            return false
        }
        return focus.handle(key)
    }
}
