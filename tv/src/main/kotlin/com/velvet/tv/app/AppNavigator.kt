package com.velvet.tv.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.velvet.feature.api.Title
import com.velvet.feature.api.TitleKind
import com.velvet.feature.api.VelvetData
import com.velvet.feature.details.DetailsNavigator
import com.velvet.feature.details.DetailsState
import com.velvet.feature.home.HomeNavigator
import com.velvet.feature.home.HomeState
import com.velvet.feature.player.PlaybackDeps
import com.velvet.feature.player.PlayerNavigator
import com.velvet.feature.player.PlayerState
import com.velvet.feature.search.SearchNavigator
import com.velvet.feature.search.SearchState
import com.velvet.ui.KeyTarget
import com.velvet.ui.RemoteKey
import com.velvet.ui.Tab
import com.velvet.ui.ToastState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** One screen on the stack: its state and the scope that state loads in. */
class Entry(val id: Int, val state: KeyTarget, val scope: CoroutineScope)

/**
 * The screen stack. Screens keep their state while covered, so Back returns
 * to the same row and card; a screen's scope ends when it leaves the stack.
 */
class AppNavigator(
    private val data: VelvetData,
    private val playbackDeps: PlaybackDeps?,
    private val appScope: CoroutineScope,
) : HomeNavigator, DetailsNavigator, SearchNavigator, PlayerNavigator {
    val stack = mutableStateListOf<Entry>()
    val toast = ToastState(appScope)

    /** True when the last change removed a screen: the transition runs backwards. */
    var popping by mutableStateOf(false)
        private set
    private var nextId = 0

    val top: Entry? get() = stack.lastOrNull()

    init {
        push { HomeState(data, this, it) }
    }

    private fun push(build: (CoroutineScope) -> KeyTarget) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        popping = false
        stack.add(Entry(nextId++, build(scope), scope))
    }

    private fun dispose(entry: Entry) {
        (entry.state as? PlayerState)?.release()
        entry.scope.cancel()
    }

    private fun pop(): Boolean {
        if (stack.size < 2) return false
        popping = true
        dispose(stack.removeAt(stack.lastIndex))
        return true
    }

    fun onKey(key: RemoteKey): Boolean {
        val entry = top ?: return false
        if (entry.state.onRemoteKey(key)) return true
        return key == RemoteKey.Back && pop()
    }

    fun onStop() = (top?.state as? PlayerState)?.onStop()
    fun onStart() = (top?.state as? PlayerState)?.onStart()

    // ---- navigation the screens ask for ----

    override fun openDetails(titleId: String) = push { DetailsState(titleId, data, this, it) }

    override fun play(title: Title) {
        if (title.kind == TitleKind.Movie) return play(title.id, null, null, 0)
        appScope.launch {
            val details = data.titles.details(title.id) ?: return@launch
            val p = details.progress
            play(title.id, p?.season ?: details.seasons.firstOrNull() ?: 1, p?.episode ?: 1, 0)
        }
    }

    override fun play(titleId: String, season: Int?, episode: Int?, sourceIndex: Int) =
        push { PlayerState(titleId, season, episode, sourceIndex, data, this, it, playbackDeps) }

    override fun playNext(titleId: String, season: Int, episode: Int, sourceIndex: Int) {
        // Swap the finished episode's player for the next one's; Back still leads to Details.
        if (top?.state is PlayerState) dispose(stack.removeAt(stack.lastIndex))
        play(titleId, season, episode, sourceIndex)
    }

    override fun openTab(tab: Tab) {
        when (tab) {
            Tab.Search -> if (top?.state !is SearchState) push { SearchState(data, this, it) }
            Tab.Home -> {
                popping = true
                while (stack.size > 1) dispose(stack.removeAt(stack.lastIndex))
            }
            else -> notAvailable(tab.label ?: "Settings")
        }
    }

    override fun back() {
        pop()
    }

    override fun notAvailable(what: String) = toast.show("$what is not available yet")

    /** A Watch Next card or another deep link: velvet://play/<title>?s=&e= */
    fun openPlayback(titleId: String, season: Int?, episode: Int?) {
        while (stack.size > 1) dispose(stack.removeAt(stack.lastIndex))
        play(titleId, season, episode, 0)
    }
}
