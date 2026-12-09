package com.velvet.tv.app.data

import com.velvet.core.data.VelvetDataClient
import com.velvet.core.data.WatchlistRepository
import com.velvet.core.model.PersonalList
import com.velvet.core.model.PersonalListItem
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import com.velvet.feature.api.EpisodeRef
import com.velvet.feature.api.WriteOutcome
import com.velvet.core.data.LibraryWriteResult
import com.velvet.core.data.PlaySessionHandle
import com.velvet.core.model.CatalogRef
import com.velvet.core.model.MetaItem
import com.velvet.core.model.MetaPreview
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.StremioLibraryItem
import com.velvet.core.model.WatchlistKey
import com.velvet.core.model.TraktMediaIds
import com.velvet.core.model.TraktMediaType
import com.velvet.core.model.TraktScrobbleAction
import com.velvet.core.model.TraktScrobbleRequest
import com.velvet.feature.api.ContinueItem
import com.velvet.feature.api.Episode
import com.velvet.feature.api.HomeRepository
import com.velvet.feature.api.HomeRow
import com.velvet.feature.api.InMemorySourcePicks
import com.velvet.feature.api.InMemorySubtitleOffsetRepository
import com.velvet.feature.api.InMemoryTrackMemoryRepository
import com.velvet.feature.api.InMemoryTrackPreferencesRepository
import com.velvet.feature.api.SkipSegmentLoader
import com.velvet.feature.api.SourcePicks
import com.velvet.feature.api.SubtitleOffsetRepository
import com.velvet.feature.api.TrackMemoryRepository
import com.velvet.feature.api.TrackPreferencesRepository
import com.velvet.feature.api.PlaybackItem
import com.velvet.feature.api.PlaybackMoment
import com.velvet.feature.api.PlaybackReport
import com.velvet.feature.api.PlaybackReporter
import com.velvet.feature.api.SearchRepository
import com.velvet.feature.api.SearchResults
import com.velvet.feature.api.Section
import com.velvet.feature.api.SourceOption
import com.velvet.feature.api.Title
import com.velvet.feature.api.TitleDetails
import com.velvet.feature.api.TitleRepository
import com.velvet.feature.api.TitleWatch
import com.velvet.feature.api.TrackOption
import com.velvet.feature.api.VelvetData
import com.velvet.feature.api.WatchStateRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The account's real data behind the screen interfaces: Stremio addons and
 * library, the Trakt watchlist, streams, and playback reporting, all through
 * `:core:data`'s [VelvetDataClient]. Screens never see that client's models.
 *
 * Everything that may touch the network, the database or the key store runs
 * on the IO dispatcher, so no screen call blocks a frame.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RealData(
    private val client: VelvetDataClient,
    private val scope: CoroutineScope,
    private val sourcePicks: SourcePicks = InMemorySourcePicks(),
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val work: CoroutineDispatcher = Dispatchers.Default,
    /** Everything the app keeps on this TV outside this class. Wiped whole at every account boundary. */
    private val local: LocalData = LocalData { true },
    /** Whose data this TV holds, remembered across restarts. */
    private val owner: AccountOwner = InMemoryAccountOwner(),
    private val trackPreferences: TrackPreferencesRepository = InMemoryTrackPreferencesRepository(),
    private val trackMemory: TrackMemoryRepository = InMemoryTrackMemoryRepository(),
    private val subtitleOffsets: SubtitleOffsetRepository = InMemorySubtitleOffsetRepository(),
    private val skipSegments: SkipSegmentLoader = SkipSegmentLoader { emptyList() },
) {
    // What screens have been shown, kept so a later toggle or progress report
    // can hand the data layer the full item it asks for.
    private val previews = ConcurrentHashMap<String, MetaPreview>()
    private val metas = ConcurrentHashMap<String, MetaItem>()
    private val sourceCache = ConcurrentHashMap<String, List<SourceOption>>()

    // The type word a title's addon answered to, by title id. See [inItsWord].
    private val words = ConcurrentHashMap<String, String>()

    @Volatile
    var serverConfig: RemoteServerConfig? = null
        private set

    /**
     * One stay of an account on this TV, or a stretch with none. [number] grows
     * with every change, so work begun in an earlier one can tell it is no longer wanted.
     */
    private data class AccountSession(val number: Int, val signedIn: Boolean)

    private val session = MutableStateFlow<AccountSession?>(null)

    // Counts account changes. Work carries the number it started under and is dropped when it differs.
    @Volatile
    private var epoch = 0

    // The account now signed in, as a short hash of its id, or NO_ACCOUNT.
    private var current = NO_ACCOUNT

    /**
     * True while this class knows whose TV this is. While it does not (nobody is
     * signed in, or the stored credentials would not open), nothing that belongs
     * to an account is shown, read or stored.
     */
    val accountKnown: Boolean get() = session.value?.signedIn == true

    /**
     * What is left to do of an account boundary. It is on record on the TV as
     * well, so a boundary that was cut short is picked up at the next start.
     * The steps are done in order, each may be repeated without harm, and both
     * the record and this state only move on when a step has really succeeded
     * and the next one is really on record:
     *
     * - [SignOut]: the account is still to be logged out of this TV. Then [Trakt].
     * - [Trakt]: Trakt is still to be disconnected. Then [Wipe].
     * - [Wipe]: everything stored is still to be wiped. Then the new owner, or
     *   nobody, is put on record and nothing is pending.
     *
     * Until Trakt is disconnected nobody is let in: the previous account's Trakt
     * would show its lists to the next viewer and take that viewer's plays.
     * With only the wipe left, the next account may browse, on shut stores.
     */
    private enum class Pending(val marker: String) {
        SignOut(AccountOwner.SIGN_OUT_DUE), Trakt(AccountOwner.TRAKT_DUE), Wipe(AccountOwner.WIPE_DUE);

        val keepsEveryoneOut: Boolean get() = this != Wipe
    }

    private fun startupPending(): Pending? {
        val onRecord = Pending.entries.firstOrNull { it.marker == owner.scope }
        // A legacy WIPE_DUE written by a build without wipe-viewer tracking may have admitted a
        // viewer who connected Trakt; disconnect Trakt first before wiping or admitting anyone.
        return if (onRecord == Pending.Wipe && owner.wipeViewer == AccountOwner.WipeViewer.Unknown) {
            Pending.Trakt
        } else {
            onRecord
        }
    }

    @Volatile
    private var pending: Pending? = startupPending()

    // Who is put on record as holding the TV once the pending wipe is done.
    private var ownerAfterWipe: String? =
        if (pending == Pending.Wipe) (owner.wipeViewer as? AccountOwner.WipeViewer.Known)?.scope else null

    // Who the data layer last said is signed in. Acted on once nothing keeps everyone out.
    private var reported = NO_ACCOUNT

    /** Where the app stands with accounts, for whoever decides which screen to show. */
    enum class Gate {
        /** Not known yet: the app has only just started. */
        Starting,

        /** A sign-out, or the removal of a previous account, is not finished. Nobody is let in until it is. */
        FinishingSignOut,

        /** Nobody is signed in, or nobody can be read as signed in. */
        SignedOut,
        SignedIn,
    }

    // Surface a persisted blocking boundary synchronously on construction so the very first frame
    // shows FinishingSignOut instead of Starting before the background io coroutine runs.
    private val initialGate = if (pending?.keepsEveryoneOut == true) Gate.FinishingSignOut else Gate.Starting

    private val _gate = MutableStateFlow(initialGate)
    val gate: StateFlow<Gate> = _gate

    /**
     * Which root screen belongs on the stack: the gate, and for a signed-in
     * account which stay of an account it is. When one account takes another's
     * place the gate reads "signed in" before and after; the session differs,
     * and whatever the first account had open must go.
     */
    data class Root(val gate: Gate, val session: Int)

    private val _root = MutableStateFlow(Root(initialGate, 0))
    val root: StateFlow<Root> = _root

    private fun publishGate() {
        val now = session.value
        val gate = when {
            pending?.keepsEveryoneOut == true -> Gate.FinishingSignOut
            pending == Pending.Wipe && reported != NO_ACCOUNT && now?.signedIn != true -> Gate.FinishingSignOut
            now == null -> Gate.Starting
            now.signedIn -> Gate.SignedIn
            else -> Gate.SignedOut
        }
        _gate.value = gate
        _root.value = Root(gate, if (gate == Gate.SignedIn) now!!.number else 0)
    }

    /**
     * True while what is stored on this TV may be used: an account is known and
     * no boundary is unfinished. While it is false the app works from throwaway
     * tables and publishes nothing to the launcher, so nothing of an earlier
     * account can be read and nothing of this one lands beside it.
     */
    val localStoresOpen: Boolean get() = accountKnown && pending == null

    /** Grows with every account change. Whatever was started under an earlier number belongs to an account that left. */
    val sessionNumber: Int get() = epoch

    // Account changes are taken one at a time: a wipe always finishes before the next account begins.
    private val boundary = Mutex()

    // Says the launcher's Watch Next row should be brought up to date: after a sync, and when
    // playback pauses or ends. Carries the epoch of the work that asked.
    private val watchNextDue = MutableSharedFlow<Int>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Short notes for the viewer about something that could not be saved. */
    val messages = MutableSharedFlow<String>(extraBufferCapacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * Takes everything held in memory for the account out of sight: titles seen,
     * their details, their sources, open play sessions, playback reports still
     * waiting. Every screen and the launcher's row go empty, and nothing begun
     * before this call can put anything back.
     */
    private fun hide() {
        synchronized(caches) {
            val next = ++epoch
            previews.clear()
            metas.clear()
            sourceCache.clear()
            words.clear()
            sessions.clear()
            current = NO_ACCOUNT
            session.value = AccountSession(next, signedIn = false)
        }
    }

    // Guards the caches against a write that started under an earlier account.
    private val caches = Any()

    /** Writes into a cache only if the account is still the one the work started under. */
    private inline fun commit(startedIn: Int, write: () -> Unit) {
        synchronized(caches) { if (startedIn == epoch) write() }
    }

    // Begins a boundary: from here on [what] is pending. It holds in memory at once; getting it
    // on record is the first thing [settle] does, and a step of its own.
    private fun begin(what: Pending, newOwner: String?) {
        pending = what
        ownerAfterWipe = newOwner
    }

    /**
     * Does what is left of the pending boundary, once. True when nothing is
     * pending any more. A step that fails ends the attempt where it stands; the
     * next attempt starts at the same step. Writing the record is a step like
     * any other: a marker that did not reach the disk was not written.
     */
    private suspend fun settle(): Boolean {
        while (true) {
            val step = pending ?: return true
            // What is pending is on record before anything is done about it.
            if (owner.scope != step.marker && !owner.record(step.marker)) return false
            when (step) {
                Pending.SignOut -> {
                    if (runCatching { client.account.signOutStremio() }.isFailure) return false
                    // The logout is done and is not done again: by a later attempt someone else may
                    // be signed in. The next step goes on record at the top of the loop, as every
                    // step does before it is acted on; either way everyone stays out.
                    // Nobody is signed in now, whatever the last report said: that report named
                    // the account just logged out, and must not let it back in.
                    reported = NO_ACCOUNT
                    pending = Pending.Trakt
                }
                Pending.Trakt -> {
                    // Trakt belongs to the account that left.
                    if (runCatching { client.account.disconnectTrakt() }.isFailure) return false
                    if (!owner.record(Pending.Wipe.marker)) return false
                    pending = Pending.Wipe
                }
                Pending.Wipe -> {
                    if (!runCatching { local.wipe() }.getOrDefault(false)) return false
                    // Only a record that was really written counts.
                    if (!owner.record(ownerAfterWipe)) return false
                    pending = null
                }
            }
        }
    }

    // A few attempts in a row, for a step that fails once and then works.
    private suspend fun settleNow(): Boolean {
        repeat(SETTLE_ATTEMPTS) { attempt ->
            if (attempt > 0) delay(SETTLE_RETRY_MS * attempt)
            if (settle()) return true
        }
        return false
    }

    /**
     * Signs the account out of this TV, all of it: Trakt is disconnected too,
     * since the TV holds one account at a time. Returns when nothing of the
     * account is left here, or what is left is on record as still to do; only
     * then may a sign-in screen be shown.
     *
     * The sign-out is put on record before the first call that can fail or be
     * interrupted, so one that is killed half way is finished at the next start.
     */
    suspend fun signOut() = boundary.withLock {
        hide()
        withContext(io) {
            begin(Pending.SignOut, newOwner = null)
            // From this moment the sign-out is under way: the finishing screen replaces whatever
            // was open, so nothing can be pressed while the steps run or are tried again.
            publishGate()
            settleNow()
            admitIfNothingIsInTheWay()
        }
    }

    /**
     * Tries once more to finish what is pending, at the viewer's request from
     * the "Finishing sign-out" screen. The same happens by itself every few minutes.
     */
    suspend fun retryPending() = boundary.withLock {
        withContext(io) {
            val wasShut = pending != null
            if (settle() && wasShut && accountKnown) watchNextDue.tryEmit(epoch)
            admitIfNothingIsInTheWay()
        }
    }

    // Once nothing keeps everyone out, whoever the data layer last reported is let in, and
    // the gate says where the app stands now.
    private suspend fun admitIfNothingIsInTheWay() {
        if (pending?.keepsEveryoneOut != true && (session.value != null || reported != NO_ACCOUNT)) {
            accountIs(reported, atStart = false)
        }
        publishGate()
    }

    /**
     * A flow of something that belongs to the account, as the screens may see
     * it. While no account is known it is [nothing]. The flow is built for one
     * account session and is given that session's number.
     *
     * For a signed-in account its first value is the real one, not a placeholder:
     * a section made of several of these shows all its rows at once, in order,
     * instead of each as it arrives with focus landing on whichever came first.
     * One account straight after another may leave no stretch with none in
     * between, so a flow that must never show the earlier account's value
     * while the next one's is on its way starts with [nothing] itself.
     */
    private fun <T> owned(nothing: T, ofAccount: (Int) -> Flow<T>): Flow<T> = session.filterNotNull().flatMapLatest { now ->
        if (!now.signedIn) flowOf(nothing) else ofAccount(now.number)
    }

    /** Remembers a title a screen is about to show, if the account is still the one it was loaded for. */
    private fun seen(preview: MetaPreview, startedIn: Int): Title {
        val title = preview.toTitle()
        commit(startedIn) { previews.putIfAbsent(title.id, preview) }
        return title
    }

    private fun previewFor(titleId: String): MetaPreview? =
        ContentKey.parse(titleId)?.let { key -> previews[key.titleId] ?: MetaPreview(id = key.id, type = key.type, name = "") }

    // The type to ask the addons with. A title's key names a series "series" whatever its addon
    // calls it; the addon is still asked in its own word, which the row it came from holds.
    // The word an addon answered to before comes first, then the word of the row the title
    // came from (a catalog, the library, the watchlist), then the key's own.
    private fun addonType(key: ContentKey): String = words[key.titleId] ?: previews[key.titleId]?.type ?: key.type

    private fun otherWord(word: String): String? = when (word.trim().lowercase()) {
        "series" -> "show"
        "show" -> "series"
        else -> null
    }

    /**
     * Asks the addons about a title in the word its addon uses for its type.
     * That word is not always known: a launcher card or a link names a series
     * only by its key, and a watchlist row may carry the other word than the
     * addon that has the title. So when the first word brings back nothing, the
     * other one ("series" for "show", "show" for "series") is tried once, and
     * the word that got an answer is the one asked first from then on.
     */
    private suspend fun <T> inItsWord(key: ContentKey, startedIn: Int, nothing: (T) -> Boolean, ask: suspend (String) -> T): T {
        val first = addonType(key)
        val answer = ask(first)
        if (!nothing(answer)) {
            commit(startedIn) { words[key.titleId] = first }
            return answer
        }
        val other = otherWord(first) ?: return answer
        val second = ask(other)
        if (nothing(second)) return answer
        commit(startedIn) { words[key.titleId] = other }
        return second
    }

    /** Pulls the account's addons, library and watchlist. Safe to call on every start and after sign-in. */
    fun sync() {
        scope.launch(io) {
            if (!client.account.observeAccountState().first().stremioSignedIn) return@launch
            // The account this sync is for, once this class has taken note of it.
            val startedIn = session.filterNotNull().first { it.signedIn }.number
            serverConfig = runCatching { client.account.getRemoteServerConfig() }.getOrNull()
            runCatching { client.account.refreshAddons() }
            runCatching { client.library.syncWithRemote() }
            runCatching { client.watchlist.syncWatchlistAndLists() }
            val flushed = runCatching { client.account.flushOfflineQueue() }.getOrNull()
            // A watchlist change made while offline that Trakt has now refused for good was
            // taken back by the data layer. The viewer who made it is told.
            if (flushed != null && flushed.rejected > 0 && startedIn == epoch) messages.tryEmit(TRAKT_REFUSED_EARLIER)
            watchNextDue.tryEmit(startedIn)
        }
    }

    suspend fun refreshServerConfig() {
        serverConfig = withContext(io) { runCatching { client.account.getRemoteServerConfig() }.getOrNull() }
    }

    // ---- rows ----

    private fun typeLabel(type: String) = when (WatchlistKey.normalizeType(type)) {
        "movie" -> "Movies"
        "series" -> "Series"
        else -> type.replaceFirstChar { it.uppercase() }
    }

    /** One row per catalog, appearing as each loads. A catalog that fails or is empty is left out. */
    private fun catalogRows(limit: Int, withType: Boolean, startedIn: Int, pick: (CatalogRef) -> Boolean): Flow<List<HomeRow.Posters>> =
        client.catalogs.observeHomeCatalogs()
            .map { refs -> refs.filter { it.catalogId !in FEED_CATALOGS && pick(it) }.take(limit) }
            .distinctUntilChanged()
            .flatMapLatest { refs ->
                channelFlow {
                    val slots = arrayOfNulls<HomeRow.Posters>(refs.size)
                    send(emptyList())
                    refs.forEachIndexed { i, ref ->
                        launch {
                            val items = runCatching { client.catalogs.loadCatalogPage(ref).items }.getOrNull().orEmpty()
                            if (items.isEmpty()) return@launch
                            val row = HomeRow.Posters(
                                id = "${ref.addonId}|${ref.type}|${ref.catalogId}",
                                heading = if (withType) "${ref.name} · ${typeLabel(ref.type)}" else ref.name,
                                items = items.map { seen(it, startedIn) }.uniqueTitles().take(ROW_ITEMS),
                            )
                            send(synchronized(slots) { slots[i] = row; slots.filterNotNull() })
                        }
                    }
                    awaitClose()
                }
            }
            .flowOn(io)

    private val continueRow: Flow<HomeRow?> = owned(null) { startedIn ->
        client.library.observeContinueWatching().map { items ->
            // Everything the data layer has in Continue Watching, a title whose length is not known included.
            items.distinctBy { it.type to it.id }.take(ROW_ITEMS).takeIf { it.isNotEmpty() }?.let { list ->
                list.forEach { seen(it.toPreview(), startedIn) }
                HomeRow.ContinueWatching("continue", "Continue Watching", list.map(StremioLibraryItem::toContinueItem))
            }
        }
    }

    private val continueWatching: Flow<List<ContinueItem>> = client.library.observeContinueWatching()
        .map { items -> items.distinctBy { it.type to it.id }.take(WATCH_NEXT_ITEMS).map(StremioLibraryItem::toContinueItem) }
        .distinctUntilChanged().flowOn(io)

    /**
     * What the launcher's Watch Next row should hold, each time it should change.
     * While no account is known that is nothing. While one is signed in it is
     * that account's Continue Watching, sent when a sync or a play that began
     * under the same account has settled. Work begun under an earlier account is
     * ignored, so it cannot put its titles back. Collect with `collectLatest`,
     * so a newer list always replaces an older one.
     */
    val watchNext: Flow<List<ContinueItem>> = session.filterNotNull().flatMapLatest { now ->
        flow {
            if (!now.signedIn) emit(emptyList())
            // With a boundary unfinished the launcher may still hold an earlier account's cards,
            // and nothing of this account is put beside them.
            else watchNextDue.filter { it == now.number && pending == null }.collect { emit(continueWatching.first()) }
        }
    }

    private val watchlistRow: Flow<HomeRow?> = owned(null) { startedIn ->
        client.watchlist.observeWatchlist().map { items ->
            items.takeIf { it.isNotEmpty() }?.let { list ->
                HomeRow.Posters("watchlist", "Watchlist", list.map { seen(it.toPreview(), startedIn) }.uniqueTitles().take(ROW_ITEMS))
            }
        }
    }

    private val personalListRows: Flow<List<HomeRow>> = owned(emptyList()) { startedIn ->
        client.watchlist.observeHomePersonalLists().flatMapLatest { lists ->
            if (lists.isEmpty()) flowOf(emptyList())
            else combine(lists.map { list ->
                client.watchlist.observePersonalListItems(list.id).map { items ->
                    items.takeIf { it.isNotEmpty() }?.let {
                        HomeRow.Posters("list:${list.id}", list.name, it.map { i -> seen(i.toPreview(), startedIn) }.uniqueTitles().take(ROW_ITEMS))
                    }
                }
            }) { rows -> rows.filterNotNull() }
        }
    }

    private fun libraryRow(type: String, heading: String): Flow<HomeRow?> = owned(null) { startedIn ->
        client.library.observeLibrary().map { items ->
            items.filter { it.isInLibrary && WatchlistKey.normalizeType(it.type) == type }.sortedByDescending { it.mtimeEpochMs }.take(ROW_ITEMS).takeIf { it.isNotEmpty() }
                ?.let { list -> HomeRow.Posters("library:$type", heading, list.map { seen(it.toPreview(), startedIn) }.uniqueTitles()) }
        }
    }

    /**
     * The account's Trakt lists for a screen that manages them. Like every row
     * built from them, they are empty while no account is let in, and nothing is
     * changed then either.
     */
    val traktLists: WatchlistRepository = object : WatchlistRepository by client.watchlist {
        override fun observePersonalLists(): Flow<List<PersonalList>> = owned(emptyList()) { client.watchlist.observePersonalLists() }
        override fun observeHomePersonalLists(): Flow<List<PersonalList>> = owned(emptyList()) { client.watchlist.observeHomePersonalLists() }
        override fun observePersonalListItems(listId: String): Flow<List<PersonalListItem>> =
            owned(emptyList()) { client.watchlist.observePersonalListItems(listId) }

        override suspend fun setPersonalListEnabledOnHome(listId: String, enabled: Boolean) {
            if (accountKnown) client.watchlist.setPersonalListEnabledOnHome(listId, enabled)
        }
    }

    /** One section's addon catalogs, for the account now signed in; none while no account is known. */
    private fun sectionCatalogs(type: String): Flow<List<HomeRow>> =
        owned<List<HomeRow>>(emptyList()) { startedIn -> catalogRows(limit = 12, withType = false, startedIn = startedIn) { WatchlistKey.normalizeType(it.type) == type } }

    // One load of the Home catalogs serves the hero, the rows and Search's first page. It
    // stops five seconds after the last of them stops listening and then forgets what it
    // held. Another account starts it over, from an empty list.
    //
    // Every list carries the number of the account session it was loaded for, and is handed
    // out only while that session is the current one. A subscriber that arrives after the
    // account changed, while the new account's catalogs are still on their way, gets an
    // empty list, never the previous account's rows.
    private val sessionCatalogs: Flow<Pair<Int, List<HomeRow.Posters>>> =
        session.filterNotNull().flatMapLatest { current ->
            val rows = if (!current.signedIn) flowOf(emptyList()) else catalogRows(limit = 10, withType = true, startedIn = current.number) { true }
            // A screen that is already open is emptied at once; it does not wait for the new rows.
            rows.onStart { emit(emptyList()) }.map { current.number to it }
        }.shareIn(scope, SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000L, replayExpirationMillis = 0L), replay = 1)

    private val homeCatalogs: Flow<List<HomeRow.Posters>> =
        sessionCatalogs.map { (number, rows) -> if (number == epoch) rows else emptyList() }

    private val home = object : HomeRepository {
        // The hero shows the first loaded catalog's leading titles.
        override val featured: Flow<List<Title>> =
            homeCatalogs.map { rows -> rows.firstOrNull()?.items?.take(6).orEmpty() }.distinctUntilChanged()

        override fun rows(section: Section): Flow<List<HomeRow>> = when (section) {
            Section.Home -> combine(continueRow, watchlistRow, personalListRows, homeCatalogs) { cw, wl, lists, catalogs ->
                listOfNotNull(cw, wl) + lists + catalogs
            }
            Section.Movies -> sectionCatalogs("movie")
            Section.Series -> sectionCatalogs("series")
            Section.Library -> combine(continueRow, watchlistRow, libraryRow("movie", "Movies"), libraryRow("series", "Series"), personalListRows) { cw, wl, m, s, lists ->
                listOfNotNull(cw, wl, m, s) + lists
            }
        }.flowOn(io)
    }

    // ---- watchlist and watched ----

    private val watchState = object : WatchStateRepository {
        override val watchlist: StateFlow<Set<String>> = owned(emptySet<String>()) {
            client.watchlist.observeWatchlist().map { items -> items.mapTo(HashSet()) { ContentKey.of(it.type, it.id).titleId } as Set<String> }
                // Empty at every account change, until this account's own list has been read.
                .onStart { emit(emptySet()) }
        }.flowOn(io).stateIn(scope, SharingStarted.Eagerly, emptySet())

        override val watched: StateFlow<Set<String>> = owned(emptySet<String>()) {
            client.library.observeLibrary().map { items -> items.filter { it.isWatched }.mapTo(HashSet()) { ContentKey.of(it.type, it.id).titleId } as Set<String> }
                .onStart { emit(emptySet()) }
        }.flowOn(io).stateIn(scope, SharingStarted.Eagerly, emptySet())

        // The sets above follow the data layer, which keeps a change only when it was
        // saved (or, for Trakt, queued). So a failed change leaves the screen as it was.
        override suspend fun setOnWatchlist(titleId: String, on: Boolean): WriteOutcome {
            val preview = previewFor(titleId) ?: return WriteOutcome.Refused
            // The data layer writes the account's own list first and Trakt only after that was
            // saved, so one answer covers both: a failure means nothing changed anywhere.
            return write { watchlistOutcome(client.watchlist.toggleWatchlist(preview, on)) }
        }

        override suspend fun setWatched(titleId: String, watched: Boolean): WriteOutcome {
            val preview = previewFor(titleId) ?: return WriteOutcome.Refused
            return write { libraryOutcome(client.library.markWatched(preview, watched)) }
        }

        // In the app's scope: leaving the screen does not abandon a change half made.
        private suspend fun write(change: suspend () -> WriteOutcome): WriteOutcome =
            scope.async(io) { runCatching { change() }.getOrDefault(WriteOutcome.Refused) }.await()
    }

    // ---- titles ----

    private suspend fun meta(key: ContentKey): MetaItem? {
        metas[key.titleId]?.let { return it }
        val startedIn = epoch
        return withContext(io) {
            inItsWord<MetaItem?>(key, startedIn, nothing = { it == null }) { word -> runCatching { client.meta.getMeta(word, key.id) }.getOrNull() }?.also {
                commit(startedIn) {
                    metas[key.titleId] = it
                    previews[key.titleId] = it.toPreview()
                }
            }
        }
    }

    // What the account's library says about a title: progress, the position to resume at.
    // Nothing while no account is known, whatever the data layer may still hold. The data
    // layer finds a row by id alone; a row of another kind under that id is another title.
    private suspend fun libraryItem(key: ContentKey): StremioLibraryItem? {
        val startedIn = epoch
        val item = withContext(io) { runCatching { client.library.observeItem(key.id).first() }.getOrNull() }
        return item.takeIf { it.isRowOf(key) && accountKnown && startedIn == epoch }
    }

    private val titles = object : TitleRepository {
        override suspend fun details(titleId: String): TitleDetails? {
            val key = ContentKey.parse(titleId) ?: return null
            val meta = meta(key)
            // An addon that cannot describe the title still leaves what the row showed.
            val title = meta?.toTitle() ?: previews[key.titleId]?.toTitle() ?: return null
            val progress = libraryItem(key)?.takeIf { it.isInContinueWatching }?.toProgress(meta?.videos)
            return TitleDetails(title = title, seasons = seasonsOf(meta?.videos.orEmpty()), progress = progress, related = emptyList())
        }

        override fun watch(titleId: String): Flow<TitleWatch> {
            val key = ContentKey.parse(titleId) ?: return flowOf(TitleWatch())
            // The row is read by its id, so a title outside the library is covered too, and
            // counts only when it is of this title's kind.
            return owned(TitleWatch()) { client.library.observeItem(key.id).map { item -> titleWatch(item.takeIf { it.isRowOf(key) }, meta(key)?.videos) } }
                .distinctUntilChanged().flowOn(io)
        }

        override suspend fun ratings(titleId: String): com.velvet.feature.api.TitleRatings? {
            val key = ContentKey.parse(titleId) ?: return null
            val startedIn = epoch
            val cachedMeta = metas[key.titleId]
            val cachedPreview = previews[key.titleId]
            val resolvedMeta = cachedMeta
                ?: if (com.velvet.feature.api.formatImdbRating(cachedPreview?.imdbRating) == null) meta(key) else null
            val cinemetaImdb = com.velvet.feature.api.formatImdbRating(resolvedMeta?.imdbRating ?: cachedPreview?.imdbRating)

            // Always delegate to client.meta so its 24 h TTL cache (not unexpiring in-memory maps)
            // governs freshness for both direct Trakt and MDBList lookups.
            val (traktRating, mdbRatings) = kotlinx.coroutines.coroutineScope {
                val traktJob = async(io) {
                    try {
                        client.meta.getTraktRating(addonType(key), key.id)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        null
                    }
                }
                val mdbJob = async(io) {
                    try {
                        client.meta.getMdbListRatings(addonType(key), key.id)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        null
                    }
                }
                traktJob.await() to mdbJob.await()
            }
            if (traktRating != null || mdbRatings != null) {
                commit(startedIn) {
                    metas[key.titleId]?.let { m ->
                        metas[key.titleId] = m.copy(
                            traktRating = traktRating?.rating ?: m.traktRating,
                            traktVotes = traktRating?.votes ?: m.traktVotes,
                            mdbListRatings = mdbRatings ?: m.mdbListRatings,
                        )
                    }
                    previews[key.titleId]?.let { p ->
                        previews[key.titleId] = p.copy(
                            traktRating = traktRating?.rating ?: p.traktRating,
                            traktVotes = traktRating?.votes ?: p.traktVotes,
                            mdbListRatings = mdbRatings ?: p.mdbListRatings,
                        )
                    }
                }
            }
            // Direct Trakt API stays first when configured; fall back to MDBList "trakt" otherwise.
            val directTrakt = com.velvet.feature.api.formatTraktRating(traktRating?.rating, traktRating?.votes)
            val mdbTrakt = com.velvet.feature.api.formatTraktRating(mdbRatings?.trakt, mdbRatings?.traktVotes)
            val trakt = directTrakt ?: mdbTrakt
            val votes = when {
                directTrakt != null -> traktRating?.votes
                mdbTrakt != null -> mdbRatings?.traktVotes
                else -> null
            }
            val rtCritics = com.velvet.feature.api.formatHundredPointRating(mdbRatings?.rtCritics)
            val rtAudience = com.velvet.feature.api.formatHundredPointRating(mdbRatings?.rtAudience)
            // MDBList IMDb when configured/present, else fall back to Cinemeta's imdbRating.
            val imdb = com.velvet.feature.api.formatImdbRating(mdbRatings?.imdb) ?: cinemetaImdb
            val metacritic = com.velvet.feature.api.formatHundredPointRating(mdbRatings?.metacritic)
            val fetchedAtMs = listOfNotNull(traktRating?.fetchedAtMs, mdbRatings?.fetchedAtMs).minOrNull()
            val originalLanguage = resolveOriginalLanguage(
                mdbListLanguage = mdbRatings?.originalLanguage,
                metaLanguage = resolvedMeta?.originalLanguage ?: cachedPreview?.originalLanguage,
            )
            val result = com.velvet.feature.api.TitleRatings(
                trakt = trakt,
                traktVotes = votes,
                rtCritics = rtCritics,
                rtAudience = rtAudience,
                imdb = imdb,
                metacritic = metacritic,
                fetchedAtMs = fetchedAtMs,
                originalLanguage = originalLanguage,
            )
            return result.takeIf { it.chips().isNotEmpty() || it.originalLanguage != null }
        }

        override fun cachedOriginalLanguage(titleId: String): String? {
            val key = ContentKey.parse(titleId) ?: return null
            val latestMeta = metas[key.titleId]
            val latestPreview = previews[key.titleId]
            return resolveOriginalLanguage(
                mdbListLanguage = latestMeta?.mdbListRatings?.originalLanguage ?: latestPreview?.mdbListRatings?.originalLanguage,
                metaLanguage = latestMeta?.originalLanguage ?: latestPreview?.originalLanguage,
            )
        }

        override suspend fun episodes(titleId: String, season: Int): List<Episode> {
            val key = ContentKey.parse(titleId) ?: return emptyList()
            return episodesOf(meta(key)?.videos.orEmpty(), season)
        }

        override suspend fun sources(titleId: String, season: Int?, episode: Int?): List<SourceOption> {
            val key = ContentKey.parse(titleId) ?: return emptyList()
            val videoId = videoIdOf(meta(key), key, season, episode)
            // A movie and an episode can carry the same addon id; their streams are not the same.
            val cacheKey = "${key.type}|$videoId"
            sourceCache[cacheKey]?.let { return it }
            // The lookup and the reading of its answer take a while. If the account changes
            // meanwhile, what comes back belongs to the earlier one and is not kept.
            val startedIn = epoch
            val streams = withContext(io) {
                inItsWord(key, startedIn, nothing = { it.isEmpty() }) { word -> runCatching { client.streams.getStreams(word, videoId).items }.getOrNull().orEmpty() }
            }
            // Reading a long source list is text work; it stays off the main thread.
            val found = withContext(work) { streams.toSourceOptions() }
            if (found.isNotEmpty()) commit(startedIn) { sourceCache[cacheKey] = found }
            return found
        }

        override fun invalidateSources(titleId: String, season: Int?, episode: Int?) {
            val key = ContentKey.parse(titleId) ?: return
            val videoId = videoIdOf(metas[key.titleId], key, season, episode)
            sourceCache.remove("${key.type}|$videoId")
        }

        override suspend fun refreshSources(titleId: String, season: Int?, episode: Int?): List<SourceOption> {
            val key = ContentKey.parse(titleId) ?: return emptyList()
            val videoId = videoIdOf(meta(key), key, season, episode)
            sourceCache.remove("${key.type}|$videoId")
            return sources(titleId, season, episode)
        }

        override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem? {
            val key = ContentKey.parse(titleId) ?: return null
            val meta = meta(key)
            val baseTitle = meta?.toTitle() ?: previews[key.titleId]?.toTitle() ?: return null
            val videoId = videoIdOf(meta, key, season, episode)
            val startedIn = epoch
            // Fetch streams and addon subtitles in parallel; each addon's subtitles are collected as
            // they arrive so a slow addon (>4 s) never delays playback or discards a fast addon's tracks.
            val (found, externalSubs) = kotlinx.coroutines.coroutineScope {
                val streamsJob = async { sources(titleId, season, episode) }
                val subsJob = async(io) {
                    val collected = mutableListOf<com.velvet.core.model.ExternalSubtitle>()
                    withTimeoutOrNull(SUBTITLES_WAIT_MS) {
                        inItsWord(key, startedIn, nothing = { it.isEmpty() }) { word ->
                            try {
                                client.subtitles.observeSubtitles(
                                    type = word,
                                    id = videoId,
                                    perAddonTimeoutMs = SUBTITLES_WAIT_MS,
                                ).collect { batch ->
                                    if (batch.isNotEmpty()) collected += batch
                                }
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (_: Exception) {
                            }
                            collected.toList()
                        }
                    }
                    collected.toList()
                }
                streamsJob.await() to subsJob.await()
            }
            // Read the latest cached original language AFTER streams resolve (still never waiting
            // on MDBList), so a Details/Home lookup that completed while streams loaded is picked up.
            val latestLang = cachedOriginalLanguage(titleId) ?: baseTitle.originalLanguage
            val title = if (latestLang != baseTitle.originalLanguage) {
                baseTitle.copy(originalLanguage = latestLang)
            } else {
                baseTitle
            }
            val item = libraryItem(key)
            val saved = item?.state?.takeIf { season == null || it.videoId == videoId }
            val ep = if (season != null && episode != null) episodesOf(meta?.videos.orEmpty(), season).firstOrNull { it.number == episode } else null
            val kitsu = kitsuEpisodeOf(videoId = videoId, contentId = key.id, fallbackEpisode = episode)
            return PlaybackItem(
                title = title,
                episode = ep ?: if (season != null && episode != null) Episode(season, episode, "Episode $episode") else null,
                durationMs = saved?.durationMs?.takeIf { it > 0L } ?: (title.runtimeMinutes ?: 0) * 60_000L,
                startPositionMs = saved?.timeOffsetMs ?: 0L,
                startPositionAtMs = if (saved != null) saved.lastWatchedEpochMs ?: item.mtimeEpochMs else 0L,
                startMeasuredMs = saved?.durationMs?.takeIf { it > 0L } ?: 0L,
                sources = found,
                audioTracks = emptyList(),
                subtitleTracks = emptyList(),
                skipSegments = emptyList(),
                problem = if (found.isEmpty()) "No sources were found for this title. Check the addons on your account." else null,
                videoId = videoId,
                imdbId = imdbIdOf(key.id) ?: imdbIdOf(videoId),
                malId = malIdOf(videoId) ?: malIdOf(key.id),
                kitsuId = kitsu?.kitsuId,
                kitsuEpisode = kitsu?.episode,
                externalSubtitles = externalSubs,
            )
        }
    }

    // ---- search ----

    private val search = object : SearchRepository {
        override suspend fun trending(): SearchResults {
            // With no catalogs or no network there is nothing to wait for: show an empty page.
            val items = withTimeoutOrNull(TRENDING_WAIT_MS) { homeCatalogs.first { it.isNotEmpty() } }?.first()?.items?.uniqueTitles().orEmpty()
            return SearchResults("", items.take(4), items.drop(4).take(16))
        }

        override suspend fun search(query: String): SearchResults {
            val startedIn = epoch
            val found = withContext(io) {
                runCatching { client.search.search(query).items }.getOrNull().orEmpty()
            }.map { seen(it, startedIn) }.uniqueTitles()
            return SearchResults(query, found.take(4), found.drop(4).take(24))
        }
    }

    /** The season and episode an addon's own video id stands for, read from the title's episode list. */
    suspend fun episodeFor(titleId: String, videoId: String): EpisodeRef? {
        val key = ContentKey.parse(titleId) ?: return null
        return episodeOfVideo(meta(key)?.videos.orEmpty(), videoId)
    }

    // ---- playback reporting ----

    /** One play as this class follows it, from its Started report to its Stopped or Finished one. */
    private class Session(val id: String, val startedAtMs: Long) {
        var lastLibraryWritePositionMs = startedAtMs
        var wroteLibrary = false

        // The play as the data layer knows it. Opened once, with the first write that gets that far.
        var handle: PlaySessionHandle? = null

        // The data layer says this play is over: it was finished, or another play of the title took its place.
        var over = false

        // A picture of this play has been shown. Until then nothing of it reaches the account.
        var shown = false

        // The play's length as last known. A source switched to mid-play reports none until
        // its own stream is read; the title is no shorter for that.
        var durationMs = 0L

        // Trakt has been told this play started.
        var traktStarted = false

        // The library refuses this play: the title's id is taken by another title of another
        // kind. The viewer was told when this was found, and Trakt hears nothing of the play.
        var conflict = false
    }
    private val sessions = ConcurrentHashMap<String, Session>()

    /** A report and the account epoch it was made under. */
    private class Queued(val report: PlaybackReport, val epoch: Int)

    // Reports are handled one at a time, in the order the player sent them. A pause can
    // never overtake the progress before it, and a finish is always the last word.
    private val reports = Channel<Queued>(Channel.UNLIMITED)
    // A play watched while nobody is known to be signed in is nobody's: it is not reported at all.
    private val reporter = PlaybackReporter { r -> if (accountKnown) reports.trySend(Queued(r, epoch)) }

    private suspend fun handle(queued: Queued) {
        val r = queued.report
        // Made under an account that has since left: it must reach neither the library nor Trakt.
        fun stale() = queued.epoch != epoch
        if (stale()) return
        val key = ContentKey.parse(r.titleId) ?: return
        val preview = previewFor(r.titleId) ?: return
        // The video this play is of: the movie itself, or the episode. A series without an
        // episode names no video, and nothing can be written for it.
        val videoId = playVideoId(metas[key.titleId], key, r.season, r.episode)
        val sessionKey = "${r.titleId}|${r.season}|${r.episode}"
        val ending = r.moment == PlaybackMoment.Stopped || r.moment == PlaybackMoment.Finished
        val session = if (r.moment == PlaybackMoment.Started) Session(UUID.randomUUID().toString(), r.positionMs).also { sessions[sessionKey] = it }
        else sessions[sessionKey] ?: return
        if (ending) sessions.remove(sessionKey)
        if (r.durationMs > 0L) session.durationMs = r.durationMs
        val durationMs = session.durationMs
        // Nothing of a play reaches the account before its first picture: no library write, no
        // play opened with the data layer, nothing to Trakt. A source that never starts, or a
        // viewer who backs out while it loads, leaves the title exactly as it was: the episode
        // to resume, its position, its place in Continue Watching.
        if (r.played) session.shown = true
        if (!session.shown) return
        // With no length known yet there is nothing to measure progress against, so nothing is
        // written. The end of a play is another matter: it is settled with what is known.
        if (durationMs <= 0L && !ending) return

        // Opens the play with the data layer, once. It is a new play when it starts at the very
        // beginning, a first watch or a rewatch, and a resumed one otherwise, so the time
        // already watched is kept. A play that could not be opened is opened by the next write.
        suspend fun play(): PlaySessionHandle? {
            session.handle?.let { return it }
            if (stale() || videoId == null) return null
            return runCatching { client.library.openPlaySession(preview, videoId, isNewPlay = session.startedAtMs <= 0L) }
                .getOrNull()?.also { session.handle = it }
        }

        fun refusedAsAnotherTitle() {
            if (session.conflict || stale()) return
            session.conflict = true
            messages.tryEmit(TYPE_CONFLICT)
        }

        // One library write. The bookkeeping moves only when the write was kept, so a failed
        // one is tried again. A play the data layer has closed gets no more writes.
        suspend fun record(): LibraryWriteResult? {
            if (session.over || stale()) return null
            val handle = play() ?: return null
            val result = client.library.recordPlaybackProgress(handle, r.positionMs, durationMs, isSeek = r.seeked)
            if (result.playIsOver) {
                session.over = true
                sessions.remove(sessionKey)
            }
            if (result.kept) {
                session.wroteLibrary = true
                session.lastLibraryWritePositionMs = r.positionMs
            }
            // The account holds another title under this id. No write of this play will be
            // kept; the viewer is told once, not at every tick.
            if (result.isTypeConflict) refusedAsAnotherTitle()
            return result
        }

        when (r.moment) {
            // Written with the first picture, at the position playback starts from, so the title
            // and episode being watched are known from the first second and a short play counts.
            PlaybackMoment.Started -> record()
            PlaybackMoment.Paused, PlaybackMoment.Progress -> {
                // A write every LIBRARY_WRITE_MS of playback, at once after a jump (to the very
                // start included), and on pause.
                val due = kotlin.math.abs(r.positionMs - session.lastLibraryWritePositionMs) >= LIBRARY_WRITE_MS
                if (!session.wroteLibrary || r.seeked || due || (r.moment == PlaybackMoment.Paused && r.positionMs > 0L)) record()
            }
            PlaybackMoment.Stopped, PlaybackMoment.Finished -> {
                // The data layer must know which episode this was before it settles it.
                if (!session.wroteLibrary && durationMs > 0L) record()
                if (stale()) return
                // The end of this play: the data layer settles the title (watched, next
                // episode, or off Continue Watching) from the final position. A play that
                // another one has taken the place of is not settled a second time. One whose
                // length was never learned is settled only if it was opened, with the length
                // the data layer itself holds.
                val handle = if (session.over) null else if (durationMs > 0L) play() else session.handle
                if (handle != null) {
                    val result = client.library.finishPlaybackSession(handle, r.positionMs, durationMs)
                    // Progress is otherwise saved without a word. A stop that was lost is worth one.
                    if (!stale()) {
                        if (result == LibraryWriteResult.Offline) messages.tryEmit(PROGRESS_NOT_SAVED)
                        if (result.isTypeConflict) {
                            refusedAsAnotherTitle()
                        } else if (result is LibraryWriteResult.NotSaved && !result.playIsOver) {
                            messages.tryEmit(PROGRESS_REFUSED)
                        }
                    }
                }
            }
            PlaybackMoment.Resumed -> Unit
        }

        // Trakt: start, pause and stop only. The data layer decides whether to send. The start
        // goes out with the first picture, whichever report brings the news of it.
        val action = when (r.moment) {
            PlaybackMoment.Started, PlaybackMoment.Resumed -> TraktScrobbleAction.START
            PlaybackMoment.Paused -> TraktScrobbleAction.PAUSE
            // A stop tells Trakt how far the title was watched, and far enough counts as watched.
            PlaybackMoment.Stopped, PlaybackMoment.Finished -> TraktScrobbleAction.STOP
            PlaybackMoment.Progress -> if (!session.traktStarted) TraktScrobbleAction.START else null
        }
        // A play the library refused as another title is not Trakt's to hear of either. And
        // Trakt is told how far a title is, which takes its length.
        if (action != null && durationMs > 0L && !session.conflict && !stale()) {
            if (action == TraktScrobbleAction.START) session.traktStarted = true
            runCatching {
                client.scrobble.scrobble(
                    TraktScrobbleRequest(
                        action = action,
                        mediaType = if (r.season != null) TraktMediaType.EPISODE else TraktMediaType.MOVIE,
                        ids = TraktMediaIds.fromContentId(key.id),
                        season = r.season,
                        episode = r.episode,
                        progressPercent = (r.positionMs * 100.0 / durationMs).coerceIn(0.0, 100.0),
                        sessionId = session.id,
                        occurredAtEpochMs = System.currentTimeMillis(),
                    ),
                )
            }
        }
        // The launcher's row changes when playback settles, not on every progress write.
        if (r.moment == PlaybackMoment.Paused || ending) watchNextDue.tryEmit(queued.epoch)
    }

    val data = VelvetData(
        home = home,
        watchState = watchState,
        titles = titles,
        search = search,
        playback = reporter,
        sourcePicks = sourcePicks,
        trackPreferences = trackPreferences,
        trackMemory = trackMemory,
        subtitleOffsets = subtitleOffsets,
        skipSegments = skipSegments,
    )

    // Last in the class on purpose: these start work that touches the caches and sessions
    // declared above, and must not run before every one of them exists.
    init {
        scope.launch(io) {
            var first = true
            // Only who is signed in matters here: every report is reduced to that. The same user
            // reported again, with a newer sync time or anything else changed, changes nothing below.
            client.account.observeAccountState()
                .map { state -> state.stremioUser?.id?.takeIf { state.stremioSignedIn }?.let(::accountScopeOf) ?: NO_ACCOUNT }
                .collect { now ->
                    boundary.withLock {
                        accountIs(now, first)
                        publishGate()
                    }
                    first = false
                }
        }
    }

    // Takes note of who the data layer says is signed in. [atStart] is true for the first report after the app started.
    private suspend fun accountIs(now: String, atStart: Boolean) {
        reported = now
        if (atStart) {
            // A boundary that was cut short last time is finished before anything is shown.
            pending = startupPending()
            if (pending == Pending.Wipe) {
                ownerAfterWipe = (owner.wipeViewer as? AccountOwner.WipeViewer.Known)?.scope
            }
            if (pending != null) {
                val wasSigningOut = pending == Pending.SignOut
                session.value = AccountSession(epoch, signedIn = false)
                if (pending?.keepsEveryoneOut == true) publishGate()
                settleNow()
                // A sign-out that has just gone through leaves this report out of date: it may
                // still name the account that was signed out. The data layer reports again.
                if (wasSigningOut) return
            }
        }
        if (pending?.keepsEveryoneOut == true) {
            // The logout or the Trakt disconnect has not gone through yet. Whoever the data
            // layer names, nobody is let in; the report is kept for when they have.
            if (session.value == null) session.value = AccountSession(epoch, signedIn = false) else if (current != NO_ACCOUNT) hide()
            return
        }
        if (now == NO_ACCOUNT) {
            // No user can be read. That is a sign-out, or stored credentials that would not open
            // just now; this class cannot tell which. Either way nothing of the account is shown.
            // Nothing stored is wiped here: [signOut] does that, and the same account coming back
            // finds its data.
            if (session.value == null) session.value = AccountSession(epoch, signedIn = false) else if (current != NO_ACCOUNT) hide()
            return
        }
        if (pending == null) {
            val held = owner.scope
            if (held == null) {
                // A clean TV takes its first owner as it is. If that cannot be written down the
                // stores stay shut until it can.
                if (!owner.record(now)) begin(Pending.Wipe, newOwner = now)
            } else if (held != now) {
                // Someone else's data is on this TV, and maybe their Trakt. Both go before this
                // account is let in.
                hide()
                begin(Pending.Trakt, newOwner = now)
                publishGate()
                settleNow()
                if (pending?.keepsEveryoneOut == true) return
            }
        } else if (ownerAfterWipe != null && ownerAfterWipe != now) {
            // Another account already browsed while the wipe was pending and may have connected
            // Trakt. Disconnect Trakt before letting this new account in.
            hide()
            begin(Pending.Trakt, newOwner = now)
            publishGate()
            settleNow()
            if (pending?.keepsEveryoneOut == true) return
        }
        if (pending == Pending.Wipe) {
            // Only the wipe is still due. Persist both WIPE_DUE and who is browsing BEFORE any
            // admission path (direct switch, post-sign-out, or clean-TV write failure) so a
            // restart cannot forget who may have connected Trakt. Fail closed if persistence fails.
            ownerAfterWipe = now
            val wipeOnRecord = owner.scope == AccountOwner.WIPE_DUE || owner.record(AccountOwner.WIPE_DUE)
            val viewerOnRecord = wipeOnRecord && (owner.wipeViewer == AccountOwner.WipeViewer.Known(now) || owner.recordBrowsingDuringWipe(now))
            if (!viewerOnRecord) {
                if (session.value == null) session.value = AccountSession(epoch, signedIn = false) else if (current != NO_ACCOUNT) hide()
                return
            }
        }
        if (now != current) {
            if (current != NO_ACCOUNT) hide()
            synchronized(caches) {
                current = now
                session.value = AccountSession(epoch, signedIn = true)
            }
            // Every admitted account session (initial or later, direct or after a pending
            // boundary) is synced once here by the adapter right after admission.
            sync()
        }
    }

    init {
        // A boundary that could not be finished is tried again every few minutes for as long as
        // the app runs. Until it is, the stores stay shut; then they open for whoever is signed in.
        scope.launch(io) {
            while (true) {
                delay(SETTLE_AGAIN_MS)
                boundary.withLock {
                    if (pending != null) {
                        if (settle() && accountKnown) watchNextDue.tryEmit(epoch)
                        admitIfNothingIsInTheWay()
                    }
                }
            }
        }
    }

    init {
        scope.launch(io) { for (r in reports) runCatching { handle(r) } }
    }

    private companion object {
        const val ROW_ITEMS = 40

        // Cinemeta's notification feeds. They answer only when given a list of library ids,
        // and without one repeat another catalog, so they are not rows.
        val FEED_CATALOGS = setOf("last-videos", "calendar-videos")
        const val WATCH_NEXT_ITEMS = 10
        const val LIBRARY_WRITE_MS = 30_000L
        const val SUBTITLES_WAIT_MS = 4_000L
        const val TRENDING_WAIT_MS = 8_000L
        const val NO_ACCOUNT = "none"
        const val SETTLE_ATTEMPTS = 3
        const val SETTLE_RETRY_MS = 500L
        const val SETTLE_AGAIN_MS = 5 * 60_000L
        const val PROGRESS_NOT_SAVED = "Progress not saved, no connection"
        const val PROGRESS_REFUSED = "Progress not saved"
        const val TYPE_CONFLICT = "This title conflicts with another one in your library"
        const val TRAKT_REFUSED_EARLIER = "Trakt refused a watchlist change made earlier"

        fun accountScopeOf(userId: String): String =
            MessageDigest.getInstance("SHA-256").digest(userId.toByteArray(Charsets.UTF_8)).take(8).joinToString("") { "%02x".format(it) }
    }
}

/**
 * Whose data this TV holds, remembered across restarts: a short hash of the
 * account's id, or null for a TV that holds nothing. While an account
 * boundary is unfinished it holds a marker instead: [SIGN_OUT_DUE] from the
 * moment a sign-out begins until the account is logged out, then [TRAKT_DUE]
 * until Trakt is disconnected, then [WIPE_DUE] until everything stored is wiped.
 */
interface AccountOwner {
    /** Distinguishes no viewer yet, a known viewer, and a legacy [WIPE_DUE] without viewer tracking. */
    sealed interface WipeViewer {
        data object None : WipeViewer
        data class Known(val scope: String) : WipeViewer
        data object Unknown : WipeViewer
    }

    val scope: String?

    /**
     * Who has browsed on this TV while [WIPE_DUE] is pending, persisted across restarts so a
     * different viewer after a restart or unreadable-credentials read cannot inherit their Trakt.
     */
    val wipeViewer: WipeViewer get() = browsingDuringWipe?.let(WipeViewer::Known) ?: WipeViewer.None

    /** Convenience view of [wipeViewer] when a known viewer scope is persisted. */
    val browsingDuringWipe: String? get() = (wipeViewer as? WipeViewer.Known)?.scope

    /** Writes the record through to disk. False when it could not be written: then it does not count as recorded. */
    fun record(holder: String?): Boolean

    /** Persists who is browsing while [WIPE_DUE] is pending. */
    fun recordBrowsingDuringWipe(viewer: String?): Boolean = true

    companion object {
        const val SIGN_OUT_DUE = "sign-out-due"
        const val TRAKT_DUE = "trakt-due"
        const val WIPE_DUE = "wipe-due"
    }
}

class InMemoryAccountOwner : AccountOwner {
    override var scope: String? = null
    override var wipeViewer: AccountOwner.WipeViewer = AccountOwner.WipeViewer.None

    /** A disk that will not take the write. */
    var refusesWrites = false

    /** A disk that will not take this one write. */
    var refuses: (String?) -> Boolean = { false }

    override fun record(holder: String?): Boolean {
        if (refusesWrites || refuses(holder)) return false
        val previous = scope
        scope = holder
        if (holder != AccountOwner.WIPE_DUE || previous != AccountOwner.WIPE_DUE) {
            wipeViewer = AccountOwner.WipeViewer.None
        }
        return true
    }

    override fun recordBrowsingDuringWipe(viewer: String?): Boolean {
        if (refusesWrites || refuses(viewer)) return false
        wipeViewer = viewer?.let(AccountOwner.WipeViewer::Known) ?: AccountOwner.WipeViewer.None
        return true
    }
}

/**
 * Everything the app keeps on this TV outside the data adapter: resume
 * positions, remembered source choices, the launcher's Watch Next cards.
 * [wipe] removes all of it, whoever it belonged to, and says whether every
 * part is really gone.
 */
fun interface LocalData {
    suspend fun wipe(): Boolean
}
