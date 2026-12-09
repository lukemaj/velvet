package com.velvet.fake

import com.velvet.feature.api.Episode
import com.velvet.feature.api.HomeRepository
import com.velvet.feature.api.HomeRow
import com.velvet.feature.api.PlaybackItem
import com.velvet.feature.api.PlaybackReporter
import com.velvet.feature.api.SearchRepository
import com.velvet.feature.api.Section
import com.velvet.feature.api.TitleKind
import com.velvet.feature.api.SearchResults
import com.velvet.feature.api.SourceOption
import com.velvet.feature.api.Title
import com.velvet.feature.api.TitleDetails
import com.velvet.feature.api.TitleRepository
import com.velvet.feature.api.TitleWatch
import com.velvet.feature.api.VelvetData
import com.velvet.feature.api.WatchStateRepository
import com.velvet.feature.api.WriteOutcome
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/** In-memory stand-ins for the Milestone 2 data layer, over [FakeCatalog]. */
class FakeWatchState(initialWatchlist: Set<String> = FakeCatalog.initialWatchlist) : WatchStateRepository {
    private val _watchlist = MutableStateFlow(initialWatchlist)
    private val _watched = MutableStateFlow(emptySet<String>())
    override val watchlist: StateFlow<Set<String>> = _watchlist
    override val watched: StateFlow<Set<String>> = _watched

    override suspend fun setOnWatchlist(titleId: String, on: Boolean): WriteOutcome {
        _watchlist.update { if (on) it + titleId else it - titleId }
        return WriteOutcome.Saved
    }

    override suspend fun setWatched(titleId: String, watched: Boolean): WriteOutcome {
        _watched.update { if (watched) it + titleId else it - titleId }
        return WriteOutcome.Saved
    }
}

class FakeHome(private val watchState: WatchStateRepository) : HomeRepository {
    override val featured: Flow<List<Title>> = flowOf(FakeCatalog.featured)

    override fun rows(section: Section): Flow<List<HomeRow>> = watchState.watchlist.map { onList ->
        // Newest first, as a synced watchlist lists them. Hidden while empty.
        val listed = onList.reversed().mapNotNull { FakeCatalog.title(it) }
        val movies = FakeCatalog.titles.filter { it.kind == TitleKind.Movie }
        buildList {
            when (section) {
                Section.Home -> {
                    add(HomeRow.ContinueWatching("continue", "Continue Watching", FakeCatalog.continueWatching))
                    if (listed.isNotEmpty()) add(HomeRow.Posters("watchlist", "Watchlist", listed))
                    add(HomeRow.Posters("top-picks", "Top Picks for You", FakeCatalog.topPicks))
                    add(HomeRow.Posters("new-series", "New Series", FakeCatalog.newSeries))
                    add(HomeRow.Posters("thrillers", "Thrillers and Mysteries", FakeCatalog.thrillers))
                }
                Section.Movies -> {
                    add(HomeRow.Posters("movies", "Popular Movies", movies))
                    add(HomeRow.Posters("movies-thrillers", "Thrillers and Mysteries", movies.filter { "Thriller" in it.genres || "Mystery" in it.genres }))
                    add(HomeRow.Posters("movies-drama", "Drama", movies.filter { "Drama" in it.genres }))
                }
                Section.Series -> {
                    add(HomeRow.Posters("series", "Popular Series", FakeCatalog.newSeries))
                    add(HomeRow.Posters("series-drama", "Drama", FakeCatalog.newSeries.filter { "Drama" in it.genres }))
                }
                Section.Library -> {
                    add(HomeRow.ContinueWatching("continue", "Continue Watching", FakeCatalog.continueWatching))
                    if (listed.isNotEmpty()) add(HomeRow.Posters("watchlist", "Watchlist", listed))
                }
            }
        }
    }
}

class FakeTitles(private val demoStreamUrl: String? = null, private val watchState: FakeWatchState = FakeWatchState()) : TitleRepository {
    override fun watch(titleId: String): Flow<TitleWatch> =
        watchState.watched.map { watched -> TitleWatch(progress = FakeCatalog.progress[titleId], watched = titleId in watched) }

    override suspend fun details(titleId: String): TitleDetails? = FakeCatalog.details(titleId)
    override suspend fun episodes(titleId: String, season: Int): List<Episode> = FakeCatalog.episodes(titleId, season)
    override suspend fun sources(titleId: String, season: Int?, episode: Int?): List<SourceOption> = FakeCatalog.sources(demoStreamUrl)
    override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem? =
        FakeCatalog.playback(titleId, season, episode, demoStreamUrl)
}

class FakeSearch : SearchRepository {
    override suspend fun trending(): SearchResults = FakeCatalog.trending()
    override suspend fun search(query: String): SearchResults = FakeCatalog.search(query)
}

/** [demoStreamUrl] gives every fake source one real stream, to exercise the player. */
fun fakeVelvetData(demoStreamUrl: String? = null, playback: PlaybackReporter = PlaybackReporter { }): VelvetData {
    val watchState = FakeWatchState()
    return VelvetData(home = FakeHome(watchState), watchState = watchState, titles = FakeTitles(demoStreamUrl, watchState), search = FakeSearch(), playback = playback)
}
