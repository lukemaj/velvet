package com.velvet.tv.app

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.allowHardware
import com.velvet.core.data.DefaultVelvetDataClient
import com.velvet.core.model.subtitles.SubtitleOffsetKey
import com.velvet.core.model.tracks.AudioMemory
import com.velvet.core.model.tracks.SubtitleMemory
import com.velvet.core.model.tracks.TitleTrackMemory
import com.velvet.core.model.tracks.TrackPreferences
import com.velvet.core.storage.PlaybackResumeDao
import com.velvet.core.storage.TrackPreferencesStorage
import com.velvet.core.storage.data.SubtitleOffsetStore
import com.velvet.core.storage.data.TitleTrackMemoryStore
import com.velvet.core.stremio.skip.SkipSegmentRepository
import com.velvet.fake.GeneratedArtFetcher
import com.velvet.feature.api.InMemorySubtitleOffsetRepository
import com.velvet.feature.api.InMemoryTrackMemoryRepository
import com.velvet.feature.api.SkipSegmentLoader
import com.velvet.feature.api.SourcePicks
import com.velvet.feature.api.SourcePick
import com.velvet.feature.api.SubtitleOffsetRepository
import com.velvet.feature.api.TrackMemoryRepository
import com.velvet.feature.api.TrackPreferencesRepository
import com.velvet.tv.app.data.ResumeStorage
import com.velvet.tv.app.data.ResumeTables
import com.velvet.tv.app.data.TemporaryResumeRows
import com.velvet.tv.app.data.AccountOwner
import com.velvet.tv.app.data.RealData
import com.velvet.tv.app.data.toUiSkipSegment
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * What lives as long as the process: one data client, one adapter over it and
 * one resume store. An activity that is recreated gets the same instances, so
 * there is never a second database connection or a second sync running.
 */
class AppGraph(context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** For short clean-up work that must finish after a screen has gone. */
    val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val resume: ResumeStorage by lazy {
        ResumeStorage(context).also { storage -> background.launch { runCatching { storage.cleanAll() } } }
    }

    /**
     * The resume table for a player engine about to start. It keeps positions only
     * (no source address, header or resolved URL), and only for the account
     * session it is handed out in.
     */
    fun resumeRowsForEngine(): PlaybackResumeDao = resumeTables.forEngine()

    /** In demo mode there is no account: positions are kept for as long as the app runs, and never stored. */
    val demoResumeRows: PlaybackResumeDao = TemporaryResumeRows()
    private val resumeTables: ResumeTables by lazy { ResumeTables(resume.rows, open = { real.localStoresOpen }, session = { real.sessionNumber }) }
    val client: DefaultVelvetDataClient by lazy {
        DefaultVelvetDataClient.create(
            context = context,
            defaultTraktClientId = BuildConfig.TRAKT_CLIENT_ID,
            mdbListApiKey = BuildConfig.MDBLIST_API_KEY,
        )
    }
    private val sourcePicks = StoredSourcePicks(context, open = { real.localStoresOpen }, session = { real.sessionNumber })
    private val watchNext = WatchNextPublisher(context)
    private val trackPreferencesStorage by lazy { TrackPreferencesStorage(context) }
    val trackPreferences: TrackPreferencesRepository by lazy {
        object : TrackPreferencesRepository {
            override val preferences: StateFlow<TrackPreferences> get() = trackPreferencesStorage.preferences
            override fun update(transform: (TrackPreferences) -> TrackPreferences): TrackPreferences =
                trackPreferencesStorage.update(transform)
        }
    }
    private val trackMemory: GuardedTrackMemoryRepository by lazy {
        GuardedTrackMemoryRepository(
            stored = client.titleTrackMemoryStore,
            open = { real.localStoresOpen },
            session = { real.sessionNumber },
        )
    }
    private val subtitleOffsets: GuardedSubtitleOffsetRepository by lazy {
        GuardedSubtitleOffsetRepository(
            stored = client.subtitleOffsetStore,
            open = { real.localStoresOpen },
            session = { real.sessionNumber },
        )
    }
    private val skipSegmentRepository by lazy {
        SkipSegmentRepository.withPublicSources(OkHttpClient(), kitsuMalCache = client.kitsuMalCacheStore)
    }
    private val skipSegments = SkipSegmentLoader.withProtected { query ->
        withContext(Dispatchers.IO) {
            val loaded = skipSegmentRepository.load(query)
            com.velvet.feature.api.LoadedSkipSegments(
                segments = loaded.segments.mapNotNull { it.toUiSkipSegment(query.durationMs) },
                protectedIntervals = loaded.protectedIntervals,
            )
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
                )
            },
            owner = StoredAccountOwner(context),
            trackPreferences = trackPreferences,
            trackMemory = trackMemory,
            subtitleOffsets = subtitleOffsets,
            skipSegments = skipSegments,
        ).also { real ->
            // The launcher's Watch Next row follows the account: emptied while none is known,
            // and brought up to date when it has synced and whenever playback pauses or ends.
            // The latest list always wins; an older one still being written is abandoned.
            scope.launch { real.watchNext.collectLatest { watchNext.sync(it) } }
        }
    }
}

