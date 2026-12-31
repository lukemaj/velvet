package com.velvet.feature.api

import com.velvet.core.model.skip.ProtectedInterval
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
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap

enum class Section { Home, Movies, Series, Library, Lists }

interface HomeRepository {
    val featured: Flow<List<Title>>
    fun rows(section: Section): Flow<List<HomeRow>>
}

interface WatchStateRepository {
    val watchlist: StateFlow<Set<String>>
    val watched: StateFlow<Set<String>>
    suspend fun setOnWatchlist(titleId: String, on: Boolean): WriteOutcome
    suspend fun setWatched(titleId: String, watched: Boolean): WriteOutcome
}

enum class WriteOutcome { Saved, WillSyncLater, NotSaved, Refused, TypeConflict, RefusedByTrakt, NotOnTrakt }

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

/** The sources found so far for one video. Until [complete], slower addons can still add more. */
data class SourceBatch(val sources: List<SourceOption>, val complete: Boolean)

/** What the addons say about a title now. The episodes that go with it come from [TitleRepository.episodes]. */
data class TitleMetadata(val title: Title, val seasons: List<Int>)

interface TitleRepository {
    suspend fun details(titleId: String): TitleDetails?
    /**
     * The title's metadata now, and again each time a slower addon or a background refresh changes the title,
     * its seasons, episodes, video ids or cast.
     */
    fun observeMetadata(titleId: String): Flow<TitleMetadata> = emptyFlow()
    suspend fun episodes(titleId: String, season: Int): List<Episode>
    /** The id the addons are asked for sources under, as far as it is known now. Late metadata can change it. */
    fun videoId(titleId: String, season: Int?, episode: Int?): String? = null
    suspend fun sources(titleId: String, season: Int?, episode: Int?): List<SourceOption>
    /** Emits everything found so far each time an addon answers, and ends with the one complete batch. */
    fun observeSources(titleId: String, season: Int?, episode: Int?): Flow<SourceBatch> =
        flow { emit(SourceBatch(sources(titleId, season, episode), complete = true)) }
    fun invalidateSources(titleId: String, season: Int?, episode: Int?) = Unit
    suspend fun refreshSources(titleId: String, season: Int?, episode: Int?): List<SourceOption> {
        invalidateSources(titleId, season, episode)
        return sources(titleId, season, episode)
    }
    suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem?
    fun watch(titleId: String): Flow<TitleWatch>
    suspend fun ratings(titleId: String): TitleRatings? = null
    fun cachedOriginalLanguage(titleId: String): String? = null
    fun cachedOriginalLanguageState(titleId: String): OriginalLanguage? =
        cachedOriginalLanguage(titleId)?.let(OriginalLanguage::Explicit)
    fun observeOriginalLanguage(titleId: String): Flow<OriginalLanguage> =
        cachedOriginalLanguageState(titleId)?.let(::flowOf) ?: emptyFlow()
    fun cachedResumeEpisode(titleId: String): Pair<Int, Int>? = null
    /** The cast for the title, or for one episode of a series; null when there is none to show. */
    suspend fun cast(titleId: String, season: Int?, episode: Int?): CastInfo? = null
}

interface SearchRepository {
    suspend fun trending(): SearchResults

    /** Emits results as each addon answers, best matches first. Completes once every addon answered or timed out. */
    fun search(query: String): Flow<SearchResults>
}

enum class PlaybackMoment { Started, Paused, Resumed, Progress, Stopped, Finished }

data class PlaybackReport(
    val titleId: String,
    val season: Int?,
    val episode: Int?,
    val moment: PlaybackMoment,
    val positionMs: Long,
    val durationMs: Long,
    val seeked: Boolean = false,
    val played: Boolean = true,
    /** The [PlaybackItem.videoId] that is playing. Metadata can name the episode differently by the time of a report. */
    val videoId: String? = null,
)

fun interface PlaybackReporter {
    fun report(report: PlaybackReport)
}

interface TrackPreferencesRepository {
    val preferences: StateFlow<TrackPreferences>
    fun update(transform: (TrackPreferences) -> TrackPreferences): TrackPreferences
}

