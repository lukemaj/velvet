package com.velvet.tv.app

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Process
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.bitmapFactoryMaxParallelism
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.allowHardware
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import com.velvet.core.data.DefaultVelvetDataClient
import com.velvet.core.model.subtitles.SubtitleOffsetKey
import com.velvet.core.model.tracks.*
import com.velvet.core.storage.LibraryCatalogsStorage
import com.velvet.core.storage.PlaybackResumeDao
import com.velvet.core.storage.TrackPreferencesStorage
import com.velvet.core.storage.data.SubtitleOffsetStore
import com.velvet.core.storage.data.TitleTrackMemoryStore
import com.velvet.core.stremio.skip.SkipSegmentRepository
import com.velvet.fake.GeneratedArtFetcher
import com.velvet.feature.api.*
import com.velvet.tv.app.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

class AppGraph(context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    private val resume: ResumeStorage by lazy {
        ResumeStorage(context).also { storage -> background.launch { runCatching { storage.cleanAll() } } }
    }

    fun resumeRowsForEngine(): PlaybackResumeDao = resumeTables.forEngine()

    val demoResumeRows: PlaybackResumeDao = TemporaryResumeRows()
    private val resumeTables: ResumeTables by lazy { ResumeTables(resume.rows, open = { real.localStoresOpen }, session = { real.sessionNumber }) }
    val client: DefaultVelvetDataClient by lazy {
        DefaultVelvetDataClient.create(context, defaultTraktClientId = BuildConfig.TRAKT_CLIENT_ID, mdbListApiKey = BuildConfig.MDBLIST_API_KEY)
    }
    private val sourcePicks = StoredSourcePicks(context, open = { real.localStoresOpen }, session = { real.sessionNumber })
    private val recentSearches = StoredRecentSearches(context, open = { real.localStoresOpen }, session = { real.sessionNumber })
    private val libraryChoices =
        StoredLibraryCatalogChoices(LibraryCatalogsStorage(context), open = { real.localStoresOpen }, session = { real.sessionNumber })
    private val watchNext = WatchNextPublisher(context)
    private val trackPreferencesStorage by lazy { TrackPreferencesStorage(context) }
    val trackPreferences: TrackPreferencesRepository by lazy {
        object : TrackPreferencesRepository {
            override val preferences: StateFlow<TrackPreferences> get() = trackPreferencesStorage.preferences
            override fun update(transform: (TrackPreferences) -> TrackPreferences): TrackPreferences = trackPreferencesStorage.update(transform)
        }
    }
    private val trackMemory by lazy { GuardedTrackMemoryRepository(client.titleTrackMemoryStore, open = { real.localStoresOpen }, session = { real.sessionNumber }) }
    private val subtitleOffsets by lazy { GuardedSubtitleOffsetRepository(client.subtitleOffsetStore, open = { real.localStoresOpen }, session = { real.sessionNumber }) }
    private val skipSegmentRepository by lazy { SkipSegmentRepository.withPublicSources(httpClient, kitsuMalCache = client.kitsuMalCacheStore) }
    private val skipSegments = SkipSegmentLoader.withProtected { query ->
        withContext(Dispatchers.IO) {
            val loaded = skipSegmentRepository.load(query)
            LoadedSkipSegments(loaded.segments.mapNotNull { it.toUiSkipSegment(query.durationMs) }, loaded.protectedIntervals)
        }
    }
    /** A HEAD request that follows redirects: true for 2xx, false for 404 or 410, null when it could not tell. Cancels with its caller. */
    private suspend fun imageExists(url: String): Boolean? {
        val request = runCatching { Request.Builder().url(url).head().build() }.getOrNull() ?: return null
        val call = httpClient.newCall(request)
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { cont.resume(null) }
                override fun onResponse(call: Call, response: Response) {
                    val code = response.use { it.code }
                    cont.resume(when { code in 200..299 -> true; code == 404 || code == 410 -> false; else -> null })
                }
            })
        }
    }

    val real: RealData by lazy {
        RealData(
            client, scope, sourcePicks,
            local = {
                wipeLocalData(
                    sourcePicks, resumeTables, resume, watchNext,
                    client.titleTrackMemoryStore, client.subtitleOffsetStore,
                    trackMemoryWipe = { trackMemory.wipe() },
                    subtitleOffsetWipe = { subtitleOffsets.wipe() },
                    recentSearches = recentSearches,
                    libraryChoices = libraryChoices,
                )
            },
            owner = StoredAccountOwner(context),
            trackPreferences = trackPreferences,
            trackMemory = trackMemory,
            subtitleOffsets = subtitleOffsets,
            skipSegments = skipSegments,
            recentSearches = recentSearches,
            imageExists = ::imageExists,
            libraryChoices = libraryChoices,
        ).also { real -> scope.launch { real.watchNext.collectLatest { watchNext.sync(it) } } }
    }
}