/**
 * The wipe at an account boundary: every resume position, every remembered
 * source choice and every Watch Next card of this app, whoever they belonged
 * to. True only when all three are gone; then, and only then, the TV may be
 * recorded as holding the next owner's data.
 */
suspend fun wipeLocalData(
    picks: StoredSourcePicks,
    tables: ResumeTables,
    resume: ResumeStorage,
    watchNext: WatchNextPublisher,
    trackMemory: TitleTrackMemoryStore? = null,
    subtitleOffsets: SubtitleOffsetStore? = null,
    trackMemoryWipe: (suspend () -> Unit)? = null,
    subtitleOffsetWipe: (suspend () -> Unit)? = null,
): Boolean {
    val picksGone = picks.clear()
    val positionsGone = runCatching { tables.wipe { resume.deleteAll() } }.isSuccess
    val cardsGone = watchNext.clear()
    val memoryGone = when {
        trackMemoryWipe != null -> runCatching { trackMemoryWipe() }.isSuccess
        trackMemory != null -> runCatching { trackMemory.clear() }.isSuccess
        else -> true
    }
    val offsetsGone = when {
        subtitleOffsetWipe != null -> runCatching { subtitleOffsetWipe() }.isSuccess
        subtitleOffsets != null -> runCatching { subtitleOffsets.clear() }.isSuccess
        else -> true
    }
    return picksGone && positionsGone && cardsGone && memoryGone && offsetsGone
}

/**
 * Per-title track memory guarded by the account boundary.
 *
 * Every read and write is bound to the account session that initiated it and serialized against
 * [wipe] through [gate]: a pending write that wakes up after sign-out or an account switch is
 * dropped rather than leaking into the next account's store.
 */
