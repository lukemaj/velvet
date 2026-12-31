package com.velvet.fake

import com.velvet.feature.api.*
import kotlinx.coroutines.flow.*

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

class FakeHome(
    private val watchState: WatchStateRepository,
    private val libraryCatalogs: LibraryCatalogsRepository = InMemoryLibraryCatalogsRepository(FakeCatalog.libraryCatalogs),
) : HomeRepository {
    override val featured: Flow<List<Title>> = flowOf(FakeCatalog.featured)

    override fun rows(section: Section): Flow<List<HomeRow>> = combine(watchState.watchlist, libraryCatalogs.catalogs) { onList, catalogs ->
        val listed = onList.reversed().mapNotNull { FakeCatalog.title(it) }
        val movies = FakeCatalog.titles.filter { it.kind == TitleKind.Movie }
        buildList {
            when (section) {
                Section.Home -> {
                    add(HomeRow.ContinueWatching("continue", "Continue Watching", FakeCatalog.continueWatching))
                    if (listed.isNotEmpty()) add(HomeRow.Posters("watchlist", "Watchlist", listed))
                    add(HomeRow.Posters("recommended-movies", "Recommendations · Movies", movies.reversed()))
                    add(HomeRow.Posters("recommended-series", "Recommendations · Series", FakeCatalog.newSeries.reversed()))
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
                Section.Lists -> {
                    add(HomeRow.Posters("list:weekend", "Weekend Picks", FakeCatalog.topPicks))
                    add(HomeRow.Posters("list:mysteries", "Mystery Night", FakeCatalog.thrillers))
                }
                Section.Library -> {
                    add(HomeRow.ContinueWatching("continue", "Continue Watching", FakeCatalog.continueWatching))
                    val chosen = catalogs.filter { it.chosen }
                    chosen.forEach { add(HomeRow.Grid("catalog:${it.key}", it.heading, FakeCatalog.titlesOf(it))) }
                    if (chosen.isEmpty()) {
                        add(HomeRow.Grid("library:series", "Series", FakeCatalog.newSeries))
                        add(HomeRow.Grid("library:movie", "Movies", movies))
                    }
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
    override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem? = FakeCatalog.playback(titleId, season, episode, demoStreamUrl)
    override suspend fun cast(titleId: String, season: Int?, episode: Int?): CastInfo? = FakeCatalog.cast(titleId, season, episode)
}

class FakeSearch : SearchRepository {
    override suspend fun trending(): SearchResults = FakeCatalog.trending()
    override fun search(query: String): Flow<SearchResults> = flowOf(FakeCatalog.search(query))
}

fun fakeVelvetData(demoStreamUrl: String? = null, playback: PlaybackReporter = PlaybackReporter { }): VelvetData {
    val watchState = FakeWatchState()
    val libraryCatalogs = InMemoryLibraryCatalogsRepository(FakeCatalog.libraryCatalogs)
    return VelvetData(
        FakeHome(watchState, libraryCatalogs), watchState, FakeTitles(demoStreamUrl, watchState), FakeSearch(), playback,
        libraryCatalogs = libraryCatalogs,
    )
}