suspend fun wipeLocalData(
    picks: StoredSourcePicks,
    tables: ResumeTables,
    resume: ResumeStorage,
    watchNext: WatchNextPublisher,
    trackMemory: TitleTrackMemoryStore? = null,
    subtitleOffsets: SubtitleOffsetStore? = null,
    trackMemoryWipe: (suspend () -> Unit)? = null,
    subtitleOffsetWipe: (suspend () -> Unit)? = null,
    recentSearches: StoredRecentSearches? = null,
    libraryChoices: StoredLibraryCatalogChoices? = null,
): Boolean {
    suspend fun wipeOptional(custom: (suspend () -> Unit)?, fallback: (suspend () -> Unit)?): Boolean = when {
        custom != null -> runCatching { custom() }.isSuccess
        fallback != null -> runCatching { fallback() }.isSuccess
        else -> true
    }
    val picksGone = picks.clear()
    val positionsGone = runCatching { tables.wipe { resume.deleteAll() } }.isSuccess
    val cardsGone = watchNext.clear()
    val memoryGone = wipeOptional(trackMemoryWipe, trackMemory?.let { { it.clear() } })
    val offsetsGone = wipeOptional(subtitleOffsetWipe, subtitleOffsets?.let { { it.clear() } })
    val searchesGone = recentSearches?.clear() ?: true
    val choicesGone = libraryChoices?.clear() ?: true
    return picksGone && positionsGone && cardsGone && memoryGone && offsetsGone && searchesGone && choicesGone
}

/** Serializes session-bound reads/writes against [wipe], dropping stale ops after sign-out or switch. */
internal class SessionGuardedStore<S, T>(
    private val stored: S,
    private val createTemporary: () -> T,
    private val open: () -> Boolean,
    private val session: () -> Int,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private var temporary = createTemporary()
    private var temporarySession = Int.MIN_VALUE
    private val gate = Mutex()

    @Synchronized
    private fun unsaved(): T {
        val now = session()
        if (now != temporarySession) { temporary = createTemporary(); temporarySession = now }
        return temporary
    }

    fun capture(): Pair<Int, Boolean> = session() to open()
    suspend fun wipe(deleteStored: suspend () -> Unit) = withContext(io) { gate.withLock { deleteStored() } }

    suspend fun <R> run(
        boundSession: Int,
        allowStored: Boolean,
        fallback: R,
        onStored: suspend S.() -> R,
        onTemporary: suspend T.() -> R,
    ): R = withContext(io) {
        gate.withLock {
            if (session() != boundSession) return@withLock fallback
            if (allowStored && open()) stored.onStored() else unsaved().onTemporary()
        }
    }
}

internal class GuardedTrackMemoryRepository(
    private val stored: TitleTrackMemoryStore,
    open: () -> Boolean,
    session: () -> Int,
    io: CoroutineDispatcher = Dispatchers.IO,
) : TrackMemoryRepository {
    private val guard = SessionGuardedStore(stored, ::InMemoryTrackMemoryRepository, open, session, io)

    override fun scoped(): TrackMemoryRepository = guard.capture().let { (s, allow) -> Bound(s, allow) }
    suspend fun wipe(deleteStored: suspend () -> Unit = { stored.clear() }) = guard.wipe(deleteStored)
    override suspend fun get(titleId: String): TitleTrackMemory? = scoped().get(titleId)
    override suspend fun rememberAudio(titleId: String, memory: AudioMemory) = scoped().rememberAudio(titleId, memory)
    override suspend fun rememberSubtitle(titleId: String, memory: SubtitleMemory) = scoped().rememberSubtitle(titleId, memory)

    private inner class Bound(private val s: Int, private val allow: Boolean) : TrackMemoryRepository {
        override suspend fun get(titleId: String) = guard.run(s, allow, null, { get(titleId) }, { get(titleId) })
        override suspend fun rememberAudio(titleId: String, memory: AudioMemory) =
            guard.run(s, allow, Unit, { rememberAudio(titleId, memory) }, { rememberAudio(titleId, memory) })
        override suspend fun rememberSubtitle(titleId: String, memory: SubtitleMemory) =
            guard.run(s, allow, Unit, { rememberSubtitle(titleId, memory) }, { rememberSubtitle(titleId, memory) })
    }
}

