package com.velvet.feature.api

import com.velvet.core.model.skip.SkipQuery
import com.velvet.core.model.subtitles.SubtitleOffsetKey
import com.velvet.core.model.tracks.AudioMemory
import com.velvet.core.model.tracks.SubtitleMemory
import com.velvet.core.model.tracks.TitleTrackMemory
import com.velvet.core.model.tracks.TrackPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * What the browsing and player screens need from the data layer. Screens only
 * know these interfaces; the app module decides what implements them.
 */
/** A page of rows reached from the tab bar. */
enum class Section { Home, Movies, Series, Library }

interface HomeRepository {
    /** Titles the Home hero cycles through. */
    val featured: Flow<List<Title>>

    /**
     * A section's rows in display order. Home: Continue Watching, Watchlist,
     * enabled personal lists, then addon catalogs. Movies and Series: that
     * type's catalogs. Library: what the account holds. Emits again whenever
     * a row changes, and may emit a growing list while catalogs load.
     */
    fun rows(section: Section): Flow<List<HomeRow>>
}

/** Watchlist and watched membership, shared by Home and Details. */
interface WatchStateRepository {
    val watchlist: StateFlow<Set<String>>
    val watched: StateFlow<Set<String>>

    /** [watchlist] changes only when the change was kept; the result says whether it was. */
    suspend fun setOnWatchlist(titleId: String, on: Boolean): WriteOutcome

    suspend fun setWatched(titleId: String, watched: Boolean): WriteOutcome
}

/** How a change the viewer asked for ended. */
enum class WriteOutcome {
    Saved,

    /** Kept on this TV and queued; it reaches Trakt when the connection is back. */
    WillSyncLater,

    /** No connection, and nothing was kept. The screen still shows the state from before. */
    NotSaved,

    /** Turned down for another reason, and nothing was kept. */
    Refused,

    /** The account's library holds another title under the same id, of another type. Nothing was changed. */
    TypeConflict,

    /** Trakt refused the change for good (its list is full, for one). It was taken back; the screen shows the state from before. */
    RefusedByTrakt,

    /** Trakt has no such title, so its watchlist cannot hold it. */
    NotOnTrakt,
}

/** What to tell the viewer, or null when the change simply worked. */
val WriteOutcome.notice: String?
    get() = when (this) {
        WriteOutcome.Saved -> null
        WriteOutcome.WillSyncLater -> "Will sync to Trakt"
        WriteOutcome.NotSaved -> "Not saved, no connection"
        WriteOutcome.Refused -> "Not saved"
        WriteOutcome.TypeConflict -> "This title conflicts with another one in your library"
        WriteOutcome.RefusedByTrakt -> "Trakt refused this"
        WriteOutcome.NotOnTrakt -> "Trakt does not list this title"
    }

interface TitleRepository {
    suspend fun details(titleId: String): TitleDetails?

    suspend fun episodes(titleId: String, season: Int): List<Episode>

    /** Stream options for a movie, or for one episode of a series. */
    suspend fun sources(titleId: String, season: Int?, episode: Int?): List<SourceOption>

    /** Drops any cached stream list for this title or episode so the next lookup asks the addons again. */
    fun invalidateSources(titleId: String, season: Int?, episode: Int?) = Unit

    /** Drops any cached stream list for this title or episode and asks the addons again. */
    suspend fun refreshSources(titleId: String, season: Int?, episode: Int?): List<SourceOption> {
        invalidateSources(titleId, season, episode)
        return sources(titleId, season, episode)
    }

    suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem?

    /**
     * What the account holds about the title, and again whenever that changes: a
     * play that moved the resume point to another episode, a watched mark set or
     * taken back. It covers titles outside the library too. A screen that shows
     * any of it, and the buttons that change it, read this one value.
     */
    fun watch(titleId: String): Flow<TitleWatch>

    /**
     * Loads cached or remote ratings (IMDb / Trakt) without blocking initial screen load.
     * Returns null when no additional ratings are available.
     */
    suspend fun ratings(titleId: String): TitleRatings? = null

    /**
     * Returns the title's normalized original language if already cached in memory; never performs
     * network I/O or blocks playback.
     */
    fun cachedOriginalLanguage(titleId: String): String? = null
}

interface SearchRepository {
    /** Shown before the user types. */
    suspend fun trending(): SearchResults

    suspend fun search(query: String): SearchResults
}

/** A moment in playback the data layer may sync or scrobble. */
enum class PlaybackMoment { Started, Paused, Resumed, Progress, Stopped, Finished }

data class PlaybackReport(
    val titleId: String,
    val season: Int?,
    val episode: Int?,
    val moment: PlaybackMoment,
    val positionMs: Long,
    val durationMs: Long,
    /** This position was reached by a jump (seek, skip), not by playing up to it. */
    val seeked: Boolean = false,
    /**
     * A picture has been shown in this play. False while the stream is still
     * loading: the position is then only where playback would start, and
     * nothing was watched.
     */
    val played: Boolean = true,
)

