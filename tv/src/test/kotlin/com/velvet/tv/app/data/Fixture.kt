package com.velvet.tv.app.data

import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import com.velvet.core.model.CatalogPage
import com.velvet.core.data.AccountRepository
import com.velvet.core.data.CatalogRepository
import com.velvet.core.data.CredentialsNotPersistedException
import com.velvet.core.data.LibraryRepository
import com.velvet.core.data.LibrarySyncOutcome
import com.velvet.core.data.LibraryWriteResult
import com.velvet.core.data.MetaRepository
import com.velvet.core.data.OfflineQueueFlushResult
import com.velvet.core.data.PlaySessionHandle
import com.velvet.core.model.MetaItem
import com.velvet.core.data.ScrobbleExecutionResult
import com.velvet.core.data.StreamRepository
import com.velvet.core.model.TraktScrobbleRequest
import com.velvet.core.data.TraktScrobbleRepository
import com.velvet.core.data.VelvetDataClient
import com.velvet.core.data.WatchlistRepository
import com.velvet.core.data.WatchlistSyncOutcome
import com.velvet.core.data.WatchlistToggleResult
import com.velvet.core.data.fake.FakeVelvetDataClient
import com.velvet.core.model.AccountState
import com.velvet.core.model.AddonStream
import com.velvet.core.stremio.AddonFanOutResult
import com.velvet.core.model.CatalogRef
import com.velvet.core.model.MetaPreview
import com.velvet.core.model.WatchlistItem
import com.velvet.core.model.StremioLibraryItem
import com.velvet.core.model.StremioUser
import com.velvet.core.model.TraktMediaIds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow

/**
 * The real adapter over Milestone 2's fake client, with the three things a
 * test needs to steer taken over: who is signed in, how library and watchlist
 * writes answer, and whether the catalog list has arrived.
 */
internal class RecordingLibrary(private val real: LibraryRepository) : LibraryRepository by real {
    /** Each entry is added when its call returns, so a slow call shows in the order. */
    val calls = mutableListOf<String>()

    /** Answers for the playback writes to come, first to last. When it runs out every write is saved. */
    val answers = ArrayDeque<LibraryWriteResult>()

    /** How long each progress write takes. */
    var recordTakesMs = 0L

    /** Each sync takes the next gate, if there is one, and waits there until the test opens it. */
    val syncGates = ArrayDeque<CompletableDeferred<Unit>>()

    /** Continue Watching, held still by the test so that nothing the fake does on sign-out empties it. */
    val continuing = MutableStateFlow<List<StremioLibraryItem>>(emptyList())

    /** When set, marking watched is answered with this and changes nothing. */
    var markAnswer: LibraryWriteResult? = null

    override fun observeContinueWatching(): Flow<List<StremioLibraryItem>> = continuing

    /** False while the library is still being read: a new reader waits and is given nothing yet. */
    val arrives = MutableStateFlow(true)

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun observeLibrary(): Flow<List<StremioLibraryItem>> =
        arrives.flatMapLatest { arrived -> if (arrived) real.observeLibrary().combine(alsoInLibrary) { rows, more -> rows + more } else flow { awaitCancellation() } }

    /** Rows the account's library holds besides the fake's own, as they came from the account. */
    val alsoInLibrary = MutableStateFlow<List<StremioLibraryItem>>(emptyList())

    override suspend fun syncWithRemote(): LibrarySyncOutcome {
        syncGates.removeFirstOrNull()?.await()
        return LibrarySyncOutcome(0)
    }

    override suspend fun markWatched(item: MetaPreview, watched: Boolean, videoId: String?): LibraryWriteResult =
        markAnswer ?: real.markWatched(item, watched, videoId)

    /** Every play opened with the data layer: whether as a new one, and for which video. */
    val opens = mutableListOf<String>()

    /** Every video a play was asked to be opened for, whether or not the data layer accepted it. */
    val opensAskedFor = mutableListOf<String>()

    /** How many of the next attempts to open a play fail. */
    var opensThatFail = 0

