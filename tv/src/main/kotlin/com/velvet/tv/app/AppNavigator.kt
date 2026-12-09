package com.velvet.tv.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.velvet.core.data.AccountRepository
import com.velvet.feature.account.TraktListsState
import com.velvet.feature.account.AboutState
import com.velvet.feature.account.AccountNavigator
import com.velvet.feature.account.AddonsState
import com.velvet.feature.account.FinishingSignOutState
import com.velvet.feature.account.SettingsState
import com.velvet.feature.account.SignInState
import com.velvet.feature.account.TextEntrySpec
import com.velvet.feature.account.TextEntryState
import com.velvet.feature.account.TrackSettingsState
import com.velvet.feature.account.TraktConnectState
import com.velvet.feature.api.Section
import com.velvet.feature.api.SourceOption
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
) : HomeNavigator, DetailsNavigator, SearchNavigator, PlayerNavigator, AccountNavigator {
    private val appScope = CoroutineScope(SupervisorJob(parentJob) + Dispatchers.Main.immediate)
    val stack = mutableStateListOf<Entry>()
    val toast = ToastState(appScope)

    /** True when the last change removed a screen: the transition runs backwards. */
    var popping by mutableStateOf(false)
        private set
    private var nextId = 0
    private var pendingLink: PlayLink? = null
    private var pendingLinkRoot: RealData.Root? = null
    private var started = true

    private fun cancelPendingLink() {
        linkJob?.cancel()
        linkJob = null
        pendingLink = null
        pendingLinkRoot = null
    }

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
            appScope.launch { real.root.collect(::rootIs) }
        }
    }

    // What the root screen on the stack was put there for. Null before the first one.
    private var rootShown: RealData.Root? = null

    /**
     * Puts the root screen that belongs to [root] on the stack, unless it is
     * there already. This is the only way a root screen comes up while real
     * data is in use: Home only for an account the adapter has let in, the
     * finishing screen while a sign-out is not done, sign-in otherwise. A
     * screen cannot open Home by saying so. Another account in place of the
     * one that was signed in is another root: everything the first had open,
     * a title, a player, Settings, is taken off and the new one starts on Home.
     */
    private fun rootIs(root: RealData.Root) {
        val gate = root.gate
        if (gate == RealData.Gate.Starting || root == rootShown) return
        val first = rootShown == null
        rootShown = root
        // The account found at start is synced here; one that appears later, by the adapter.
        if (first && gate == RealData.Gate.SignedIn) real?.sync()
        val initialLink = if (first && gate == RealData.Gate.SignedIn) pendingLink else null
        resetTo { scope ->
            when (gate) {
                RealData.Gate.SignedIn -> HomeState(data, this, scope)
                RealData.Gate.FinishingSignOut -> FinishingSignOutState({ real?.retryPending() }, scope)
                else -> SignInState(account!!, this, scope)
            }
        }
        if (initialLink != null) openPlayback(initialLink)
    }

    private fun resetTo(build: (CoroutineScope) -> KeyTarget) {
        cancelPendingLink()
        while (stack.isNotEmpty()) dispose(stack.removeAt(stack.lastIndex))
        push(build)
    }

    private fun popToRoot() {
        cancelPendingLink()
        popping = true
        while (stack.size > 1) dispose(stack.removeAt(stack.lastIndex))
    }

    private fun push(build: (CoroutineScope) -> KeyTarget) {
        cancelPendingLink()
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
        cancelPendingLink()
        if (stack.size < 2) return false
        popping = true
        dispose(stack.removeAt(stack.lastIndex))
        return true
    }

    fun onKey(key: RemoteKey, repeatCount: Int = 0, heldForMs: Long = 0L): Boolean {
        if (key == RemoteKey.Back) cancelPendingLink()
        val entry = top ?: return false
        if (entry.state.onRemoteKey(key, repeatCount, heldForMs)) return true
        return key == RemoteKey.Back && pop()
    }

    fun onStop() {
        started = false
        // Pause any in-flight Watch Next episode lookup without dropping pendingLink,
        // so returning in onStart() resolves and opens it without ever playing while stopped.
        linkJob?.cancel()
        linkJob = null
        (top?.state as? PlayerState)?.onStop()
    }

    fun onStart() {
        started = true
        (top?.state as? PlayerState)?.onStart()
        val link = pendingLink
        if (link != null && linkJob == null && stack.size == 1 && stack.firstOrNull()?.state is HomeState) {
            val expectedRoot = pendingLinkRoot
            if (expectedRoot == null || real?.root?.value == expectedRoot) {
                openPlayback(link)
            } else {
                cancelPendingLink()
            }
        }
    }

    // ---- navigation the screens ask for ----

    override fun openDetails(titleId: String) = push { DetailsState(titleId, data, this, it) }

    // A series opened from the hero has no episode yet. The player finds it in its own
    // scope, so going Back before it is found cancels the lookup with the screen.
    override fun play(title: Title) = push {
        PlayerState(title.id, null, null, null, data, this, it, playbackDeps, resumeSeries = title.kind == TitleKind.Series, initiallyStarted = started)
    }

    override fun play(
        titleId: String,
        season: Int?,
        episode: Int?,
        selectedSource: SourceOption?,
        sourceChosen: Boolean,
        previousSources: List<SourceOption>,
    ) = push {
        PlayerState(
            titleId,
            season,
            episode,
            null,
            data,
            this,
            it,
            playbackDeps,
            sourceChosenByViewer = sourceChosen,
            initialSource = selectedSource,
            initialSources = previousSources,
            initiallyStarted = started,
        )
    }

    override fun playNext(titleId: String, season: Int, episode: Int, sourceIndex: Int) {
        // Swap the finished episode's player for the next one's; Back still leads to Details.
        if (top?.state is PlayerState) dispose(stack.removeAt(stack.lastIndex))
        // It goes on in the release the finished episode played, and stays in it.
        push { PlayerState(titleId, season, episode, sourceIndex, data, this, it, playbackDeps, continuesBinge = true, initiallyStarted = started) }
    }

    /** Tabs are top-level: each one replaces whatever sits above Home. */
    override fun openTab(tab: Tab) {
        val accountRepo = account
        if (accountRepo == null && tab == Tab.Addons) return notAvailable("${tab.label ?: "Addons"} in demo mode")
        popToRoot()
        when (tab) {
            Tab.Home -> Unit
            Tab.Search -> push { SearchState(data, this, it) }
            Tab.Movies -> push { HomeState(data, this, it, Section.Movies) }
            Tab.Series -> push { HomeState(data, this, it, Section.Series) }
            Tab.Library -> push { HomeState(data, this, it, Section.Library) }
            Tab.Addons -> push { AddonsState(accountRepo!!, this, it) }
            Tab.Settings -> push { SettingsState(accountRepo, this, it, data.trackPreferences) }
        }
    }

    // ---- account screens ----

    override fun openTextEntry(spec: TextEntrySpec) = push { TextEntryState(spec, this) }
    override fun openTraktConnect() = push { TraktConnectState(account!!, this, it) }
    override fun openAddons() = openTab(Tab.Addons)
    override fun openAbout() = push { AboutState(version) }
    override fun openTrackSettings() = push { TrackSettingsState(data.trackPreferences, it) }

    override fun signedIn() {
        // A sign-in screen saying it is done only asks for the root the gate allows. If the
        // adapter has not let the account in (a sign-out is still being finished, or the call
        // comes late, after the gate moved on), nothing changes; Home comes up when it does.
        if (real == null) resetTo { HomeState(data, this, it) } else rootIs(real.root.value)
    }

    override fun signOut() {
        val accountRepo = account ?: return
        // The sign-in screen comes up only once this TV holds nothing of the account that left.
        appScope.launch {
            if (real == null) return@launch resetTo { SignInState(accountRepo, this@AppNavigator, it) }
            real.signOut()
            // Sign-in, or the finishing screen if the sign-out could not be completed.
            rootIs(real.root.value)
        }
    }

    override fun accountChanged() {
        real?.sync()
    }

    override fun openTraktLists() {
        // The account's Trakt lists as the adapter hands them out: nothing while no account is let in.
        val lists = real?.traktLists ?: return notAvailable("Trakt lists in demo mode")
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
        cancelPendingLink()
        while (stack.isNotEmpty()) dispose(stack.removeAt(stack.lastIndex))
    }

    override fun notAvailable(what: String) = toast.show("$what is not available yet")

    /** A Watch Next card or another deep link. */
    fun openPlayback(link: PlayLink) {
        // Any newer link supersedes an older pending episode lookup.
        cancelPendingLink()
        // Before the first screen is up the link waits; before sign-in it has nowhere to play from.
        if (stack.isEmpty()) {
            pendingLink = link
            return
        }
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
        // The account the card was opened under. The lookup takes a while; if another account
        // has taken its place by then, the card was not this one's and opens nothing.
        val openedUnder = real.root.value
        pendingLink = link
        pendingLinkRoot = openedUnder
        if (!started) return
        linkJob = appScope.launch {
            val found = real.episodeFor(link.titleId, videoId)
            if (pendingLink !== link || stack.size != 1 || real.root.value != openedUnder) return@launch
            if (!started) return@launch
            pendingLink = null
            pendingLinkRoot = null
            linkJob = null
            if (found == null) toast.show("This episode is no longer available") else play(link.titleId, found.season, found.episode, null)
        }
    }

    private var linkJob: Job? = null
}