internal class GuardedTrackMemoryRepository(
    private val stored: TitleTrackMemoryStore,
    private val open: () -> Boolean,
    private val session: () -> Int,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : TrackMemoryRepository {
    private var temporary = InMemoryTrackMemoryRepository()
    private var temporarySession = Int.MIN_VALUE
    private val gate = Mutex()

    @Synchronized
    private fun unsaved(): InMemoryTrackMemoryRepository {
        val now = session()
        if (now != temporarySession) {
            temporary = InMemoryTrackMemoryRepository()
            temporarySession = now
        }
        return temporary
    }

    override fun scoped(): TrackMemoryRepository = Bound(handedOutIn = session(), allowStored = open())

    /** Deletes the stored track memory under [gate] so in-flight writes cannot interleave with the wipe. */
    suspend fun wipe(deleteStored: suspend () -> Unit = { stored.clear() }) = withContext(io) {
        gate.withLock { deleteStored() }
    }

    override suspend fun get(titleId: String): TitleTrackMemory? {
        val startedIn = session()
        return readForSession(titleId, startedIn, allowStored = open())
    }

    override suspend fun rememberAudio(titleId: String, memory: AudioMemory) {
        val startedIn = session()
        writeAudioForSession(titleId, memory, startedIn, allowStored = open())
    }

    override suspend fun rememberSubtitle(titleId: String, memory: SubtitleMemory) {
        val startedIn = session()
        writeSubtitleForSession(titleId, memory, startedIn, allowStored = open())
    }

    private suspend fun readForSession(titleId: String, boundSession: Int, allowStored: Boolean): TitleTrackMemory? =
        withContext(io) {
            gate.withLock {
                if (session() != boundSession) return@withLock null
                if (allowStored && open()) stored.get(titleId) else unsaved().get(titleId)
            }
        }

    private suspend fun writeAudioForSession(titleId: String, memory: AudioMemory, boundSession: Int, allowStored: Boolean) {
        withContext(io) {
            gate.withLock {
                if (session() != boundSession) return@withLock
                if (allowStored && open()) stored.rememberAudio(titleId, memory) else unsaved().rememberAudio(titleId, memory)
            }
        }
    }

    private suspend fun writeSubtitleForSession(titleId: String, memory: SubtitleMemory, boundSession: Int, allowStored: Boolean) {
        withContext(io) {
            gate.withLock {
                if (session() != boundSession) return@withLock
                if (allowStored && open()) stored.rememberSubtitle(titleId, memory) else unsaved().rememberSubtitle(titleId, memory)
            }
        }
    }

    private inner class Bound(
        private val handedOutIn: Int,
        private val allowStored: Boolean,
    ) : TrackMemoryRepository {
        override suspend fun get(titleId: String): TitleTrackMemory? =
            readForSession(titleId, handedOutIn, allowStored)

        override suspend fun rememberAudio(titleId: String, memory: AudioMemory) =
            writeAudioForSession(titleId, memory, handedOutIn, allowStored)

        override suspend fun rememberSubtitle(titleId: String, memory: SubtitleMemory) =
            writeSubtitleForSession(titleId, memory, handedOutIn, allowStored)
    }
}

/**
 * Per-(title, video, source, track) subtitle offset store guarded by the account boundary.
 *
 * Every write is bound to the account session that initiated it and serialized against [wipe]
 * through [gate]: a pending write that wakes up after sign-out or an account switch is dropped
 * rather than leaking into the next account's store.
 */
internal class GuardedSubtitleOffsetRepository(
    private val stored: SubtitleOffsetStore,
    private val open: () -> Boolean,
    private val session: () -> Int,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : SubtitleOffsetRepository {
    private var temporary = InMemorySubtitleOffsetRepository()
    private var temporarySession = Int.MIN_VALUE
    private val gate = Mutex()

    @Synchronized
    private fun unsaved(): InMemorySubtitleOffsetRepository {
        val now = session()
        if (now != temporarySession) {
            temporary = InMemorySubtitleOffsetRepository()
            temporarySession = now
        }
        return temporary
    }

    override fun scoped(): SubtitleOffsetRepository = Bound(handedOutIn = session(), allowStored = open())

    /** Deletes the stored offsets under [gate] so in-flight writes cannot interleave with the wipe. */
    suspend fun wipe(deleteStored: suspend () -> Unit = { stored.clear() }) = withContext(io) {
        gate.withLock { deleteStored() }
    }

    override suspend fun get(key: SubtitleOffsetKey): Long {
        val startedIn = session()
        return readForSession(key, startedIn, allowStored = open())
    }

    override suspend fun set(key: SubtitleOffsetKey, offsetMs: Long) {
        val startedIn = session()
        writeForSession(key, offsetMs, startedIn, allowStored = open())
    }

    private suspend fun readForSession(key: SubtitleOffsetKey, boundSession: Int, allowStored: Boolean): Long =
        withContext(io) {
            gate.withLock {
                if (session() != boundSession) return@withLock 0L
                if (allowStored && open()) stored.get(key) else unsaved().get(key)
            }
        }

    private suspend fun writeForSession(key: SubtitleOffsetKey, offsetMs: Long, boundSession: Int, allowStored: Boolean) {
        withContext(io) {
            gate.withLock {
                if (session() != boundSession) return@withLock
                if (allowStored && open()) stored.set(key, offsetMs) else unsaved().set(key, offsetMs)
            }
        }
    }

    private inner class Bound(
        private val handedOutIn: Int,
        private val allowStored: Boolean,
    ) : SubtitleOffsetRepository {
        override suspend fun get(key: SubtitleOffsetKey): Long =
            readForSession(key, handedOutIn, allowStored)

        override suspend fun set(key: SubtitleOffsetKey, offsetMs: Long) =
            writeForSession(key, offsetMs, handedOutIn, allowStored)
    }
}

/**
 * Whose stored data this TV holds, kept across restarts. See [AccountOwner].
 * Read and written off the main thread.
 *
 * What it reports is what is known to be on disk. Android puts an edit into
 * memory before it tries the disk, so after a write that failed the
 * preferences themselves would still read back the new value, and a retry
 * would take a step for done that a restart knows nothing of. So the value is
 * kept here and changed only when the write was confirmed; the preferences
 * are read once, at start, when they hold what the disk holds.
 */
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
        val nextWipeViewer: AccountOwner.WipeViewer
        val persistedViewer: String?
        if (holder == AccountOwner.WIPE_DUE) {
            nextWipeViewer = if (onDisk == AccountOwner.WIPE_DUE) onDiskWipeViewer else AccountOwner.WipeViewer.None
            persistedViewer = when (nextWipeViewer) {
                AccountOwner.WipeViewer.None -> ""
                is AccountOwner.WipeViewer.Known -> nextWipeViewer.scope
                AccountOwner.WipeViewer.Unknown -> null
            }
        } else {
            nextWipeViewer = AccountOwner.WipeViewer.None
            persistedViewer = null
        }
        val written = prefs.edit()
            .putString(KEY, holder)
            .putString(KEY_WIPE_VIEWER, persistedViewer)
            .commit()
        if (written) {
            onDisk = holder
            onDiskWipeViewer = nextWipeViewer
        }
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

/**
 * The viewer's manual source choices, kept in app-private storage so they
 * survive a restart: one short entry per title. They belong to the account
 * signed in and go at every account boundary. An entry holds two short hashes
 * and labels, never an address.
 *
 * While the stored ones may not be used ([open] is false: nobody is known to
 * be signed in, or a wipe is outstanding) choices are kept in memory only,
 * apart from the stored ones, for the length of one account session.
 */
class StoredSourcePicks(context: Context, private val open: () -> Boolean, private val session: () -> Int) : SourcePicks {
    private val prefs = context.getSharedPreferences("source_picks", Context.MODE_PRIVATE)
    private val temporary = HashMap<String, SourcePick>()
    private var temporaryIsOf = Int.MIN_VALUE
    private val remembered = MutableStateFlow(0)
    override val changes: StateFlow<Int> = remembered

    // The in-memory choices of the session now running; an earlier session's are dropped on the way.
    private fun unsaved(): HashMap<String, SourcePick> {
        val now = session()
        if (now != temporaryIsOf) {
            temporary.clear()
            temporaryIsOf = now
        }
        return temporary
    }

    @Synchronized
    override fun pickFor(titleId: String): SourcePick? = if (open()) decodePick(prefs.getString(titleId, null)) else unsaved()[titleId]

    @Synchronized
    override fun remember(titleId: String, pick: SourcePick) {
        if (open()) prefs.edit().putString(titleId, encodePick(pick)).apply() else unsaved()[titleId] = pick
        remembered.update { it + 1 }
    }

    /** Forgets every stored choice. True once that is on disk. */
    fun clear(): Boolean = prefs.edit().clear().commit()
}

/** A pick as one stored line: the exact stream's fingerprint, a tab, the group. */
fun encodePick(pick: SourcePick): String = "${pick.exact.orEmpty()}\t${pick.group}"

/** Null for nothing stored and for an entry from before picks named the exact stream. */
fun decodePick(stored: String?): SourcePick? {
    val cut = stored?.indexOf('\t') ?: return null
    if (cut < 0) return null
    return SourcePick(stored.substring(0, cut).takeIf { it.isNotEmpty() }, stored.substring(cut + 1))
}

class VelvetApp : Application(), SingletonImageLoader.Factory {
    val graph: AppGraph by lazy { AppGraph(applicationContext) }

    /**
     * One image loader for the app. Its memory cache is capped at 32 MB, or
     * 24 MB on a low-RAM TV: a Home screen holds about 12 MB of artwork, so the
     * cap leaves room for the next screen without letting artwork grow with use.
     * Bitmaps are hardware bitmaps, decoded at the size they are drawn.
     */
    override fun newImageLoader(context: PlatformContext): ImageLoader {
        val lowRam = (getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).isLowRamDevice
        val capBytes = (if (lowRam) IMAGE_CACHE_LOW_RAM_MB else IMAGE_CACHE_MB) * 1024L * 1024L
        return ImageLoader.Builder(context)
            .memoryCache { MemoryCache.Builder().maxSizeBytes(capBytes).build() }
            .allowHardware(true)
            .components {
                add(GeneratedArtFetcher.Factory())
                add(OkHttpNetworkFetcherFactory())
            }
            .build()
    }

    companion object {
        const val IMAGE_CACHE_MB = 32
        const val IMAGE_CACHE_LOW_RAM_MB = 24
    }
}