    override suspend fun openPlaySession(item: MetaPreview, videoId: String, isNewPlay: Boolean): PlaySessionHandle {
        opensAskedFor += videoId
        if (opensThatFail > 0) {
            opensThatFail--
            throw java.io.IOException("open")
        }
        return real.openPlaySession(item, videoId, isNewPlay).also { opens += "new=${it.isNewPlay} video=${it.videoId}" }
    }

    override suspend fun recordPlaybackProgress(handle: PlaySessionHandle, positionMs: Long, durationMs: Long, isSeek: Boolean): LibraryWriteResult {
        delay(recordTakesMs)
        val answer = answers.removeFirstOrNull() ?: LibraryWriteResult.Saved
        calls += "record pos=$positionMs seek=$isSeek" + if (answer == LibraryWriteResult.Saved) "" else " -> $answer"
        return answer
    }

    override suspend fun finishPlaybackSession(handle: PlaySessionHandle, positionMs: Long, durationMs: Long): LibraryWriteResult {
        val answer = answers.removeFirstOrNull() ?: LibraryWriteResult.Saved
        calls += "finish pos=$positionMs" + if (answer == LibraryWriteResult.Saved) "" else " -> $answer"
        return answer
    }
}

internal class SteeredWatchlist(private val real: WatchlistRepository) : WatchlistRepository by real {
    val syncCalls = mutableListOf<Boolean>()
    var syncGate: CompletableDeferred<Unit>? = null

    override suspend fun syncWatchlistAndLists(forceRefresh: Boolean): WatchlistSyncOutcome {
        syncCalls += forceRefresh
        syncGate?.await()
        return real.syncWatchlistAndLists(forceRefresh)
    }

    /** When set, a toggle is answered with this and changes nothing. */
    var answer: WatchlistToggleResult? = null

    override suspend fun toggleWatchlist(item: MetaPreview, add: Boolean, explicitIds: TraktMediaIds?): WatchlistToggleResult =
        answer ?: real.toggleWatchlist(item, add, explicitIds)

