package com.velvet.tv.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.velvet.core.data.AccountRepository
import com.velvet.feature.account.*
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
import com.velvet.feature.player.StreamController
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
import kotlinx.coroutines.launch

class Entry(val id: Int, val state: KeyTarget, val scope: CoroutineScope)

class AppNavigator(
    private val data: VelvetData,
    private val playbackDeps: PlaybackDeps?,
    private val parentJob: Job,
    private val account: AccountRepository? = null,
    private val real: RealData? = null,
    private val version: String = "",
    private val knowsTitle: (String) -> Boolean = { true },
    private val benchmarkControllers: ((com.velvet.core.storage.PlaybackResumeStore) -> StreamController)? = null,
) : HomeNavigator, DetailsNavigator, SearchNavigator, PlayerNavigator, AccountNavigator {
    private val appScope = CoroutineScope(SupervisorJob(parentJob) + Dispatchers.Main.immediate)
    val stack = mutableStateListOf<Entry>()
    val toast = ToastState(appScope)
    var popping by mutableStateOf(false)
        private set
    private var nextId = 0
    private var pendingLink: PlayLink? = null
    private var pendingLinkRoot: RealData.Root? = null
    private var pendingBenchmark: BenchmarkLaunch? = null
    private var started = true
    private var rootShown: RealData.Root? = null
    private var linkJob: Job? = null

    val top: Entry? get() = stack.lastOrNull()

    private fun cancelPendingLink() {
        linkJob?.cancel(); linkJob = null; pendingLink = null; pendingLinkRoot = null
    }

    init {
        real?.let { appScope.launch { it.messages.collect(toast::show) } }
        if (account == null || real == null) push { HomeState(data, this, it) }
        else appScope.launch { real.root.collect(::rootIs) }
    }

    private fun rootIs(root: RealData.Root) {
        val gate = root.gate
        if (gate == RealData.Gate.Starting || root == rootShown) return
        val first = rootShown == null
        rootShown = root
        val initialLink = if (first && gate == RealData.Gate.SignedIn) pendingLink else null
        val initialBenchmark = if (first) pendingBenchmark else null
        pendingBenchmark = null
        resetTo { scope ->
            when (gate) {
                RealData.Gate.SignedIn -> HomeState(data, this, scope)
                RealData.Gate.FinishingSignOut -> FinishingSignOutState({ real?.retryPending() }, scope)
                else -> SignInState(account!!, this, scope)
            }
        }
        if (initialBenchmark != null) openBenchmark(initialBenchmark)
        else if (initialLink != null) openPlayback(initialLink)
    }

    private fun resetTo(build: (CoroutineScope) -> KeyTarget) {
        cancelPendingLink()
        while (stack.isNotEmpty()) dispose(stack.removeAt(stack.lastIndex))
        push(build)
    }

    private fun popToRoot() {
        cancelPendingLink(); popping = true
        while (stack.size > 1) dispose(stack.removeAt(stack.lastIndex))
    }

    private fun push(build: (CoroutineScope) -> KeyTarget) {
        cancelPendingLink()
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
        started = false; linkJob?.cancel(); linkJob = null
        (top?.state as? PlayerState)?.onStop()
    }

    fun onStart() {
        started = true
        (top?.state as? PlayerState)?.onStart()
        val link = pendingLink
        if (link != null && linkJob == null && stack.size == 1 && stack.firstOrNull()?.state is HomeState) {
            val expectedRoot = pendingLinkRoot
            if (expectedRoot == null || real?.root?.value == expectedRoot) openPlayback(link) else cancelPendingLink()
        }
    }

    override fun openDetails(titleId: String) = push { DetailsState(titleId, data, this, it) }
    override fun play(title: Title) = push { PlayerState(title.id, null, null, null, data, this, it, playbackDeps, resumeSeries = title.kind == TitleKind.Series, initiallyStarted = started) }

    override fun play(
        titleId: String, season: Int?, episode: Int?, selectedSource: SourceOption?, sourceChosen: Boolean, previousSources: List<SourceOption>,
    ) = push {
        PlayerState(
            titleId, season, episode, null, data, this, it, playbackDeps,
            sourceChosenByViewer = sourceChosen, initialSource = selectedSource, initialSources = previousSources, initiallyStarted = started,
        )
    }

    override fun playNext(titleId: String, season: Int, episode: Int, sourceIndex: Int) {
        if (top?.state is PlayerState) dispose(stack.removeAt(stack.lastIndex))
        push { PlayerState(titleId, season, episode, sourceIndex, data, this, it, playbackDeps, continuesBinge = true, initiallyStarted = started) }
    }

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

    override fun openTextEntry(spec: TextEntrySpec) = push { TextEntryState(spec, this) }
    override fun openTraktConnect() = push { TraktConnectState(account!!, this, it) }
    override fun openAddons() = openTab(Tab.Addons)
    override fun openAbout() = push { AboutState(version) }
    override fun openTrackSettings() = push { TrackSettingsState(data.trackPreferences, it) }
    override fun signedIn() { if (real == null) resetTo { HomeState(data, this, it) } else rootIs(real.root.value) }
    override fun accountChanged() { real?.sync() }
    override fun serverChanged() { appScope.launch { real?.refreshServerConfig() } }
    override fun message(text: String) = toast.show(text)
    override fun notAvailable(what: String) = toast.show("$what is not available yet")

    override fun signOut() {
        val accountRepo = account ?: return
        appScope.launch {
            if (real == null) return@launch resetTo { SignInState(accountRepo, this@AppNavigator, it) }
            real.signOut()
            rootIs(real.root.value)
        }
    }

    override fun openTraktLists() {
        val lists = real?.traktLists ?: return notAvailable("Trakt lists in demo mode")
        push { TraktListsState(lists, this, it) }
    }

    override fun close(screen: KeyTarget) {
        val index = stack.indexOfFirst { it.state === screen }
        if (index < 0 || stack.size <= 1) return
        if (index == stack.lastIndex) pop() else dispose(stack.removeAt(index))
    }

    fun dispose() {
        cancelPendingLink()
        while (stack.isNotEmpty()) dispose(stack.removeAt(stack.lastIndex))
    }

    fun openBenchmark(bench: BenchmarkLaunch) {
        val deps = playbackDeps ?: return
        cancelPendingLink()
        if (stack.isEmpty()) { pendingBenchmark = bench; return }
        pendingBenchmark = null
        while (stack.size > 1) dispose(stack.removeAt(stack.lastIndex))
        push {
            PlayerState(
                titleId = bench.fixtureId,
                season = null,
                episode = null,
                initialSourceIndex = 0,
                data = bench.data(),
                nav = this,
                scope = it,
                deps = deps,
                engines = bench.engineFactory(deps, benchmarkControllers),
                serverMissing = { false },
                sourceChosenByViewer = true,
                initiallyStarted = started,
            )
        }
    }

    fun openPlayback(link: PlayLink) {
        cancelPendingLink()
        if (stack.isEmpty()) { pendingLink = link; return }
        if (stack.firstOrNull()?.state !is HomeState) return
        if (!knowsTitle(link.titleId)) return toast.show("This title is no longer available")
        while (stack.size > 1) dispose(stack.removeAt(stack.lastIndex))
        val videoId = link.videoId
        if (link.season != null || videoId == null || real == null) return play(link.titleId, link.season, link.episode, null)
        val openedUnder = real.root.value
        pendingLink = link; pendingLinkRoot = openedUnder
        if (!started) return
        linkJob = appScope.launch {
            val found = real.episodeFor(link.titleId, videoId)
            if (pendingLink !== link || stack.size != 1 || real.root.value != openedUnder || !started) return@launch
            pendingLink = null; pendingLinkRoot = null; linkJob = null
            if (found == null) toast.show("This episode is no longer available") else play(link.titleId, found.season, found.episode, null)
        }
    }
}