internal class GuardedSubtitleOffsetRepository(
    private val stored: SubtitleOffsetStore,
    open: () -> Boolean,
    session: () -> Int,
    io: CoroutineDispatcher = Dispatchers.IO,
) : SubtitleOffsetRepository {
    private val guard = SessionGuardedStore(stored, ::InMemorySubtitleOffsetRepository, open, session, io)

    override fun scoped(): SubtitleOffsetRepository = guard.capture().let { (s, allow) -> Bound(s, allow) }
    suspend fun wipe(deleteStored: suspend () -> Unit = { stored.clear() }) = guard.wipe(deleteStored)
    override suspend fun get(key: SubtitleOffsetKey): Long = scoped().get(key)
    override suspend fun set(key: SubtitleOffsetKey, offsetMs: Long) = scoped().set(key, offsetMs)

    private inner class Bound(private val s: Int, private val allow: Boolean) : SubtitleOffsetRepository {
        override suspend fun get(key: SubtitleOffsetKey) = guard.run(s, allow, 0L, { get(key) }, { get(key) })
        override suspend fun set(key: SubtitleOffsetKey, offsetMs: Long) =
            guard.run(s, allow, Unit, { set(key, offsetMs) }, { set(key, offsetMs) })
    }
}

class StoredAccountOwner(private val prefs: SharedPreferences) : AccountOwner {
    constructor(context: Context) : this(context.getSharedPreferences("account_owner", Context.MODE_PRIVATE))

    private var onDisk: String? = prefs.getString(KEY, null)
    private var onDiskWipeViewer: AccountOwner.WipeViewer = when {
        onDisk != AccountOwner.WIPE_DUE -> AccountOwner.WipeViewer.None
        else -> when (val raw = prefs.getString(KEY_WIPE_VIEWER, null)) {
            null -> AccountOwner.WipeViewer.Unknown
            "" -> AccountOwner.WipeViewer.None
            else -> AccountOwner.WipeViewer.Known(raw)
        }
    }

    override val scope: String? get() = onDisk
    override val wipeViewer: AccountOwner.WipeViewer get() = onDiskWipeViewer

    override fun record(holder: String?): Boolean {
        val nextViewer = if (holder == AccountOwner.WIPE_DUE && onDisk == AccountOwner.WIPE_DUE) onDiskWipeViewer else AccountOwner.WipeViewer.None
        val persistedViewer = if (holder != AccountOwner.WIPE_DUE) null else when (nextViewer) {
            AccountOwner.WipeViewer.None -> ""
            is AccountOwner.WipeViewer.Known -> nextViewer.scope
            AccountOwner.WipeViewer.Unknown -> null
        }
        val written = prefs.edit().putString(KEY, holder).putString(KEY_WIPE_VIEWER, persistedViewer).commit()
        if (written) { onDisk = holder; onDiskWipeViewer = nextViewer }
        return written
    }

    override fun recordBrowsingDuringWipe(viewer: String?): Boolean {
        val next = viewer?.takeIf { it.isNotEmpty() }?.let(AccountOwner.WipeViewer::Known) ?: AccountOwner.WipeViewer.None
        val written = prefs.edit().putString(KEY_WIPE_VIEWER, viewer.orEmpty()).commit()
        if (written) onDiskWipeViewer = next
        return written
    }

    private companion object {
        const val KEY = "scope"
        const val KEY_WIPE_VIEWER = "wipe_viewer"
    }
}

class StoredSourcePicks(context: Context, private val open: () -> Boolean, private val session: () -> Int) : SourcePicks {
    private val prefs = context.getSharedPreferences("source_picks", Context.MODE_PRIVATE)
    private val temporary = HashMap<String, SourcePick>()
    private var temporaryIsOf = Int.MIN_VALUE
    private val remembered = MutableStateFlow(0)
    override val changes: StateFlow<Int> = remembered

    private fun unsaved(): HashMap<String, SourcePick> {
        val now = session()
        if (now != temporaryIsOf) { temporary.clear(); temporaryIsOf = now }
        return temporary
    }