    /** False while the watchlist is still being read: a new reader waits and is given nothing yet. */
    val arrives = MutableStateFlow(true)

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun observeWatchlist(): Flow<List<WatchlistItem>> =
        arrives.flatMapLatest { arrived -> if (arrived) real.observeWatchlist() else flow { awaitCancellation() } }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class Fixture(
    scope: CoroutineScope,
    dispatcher: CoroutineDispatcher,
    local: LocalData = LocalData { true },
    val owner: AccountOwner = InMemoryAccountOwner(),
    startAs: AccountState = signedInAs("user-a"),
    libraryChoices: LibraryCatalogChoices = InMemoryLibraryCatalogChoices(),
) {
    val fake = FakeVelvetDataClient()
    val library = RecordingLibrary(fake.library)
    val watchlist = SteeredWatchlist(fake.watchlist)

    /** Who the data layer says is signed in. */
    val account = MutableStateFlow(startAs)

    /** Makes the addons answer with other streams for the same title, as they do for another account. */
    var streamsVariant = ""

    /** When set, a stream lookup that has already been sent waits here for its answer. */
    var streamsGate: CompletableDeferred<Unit>? = null

    /** What a sign-out asked of the data layer, in order, and what the TV had on record when it logged out. */
    val signOutCalls = mutableListOf<String>()

    /** The data layer cannot write the removal of credentials to disk, and says so. */
    var credentialsCannotBeWritten = false

    /** How many queued watchlist changes Trakt refuses for good when the queue is next flushed. */
    var traktRejectedWhileFlushing = 0

    /** What was sent to Trakt as scrobbles: the action and how far into the title. */
    val scrobbles = mutableListOf<String>()

    /** Trakt does not answer: disconnecting it fails. */
    var traktCannotBeReached = false

    /** When set, the logout waits here, as a slow network makes it. */
    var logoutGate: CompletableDeferred<Unit>? = null

    /** When set, Trakt disconnect waits here, as a slow network makes it. */
    var traktGate: CompletableDeferred<Unit>? = null

    /** The account cannot be logged out just now. */
    var logoutFails = false

    /** When set, a search that has already been sent waits here for its answer. */
    var searchGate: CompletableDeferred<Unit>? = null

    /** When set, every search finds exactly these, in this order. */
    var searchAnswer: List<MetaPreview>? = null

    /** When set, every search answers with these snapshots one after another, as catalogs answering at different times do. */
    var searchSnapshots: List<List<MetaPreview>>? = null

    /** When true the addons cannot describe any title, so a screen falls back on what a row or a search showed. */
    var noDetails = false

    /** When set, a lookup of a title's details that has already been sent waits here for its answer. */
    var metaGate: CompletableDeferred<Unit>? = null

    /** Added to every title name the addons answer with, as another account's addons may describe a title differently. */
    var metaVariant = ""
    var metaTransform: (suspend (MetaItem) -> MetaItem)? = null
    val metaUpdates = kotlinx.coroutines.flow.MutableSharedFlow<com.velvet.core.data.MetaUpdate>(extraBufferCapacity = 8)

    /** When set, the account also has this catalog, from an addon that calls a series a "show". */
    var showCatalog: CatalogRef? = null
    /** The account's catalogs, when a test decides them. */
    val catalogRefs = MutableStateFlow<List<CatalogRef>?>(null)

    /** When set, answers every catalog page, by catalog and `skip`. */
    var catalogPages: (suspend (ref: CatalogRef, skip: Int) -> List<MetaPreview>)? = null
    val showCatalogItems = listOf(MetaPreview(id = "tt7700001", type = "show", name = "Fixture Show"))
    var catalogPageOverride: ((CatalogRef) -> CatalogPage?)? = null

    /** When set, the only type word the account's addons answer to, as an addon does that declares "show" and not "series". */
    var addonsWord: String? = null

    /** The types the addons were asked with: for a title's details, and for its streams. */
    val metaAskedWith = mutableListOf<String>()
    val streamsAskedWith = mutableListOf<String>()

    /** Optional ratings providers for tests steering Trakt and MDBList cache/expiry behavior. */
    var traktRatingProvider: (suspend (type: String, id: String) -> com.velvet.core.model.TraktRating?)? = null
    var mdbListRatingsProvider: (suspend (type: String, id: String) -> com.velvet.core.model.MdbListRatings?)? = null

    /** False while the list of catalogs is still on its way. */
    val catalogsArrived = MutableStateFlow(true)

    val client: VelvetDataClient = object : VelvetDataClient by fake {
        override val library: LibraryRepository = this@Fixture.library
        override val watchlist: WatchlistRepository = this@Fixture.watchlist
        override val account: AccountRepository = object : AccountRepository by fake.account {
            override fun observeAccountState(): Flow<AccountState> = this@Fixture.account

            override suspend fun flushOfflineQueue(): OfflineQueueFlushResult =
                fake.account.flushOfflineQueue().copy(rejected = traktRejectedWhileFlushing)

            override suspend fun disconnectTrakt() {
                signOutCalls += "disconnectTrakt with ${owner.scope} on record"
                traktGate?.await()
                if (traktCannotBeReached) throw java.io.IOException("trakt")
                if (credentialsCannotBeWritten) throw CredentialsNotPersistedException("trakt_disconnect")
                fake.account.disconnectTrakt()
            }

            override suspend fun signOutStremio() {
                signOutCalls += "signOutStremio with ${owner.scope} on record"
                logoutGate?.await()
                if (logoutFails) throw java.io.IOException("logout")
                if (credentialsCannotBeWritten) throw CredentialsNotPersistedException("stremio_sign_out")
                fake.account.signOutStremio()
                // As the data layer does: after the logout it reports no user.
                this@Fixture.account.value = noUser
            }
        }
        override val scrobble: TraktScrobbleRepository = object : TraktScrobbleRepository {
            override suspend fun scrobble(request: TraktScrobbleRequest): ScrobbleExecutionResult {
                scrobbles += "${request.action} at ${request.progressPercent.toInt()}%"
                return fake.scrobble.scrobble(request)
            }
        }
        override val meta: MetaRepository = object : MetaRepository {
            override fun observeMetaUpdates(): Flow<com.velvet.core.data.MetaUpdate> = metaUpdates

            override suspend fun getMeta(type: String, id: String, forceRefresh: Boolean): MetaItem? {
                metaAskedWith += type
                if (noDetails || (addonsWord != null && type != addonsWord)) return null
                val variant = metaVariant
                metaGate?.await()
                return fake.meta.getMeta(type, id, forceRefresh)?.let {
                    val base = it.copy(name = it.name + variant)
                    metaTransform?.invoke(base) ?: base
                }
            }

            override suspend fun getTraktRating(type: String, id: String): com.velvet.core.model.TraktRating? =
                traktRatingProvider?.invoke(type, id)

            override suspend fun getMdbListRatings(type: String, id: String): com.velvet.core.model.MdbListRatings? =
                mdbListRatingsProvider?.invoke(type, id)
        }
        override val search: com.velvet.core.data.SearchRepository = object : com.velvet.core.data.SearchRepository {
            override suspend fun search(query: String, typeFilter: String?): AddonFanOutResult<MetaPreview> {
                val answer = searchAnswer?.let { AddonFanOutResult(it) } ?: fake.search.search(query, typeFilter)
                searchGate?.await()
                return answer
            }

            override fun observeSearch(query: String, typeFilter: String?): Flow<List<MetaPreview>> =
                searchSnapshots?.asFlow() ?: super.observeSearch(query, typeFilter)
        }
        override val streams: StreamRepository = object : StreamRepository by fake.streams {
            override fun observeStreams(type: String, id: String) = super.observeStreams(type, id)
            override suspend fun getStreams(type: String, id: String): AddonFanOutResult<AddonStream> {
                // The question goes out as the account is now; the answer may come much later.
                val asked = id + streamsVariant
                streamsAskedWith += type
                streamsGate?.await()
                // An addon is not asked at all in a word it did not declare.
                if (addonsWord != null && type != addonsWord) return AddonFanOutResult(emptyList())
                return fake.streams.getStreams(type, asked)
            }
        }
        override val catalogs: CatalogRepository = object : CatalogRepository by fake.catalogs {
            override fun observeCatalogs(): Flow<List<CatalogRef>> =
                catalogsArrived.flatMapLatest { arrived ->
                    if (arrived) fake.catalogs.observeCatalogs().combine(catalogRefs) { refs, own -> own ?: (refs + listOfNotNull(showCatalog)) } else flow { awaitCancellation() }
                }

            override suspend fun loadCatalogPage(ref: CatalogRef, extra: Map<String, String>, forceRefresh: Boolean): CatalogPage =
                catalogPages?.let { CatalogPage(ref, it(ref, extra["skip"]?.toInt() ?: 0)) }
                    ?: catalogPageOverride?.invoke(ref)
                    ?: if (ref == showCatalog) CatalogPage(ref, showCatalogItems) else fake.catalogs.loadCatalogPage(ref, extra, forceRefresh)
        }
    }

    /** Poster URLs that answer 404; [stalledImages] never answer; [posterChecksFail] makes every check unable to tell. */
    val missingImages = mutableSetOf<String>()
    val stalledImages = mutableSetOf<String>()
    var posterChecksFail = false

    val real = RealData(
        client, scope, io = dispatcher, work = dispatcher, local = local, owner = owner, libraryChoices = libraryChoices,
        imageExists = { url -> if (url in stalledImages) awaitCancellation(); if (posterChecksFail) null else url !in missingImages },
    )

    companion object {
        fun signedInAs(userId: String) = AccountState(stremioSignedIn = true, stremioUser = StremioUser(id = userId, traktLinked = false))

        /** What the data layer reports both after a sign-out and when the stored credentials cannot be read. */
        val noUser = AccountState(stremioSignedIn = false, stremioUser = null)
    }
}

internal fun adapter(scope: CoroutineScope, dispatcher: CoroutineDispatcher) = Fixture(scope, dispatcher)
