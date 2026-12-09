package com.velvet.feature.api

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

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

/** The set a feature screen is handed. */
class VelvetData(
    val home: HomeRepository,
    val watchState: WatchStateRepository,
    val titles: TitleRepository,
    val search: SearchRepository,
    val playback: PlaybackReporter = PlaybackReporter { },
    val sourcePicks: SourcePicks = InMemorySourcePicks(),
)
