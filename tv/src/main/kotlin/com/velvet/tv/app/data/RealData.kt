package com.velvet.tv.app.data

import android.os.SystemClock
import com.velvet.core.data.LibraryWriteResult
import com.velvet.core.data.PlaySessionHandle
import com.velvet.core.data.VelvetDataClient
import com.velvet.core.data.WatchlistRepository
import com.velvet.core.data.observeHomeCatalogs
import com.velvet.core.model.*
import com.velvet.feature.api.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Collections
import java.util.LinkedHashMap
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

internal const val WATCHLIST_ROW_ID = "watchlist"

@OptIn(ExperimentalCoroutinesApi::class)
class RealData(
    private val client: VelvetDataClient,
    private val scope: CoroutineScope,
    private val sourcePicks: SourcePicks = InMemorySourcePicks(),
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val work: CoroutineDispatcher = Dispatchers.Default,
    private val local: LocalData = LocalData { true },
    private val owner: AccountOwner = InMemoryAccountOwner(),
    private val trackPreferences: TrackPreferencesRepository = InMemoryTrackPreferencesRepository(),
    private val trackMemory: TrackMemoryRepository = InMemoryTrackMemoryRepository(),
    private val subtitleOffsets: SubtitleOffsetRepository = InMemorySubtitleOffsetRepository(),
    private val skipSegments: SkipSegmentLoader = SkipSegmentLoader { emptyList() },
    private val catalogCoalesceMs: Long = CATALOG_COALESCE_MS,
    private val recentSearches: RecentSearches = InMemoryRecentSearches(),
    private val libraryChoices: LibraryCatalogChoices = InMemoryLibraryCatalogChoices(),
    private val streamGraceMs: Long = STREAM_GRACE_MS,
    private val subtitleGraceMs: Long = SUBTITLE_GRACE_MS,
    /** Whether an image exists at the URL; null when the check could not tell (offline, timeout). */
    private val imageExists: suspend (String) -> Boolean? = { null },
    private val elapsedRealtimeMs: () -> Long = SystemClock::elapsedRealtime,
) {
    private val previews = boundedLruMap<String, MetaPreview>(PREVIEW_CACHE_MAX)
    private val metas = boundedLruMap<String, MetaItem>(META_CACHE_MAX)
    /** The one lookup in flight per title, shared by everyone who asks meanwhile. Guarded by [caches]. */
    private val metaLookups = HashMap<String, Deferred<MetaItem?>>()
    private val lateMetaEvidence = HashMap<String, Pair<MetaItem, Boolean>>()
    private val sourceCache = boundedLruMap<String, List<SourceOption>>(SOURCE_CACHE_MAX)
    /** The one stream lookup in flight per video, shared by Details and playback. Guarded by [caches]. */
    private val sourceLookups = HashMap<String, MutableStateFlow<SourceLookup>>()
    private val resumeEpisodes = ConcurrentHashMap<String, Pair<Int, Int>>()
    private val resumeVideoIds = ConcurrentHashMap<String, Pair<Pair<Int, Int>, String>>()

    @Volatile var serverConfig: RemoteServerConfig? = null
        private set

    private data class AccountSession(val number: Int, val signedIn: Boolean)
    private val session = MutableStateFlow<AccountSession?>(null)
    @Volatile private var epoch = 0
    private var current = NO_ACCOUNT
    val accountKnown: Boolean get() = session.value?.signedIn == true

    private enum class Pending(val marker: String) {
        SignOut(AccountOwner.SIGN_OUT_DUE), Trakt(AccountOwner.TRAKT_DUE), Wipe(AccountOwner.WIPE_DUE);
        val keepsEveryoneOut: Boolean get() = this != Wipe
    }

    private fun startupPending(): Pending? {
        val onRecord = Pending.entries.firstOrNull { it.marker == owner.scope }
        return if (onRecord == Pending.Wipe && owner.wipeViewer == AccountOwner.WipeViewer.Unknown) Pending.Trakt else onRecord
    }

    @Volatile private var pending: Pending? = startupPending()
    private var ownerAfterWipe: String? = if (pending == Pending.Wipe) (owner.wipeViewer as? AccountOwner.WipeViewer.Known)?.scope else null
    private var reported = NO_ACCOUNT

    enum class Gate { Starting, FinishingSignOut, SignedOut, SignedIn }
    data class Root(val gate: Gate, val session: Int)

    private val initialGate = if (pending?.keepsEveryoneOut == true) Gate.FinishingSignOut else Gate.Starting
    private val _gate = MutableStateFlow(initialGate)
    val gate: StateFlow<Gate> = _gate
    private val _root = MutableStateFlow(Root(initialGate, 0))
    val root: StateFlow<Root> = _root

    private fun publishGate() {
        val now = session.value
        val g = when {
            pending?.keepsEveryoneOut == true -> Gate.FinishingSignOut
            pending == Pending.Wipe && reported != NO_ACCOUNT && now?.signedIn != true -> Gate.FinishingSignOut
            now == null -> Gate.Starting
            now.signedIn -> Gate.SignedIn
            else -> Gate.SignedOut
        }
        _gate.value = g
        _root.value = Root(g, if (g == Gate.SignedIn) now!!.number else 0)
    }

    val localStoresOpen: Boolean get() = accountKnown && pending == null
    val sessionNumber: Int get() = epoch

    private val boundary = Mutex()
    private val watchNextDue = MutableSharedFlow<Int>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** Goes up whenever [previews] or [metas] changed in a way an open screen may show. */
    private val titleVersion = MutableStateFlow(0)
    internal val titleVersionForTesting: StateFlow<Int> get() = titleVersion
    val messages = MutableSharedFlow<String>(extraBufferCapacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val caches = Any()

    private fun hide() = synchronized(caches) {
        val next = ++epoch
        previews.clear(); metas.clear(); metaLookups.clear(); lateMetaEvidence.clear(); sourceCache.clear(); sourceLookups.clear()
        resumeEpisodes.clear(); resumeVideoIds.clear(); sessions.clear()
        current = NO_ACCOUNT
        session.value = AccountSession(next, signedIn = false)
        titleVersion.update { it + 1 }
    }

    private fun ensureSignedOut() {
        if (session.value == null) session.value = AccountSession(epoch, signedIn = false) else if (current != NO_ACCOUNT) hide()
    }

    private inline fun commit(startedIn: Int, write: () -> Unit) = synchronized(caches) { if (startedIn == epoch) write() }
    private fun begin(what: Pending, newOwner: String?) { pending = what; ownerAfterWipe = newOwner }

    private suspend fun startTraktReset(newOwner: String): Boolean {
        hide(); begin(Pending.Trakt, newOwner); publishGate(); settleNow()
        return pending?.keepsEveryoneOut == true
    }

    private suspend fun settle(): Boolean {
        while (true) {
            val step = pending ?: return true
            if (owner.scope != step.marker && !owner.record(step.marker)) return false
            when (step) {
                Pending.SignOut -> {
                    if (runCatching { client.account.signOutStremio() }.isFailure) return false
                    reported = NO_ACCOUNT
                    pending = Pending.Trakt
                }
                Pending.Trakt -> {
                    if (runCatching { client.account.disconnectTrakt() }.isFailure) return false
                    if (!owner.record(Pending.Wipe.marker)) return false
                    pending = Pending.Wipe
                }
                Pending.Wipe -> {
                    if (!runCatching { local.wipe() }.getOrDefault(false)) return false
                    if (!owner.record(ownerAfterWipe)) return false
                    pending = null
                }
            }
        }
    }

    private suspend fun settleNow(): Boolean {
        repeat(SETTLE_ATTEMPTS) { attempt ->
            if (attempt > 0) delay(SETTLE_RETRY_MS * attempt)
            if (settle()) return true
        }
        return false
    }

    suspend fun signOut() = boundary.withLock {
        hide()
        withContext(io) {
            begin(Pending.SignOut, null); publishGate(); settleNow(); admitIfNothingIsInTheWay()
        }
    }

    suspend fun retryPending() = boundary.withLock {
        withContext(io) {
            val wasShut = pending != null
            if (settle() && wasShut && accountKnown) watchNextDue.tryEmit(epoch)
            admitIfNothingIsInTheWay()
        }
    }

    private suspend fun admitIfNothingIsInTheWay() {
        if (pending?.keepsEveryoneOut != true && (session.value != null || reported != NO_ACCOUNT)) accountIs(reported, false)
        publishGate()
    }

    private fun <T> owned(nothing: T, ofAccount: (Int) -> Flow<T>): Flow<T> =
        session.filterNotNull().flatMapLatest { now -> if (!now.signedIn) flowOf(nothing) else ofAccount(now.number) }

    private fun mergePreviewLanguages(existing: MetaPreview, incoming: MetaPreview): MetaPreview =
        existing.mergeLanguageMetadata(incoming)

    private fun recordPreviewLocked(preview: MetaPreview, titleId: String): Boolean {
        val existing = previews[titleId]
        return if (existing == null) {
            previews[titleId] = preview
            preview.originalLanguage != null || preview.countryLanguage != null || preview.countryMetadataPresent || preview.mdbListRatings != null
        } else {
            val merged = mergePreviewLanguages(existing, preview)
            if (merged !== existing) {
                previews[titleId] = merged
                true
            } else {
                false
            }
        }
    }

    private fun seenAll(items: List<MetaPreview>, startedIn: Int): List<Title> {
        if (items.isEmpty()) return emptyList()
        val bases = items.map { it.toTitle() }
        var changed = false
        commit(startedIn) {
            for (i in items.indices) {
                if (recordPreviewLocked(items[i], bases[i].id)) changed = true
            }
        }
        if (changed) titleVersion.update { v -> v + 1 }
        return bases.map { it.withResolvedLanguage() }
    }

    /**
     * A search result as the screens already know it: a preview cached earlier (from a row, an earlier search
     * answer or a meta and ratings fetch) wins over this one, so the card shows what its Details falls back on
     * and a search never replaces what another screen or a fetch stored.
     */
    private fun shown(preview: MetaPreview, startedIn: Int): Title {
        val title = preview.toTitle()
        var changed = false
        val result = synchronized(caches) {
            if (startedIn != epoch) return title
            val existing = previews[title.id]
            if (existing == null) {
                previews[title.id] = preview
                changed = preview.originalLanguage != null || preview.countryLanguage != null || preview.countryMetadataPresent || preview.mdbListRatings != null
                title
            } else {
                val merged = mergePreviewLanguages(existing, preview)
                if (merged !== existing) {
                    previews[title.id] = merged
                    changed = true
                }
                merged.toTitle()
            }
        }
        if (changed) titleVersion.update { v -> v + 1 }
        return result.withResolvedLanguage()
    }

    private fun previewFor(titleId: String): MetaPreview? =
        ContentKey.parse(titleId)?.let { k -> previews[k.titleId] ?: MetaPreview(id = k.id, type = k.type, name = "") }

    /** The word the title's own catalog uses. The data layer asks an addon that only knows "show" for a "series", and the reverse. */
    private fun addonType(key: ContentKey): String = previews[key.titleId]?.type ?: key.type

    private val watchlistSync = Mutex()
    // Both the cooldown and its account session are guarded by watchlistSync.
    private var lastWatchlistSync: Pair<Int, Long>? = null

    fun refreshTraktLists() {
        val startedIn = session.value?.takeIf { it.signedIn }?.number ?: return
        scope.launch(io) {
            if (!watchlistSync.tryLock()) return@launch
            try {
                syncTraktLists(startedIn)
            } finally {
                watchlistSync.unlock()
            }
        }
    }

    private suspend fun syncTraktLists(startedIn: Int, afterTraktConnect: Boolean = false) {
        if (!afterTraktConnect && lastWatchlistSync?.let { (owner, at) ->
            owner == startedIn && elapsedRealtimeMs() - at < TRAKT_LIST_COOLDOWN_MS
        } == true) return

        try {
            val account = client.account.observeAccountState().first()
            if (!account.stremioSignedIn || !account.traktConnected) return
            val accountScope = account.stremioUser?.id?.let(::shortSha256) ?: return
            if (!synchronized(caches) { epoch == startedIn && current == accountScope }) return
            lastWatchlistSync = startedIn to elapsedRealtimeMs()
            client.watchlist.syncWatchlistAndLists(forceRefresh = false)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The stored rows stay visible when Trakt cannot be reached.
        }
    }

    fun sync(afterTraktConnect: Boolean = false) {
        scope.launch(io) {
            if (!client.account.observeAccountState().first().stremioSignedIn) return@launch
            val startedIn = session.filterNotNull().first { it.signedIn }.number
            coroutineScope {
                val cfg = async { runCatching { client.account.getRemoteServerConfig() }.getOrNull() }
                val addons = async { runCatching { client.account.refreshAddons() } }
                val lib = async { runCatching { client.library.syncWithRemote() } }
                val wl = async { watchlistSync.withLock { syncTraktLists(startedIn, afterTraktConnect) } }
                serverConfig = cfg.await()
                addons.await(); lib.await(); wl.await()
            }
            val flushed = runCatching { client.account.flushOfflineQueue() }.getOrNull()
            if (flushed != null && flushed.rejected > 0 && startedIn == epoch) messages.tryEmit(TRAKT_REFUSED_EARLIER)
            watchNextDue.tryEmit(startedIn)
        }
    }

    suspend fun refreshServerConfig() {
        serverConfig = withContext(io) { runCatching { client.account.getRemoteServerConfig() }.getOrNull() }
    }

    /** [select] picks and orders the account's catalogs that get a row; [heading] names each row. */
    private fun catalogRows(startedIn: Int, select: (List<CatalogRef>) -> List<CatalogRef>, heading: (CatalogRef) -> String): Flow<List<HomeRow.Posters>> =
        client.catalogs.observeHomeCatalogs()
            .map { refs -> select(refs.filter { it.catalogId !in FEED_CATALOGS }) }
            .distinctUntilChanged()
            .flatMapLatest { refs ->
                channelFlow {
                    send(emptyList())
                    if (refs.isEmpty()) { awaitClose(); return@channelFlow }
                    val slots = arrayOfNulls<HomeRow.Posters>(refs.size)
                    val dirty = Channel<Unit>(Channel.CONFLATED)
                    val remaining = AtomicInteger(refs.size)
                    val allDone = CompletableDeferred<Unit>()
                    val emitter = launch {
                        var emittedFirst = false
                        var lastSent: List<HomeRow.Posters> = emptyList()
                        for (signal in dirty) {
                            if (emittedFirst && !allDone.isCompleted && catalogCoalesceMs > 0L) {
                                withTimeoutOrNull(catalogCoalesceMs) { allDone.await() }
                            }
                            val snapshot = synchronized(slots) { slots.filterNotNull() }
                            if (snapshot.isNotEmpty() && snapshot != lastSent) {
                                send(snapshot); lastSent = snapshot; emittedFirst = true
                            }
                        }
                    }
                    refs.forEachIndexed { i, ref ->
                        launch {
                            try {
                                val page = runCatching { client.catalogs.loadCatalogPage(ref) }.getOrNull()
                                val items = page?.stampedItems().orEmpty()
                                if (items.isNotEmpty()) {
                                    val row = HomeRow.Posters(
                                        "${ref.addonId}|${ref.type}|${ref.catalogId}",
                                        heading(ref),
                                        seenAll(items, startedIn).uniqueTitles().take(ROW_ITEMS),
                                    )
                                    synchronized(slots) { slots[i] = row }
                                    dirty.trySend(Unit)
                                }
                            } finally {
                                if (remaining.decrementAndGet() == 0) { allDone.complete(Unit); dirty.close() }
                            }
                        }
                    }
                    emitter.join()
                    awaitClose()
                }
            }
            .flowOn(io)

    private val continueRow: Flow<HomeRow?> = owned(null) { startedIn ->
        client.library.observeContinueWatching().map { items ->
            items.distinctBy { it.type to it.id }.take(ROW_ITEMS).takeIf { it.isNotEmpty() }?.let { list ->
                seenAll(list.map(StremioLibraryItem::toPreview), startedIn)
                HomeRow.ContinueWatching("continue", "Continue Watching", list.map { lib ->
                    lib.toContinueItem().also { item ->
                        val s = item.progress.season; val e = item.progress.episode
                        if (s != null && e != null) commit(startedIn) {
                            resumeEpisodes[item.title.id] = s to e
                            item.progress.videoId?.let { vid -> resumeVideoIds[item.title.id] = (s to e) to vid }
                        }
                    }
                })
            }
        }
    }

    private val continueWatching: Flow<List<ContinueItem>> = client.library.observeContinueWatching()
        .map { items -> items.distinctBy { it.type to it.id }.take(WATCH_NEXT_ITEMS).map(StremioLibraryItem::toContinueItem) }
        .distinctUntilChanged().flowOn(io)

    val watchNext: Flow<List<ContinueItem>> = session.filterNotNull().flatMapLatest { now ->
        flow {
            if (!now.signedIn) emit(emptyList())
            else watchNextDue.filter { it == now.number && pending == null }.collect { emit(continueWatching.first()) }
        }
    }

    private val watchlistRow: Flow<HomeRow?> = owned(null) { startedIn ->
        client.watchlist.observeWatchlist().map { items ->
            items.takeIf { it.isNotEmpty() }?.let { list ->
                HomeRow.Posters(WATCHLIST_ROW_ID, "Watchlist", seenAll(list.map(WatchlistItem::toPreview), startedIn).uniqueTitles().take(ROW_ITEMS))
            }
        }
    }

    private val homePersonalListRows = personalListRows { client.watchlist.observeHomePersonalLists() }

    private fun personalListRows(observe: () -> Flow<List<PersonalList>>): Flow<List<HomeRow>> = owned(emptyList()) { startedIn ->
        observe().flatMapLatest { lists ->
            if (lists.isEmpty()) flowOf(emptyList())
            else combine(lists.map { list ->
                client.watchlist.observePersonalListItems(list.id).map { items ->
                    items.takeIf { it.isNotEmpty() }?.let {
                        HomeRow.Posters("list:${list.id}", list.name, seenAll(it.map(PersonalListItem::toPreview), startedIn).uniqueTitles().take(ROW_ITEMS))
                    }
                }
            }) { it.filterNotNull() }
        }
    }

    /** Every library title of one type, newest first, as a grid so the whole library is in view. */
    private fun libraryGrid(type: String, heading: String): Flow<HomeRow?> = owned(null) { startedIn ->
        client.library.observeLibrary().map { items ->
            items.filter { it.isInLibrary && WatchlistKey.normalizeType(it.type) == type }.sortedByDescending { it.mtimeEpochMs }
                .takeIf { it.isNotEmpty() }?.let { list -> HomeRow.Grid("library:$type", heading, seenAll(list.map(StremioLibraryItem::toPreview), startedIn).uniqueTitles()) }
        }
    }

    private val chosenKeys: Flow<Set<String>> =
        owned(emptySet()) { libraryChoices.changes.map { libraryChoices.chosen() } }.distinctUntilChanged()

    val libraryCatalogs: LibraryCatalogsRepository = object : LibraryCatalogsRepository {
        override val catalogs: Flow<List<LibraryCatalog>> = owned(emptyList<LibraryCatalog>()) {
            combine(client.catalogs.observeCatalogs(), chosenKeys) { refs, chosen -> libraryCatalogRefs(refs).map { it.toLibraryCatalog(chosen) } }
        }.flowOn(io)

        override fun setChosen(key: String, chosen: Boolean) { if (accountKnown) libraryChoices.set(key, chosen) }
    }

    /**
     * Every title of one chosen catalog, up to [limit], growing as its pages arrive; null while there is nothing to show.
     * Pages are asked for until one repeats only what came before: an addon without paging answers the same page again.
     * A page the addon failed to answer ends that series, even when the client still holds an old copy of it.
     */
    private fun catalogGrid(startedIn: Int, ref: CatalogRef, limit: Int): Flow<HomeRow?> = flow {
        emit(null)
        val titles = LinkedHashMap<String, Title>()
        for (extra in ref.browseExtras()) {
            val answered = HashSet<String>()
            var skip = 0
            while (titles.size < limit) {
                val page = try {
                    client.catalogs.loadCatalogPage(ref, if (skip == 0) extra else extra + ("skip" to "$skip"))
                } catch (e: CancellationException) { throw e } catch (_: Exception) { break }
                if (page.stale) break
                val fresh = page.stampedItems().filter { answered.add(ContentKey.of(it.type, it.id).titleId) }
                if (fresh.isEmpty()) break
                skip += page.items.size
                val before = titles.size
                val added = fresh.filter { ContentKey.of(it.type, it.id).titleId !in titles }.take(limit - before)
                seenAll(added, startedIn).forEach { titles[it.id] = it }
                if (titles.size > before) emit(HomeRow.Grid("catalog:${ref.key}", catalogHeading(ref), titles.values.toList()))
            }
        }
    }

    /** Library's own grids: the chosen addon catalogs, or the Stremio library while none of the account's catalogs is chosen. */
    private val libraryGrids: Flow<List<HomeRow>> = owned(emptyList()) { startedIn ->
        chosenKeys.flatMapLatest { keys ->
            if (keys.isEmpty()) flowOf(emptyList())
            else client.catalogs.observeCatalogs().map { refs -> libraryCatalogRefs(refs).filter { it.toLibraryCatalog(keys).chosen } }
        }.distinctUntilChanged().flatMapLatest { refs ->
            if (refs.isEmpty()) combine(libraryGrid("series", "Series"), libraryGrid("movie", "Movies")) { s, m -> listOfNotNull(s, m) }
            else combine(refs.map { catalogGrid(startedIn, it, titlesPerLibraryCatalog(refs.size)) }) { it.filterNotNull() }
        }
    }

    val traktLists: WatchlistRepository = object : WatchlistRepository by client.watchlist {
        override fun observePersonalLists() = owned(emptyList<PersonalList>()) { client.watchlist.observePersonalLists() }
        override fun observeHomePersonalLists() = owned(emptyList<PersonalList>()) { client.watchlist.observeHomePersonalLists() }
        override fun observePersonalListItems(listId: String) = owned(emptyList<PersonalListItem>()) { client.watchlist.observePersonalListItems(listId) }
        override suspend fun setPersonalListEnabledOnHome(listId: String, enabled: Boolean) {
            if (accountKnown) client.watchlist.setPersonalListEnabledOnHome(listId, enabled)
        }
    }

    private fun sectionCatalogs(type: String): Flow<List<HomeRow>> =
        owned<List<HomeRow>>(emptyList()) { s ->
            catalogRows(s, { refs -> refs.filter { WatchlistKey.normalizeType(it.type) == type && sectionCatalogHeading(it) != null }.take(12) }) { ref ->
                sectionCatalogHeading(ref) ?: ref.name
            }
        }

    /** Home's catalog rows: the pinned Trakt Recommendations rows, and the rest (see [pickHomeCatalogs]). */
    private val sessionCatalogs: Flow<Pair<Int, Pair<List<HomeRow.Posters>, List<HomeRow.Posters>>>> =
        session.filterNotNull().flatMapLatest { cur ->
            val none = emptyList<HomeRow.Posters>() to emptyList<HomeRow.Posters>()
            val rows = if (!cur.signedIn) flowOf(none) else {
                combine(
                    catalogRows(cur.number, { pickHomeCatalogs(it, HOME_CATALOGS).pinned }, ::catalogHeading),
                    catalogRows(cur.number, { pickHomeCatalogs(it, HOME_CATALOGS).rest }, ::catalogHeading),
                ) { pinned, rest -> pinned to rest }
            }
            rows.onStart { emit(none) }.map { cur.number to it }
        }.shareIn(scope, SharingStarted.WhileSubscribed(5_000L, 0L), replay = 1)

    private val pinnedHomeCatalogs: Flow<List<HomeRow.Posters>> =
        sessionCatalogs.map { (number, rows) -> if (number == epoch) rows.first else emptyList() }
    private val homeCatalogs: Flow<List<HomeRow.Posters>> =
        sessionCatalogs.map { (number, rows) -> if (number == epoch) rows.second else emptyList() }

    private val home = object : HomeRepository {
        override val featured: Flow<List<Title>> = homeCatalogs.map { it.firstOrNull()?.items?.take(6).orEmpty() }.distinctUntilChanged()
        override fun rows(section: Section): Flow<List<HomeRow>> = when (section) {
            Section.Home -> combine(continueRow, watchlistRow, pinnedHomeCatalogs, homePersonalListRows, homeCatalogs) { cw, wl, pinned, lists, catalogs ->
                listOfNotNull(cw, wl) + pinned + lists + catalogs
            }
            Section.Movies -> sectionCatalogs("movie")
            Section.Series -> sectionCatalogs("series")
            Section.Lists -> personalListRows { client.watchlist.observePersonalLists() }
            Section.Library -> combine(continueRow, libraryGrids, homePersonalListRows) { cw, grids, lists ->
                listOfNotNull(cw) + grids + lists
            }
        }.flowOn(io)
    }

    private val watchState = object : WatchStateRepository {
        override val watchlist: StateFlow<Set<String>> = owned(emptySet<String>()) {
            client.watchlist.observeWatchlist().map { items -> items.mapTo(HashSet()) { ContentKey.of(it.type, it.id).titleId } as Set<String> }.onStart { emit(emptySet()) }
        }.flowOn(io).stateIn(scope, SharingStarted.Eagerly, emptySet())

        override val watched: StateFlow<Set<String>> = owned(emptySet<String>()) {
            client.library.observeLibrary().map { items -> items.filter { it.isWatched }.mapTo(HashSet()) { ContentKey.of(it.type, it.id).titleId } as Set<String> }.onStart { emit(emptySet()) }
        }.flowOn(io).stateIn(scope, SharingStarted.Eagerly, emptySet())

        override suspend fun setOnWatchlist(titleId: String, on: Boolean): WriteOutcome =
            previewFor(titleId)?.let { p -> write { watchlistOutcome(client.watchlist.toggleWatchlist(p, on)) } } ?: WriteOutcome.Refused

        override suspend fun setWatched(titleId: String, watched: Boolean): WriteOutcome =
            previewFor(titleId)?.let { p -> write { libraryOutcome(client.library.markWatched(p, watched)) } } ?: WriteOutcome.Refused

        private suspend fun write(change: suspend () -> WriteOutcome): WriteOutcome =
            scope.async(io) { runCatching { change() }.getOrDefault(WriteOutcome.Refused) }.await()
    }

    private fun resolvedLanguage(titleId: String): OriginalLanguage? {
        val key = ContentKey.parse(titleId) ?: return null
        val (m, p) = synchronized(caches) { metas[key.titleId] to previews[key.titleId] }
        if (m == null && p == null) return null
        return resolveLanguageFrom(m, p)
    }

    private fun Title.withResolvedLanguage(): Title {
        val state = resolvedLanguage(id) ?: return this
        return if (state.code != originalLanguage || state.inferred != originalLanguageInferred) {
            copy(originalLanguage = state.code, originalLanguageInferred = state.inferred)
        } else this
    }

    private suspend fun meta(key: ContentKey): MetaItem? {
        val lookup = synchronized(caches) {
            metas[key.titleId]?.let { return it }
            // Started outside the lock and after it is on record, so a lookup that answers at once still clears itself.
            metaLookups.getOrPut(key.titleId) { val startedIn = epoch; scope.async(io, CoroutineStart.LAZY) { lookUpMeta(key, startedIn) } }
        }
        return lookup.await()
    }

    private suspend fun lookUpMeta(key: ContentKey, startedIn: Int): MetaItem? {
        val self = currentCoroutineContext()[Job]
        return try {
            runCatching { client.meta.getMeta(addonType(key), key.id) }.getOrNull()?.let { fetched ->
                var result = fetched
                var committed = false
                commit(startedIn) {
                    val prev = previews[key.titleId]
                    val late = lateMetaEvidence.remove(key.titleId)
                    val fetchedWithLate = when {
                        late == null -> fetched
                        late.second -> late.first.copy(
                            originalLanguage = late.first.originalLanguage ?: fetched.originalLanguage,
                            traktRating = late.first.traktRating ?: fetched.traktRating,
                            traktVotes = late.first.traktVotes ?: fetched.traktVotes,
                            mdbListRatings = late.first.mdbListRatings ?: fetched.mdbListRatings,
                            languageLookupPending = if (late.first.originalLanguage != null) false else late.first.languageLookupPending,
                        ).keepingEpisodesOf(fetched)
                        else -> fetched.mergeLanguageMetadata(late.first)
                    }
                    val storedMeta = fetchedWithLate.copy(
                        traktRating = fetchedWithLate.traktRating ?: prev?.traktRating,
                        traktVotes = fetchedWithLate.traktVotes ?: prev?.traktVotes,
                        mdbListRatings = fetchedWithLate.mdbListRatings ?: prev?.mdbListRatings,
                    )
                    metas[key.titleId] = storedMeta
                    previews[key.titleId] = storedMeta.toPreview().copy(
                        originalLanguage = prev?.originalLanguage,
                        countryLanguage = prev?.countryLanguage,
                        countryMetadataPresent = prev?.countryMetadataPresent ?: false,
                        languageSources = prev?.languageSources.orEmpty(),
                    )
                    result = storedMeta
                    committed = true
                }
                if (committed) titleVersion.update { v -> v + 1 }
                result
            }
        } finally {
            synchronized(caches) { if (metaLookups[key.titleId] === self) metaLookups.remove(key.titleId) }
        }
    }

    private suspend fun libraryItem(key: ContentKey): StremioLibraryItem? {
        val startedIn = epoch
        val item = withContext(io) { runCatching { client.library.observeItem(key.id).first() }.getOrNull() }
        return item.takeIf { it.isRowOf(key) && accountKnown && startedIn == epoch }
    }

    private fun cachedVideoId(key: ContentKey, season: Int?, episode: Int?): String? {
        if (season == null || episode == null) return key.id
        val meta = metas[key.titleId]
        return meta?.videos?.firstOrNull { it.season == season && it.episode == episode }?.id
            // The library knows the id of the episode it resumes even when the addon that answered lists no episodes.
            ?: resumeVideoIds[key.titleId]?.takeIf { it.first == (season to episode) }?.second
            ?: meta?.let { videoIdOf(it, key, season, episode) }
    }

    /** The one id a video goes by: its sources, its playback and its saved progress all use it. */
    private fun videoIdNow(key: ContentKey, season: Int?, episode: Int?, meta: MetaItem? = metas[key.titleId]): String =
        cachedVideoId(key, season, episode) ?: videoIdOf(meta, key, season, episode)

    private suspend fun resolveVideoId(key: ContentKey, season: Int?, episode: Int?): String =
        cachedVideoId(key, season, episode) ?: videoIdNow(key, season, episode, meta(key))

    private suspend inline fun <T> safeCall(block: () -> T): T? = try { block() } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }

    /** [graceOver] once addons that are still silent have had their chance after the first sources arrived. */
    private data class SourceLookup(val batch: SourceBatch, val graceOver: Boolean = false) {
        /** [picked] is the source the viewer chose for this title, if any: once it is here there is nothing to wait for. */
        fun canStart(picked: String?): Boolean =
            batch.complete || (graceOver && batch.sources.isNotEmpty()) || (picked != null && batch.sources.any { it.pick.exact == picked })
    }

    private fun sourceKey(key: ContentKey, videoId: String) = "${key.type}|$videoId"

    /** Joins the lookup in flight for this video, or starts one. It runs to the end even if nobody waits, and is kept only once complete. */
    private fun lookUpSources(key: ContentKey, videoId: String): StateFlow<SourceLookup> {
        val cacheKey = sourceKey(key, videoId)
        val lookup = synchronized(caches) {
            sourceCache[cacheKey]?.let { return MutableStateFlow(SourceLookup(SourceBatch(it, complete = true))) }
            sourceLookups[cacheKey]?.let { return it }
            MutableStateFlow(SourceLookup(SourceBatch(emptyList(), complete = false))).also { sourceLookups[cacheKey] = it }
        }
        fun finish(batch: SourceBatch, keep: Boolean) {
            synchronized(caches) {
                // Gone from the record when the account changed or the sources were invalidated: then nothing is kept.
                if (sourceLookups[cacheKey] === lookup) {
                    sourceLookups.remove(cacheKey)
                    if (keep && batch.sources.isNotEmpty()) sourceCache[cacheKey] = batch.sources
                }
            }
            lookup.update { it.copy(batch = batch) }
        }
        scope.launch(io) {
            var grace: Job? = null
            try {
                safeCall {
                    client.streams.observeStreams(addonType(key), videoId).collect { answer ->
                        val batch = SourceBatch(withContext(work) { answer.result.items.toSourceOptions() }, answer.complete)
                        if (batch.complete) return@collect finish(batch, keep = true)
                        lookup.update { it.copy(batch = batch) }
                        if (grace == null) grace = launch { delay(streamGraceMs); lookup.update { it.copy(graceOver = true) } }
                    }
                }
            } finally {
                grace?.cancel()
                val last = lookup.value.batch
                if (!last.complete) finish(last.copy(complete = true), keep = false)
            }
        }
        return lookup
    }

    private fun forgetSources(key: ContentKey, videoId: String) = synchronized(caches) {
        sourceCache.remove(sourceKey(key, videoId))
        sourceLookups.remove(sourceKey(key, videoId))
    }

    private val titles = object : TitleRepository {
        override suspend fun details(titleId: String): TitleDetails? = coroutineScope {
            val key = ContentKey.parse(titleId) ?: return@coroutineScope null
            val metaJob = async { meta(key) }
            val libJob = async { libraryItem(key) }
            val meta = metaJob.await()
            val title = (meta?.toTitle() ?: previews[key.titleId]?.toTitle())?.withResolvedLanguage() ?: return@coroutineScope null
            val progress = libJob.await()?.takeIf { it.isInContinueWatching }?.toProgress(meta?.videos)
            TitleDetails(title, seasonsOf(meta?.videos.orEmpty()), progress, emptyList())
        }

        override fun watch(titleId: String): Flow<TitleWatch> {
            val key = ContentKey.parse(titleId) ?: return flowOf(TitleWatch())
            // Late metadata brings the episodes that the watched marks and the progress refer to.
            return owned(TitleWatch()) {
                client.library.observeItem(key.id).combine(titleVersion.map { metas[key.titleId]?.videos }.distinctUntilChanged()) { item, videos ->
                    titleWatch(item.takeIf { it.isRowOf(key) }, videos ?: meta(key)?.videos)
                }
            }
                .distinctUntilChanged().flowOn(io)
        }

        override suspend fun ratings(titleId: String): TitleRatings? {
            val key = ContentKey.parse(titleId) ?: return null
            val startedIn = epoch
            val cachedPreview = previews[key.titleId]
            val resolvedMeta = metas[key.titleId] ?: if (formatImdbRating(cachedPreview?.imdbRating) == null) meta(key) else null
            val cinemetaImdb = formatImdbRating(resolvedMeta?.imdbRating ?: cachedPreview?.imdbRating)
            val (traktRating, mdbRatings) = coroutineScope {
                val t = async(io) { safeCall { client.meta.getTraktRating(addonType(key), key.id) } }
                val m = async(io) { safeCall { client.meta.getMdbListRatings(addonType(key), key.id) } }
                t.await() to m.await()
            }
            if (traktRating != null || mdbRatings != null) {
                commit(startedIn) {
                    metas[key.titleId]?.let { m ->
                        metas[key.titleId] = m.copy(
                            traktRating = traktRating?.rating ?: m.traktRating,
                            traktVotes = traktRating?.votes ?: m.traktVotes,
                            traktRatingFetchedAtMs = traktRating?.fetchedAtMs ?: m.traktRatingFetchedAtMs,
                            mdbListRatings = mdbRatings ?: m.mdbListRatings,
                            mdbListFetchedAtMs = mdbRatings?.fetchedAtMs ?: m.mdbListFetchedAtMs,
                        )
                    }
                    previews[key.titleId]?.let { p -> previews[key.titleId] = p.copy(traktRating = traktRating?.rating ?: p.traktRating, traktVotes = traktRating?.votes ?: p.traktVotes, mdbListRatings = mdbRatings ?: p.mdbListRatings) }
                }
                if (mdbRatings != null) titleVersion.update { it + 1 }
            }
            val liveState = if (startedIn == epoch) resolvedLanguage(titleId) else null
            val result = buildTitleRatings(
                traktRating?.rating, traktRating?.votes, mdbRatings, cinemetaImdb,
                listOfNotNull(traktRating?.fetchedAtMs, mdbRatings?.fetchedAtMs).minOrNull(),
                (liveState ?: resolveLanguageFrom(resolvedMeta, cachedPreview, mdbRatings)).code,
            )
            return result.takeIf { it.chips().isNotEmpty() || it.originalLanguage != null }
        }

        override fun cachedOriginalLanguage(titleId: String): String? = resolvedLanguage(titleId)?.code

        override fun cachedOriginalLanguageState(titleId: String): OriginalLanguage? = resolvedLanguage(titleId)

        override fun observeOriginalLanguage(titleId: String): Flow<OriginalLanguage> {
            ContentKey.parse(titleId) ?: return emptyFlow()
            val startedIn = epoch
            return titleVersion
                .takeWhile { startedIn == epoch }
                .map { resolvedLanguage(titleId) ?: OriginalLanguage.Unknown }
                .distinctUntilChanged()
        }

        override fun observeMetadata(titleId: String): Flow<TitleMetadata> {
            val key = ContentKey.parse(titleId) ?: return emptyFlow()
            val startedIn = epoch
            return titleVersion
                .takeWhile { startedIn == epoch }
                .mapNotNull { metas[key.titleId] }
                .distinctUntilChangedBy { Triple(it.toTitle(), it.videos, it.cast) }
                .map { TitleMetadata(it.toTitle().withResolvedLanguage(), seasonsOf(it.videos)) }
                .flowOn(work)
        }

        override fun videoId(titleId: String, season: Int?, episode: Int?): String? {
            val key = ContentKey.parse(titleId) ?: return null
            return videoIdNow(key, season, episode)
        }

        override fun cachedResumeEpisode(titleId: String): Pair<Int, Int>? = ContentKey.parse(titleId)?.let { resumeEpisodes[it.titleId] }

        override suspend fun cast(titleId: String, season: Int?, episode: Int?): CastInfo? {
            val key = ContentKey.parse(titleId) ?: return null
            val tmdb = withContext(io) { safeCall { client.meta.getTmdbCast(addonType(key), key.id, season, episode) } }
            return castInfo(tmdb, meta(key)?.cast.orEmpty())
        }

        override suspend fun episodes(titleId: String, season: Int): List<Episode> =
            ContentKey.parse(titleId)?.let { episodesOf(meta(it)?.videos.orEmpty(), season) }.orEmpty()

        override suspend fun sources(titleId: String, season: Int?, episode: Int?): List<SourceOption> =
            observeSources(titleId, season, episode).last().sources

        override fun observeSources(titleId: String, season: Int?, episode: Int?): Flow<SourceBatch> = flow {
            val key = ContentKey.parse(titleId) ?: return@flow emit(SourceBatch(emptyList(), complete = true))
            emitAll(
                lookUpSources(key, resolveVideoId(key, season, episode))
                    .map { it.batch }.distinctUntilChanged()
                    .filter { it.complete || it.sources.isNotEmpty() }
                    .transformWhile { emit(it); !it.complete },
            )
        }

        override fun invalidateSources(titleId: String, season: Int?, episode: Int?) {
            val key = ContentKey.parse(titleId) ?: return
            forgetSources(key, videoIdOf(metas[key.titleId], key, season, episode))
            if (season != null && episode != null) {
                resumeVideoIds[key.titleId]?.takeIf { it.first == (season to episode) }?.let { forgetSources(key, it.second) }
                forgetSources(key, "${key.id}:$season:$episode")
            }
        }

        override suspend fun refreshSources(titleId: String, season: Int?, episode: Int?): List<SourceOption> {
            val key = ContentKey.parse(titleId) ?: return emptyList()
            forgetSources(key, resolveVideoId(key, season, episode))
            return sources(titleId, season, episode)
        }

        override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem? {
            val key = ContentKey.parse(titleId) ?: return null
            val meta = meta(key)
            val baseTitle = meta?.toTitle() ?: previews[key.titleId]?.toTitle() ?: return null
            val videoId = videoIdNow(key, season, episode, meta)
            val (found, externalSubs) = coroutineScope {
                val subtitles = MutableStateFlow(emptyList<ExternalSubtitle>())
                val subsJob = launch(io) {
                    withTimeoutOrNull(SUBTITLES_WAIT_MS) {
                        safeCall { client.subtitles.observeSubtitles(addonType(key), videoId, perAddonTimeoutMs = SUBTITLES_WAIT_MS).collect { more -> subtitles.update { it + more } } }
                    }
                }
                val picked = sourcePicks.pickFor(key.titleId)?.exact
                val sources = lookUpSources(key, videoId).first { it.canStart(picked) }.batch.sources
                withTimeoutOrNull(subtitleGraceMs) { subsJob.join() }
                subsJob.cancel()
                sources to subtitles.value
            }
            val title = baseTitle.withResolvedLanguage()
            val item = libraryItem(key)
            val saved = item?.state?.takeIf { season == null || it.videoId == videoId }
            val ep = if (season != null && episode != null) episodesOf(meta?.videos.orEmpty(), season).firstOrNull { it.number == episode } else null
            val kitsu = kitsuEpisodeOf(videoId, key.id, episode)
            return PlaybackItem(
                title = title,
                episode = ep ?: if (season != null && episode != null) Episode(season, episode, "Episode $episode") else null,
                durationMs = saved?.durationMs?.takeIf { it > 0L } ?: (title.runtimeMinutes ?: 0) * 60_000L,
                startPositionMs = saved?.timeOffsetMs ?: 0L,
                startPositionAtMs = if (saved != null) saved.lastWatchedEpochMs ?: item.mtimeEpochMs else 0L,
                startMeasuredMs = saved?.durationMs?.takeIf { it > 0L } ?: 0L,
                sources = found, audioTracks = emptyList(), subtitleTracks = emptyList(), skipSegments = emptyList(),
                problem = if (found.isEmpty()) "No sources were found for this title. Check the addons on your account." else null,
                videoId = videoId, imdbId = imdbIdOf(key.id) ?: imdbIdOf(videoId), malId = malIdOf(videoId) ?: malIdOf(key.id),
                kitsuId = kitsu?.kitsuId, kitsuEpisode = kitsu?.episode, externalSubtitles = externalSubs,
            )
        }
    }

    private val search = object : SearchRepository {
        override suspend fun trending(): SearchResults {
            val items = withTimeoutOrNull(TRENDING_WAIT_MS) { homeCatalogs.first { it.isNotEmpty() } }?.first()?.items?.uniqueTitles().orEmpty()
            return SearchResults("", items.take(4), items.drop(4).take(16))
        }

        override fun search(query: String): Flow<SearchResults> = flow {
            val startedIn = epoch
            // The addons are asked at once; library and Continue Watching join the ranking as each is read.
            fun read(items: suspend () -> List<StremioLibraryItem>) = flow { withTimeoutOrNull(SEARCH_PRIORS_WAIT_MS) { items() }?.let { emit(it) } }
            val priors = merge(read { client.library.observeLibrary().first() }, read { client.library.observeContinueWatching().first() })
                .runningFold(emptySet<String>()) { known, items -> known + items.map { ContentKey.of(it.type, it.id).titleId } }
            val snapshots = client.search.observeSearch(query).catch { }.map<List<MetaPreview>, List<MetaPreview>?> { it }.onStart { emit(null) }
            var answered = false
            // A later snapshot replaces the one whose posters are still being checked, so no answer waits on a slow poster host.
            emitAll(combine(snapshots, priors) { snapshot, known -> snapshot?.let { it to known } }.filterNotNull().transformLatest { (snapshot, known) ->
                // Rank by the names the addons matched; show each card as the app already knows that title.
                val onCards = snapshot.map { shown(it, startedIn) }.associateBy { it.id }
                val ranked = rankSearch(query, snapshot.map { it.toTitle() }.uniqueTitles(), known).take(28)
                val cards = ranked.map { onCards[it.id] ?: it }
                // Titles without a poster (mostly fan films and featurettes) go last, still findable. Voice picks by the name ranking alone.
                fun results(missing: Set<String>) = posterlessLast(cards) { it.id in missing }.let { SearchResults(query, it.take(4), it.drop(4), ranked.map { t -> t.name }) }
                answered = true
                emit(results(knownMissingPosters(cards)))
                if (checkPosters(cards)) emit(results(knownMissingPosters(cards)))
            })
            if (!answered) emit(SearchResults(query, emptyList(), emptyList()))
        }.distinctUntilChanged().flowOn(io)
    }

    /** Poster checks by URL, kept for the app's life: a poster that exists or not rarely changes within a session. */
    private val posterChecks = ConcurrentHashMap<String, Boolean>()

    /** The ids of [titles] with no poster URL, or whose URL answered that nothing is there. */
    private fun knownMissingPosters(titles: List<Title>): Set<String> =
        titles.filter { t -> t.poster?.let { posterChecks[it] == false } ?: true }.mapTo(HashSet()) { it.id }

    /** Checks the not yet checked poster URLs of [titles] at once, waiting at most [POSTER_CHECK_WAIT_MS]. True when one turned out missing. */
    private suspend fun checkPosters(titles: List<Title>): Boolean {
        val unknown = titles.mapNotNull { it.poster }.distinct().filter { !posterChecks.containsKey(it) }
        if (unknown.isEmpty()) return false
        withTimeoutOrNull(POSTER_CHECK_WAIT_MS) {
            coroutineScope { unknown.map { url -> async { imageExists(url)?.let { posterChecks[url] = it } } }.awaitAll() }
        }
        return unknown.any { posterChecks[it] == false }
    }

    suspend fun episodeFor(titleId: String, videoId: String): EpisodeRef? =
        ContentKey.parse(titleId)?.let { episodeOfVideo(meta(it)?.videos.orEmpty(), videoId) }

    private class Session(val id: String, val startedAtMs: Long) {
        var lastLibraryWritePositionMs = startedAtMs
        var wroteLibrary = false; var handle: PlaySessionHandle? = null; var over = false
        var shown = false; var durationMs = 0L; var traktStarted = false; var conflict = false
    }

    private val sessions = ConcurrentHashMap<String, Session>()
    private class Queued(val report: PlaybackReport, val epoch: Int)
    private val reports = Channel<Queued>(Channel.UNLIMITED)
    private val reporter = PlaybackReporter { r -> if (accountKnown) reports.trySend(Queued(r, epoch)) }

    private suspend fun handle(queued: Queued) {
        val r = queued.report
        fun stale() = queued.epoch != epoch
        if (stale()) return
        val key = ContentKey.parse(r.titleId) ?: return
        val preview = previewFor(r.titleId) ?: return
        val videoId = playVideoId(key, r.videoId ?: videoIdNow(key, r.season, r.episode))
        val sessionKey = "${r.titleId}|${r.season}|${r.episode}"
        val ending = r.moment == PlaybackMoment.Stopped || r.moment == PlaybackMoment.Finished
        val session = if (r.moment == PlaybackMoment.Started) Session(UUID.randomUUID().toString(), r.positionMs).also { sessions[sessionKey] = it }
        else sessions[sessionKey] ?: return
        if (ending) sessions.remove(sessionKey)
        if (r.durationMs > 0L) session.durationMs = r.durationMs
        val durationMs = session.durationMs
        if (r.played) session.shown = true
        if (!session.shown || (durationMs <= 0L && !ending)) return

        suspend fun play(): PlaySessionHandle? = session.handle ?: if (stale() || videoId == null) null else
            runCatching { client.library.openPlaySession(preview, videoId, isNewPlay = session.startedAtMs <= 0L) }.getOrNull()?.also { session.handle = it }

        fun refusedAsAnotherTitle() {
            if (session.conflict || stale()) return
            session.conflict = true; messages.tryEmit(TYPE_CONFLICT)
        }

        suspend fun record(): LibraryWriteResult? {
            if (session.over || stale()) return null
            val handle = play() ?: return null
            val result = client.library.recordPlaybackProgress(handle, r.positionMs, durationMs, isSeek = r.seeked)
            if (result.playIsOver) { session.over = true; sessions.remove(sessionKey) }
            if (result.kept) { session.wroteLibrary = true; session.lastLibraryWritePositionMs = r.positionMs }
            if (result.isTypeConflict) refusedAsAnotherTitle()
            return result
        }

        when (r.moment) {
            PlaybackMoment.Started -> record()
            PlaybackMoment.Paused, PlaybackMoment.Progress -> {
                val due = kotlin.math.abs(r.positionMs - session.lastLibraryWritePositionMs) >= LIBRARY_WRITE_MS
                if (!session.wroteLibrary || r.seeked || due || (r.moment == PlaybackMoment.Paused && r.positionMs > 0L)) record()
            }
            PlaybackMoment.Stopped, PlaybackMoment.Finished -> {
                if (!session.wroteLibrary && durationMs > 0L) record()
                if (stale()) return
                val handle = if (session.over) null else if (durationMs > 0L) play() else session.handle
                if (handle != null) {
                    val result = client.library.finishPlaybackSession(handle, r.positionMs, durationMs)
                    if (!stale()) {
                        if (result == LibraryWriteResult.Offline) messages.tryEmit(PROGRESS_NOT_SAVED)
                        if (result.isTypeConflict) refusedAsAnotherTitle()
                        else if (result is LibraryWriteResult.NotSaved && !result.playIsOver) messages.tryEmit(PROGRESS_REFUSED)
                    }
                }
            }
            PlaybackMoment.Resumed -> Unit
        }

        val action = when (r.moment) {
            PlaybackMoment.Started, PlaybackMoment.Resumed -> TraktScrobbleAction.START
            PlaybackMoment.Paused -> TraktScrobbleAction.PAUSE
            PlaybackMoment.Stopped, PlaybackMoment.Finished -> TraktScrobbleAction.STOP
            PlaybackMoment.Progress -> if (!session.traktStarted) TraktScrobbleAction.START else null
        }
        if (action != null && durationMs > 0L && !session.conflict && !stale()) {
            if (action == TraktScrobbleAction.START) session.traktStarted = true
            runCatching {
                client.scrobble.scrobble(
                    TraktScrobbleRequest(
                        action, if (r.season != null) TraktMediaType.EPISODE else TraktMediaType.MOVIE,
                        TraktMediaIds.fromContentId(key.id), r.season, r.episode,
                        (r.positionMs * 100.0 / durationMs).coerceIn(0.0, 100.0), session.id, System.currentTimeMillis(),
                    ),
                )
            }
        }
        if (r.moment == PlaybackMoment.Paused || ending) watchNextDue.tryEmit(queued.epoch)
    }

    val data = VelvetData(home, watchState, titles, search, reporter, sourcePicks, trackPreferences, trackMemory, subtitleOffsets, skipSegments, recentSearches, libraryCatalogs)

    init {
        scope.launch(io) {
            var first = true
            client.account.observeAccountState()
                .map { s -> s.stremioUser?.id?.takeIf { s.stremioSignedIn }?.let(::shortSha256) ?: NO_ACCOUNT }
                .collect { now -> boundary.withLock { accountIs(now, first); publishGate() }; first = false }
        }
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
        scope.launch(io) { for (r in reports) runCatching { handle(r) } }
        scope.launch(io) {
            client.meta.observeMetaUpdates().collect { update ->
                val updated = update.item
                val titleId = ContentKey.of(updated.type, updated.id).titleId
                val updateOwner = update.accountUserId?.takeIf { it.isNotBlank() }?.let(::shortSha256) ?: NO_ACCOUNT
                var changed = false
                synchronized(caches) {
                    if (pending != null || updateOwner != current) return@synchronized
                    val existing = metas[titleId]
                    if (existing != null) {
                        val merged = if (update.authoritativeRefresh) {
                            updated.copy(
                                originalLanguage = updated.originalLanguage ?: existing.originalLanguage,
                                traktRating = updated.traktRating ?: existing.traktRating,
                                traktVotes = updated.traktVotes ?: existing.traktVotes,
                                mdbListRatings = updated.mdbListRatings ?: existing.mdbListRatings,
                            ).keepingEpisodesOf(existing)
                        } else {
                            existing.mergeLanguageMetadata(updated)
                        }
                        if (merged != existing) {
                            metas[titleId] = merged
                            changed = true
                        }
                    } else if (titleId in metaLookups) {
                        val prior = lateMetaEvidence[titleId]
                        val nextPair = when {
                            prior == null -> updated to update.authoritativeRefresh
                            update.authoritativeRefresh -> updated.copy(
                                originalLanguage = updated.originalLanguage ?: prior.first.originalLanguage,
                            ).keepingEpisodesOf(prior.first) to true
                            else -> prior.first.mergeLanguageMetadata(updated) to prior.second
                        }
                        lateMetaEvidence[titleId] = nextPair
                    } else {
                        val prev = previews[titleId]
                        metas[titleId] = updated.copy(
                            traktRating = updated.traktRating ?: prev?.traktRating,
                            traktVotes = updated.traktVotes ?: prev?.traktVotes,
                            mdbListRatings = updated.mdbListRatings ?: prev?.mdbListRatings,
                        )
                        changed = true
                    }
                }
                if (changed) titleVersion.update { v -> v + 1 }
            }
        }
    }

    private suspend fun accountIs(now: String, atStart: Boolean) {
        reported = now
        if (atStart) {
            pending = startupPending()
            if (pending == Pending.Wipe) ownerAfterWipe = (owner.wipeViewer as? AccountOwner.WipeViewer.Known)?.scope
            if (pending != null) {
                val wasSigningOut = pending == Pending.SignOut
                session.value = AccountSession(epoch, signedIn = false)
                if (pending?.keepsEveryoneOut == true) publishGate()
                settleNow()
                if (wasSigningOut) return
            }
        }
        if (pending?.keepsEveryoneOut == true || now == NO_ACCOUNT) { ensureSignedOut(); return }
        if (pending == null) {
            val held = owner.scope
            if (held == null) { if (!owner.record(now)) begin(Pending.Wipe, now) }
            else if (held != now && startTraktReset(now)) return
        } else if (ownerAfterWipe != null && ownerAfterWipe != now && startTraktReset(now)) {
            return
        }
        if (pending == Pending.Wipe) {
            ownerAfterWipe = now
            val wipeOnRecord = owner.scope == AccountOwner.WIPE_DUE || owner.record(AccountOwner.WIPE_DUE)
            val viewerOnRecord = wipeOnRecord && (owner.wipeViewer == AccountOwner.WipeViewer.Known(now) || owner.recordBrowsingDuringWipe(now))
            if (!viewerOnRecord) { ensureSignedOut(); return }
        }
        if (now != current) {
            if (current != NO_ACCOUNT) hide()
            synchronized(caches) { current = now; session.value = AccountSession(epoch, signedIn = true) }
            sync()
        }
    }

    private companion object {
        const val ROW_ITEMS = 40; const val HOME_CATALOGS = 10
        const val WATCH_NEXT_ITEMS = 10; const val LIBRARY_WRITE_MS = 30_000L
        const val SUBTITLES_WAIT_MS = 4_000L; const val TRENDING_WAIT_MS = 8_000L
        const val STREAM_GRACE_MS = 600L; const val SUBTITLE_GRACE_MS = 500L
        const val CATALOG_COALESCE_MS = 40L; const val NO_ACCOUNT = "none"
        const val TRAKT_LIST_COOLDOWN_MS = 45_000L
        const val SETTLE_ATTEMPTS = 3; const val SETTLE_RETRY_MS = 500L; const val SETTLE_AGAIN_MS = 5 * 60_000L
        const val PROGRESS_NOT_SAVED = "Progress not saved, no connection"
        const val PROGRESS_REFUSED = "Progress not saved"
        const val SEARCH_PRIORS_WAIT_MS = 500L
        const val POSTER_CHECK_WAIT_MS = 1_500L
        const val TYPE_CONFLICT = "This title conflicts with another one in your library"
        const val TRAKT_REFUSED_EARLIER = "Trakt refused a watchlist change made earlier"
        const val PREVIEW_CACHE_MAX = 512
        const val META_CACHE_MAX = 128
        const val SOURCE_CACHE_MAX = 64

        private fun <K, V> boundedLruMap(maxEntries: Int): MutableMap<K, V> =
            Collections.synchronizedMap(
                object : LinkedHashMap<K, V>(minOf(maxEntries, 64), 0.75f, true) {
                    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean = size > maxEntries
                },
            )
    }
}

