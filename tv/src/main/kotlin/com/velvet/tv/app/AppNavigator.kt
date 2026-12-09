package com.velvet.tv.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.velvet.core.data.AccountRepository
import com.velvet.core.data.WatchlistRepository
import com.velvet.feature.account.TraktListsState
import com.velvet.feature.account.AboutState
import com.velvet.feature.account.AccountNavigator
import com.velvet.feature.account.AddonsState
import com.velvet.feature.account.FinishingSignOutState
import com.velvet.feature.account.SettingsState
import com.velvet.feature.account.SignInState
import com.velvet.feature.account.TextEntrySpec
import com.velvet.feature.account.TextEntryState
import com.velvet.feature.account.TraktConnectState
import com.velvet.feature.api.Section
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
import com.velvet.tv.app.data.RealData
import com.velvet.ui.KeyTarget
import com.velvet.ui.RemoteKey
import com.velvet.ui.Tab
import com.velvet.ui.ToastState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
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
    /** The activity's job. Every screen's scope is its child, so none outlives the activity. */
    private val parentJob: Job,
    /** The account behind real data. Null in demo mode, where there is nothing to sign in to. */
    private val account: AccountRepository? = null,
    private val real: RealData? = null,
    private val version: String = "",
    /** Whether a link's title id can be looked up at all. A link that fails this never opens a player. */
    private val knowsTitle: (String) -> Boolean = { true },
    private val watchlist: WatchlistRepository? = null,
) : HomeNavigator, DetailsNavigator, SearchNavigator, PlayerNavigator, AccountNavigator {
    private val appScope = CoroutineScope(SupervisorJob(parentJob) + Dispatchers.Main.immediate)
    val stack = mutableStateListOf<Entry>()
    val toast = ToastState(appScope)

    /** True when the last change removed a screen: the transition runs backwards. */
    var popping by mutableStateOf(false)
        private set
    private var nextId = 0
    private var pendingLink: PlayLink? = null

    val top: Entry? get() = stack.lastOrNull()

    init {
        // Something that could not be saved while the viewer was elsewhere, such as the stop of a play.
        real?.let { appScope.launch { it.messages.collect(toast::show) } }
        if (account == null || real == null) {
            push { HomeState(data, this, it) }
        } else {
            // Which screen comes first, and when the whole stack is replaced, follows what the data
            // adapter says about the account. Not the data layer's raw report: after a sign-out
            // that was cut short that still names the account being signed out.
            appScope.launch { real.gate.collect(::gateIs) }
        }
    }

    private var gateShown: RealData.Gate? = null

    private fun gateIs(gate: RealData.Gate) {
        if (gate == RealData.Gate.Starting || gate == gateShown) return
        val before = gateShown
        gateShown = gate
        val finishing = RealData.Gate.FinishingSignOut
        when {
            before == null -> {
                if (gate == RealData.Gate.SignedIn) real?.sync()
                resetTo(rootFor(gate))
                if (gate == RealData.Gate.SignedIn) pendingLink?.let(::openPlayback)
            }
            // Into or out of "finishing sign-out" everything on screen is replaced.
            gate == finishing || before == finishing -> resetTo(rootFor(gate))
            // Between signed in and signed out the screens move themselves: sign-in opens Home,
            // sign-out opens sign-in, and an account that merely cannot be read keeps its place.
            else -> Unit
        }
    }

    private fun rootFor(gate: RealData.Gate): (CoroutineScope) -> KeyTarget = { scope ->
        when (gate) {
            RealData.Gate.SignedIn -> HomeState(data, this, scope)
            RealData.Gate.FinishingSignOut -> FinishingSignOutState({ real?.retryPending() }, scope)
            else -> SignInState(account!!, this, scope)
        }
    }

    private fun resetTo(build: (CoroutineScope) -> KeyTarget) {
        while (stack.isNotEmpty()) dispose(stack.removeAt(stack.lastIndex))
        push(build)
    }

    private fun popToRoot() {
        popping = true
        while (stack.size > 1) dispose(stack.removeAt(stack.lastIndex))
    }

    private fun push(build: (CoroutineScope) -> KeyTarget) {
        // Not the immediate dispatcher: what a screen starts in its constructor runs after the
        // screen is on the stack, so a screen that gives up at once can still be closed.
        val scope = CoroutineScope(SupervisorJob(parentJob) + Dispatchers.Main)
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

    // A series opened from the hero has no episode yet. The player finds it in its own
    // scope, so going Back before it is found cancels the lookup with the screen.
    override fun play(title: Title) = push {
        PlayerState(title.id, null, null, null, data, this, it, playbackDeps, resumeSeries = title.kind == TitleKind.Series)
    }

    override fun play(titleId: String, season: Int?, episode: Int?, sourceIndex: Int?) =
        push { PlayerState(titleId, season, episode, sourceIndex, data, this, it, playbackDeps) }

    override fun playNext(titleId: String, season: Int, episode: Int, sourceIndex: Int) {
        // Swap the finished episode's player for the next one's; Back still leads to Details.
        if (top?.state is PlayerState) dispose(stack.removeAt(stack.lastIndex))
        play(titleId, season, episode, sourceIndex)
    }

    /** Tabs are top-level: each one replaces whatever sits above Home. */
    override fun openTab(tab: Tab) {
        val accountRepo = account
        if (accountRepo == null && (tab == Tab.Addons || tab == Tab.Settings)) return notAvailable("${tab.label ?: "Settings"} in demo mode")
        popToRoot()
        when (tab) {
            Tab.Home -> Unit
            Tab.Search -> push { SearchState(data, this, it) }
            Tab.Movies -> push { HomeState(data, this, it, Section.Movies) }
            Tab.Series -> push { HomeState(data, this, it, Section.Series) }
            Tab.Library -> push { HomeState(data, this, it, Section.Library) }
            Tab.Addons -> push { AddonsState(accountRepo!!, this, it) }
            Tab.Settings -> push { SettingsState(accountRepo!!, this, it) }
        }
    }

    // ---- account screens ----

    override fun openTextEntry(spec: TextEntrySpec) = push { TextEntryState(spec, this) }
    override fun openTraktConnect() = push { TraktConnectState(account!!, this, it) }
    override fun openAddons() = openTab(Tab.Addons)
    override fun openAbout() = push { AboutState(version) }

    override fun signedIn() {
        // The data adapter syncs an account by itself when it appears.
        resetTo { HomeState(data, this, it) }
    }

    override fun signOut() {
        val accountRepo = account ?: return
        // The sign-in screen comes up only once this TV holds nothing of the account that left.
        appScope.launch {
            real?.signOut()
            // A sign-out that could not be finished shows its own screen, by way of the gate.
            if (real?.gate?.value != RealData.Gate.FinishingSignOut) resetTo { SignInState(accountRepo, this@AppNavigator, it) }
        }
    }

    override fun accountChanged() {
        real?.sync()
    }

    override fun openTraktLists() {
        val lists = watchlist ?: return notAvailable("Trakt lists in demo mode")
        push { TraktListsState(lists, this, it) }
    }

    override fun serverChanged() {
        appScope.launch { real?.refreshServerConfig() }
    }

    override fun message(text: String) = toast.show(text)

    /**
     * Removes one screen, wherever it is. A screen that gives up after loading
     * (a title that no longer exists) may no longer be on top by then.
     */
    override fun close(screen: KeyTarget) {
        val index = stack.indexOfFirst { it.state === screen }
        if (index < 0) return
        if (index == stack.lastIndex && stack.size > 1) {
            pop()
        } else if (stack.size > 1) {
            dispose(stack.removeAt(index))
        }
    }

    /** The activity is going away: release every screen, players first among them. */
    fun dispose() {
        while (stack.isNotEmpty()) dispose(stack.removeAt(stack.lastIndex))
    }

    override fun notAvailable(what: String) = toast.show("$what is not available yet")

    /** A Watch Next card or another deep link. */
    fun openPlayback(link: PlayLink) {
        // Before the first screen is up the link waits; before sign-in it has nowhere to play from.
        if (stack.isEmpty()) {
            pendingLink = link
            return
        }
        pendingLink = null
        if (stack.firstOrNull()?.state !is HomeState) return
        if (!knowsTitle(link.titleId)) {
            // A card from an older build, or a link that was never ours.
            toast.show("This title is no longer available")
            return
        }
        while (stack.size > 1) dispose(stack.removeAt(stack.lastIndex))
        val videoId = link.videoId
        if (link.season != null || videoId == null || real == null) return play(link.titleId, link.season, link.episode, null)
        // The card names its episode by the addon's own id. The title's episode list says
        // which season and episode that is; without them the player would not know what to play.
        linkJob?.cancel()
        linkJob = appScope.launch {
            val found = real.episodeFor(link.titleId, videoId)
            if (stack.size != 1) return@launch
            if (found == null) toast.show("This episode is no longer available") else play(link.titleId, found.season, found.episode, null)
        }
    }

    private var linkJob: Job? = null
}
