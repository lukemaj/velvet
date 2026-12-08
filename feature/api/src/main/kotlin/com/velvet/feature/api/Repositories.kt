package com.velvet.feature.api

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * What the browsing and player screens need from the data layer. Screens only
 * know these interfaces; the app module decides what implements them.
 */
interface HomeRepository {
    /** Titles the Home hero cycles through. */
    val featured: Flow<List<Title>>

    /**
     * Rows in display order: Continue Watching, Watchlist, enabled personal
     * lists, then addon catalogs. Emits again when any of them changes.
     */
    val rows: Flow<List<HomeRow>>
}

/** Watchlist and watched membership, shared by Home and Details. */
interface WatchStateRepository {
    val watchlist: StateFlow<Set<String>>
    val watched: StateFlow<Set<String>>

    /** Applies at once to [watchlist]; syncing outward is the implementation's job. */
    fun setOnWatchlist(titleId: String, on: Boolean)

    fun setWatched(titleId: String, watched: Boolean)
}

interface TitleRepository {
    suspend fun details(titleId: String): TitleDetails?

    suspend fun episodes(titleId: String, season: Int): List<Episode>

    /** Stream options for a movie, or for one episode of a series. */
    suspend fun sources(titleId: String, season: Int?, episode: Int?): List<SourceOption>

    suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem?
}

interface SearchRepository {
    /** Shown before the user types. */
    suspend fun trending(): SearchResults

    suspend fun search(query: String): SearchResults
}

/** The set a feature screen is handed. */
class VelvetData(
    val home: HomeRepository,
    val watchState: WatchStateRepository,
    val titles: TitleRepository,
    val search: SearchRepository,
)