class InMemoryTrackPreferencesRepository(initial: TrackPreferences = TrackPreferences()) : TrackPreferencesRepository {
    private val state = MutableStateFlow(initial)
    override val preferences: StateFlow<TrackPreferences> = state.asStateFlow()

    @Synchronized
    override fun update(transform: (TrackPreferences) -> TrackPreferences): TrackPreferences =
        transform(state.value).also { state.value = it }
}

interface TrackMemoryRepository {
    suspend fun get(titleId: String): TitleTrackMemory?
    suspend fun rememberAudio(titleId: String, memory: AudioMemory)
    suspend fun rememberSubtitle(titleId: String, memory: SubtitleMemory)
    fun scoped(): TrackMemoryRepository = this
}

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

interface SubtitleOffsetRepository {
    suspend fun get(key: SubtitleOffsetKey): Long
    suspend fun set(key: SubtitleOffsetKey, offsetMs: Long)
    fun scoped(): SubtitleOffsetRepository = this
}

class InMemorySubtitleOffsetRepository : SubtitleOffsetRepository {
    private val map = ConcurrentHashMap<SubtitleOffsetKey, Long>()
    override suspend fun get(key: SubtitleOffsetKey): Long = map[key] ?: 0L
    override suspend fun set(key: SubtitleOffsetKey, offsetMs: Long) {
        if (offsetMs == 0L) map.remove(key) else map[key] = offsetMs
    }
}

data class LoadedSkipSegments(val segments: List<SkipSegment>, val protectedIntervals: List<ProtectedInterval> = emptyList())

fun interface SkipSegmentLoader {
    suspend fun load(query: SkipQuery): List<SkipSegment>
    suspend fun loadWithProtected(query: SkipQuery): LoadedSkipSegments = LoadedSkipSegments(segments = load(query))

    companion object {
        fun withProtected(loader: suspend (SkipQuery) -> LoadedSkipSegments): SkipSegmentLoader =
            object : SkipSegmentLoader {
                override suspend fun load(query: SkipQuery): List<SkipSegment> = loader(query).segments
                override suspend fun loadWithProtected(query: SkipQuery): LoadedSkipSegments = loader(query)
            }
    }
}

/** The viewer's last searches on this TV, newest first; Search shows them as chips while its field is empty. */
interface RecentSearches {
    fun recent(): List<String>
    fun remember(query: String)
}

const val RECENT_SEARCHES = 8

/** [query] first, then the earlier ones without it (ignoring case), at most [RECENT_SEARCHES]. */
fun withRecent(recent: List<String>, query: String): List<String> {
    val q = query.trim().replace('\n', ' ')
    if (q.isEmpty()) return recent
    return (listOf(q) + recent.filterNot { it.equals(q, ignoreCase = true) }).take(RECENT_SEARCHES)
}

class InMemoryRecentSearches : RecentSearches {
    private var list = emptyList<String>()
    @Synchronized override fun recent(): List<String> = list
    @Synchronized override fun remember(query: String) { list = withRecent(list, query) }
}

/**
 * One movie or series catalog of an installed addon, and whether the viewer chose it for Library.
 * One that is not [available] answers only requests Library cannot make, such as a search, and is never chosen.
 */
data class LibraryCatalog(
    val key: String, val heading: String, val addonName: String, val chosen: Boolean = false, val available: Boolean = true,
)

/** The addon catalogs Library can show. With at least one chosen, they replace the Stremio library there. */
interface LibraryCatalogsRepository {
    val catalogs: Flow<List<LibraryCatalog>>
    fun setChosen(key: String, chosen: Boolean)
}

class InMemoryLibraryCatalogsRepository(initial: List<LibraryCatalog> = emptyList()) : LibraryCatalogsRepository {
    private val state = MutableStateFlow(initial)
    override val catalogs: StateFlow<List<LibraryCatalog>> = state.asStateFlow()
    override fun setChosen(key: String, chosen: Boolean) =
        state.update { list -> list.map { if (it.key == key) it.copy(chosen = chosen) else it } }
}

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
    val recentSearches: RecentSearches = InMemoryRecentSearches(),
    val libraryCatalogs: LibraryCatalogsRepository = InMemoryLibraryCatalogsRepository(),
)