interface AccountOwner {
    sealed interface WipeViewer {
        data object None : WipeViewer
        data class Known(val scope: String) : WipeViewer
        data object Unknown : WipeViewer
    }
    val scope: String?
    val wipeViewer: WipeViewer get() = browsingDuringWipe?.let(WipeViewer::Known) ?: WipeViewer.None
    val browsingDuringWipe: String? get() = (wipeViewer as? WipeViewer.Known)?.scope
    fun record(holder: String?): Boolean
    fun recordBrowsingDuringWipe(viewer: String?): Boolean = true
    companion object {
        const val SIGN_OUT_DUE = "sign-out-due"; const val TRAKT_DUE = "trakt-due"; const val WIPE_DUE = "wipe-due"
    }
}

class InMemoryAccountOwner : AccountOwner {
    override var scope: String? = null
    override var wipeViewer: AccountOwner.WipeViewer = AccountOwner.WipeViewer.None
    var refusesWrites = false
    var refuses: (String?) -> Boolean = { false }

    override fun record(holder: String?): Boolean {
        if (refusesWrites || refuses(holder)) return false
        val prev = scope; scope = holder
        if (holder != AccountOwner.WIPE_DUE || prev != AccountOwner.WIPE_DUE) wipeViewer = AccountOwner.WipeViewer.None
        return true
    }

    override fun recordBrowsingDuringWipe(viewer: String?): Boolean {
        if (refusesWrites || refuses(viewer)) return false
        wipeViewer = viewer?.let(AccountOwner.WipeViewer::Known) ?: AccountOwner.WipeViewer.None
        return true
    }
}

fun interface LocalData { suspend fun wipe(): Boolean }

/** Which addon catalogs the signed-in viewer chose for Library, by [key]. */
interface LibraryCatalogChoices {
    /** Goes up with every change to [chosen]. */
    val changes: StateFlow<Int>
    fun chosen(): Set<String>
    fun set(key: String, chosen: Boolean)
}

class InMemoryLibraryCatalogChoices : LibraryCatalogChoices {
    private val keys = MutableStateFlow(emptySet<String>())
    override val changes = MutableStateFlow(0)
    override fun chosen(): Set<String> = keys.value
    override fun set(key: String, chosen: Boolean) { keys.update { if (chosen) it + key else it - key }; changes.update { it + 1 } }
}