    @Synchronized
    override fun pickFor(titleId: String): SourcePick? = if (open()) decodePick(prefs.getString(titleId, null)) else unsaved()[titleId]

    @Synchronized
    override fun remember(titleId: String, pick: SourcePick) {
        if (open()) prefs.edit().putString(titleId, encodePick(pick)).apply() else unsaved()[titleId] = pick
        remembered.update { it + 1 }
    }

    fun clear(): Boolean = prefs.edit().clear().commit()
}

/** Recent searches in app-private storage while the account's local stores are open; until then only for this session. */
class StoredRecentSearches(context: Context, private val open: () -> Boolean, private val session: () -> Int) : RecentSearches {
    private val prefs = context.getSharedPreferences("recent_searches", Context.MODE_PRIVATE)
    private var temporary = emptyList<String>()
    private var temporaryIsOf = Int.MIN_VALUE

    private fun unsaved(): List<String> {
        val now = session()
        if (now != temporaryIsOf) { temporary = emptyList(); temporaryIsOf = now }
        return temporary
    }

    @Synchronized
    override fun recent(): List<String> =
        if (open()) prefs.getString(KEY, null)?.split('\n')?.filter { it.isNotBlank() }.orEmpty() else unsaved()

    @Synchronized
    override fun remember(query: String) {
        val next = withRecent(recent(), query)
        if (open()) prefs.edit().putString(KEY, next.joinToString("\n")).apply() else { unsaved(); temporary = next }
    }

    fun clear(): Boolean = prefs.edit().clear().commit()

    private companion object { const val KEY = "queries" }
}

/** The catalogs chosen for Library, stored while the account's local stores are open; until then only for this session. */
class StoredLibraryCatalogChoices(
    private val stored: LibraryCatalogsStorage,
    private val open: () -> Boolean,
    private val session: () -> Int,
) : LibraryCatalogChoices {
    private var temporary = emptySet<String>()
    private var temporaryIsOf = Int.MIN_VALUE
    override val changes = MutableStateFlow(0)

    private fun unsaved(): Set<String> {
        val now = session()
        if (now != temporaryIsOf) { temporary = emptySet(); temporaryIsOf = now }
        return temporary
    }

    @Synchronized
    override fun chosen(): Set<String> = if (open()) stored.read() else unsaved()

    @Synchronized
    override fun set(key: String, chosen: Boolean) {
        val next = chosen().let { if (chosen) it + key else it - key }
        if (open()) stored.write(next) else temporary = next
        changes.update { it + 1 }
    }

    fun clear(): Boolean = stored.clear()
}

fun encodePick(pick: SourcePick): String = "${pick.exact.orEmpty()}\t${pick.group}"

fun decodePick(stored: String?): SourcePick? {
    val cut = stored?.indexOf('\t') ?: return null
    if (cut < 0) return null
    return SourcePick(stored.substring(0, cut).takeIf { it.isNotEmpty() }, stored.substring(cut + 1))
}

class VelvetApp : Application(), SingletonImageLoader.Factory {
    val graph: AppGraph by lazy { AppGraph(applicationContext) }
    private val imageDecodeDispatcher: CoroutineDispatcher by lazy {
        Executors.newFixedThreadPool(IMAGE_DECODE_THREADS) { runnable ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                runnable.run()
            }, "velvet-img-dec").apply { isDaemon = true }
        }.asCoroutineDispatcher()
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader {
        val lowRam = (getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).isLowRamDevice
        val capBytes = (if (lowRam) IMAGE_CACHE_LOW_RAM_MB else IMAGE_CACHE_MB) * 1024L * 1024L
        return ImageLoader.Builder(context)
            .memoryCache { MemoryCache.Builder().maxSizeBytes(capBytes).build() }
            .allowHardware(true)
            .decoderCoroutineContext(imageDecodeDispatcher)
            .bitmapFactoryMaxParallelism(IMAGE_DECODE_THREADS)
            .components {
                add(GeneratedArtFetcher.Factory())
                add(OkHttpNetworkFetcherFactory(callFactory = { graph.httpClient }))
            }
            .build()
    }

    companion object {
        const val IMAGE_CACHE_MB = 32
        const val IMAGE_CACHE_LOW_RAM_MB = 24
        const val IMAGE_DECODE_THREADS = 2
    }
}