/**
 * Where the player tells the data layer what is being watched: resume
 * position, Continue Watching, scrobbling. Called on the main thread; an
 * implementation hands the work off and returns at once.
 */
fun interface PlaybackReporter {
    fun report(report: PlaybackReport)
}

/** The viewer's audio/subtitle language preferences (ordered audio, spoken, subtitle overrides). */
interface TrackPreferencesRepository {
    val preferences: StateFlow<TrackPreferences>
    fun update(transform: (TrackPreferences) -> TrackPreferences): TrackPreferences
}

/** In-memory [TrackPreferencesRepository] for tests and demo mode. */
class InMemoryTrackPreferencesRepository(
    initial: TrackPreferences = TrackPreferences(),
) : TrackPreferencesRepository {
    private val state = MutableStateFlow(initial)
    override val preferences: StateFlow<TrackPreferences> = state.asStateFlow()

    @Synchronized
    override fun update(transform: (TrackPreferences) -> TrackPreferences): TrackPreferences {
        val next = transform(state.value)
        state.value = next
        return next
    }
}

/** Per-title (series or movie) remembered manual audio/subtitle picks. */
interface TrackMemoryRepository {
    suspend fun get(titleId: String): TitleTrackMemory?
    suspend fun rememberAudio(titleId: String, memory: AudioMemory)
    suspend fun rememberSubtitle(titleId: String, memory: SubtitleMemory)

    /**
     * Returns a handle bound to the account session active right now. Pending writes made through
     * the handle are dropped once an account boundary passes.
     */
    fun scoped(): TrackMemoryRepository = this
}

/** In-memory [TrackMemoryRepository] for tests and demo mode. */
class InMemoryTrackMemoryRepository : TrackMemoryRepository {
    private val map = ConcurrentHashMap<String, TitleTrackMemory>()
    override suspend fun get(titleId: String): TitleTrackMemory? = map[titleId]
    override suspend fun rememberAudio(titleId: String, memory: AudioMemory) {
        map.compute(titleId) { _, cur -> (cur ?: TitleTrackMemory()).copy(audio = memory) }
    }
    override suspend fun rememberSubtitle(titleId: String, memory: SubtitleMemory) {
        map.compute(titleId) { _, cur -> (cur ?: TitleTrackMemory()).copy(subtitle = memory) }
    }
}

/** Per-(title, video, source, subtitle track) timing offset store (ms; positive = later). */
interface SubtitleOffsetRepository {
    suspend fun get(key: SubtitleOffsetKey): Long
    suspend fun set(key: SubtitleOffsetKey, offsetMs: Long)

    /**
     * Returns a handle bound to the account session active right now. Pending writes made through
     * the handle are dropped once an account boundary passes.
     */
    fun scoped(): SubtitleOffsetRepository = this
}

/** In-memory [SubtitleOffsetRepository] for tests and demo mode. */
class InMemorySubtitleOffsetRepository : SubtitleOffsetRepository {
    private val map = ConcurrentHashMap<SubtitleOffsetKey, Long>()
    override suspend fun get(key: SubtitleOffsetKey): Long = map[key] ?: 0L
    override suspend fun set(key: SubtitleOffsetKey, offsetMs: Long) {
        if (offsetMs == 0L) map.remove(key) else map[key] = offsetMs
    }
}

/** Result of loading skip segments, including any protected scene intervals that no skip may cross or start inside. */
data class LoadedSkipSegments(
    val segments: List<SkipSegment>,
    val protectedIntervals: List<com.velvet.core.model.skip.ProtectedInterval> = emptyList(),
)

/** Loads merged skip segments once the stream's real duration is known. */
fun interface SkipSegmentLoader {
    suspend fun load(query: SkipQuery): List<SkipSegment>

    suspend fun loadWithProtected(query: SkipQuery): LoadedSkipSegments =
        LoadedSkipSegments(segments = load(query))

    companion object {
        fun withProtected(loader: suspend (SkipQuery) -> LoadedSkipSegments): SkipSegmentLoader =
            object : SkipSegmentLoader {
                override suspend fun load(query: SkipQuery): List<SkipSegment> = loader(query).segments
                override suspend fun loadWithProtected(query: SkipQuery): LoadedSkipSegments = loader(query)
            }
    }
}

/** The set a feature screen is handed. */
class VelvetData(
    val home: HomeRepository,
    val watchState: WatchStateRepository,
    val titles: TitleRepository,
    val search: SearchRepository,
    val playback: PlaybackReporter = PlaybackReporter { },
    val sourcePicks: SourcePicks = InMemorySourcePicks(),
    val trackPreferences: TrackPreferencesRepository = InMemoryTrackPreferencesRepository(),
    val trackMemory: TrackMemoryRepository = InMemoryTrackMemoryRepository(),
    val subtitleOffsets: SubtitleOffsetRepository = InMemorySubtitleOffsetRepository(),
    val skipSegments: SkipSegmentLoader = SkipSegmentLoader { emptyList() },
)
