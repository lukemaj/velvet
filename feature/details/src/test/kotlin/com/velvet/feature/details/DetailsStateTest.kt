package com.velvet.feature.details

import com.velvet.core.model.StreamSource
import com.velvet.feature.api.Episode
import com.velvet.feature.api.HomeRepository
import com.velvet.feature.api.HomeRow
import com.velvet.feature.api.PlaybackItem
import com.velvet.feature.api.SearchRepository
import com.velvet.feature.api.SearchResults
import com.velvet.feature.api.Section
import com.velvet.feature.api.SourceBatch
import com.velvet.feature.api.SourceOption
import com.velvet.feature.api.parseSizeBytes
import com.velvet.feature.api.Title
import com.velvet.feature.api.TitleDetails
import com.velvet.feature.api.TitleKind
import com.velvet.feature.api.TitleMetadata
import com.velvet.feature.api.EpisodeRef
import com.velvet.feature.api.TitleRepository
import com.velvet.feature.api.TitleWatch
import com.velvet.feature.api.WatchProgress
import com.velvet.feature.api.VelvetData
import com.velvet.feature.api.WatchStateRepository
import com.velvet.feature.api.WriteOutcome
import com.velvet.feature.api.pick
import com.velvet.ui.KeyTarget
import com.velvet.ui.RemoteKey
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** The title screen's state, over stand-in data. */
@OptIn(ExperimentalCoroutinesApi::class)
class DetailsStateTest {
    private val film = Title("movie:fixture", "Fixture", TitleKind.Movie)

    private fun source(id: String, quality: String, hash: Char) =
        SourceOption(id, quality, "", "", null, "Relay", stream = StreamSource.RemoteTorrent(infoHash = hash.toString().repeat(40), fileIdx = 0))

    // The first is the better picture and so the default; the second is what the viewer ends up choosing.
    private var offered = listOf(source("s0", "4K", 'a'), source("s1", "1080p", 'b'))

    /** What the account holds about the title; a test changes it as a play elsewhere would. */
    private val held = MutableStateFlow(TitleWatch())
    private val watchedCalls = mutableListOf<Boolean>()
    private val series = Title("series:fixture", "Fixture", TitleKind.Series)
    private val sourcesAskedFor = mutableListOf<Pair<Int?, Int?>>()

    /** The seasons the series' addon lists. Some list none. */
    private var seasonsListed = listOf(1)

    /** The runtimes the catalog states, in minutes. None unless a test sets them. */
    private var filmMinutes: Int? = null
    private var episodeMinutes: Int? = null
    private var filmRatings = com.velvet.feature.api.TitleRatings()
    private var asyncRatings: (suspend (String) -> com.velvet.feature.api.TitleRatings?) = { null }
    private var detailsGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    private var cachedResume: Pair<Int, Int>? = null
    private var castOf: (String) -> com.velvet.feature.api.CastInfo? = { null }

    private val data = VelvetData(
        home = object : HomeRepository {
            override val featured: Flow<List<Title>> = flowOf(emptyList())
            override fun rows(section: Section): Flow<List<HomeRow>> = flowOf(emptyList())
        },
        watchState = object : WatchStateRepository {
            override val watchlist: StateFlow<Set<String>> = MutableStateFlow(emptySet())
            override val watched: StateFlow<Set<String>> = MutableStateFlow(emptySet())
            override suspend fun setOnWatchlist(titleId: String, on: Boolean) = WriteOutcome.Saved
            override suspend fun setWatched(titleId: String, watched: Boolean): WriteOutcome {
                watchedCalls += watched
                held.value = held.value.copy(watched = watched)
                return WriteOutcome.Saved
            }
        },
        titles = object : TitleRepository {
            override fun cachedResumeEpisode(titleId: String): Pair<Int, Int>? = if (titleId == series.id) cachedResume else null
            override suspend fun details(titleId: String): TitleDetails {
                detailsGate?.await()
                return if (titleId == series.id) TitleDetails(series, seasonsListed, held.value.progress, emptyList())
                else TitleDetails(film.copy(runtimeMinutes = filmMinutes, ratings = filmRatings), emptyList(), null, emptyList())
            }
            override suspend fun episodes(titleId: String, season: Int): List<Episode> =
                if (titleId == series.id) (1..3).map { Episode(season, it, "Episode $it", runtimeMinutes = episodeMinutes) } else emptyList()
            override suspend fun sources(titleId: String, season: Int?, episode: Int?): List<SourceOption> {
                sourcesAskedFor += season to episode
                return offered
            }
            override fun watch(titleId: String): Flow<TitleWatch> = held
            override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem? = null
            override suspend fun ratings(titleId: String): com.velvet.feature.api.TitleRatings? = asyncRatings(titleId)
            override suspend fun cast(titleId: String, season: Int?, episode: Int?) = castOf(titleId)
        },
        search = object : SearchRepository {
            override suspend fun trending() = SearchResults("", emptyList(), emptyList())
            override fun search(query: String) = kotlinx.coroutines.flow.flowOf(SearchResults(query, emptyList(), emptyList()))
        },
    )

    private class Plays : DetailsNavigator {
        val startedWith = mutableListOf<SourceOption?>()
        val episodesStarted = mutableListOf<Pair<Int?, Int?>>()
        override fun openDetails(titleId: String) = Unit
        val chosen = mutableListOf<Boolean>()
        override fun play(
            titleId: String,
            season: Int?,
            episode: Int?,
            selectedSource: SourceOption?,
            sourceChosen: Boolean,
            previousSources: List<SourceOption>,
        ) {
            startedWith += selectedSource
            episodesStarted += season to episode
            chosen += sourceChosen
        }
        override fun close(screen: KeyTarget) = Unit
        override fun message(text: String) = Unit
    }

    @Test
    fun afterASourceSwitchInThePlayerTheLabelNamesTheSourcePlayWillUse() = runTest {
        val nav = Plays()
        val state = DetailsState(film.id, data, nav, backgroundScope)
        runCurrent()
        assertEquals("the default is the better picture", 0, state.sourceIndex)

        // Play starts the default, which does not work. In the player the viewer switches to
        // the other source; the player remembers that, and the viewer comes back to this screen.
        state.onRemoteKey(RemoteKey.Enter)
        data.sourcePicks.remember(film.id, offered[1].pick)
        runCurrent()

        // Before anything is pressed, the screen already names the source just chosen.
        assertEquals("the Source label", offered[1], state.sources[state.sourceIndex])

        // Non-manual Play hands null so PlayerState ranks with the latest remembered pick and language.
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals("non-manual Play delegates ranking to PlayerState", listOf<SourceOption?>(null, null), nav.startedWith)
    }

    @Test
    fun aChoiceMadeForAnotherTitleChangesNothingHere() = runTest {
        val state = DetailsState(film.id, data, Plays(), backgroundScope)
        runCurrent()
        data.sourcePicks.remember("movie:other", offered[1].pick)
        runCurrent()
        assertEquals(0, state.sourceIndex)
    }

    @Test
    fun playFollowsTheEpisodeTheAccountWouldResume() = runTest {
        val nav = Plays()
        val state = DetailsState(series.id, data, nav, backgroundScope)
        runCurrent()
        assertEquals("an unstarted series starts at its first episode", 1 to 1, state.current)

        // The viewer starts episode 2 from the row below and comes back. The account now resumes episode 2.
        held.value = TitleWatch(progress = WatchProgress(season = 1, episode = 2, fraction = 0.1f, remainingMinutes = 40))
        runCurrent()

        assertEquals(1 to 2, state.current)
        assertEquals("Episode 2", state.currentEpisodeName)
        assertEquals("the sources shown are that episode's", 1 to 2, sourcesAskedFor.last())
        // The Play button is where focus rests.
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(listOf<Pair<Int?, Int?>>(1 to 2), nav.episodesStarted)
    }

    @Test
    fun anEpisodeBeforeTheOneInProgressIsNotShownAsWatchedUnlessItIsMarked() = runTest {
        val state = DetailsState(series.id, data, Plays(), backgroundScope)
        // Episode 2 was started without episode 1 ever being watched: no episode is marked.
        held.value = TitleWatch(progress = WatchProgress(season = 1, episode = 2, fraction = 0.1f, remainingMinutes = 40))
        runCurrent()
        assertEquals(false, state.isWatchedEpisode(1))

        // When the account does hold a mark for episode 1, it shows.
        held.value = held.value.copy(watchedEpisodes = setOf(EpisodeRef(1, 1)))
        runCurrent()
        assertEquals(true, state.isWatchedEpisode(1))
        assertEquals(false, state.isWatchedEpisode(3))
    }

    @Test
    fun theWatchedButtonSendsTheOppositeOfTheSavedFlagItShows() = runTest {
        val state = DetailsState(film.id, data, Plays(), backgroundScope)
        runCurrent()
        assertEquals(false, state.watch.watched)
        // Play, Source, Watchlist, Watched: three to the right.
        fun pressWatched() {
            state.onRemoteKey(RemoteKey.Enter)
            runCurrent()
        }
        repeat(3) { state.onRemoteKey(RemoteKey.Right) }

        // The title is in no library; the flag is saved all the same and the button shows it.
        pressWatched()
        assertEquals(true, state.watch.watched)
        // Pressed again it takes the mark back, rather than setting it a second time.
        pressWatched()
        assertEquals(listOf(true, false), watchedCalls)
        assertEquals(false, state.watch.watched)
    }


    @Test
    fun onlyASourcePickedOnThisScreenIsHandedOverAsTheViewersChoice() = runTest {
        val nav = Plays()
        val state = DetailsState(film.id, data, nav, backgroundScope)
        runCurrent()
        // Play with the source the ranking chose: the player may try another if it will not start.
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(listOf(false), nav.chosen)

        // A source remembered from another day is not a choice made now either.
        data.sourcePicks.remember(film.id, offered[1].pick)
        runCurrent()
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(listOf(false, false), nav.chosen)

        // The viewer opens the Source sheet and picks one: that source is theirs.
        state.onRemoteKey(RemoteKey.Right)
        state.onRemoteKey(RemoteKey.Enter)
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        state.onRemoteKey(RemoteKey.Left)
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(listOf(false, false, true), nav.chosen)
        assertEquals("only manual sheet pick passes the selected SourceOption", listOf<SourceOption?>(null, null, offered[1]), nav.startedWith)
    }


    @Test
    fun aSeriesWithNoSeasonsListedDoesNotTrapFocusInAnEmptyMenu() = runTest {
        seasonsListed = emptyList()
        val nav = Plays()
        val state = DetailsState(series.id, data, nav, backgroundScope)
        runCurrent()

        // Down to the season button, OK, OK again, Back, and Up.
        state.onRemoteKey(RemoteKey.Down)
        state.onRemoteKey(RemoteKey.Enter)
        state.onRemoteKey(RemoteKey.Enter)
        state.onRemoteKey(RemoteKey.Back)
        state.onRemoteKey(RemoteKey.Up)
        assertEquals("no menu with nothing in it was opened", false, state.menu.isOpen)

        // Focus is on Play: OK starts playback.
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(1, nav.startedWith.size)
    }

    @Test
    fun theDefaultSourceIsRankedForTheRuntimeOfWhatPlayStarts() = runTest {
        fun sized(id: String, quality: String, size: String, hash: Char) = source(id, quality, hash).copy(sizeBytes = parseSizeBytes(size))
        // 30 GB is the better picture and, by its size alone, fine. Over 50 minutes it is 80 Mbit/s.
        offered = listOf(sized("s0", "4K", "30 GB", 'a'), sized("s1", "1080p", "4 GB", 'b'))

        val unknownLength = DetailsState(film.id, data, Plays(), backgroundScope)
        runCurrent()
        assertEquals("no runtime, no bitrate: the better picture", 0, unknownLength.sourceIndex)

        filmMinutes = 50
        val aShortFilm = DetailsState(film.id, data, Plays(), backgroundScope)
        runCurrent()
        assertEquals("too much for the film's length", 1, aShortFilm.sourceIndex)

        // The series states no runtime of its own; its episodes do.
        episodeMinutes = 50
        val anEpisode = DetailsState(series.id, data, Plays(), backgroundScope)
        runCurrent()
        assertEquals("too much for the episode's length", 1, anEpisode.sourceIndex)
    }

    @Test
    fun ratingsEnrichAsynchronouslyWithoutBlockingDetailsAndHideWhenMissing() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<com.velvet.feature.api.TitleRatings?>()
        filmRatings = com.velvet.feature.api.TitleRatings(imdb = "9.3")
        asyncRatings = { gate.await() }

        val state = DetailsState(film.id, data, Plays(), backgroundScope)
        runCurrent()

        // Details renders immediately with IMDb chip while Trakt lookup is still pending.
        assertEquals(listOf("IMDb 9.3"), state.details?.title?.ratings?.chips())

        gate.complete(
            com.velvet.feature.api.TitleRatings(
                trakt = "8.7",
                traktVotes = 5400,
                rtCritics = 94,
                rtAudience = 91,
                imdb = "9.3",
                metacritic = 84,
            ),
        )
        runCurrent()
        assertEquals(
            listOf("Trakt 8.7", "Tomatometer 94%", "Popcornmeter 91%", "IMDb 9.3", "Metacritic 84"),
            state.details?.title?.ratings?.chips(),
        )

        // Missing ratings keep chips hidden.
        filmRatings = com.velvet.feature.api.TitleRatings()
        asyncRatings = { null }
        val noRatings = DetailsState(film.id, data, Plays(), backgroundScope)
        runCurrent()
        assertEquals(emptyList<String>(), noRatings.details?.title?.ratings?.chips())
    }

    @Test
    fun coldCacheDetailsReranksSourceWhenOriginalLanguageArrivesAndRespectsManualPick() = runTest {
        val rus4k = source("s0", "4K", 'a').copy(languages = setOf("ru"))
        val jpn1080 = source("s1", "1080p", 'b').copy(languages = setOf("ja"))
        offered = listOf(rus4k, jpn1080)
        val gate = kotlinx.coroutines.CompletableDeferred<com.velvet.feature.api.TitleRatings?>()
        asyncRatings = { gate.await() }

        val nav = Plays()
        val state = DetailsState(film.id, data, nav, backgroundScope)
        runCurrent()
        // Before ratings/language arrive on a cold cache, 4K dub is initially ranked first.
        assertEquals(0, state.sourceIndex)

        // When MDBList original language arrives, Details updates title.originalLanguage and re-ranks to Japanese.
        gate.complete(com.velvet.feature.api.TitleRatings(originalLanguage = "ja"))
        runCurrent()
        assertEquals("ja", state.details?.title?.originalLanguage)
        assertEquals("sourceIndex re-ranks to Japanese original once language arrives", 1, state.sourceIndex)

        // Pressing Play without a manual pick hands null so PlayerState ranks with known language.
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(listOf<SourceOption?>(null), nav.startedWith)
        assertEquals(listOf(false), nav.chosen)

        // Second screen: if the viewer manually picks the 4K Russian dub before language arrives,
        // arriving language must NOT overwrite their manual pick, and Play receives rus4k with sourceChosen = true.
        val gate2 = kotlinx.coroutines.CompletableDeferred<com.velvet.feature.api.TitleRatings?>()
        asyncRatings = { gate2.await() }
        val nav2 = Plays()
        val state2 = DetailsState(film.id, data, nav2, backgroundScope)
        runCurrent()
        state2.onRemoteKey(RemoteKey.Right) // Source button
        state2.onRemoteKey(RemoteKey.Enter) // Open sheet (focus on 0)
        state2.onRemoteKey(RemoteKey.Enter) // Manually pick index 0 (4K Russian)
        runCurrent()

        gate2.complete(com.velvet.feature.api.TitleRatings(originalLanguage = "ja"))
        runCurrent()
        assertEquals("manual pick must stay at index 0 when language arrives later", 0, state2.sourceIndex)
        state2.onRemoteKey(RemoteKey.Left)  // Back to Play button
        state2.onRemoteKey(RemoteKey.Enter)
        assertEquals(listOf<SourceOption?>(rus4k), nav2.startedWith)
        assertEquals(listOf(true), nav2.chosen)
    }

    @Test
    fun episodeProgressBarReadsLiveWatchStateNotOpeningSnapshot() = runTest {
        // Series opens with episode 1 at 80% (10 min left).
        held.value = TitleWatch(progress = WatchProgress(season = 1, episode = 1, fraction = 0.8f, remainingMinutes = 10))
        val state = DetailsState(series.id, data, Plays(), backgroundScope)
        runCurrent()
        assertEquals(0.8f, state.episodeProgress(1)?.fraction)
        assertEquals(null, state.episodeProgress(2))

        // Viewer plays episode 2 to 25% (35 min left) and returns to Details.
        held.value = TitleWatch(progress = WatchProgress(season = 1, episode = 2, fraction = 0.25f, remainingMinutes = 35))
        runCurrent()
        assertEquals(null, state.episodeProgress(1))
        assertEquals(0.25f, state.episodeProgress(2)?.fraction)
        assertEquals(35, state.episodeProgress(2)?.remainingMinutes)
    }

    @Test
    fun seasonZeroIsLabelledSpecials() {
        assertEquals("Specials", seasonLabel(0))
        assertEquals("Season 1", seasonLabel(1))
        assertEquals("Season 2", seasonLabel(2))
    }

    @Test
    fun ratingsEnrichmentAndLiveEpisodeProgressCoexistOnSeries() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<com.velvet.feature.api.TitleRatings?>()
        asyncRatings = { gate.await() }
        held.value = TitleWatch(progress = WatchProgress(season = 1, episode = 1, fraction = 0.4f, remainingMinutes = 20))

        val state = DetailsState(series.id, data, Plays(), backgroundScope)
        runCurrent()
        assertEquals(0.4f, state.episodeProgress(1)?.fraction)

        gate.complete(com.velvet.feature.api.TitleRatings(trakt = "8.8", imdb = "9.0"))
        runCurrent()
        assertEquals(listOf("Trakt 8.8", "IMDb 9.0"), state.details?.title?.ratings?.chips())
        assertEquals(0.4f, state.episodeProgress(1)?.fraction)

        held.value = TitleWatch(progress = WatchProgress(season = 1, episode = 2, fraction = 0.6f, remainingMinutes = 15))
        runCurrent()
        assertEquals(listOf("Trakt 8.8", "IMDb 9.0"), state.details?.title?.ratings?.chips())
        assertEquals(0.6f, state.episodeProgress(2)?.fraction)
    }

    @Test
    fun movieSourcesPrefetchInParallelWithDetailsWithoutDuplicateFetch() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        detailsGate = gate

        val state = DetailsState(film.id, data, Plays(), backgroundScope)
        runCurrent()

        assertEquals("movie sources start before details resolves", listOf<Pair<Int?, Int?>>(null to null), sourcesAskedFor)
        gate.complete(Unit)
        runCurrent()

        assertEquals("prefetched movie sources are reused without a second fetch", listOf<Pair<Int?, Int?>>(null to null), sourcesAskedFor)
        assertEquals(offered, state.sources)
        assertEquals(true, state.sourcesLoaded)
    }

    @Test
    fun seriesWithCachedResumeEpisodePrefetchesSourcesInParallelAndReusesMatch() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        detailsGate = gate
        cachedResume = 1 to 2
        held.value = TitleWatch(progress = WatchProgress(season = 1, episode = 2, fraction = 0.3f, remainingMinutes = 30))

        val state = DetailsState(series.id, data, Plays(), backgroundScope)
        runCurrent()
        assertEquals("series sources start early for cached resume episode", listOf<Pair<Int?, Int?>>(1 to 2), sourcesAskedFor)

        gate.complete(Unit)
        runCurrent()
        assertEquals("matching episode reuses prefetched sources", listOf<Pair<Int?, Int?>>(1 to 2), sourcesAskedFor)
        assertEquals(true, state.sourcesLoaded)
    }

    @Test
    fun seriesPrefetchMismatchCancelsAndRefetchesActualEpisode() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        detailsGate = gate
        cachedResume = 1 to 2
        held.value = TitleWatch(progress = WatchProgress(season = 1, episode = 3, fraction = 0.1f, remainingMinutes = 40))

        val state = DetailsState(series.id, data, Plays(), backgroundScope)
        runCurrent()
        assertEquals(listOf<Pair<Int?, Int?>>(1 to 2), sourcesAskedFor)
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf<Pair<Int?, Int?>>(1 to 2, 1 to 3), sourcesAskedFor)
        assertEquals(1 to 3, state.current)
    }

    @Test
    fun invalidatedCountryFallbackClearsDetailsLanguageAndRecomputesSelectedSource() = runTest {
        val en4k = SourceOption(
            "s0", "4K", "", "", null, "Relay",
            stream = StreamSource.RemoteTorrent(infoHash = "a".repeat(40), fileIdx = 0),
            languages = setOf("en"),
        )
        val ja1080p = SourceOption(
            "s1", "1080p", "", "", null, "Relay",
            stream = StreamSource.RemoteTorrent(infoHash = "b".repeat(40), fileIdx = 0),
            languages = setOf("ja"),
        )
        val inferredFilm = film.copy(originalLanguage = "ja", originalLanguageInferred = true)
        val langFlow = MutableStateFlow<com.velvet.feature.api.OriginalLanguage>(com.velvet.feature.api.OriginalLanguage.Inferred("ja"))
        val ratingsGate = kotlinx.coroutines.CompletableDeferred<com.velvet.feature.api.TitleRatings?>()
        val liveData = VelvetData(
            home = data.home,
            watchState = data.watchState,
            titles = object : TitleRepository by data.titles {
                override fun observeSources(titleId: String, season: Int?, episode: Int?) = super.observeSources(titleId, season, episode)
                override suspend fun details(titleId: String): TitleDetails =
                    TitleDetails(inferredFilm, emptyList(), null, emptyList())
                override suspend fun sources(titleId: String, season: Int?, episode: Int?): List<SourceOption> =
                    listOf(en4k, ja1080p)
                override suspend fun ratings(titleId: String): com.velvet.feature.api.TitleRatings? = ratingsGate.await()
                override fun cachedOriginalLanguage(titleId: String): String? = langFlow.value.code
                override fun cachedOriginalLanguageState(titleId: String): com.velvet.feature.api.OriginalLanguage = langFlow.value
                override fun observeOriginalLanguage(titleId: String): Flow<com.velvet.feature.api.OriginalLanguage> = langFlow
            },
            search = data.search,
        )

        val state = DetailsState(inferredFilm.id, liveData, Plays(), backgroundScope)
        runCurrent()
        assertEquals("ja", state.details?.title?.originalLanguage)
        assertEquals("inferred ja initially highlights the Japanese source", 1, state.sourceIndex)

        // Late MDBList / preview invalidates the country fallback to Unknown (ratings returns null with no chips).
        langFlow.value = com.velvet.feature.api.OriginalLanguage.Unknown
        ratingsGate.complete(null)
        runCurrent()

        assertEquals("invalidated fallback clears Details originalLanguage to null", null, state.details?.title?.originalLanguage)
        assertEquals(false, state.details?.title?.originalLanguageInferred)
        assertEquals("selected source updates to match Play (4K English source)", 0, state.sourceIndex)

        // Explicit language replaced by Unknown after a successful refresh also clears Details and re-ranks sources.
        langFlow.value = com.velvet.feature.api.OriginalLanguage.Explicit("ja")
        runCurrent()
        assertEquals("ja", state.details?.title?.originalLanguage)
        assertEquals(false, state.details?.title?.originalLanguageInferred)
        assertEquals(1, state.sourceIndex)

        langFlow.value = com.velvet.feature.api.OriginalLanguage.Unknown
        runCurrent()
        assertEquals("refresh replacing explicit ja with Unknown clears Details language", null, state.details?.title?.originalLanguage)
        assertEquals(0, state.sourceIndex)
    }

    @Test
    fun theCastRowSitsUnderTheButtonsOrUnderTheEpisodesAndOnlyWhenThereIsCast() = runTest {
        castOf = { com.velvet.feature.api.CastInfo.NamesOnly(listOf("Ada Vale", "Rui Sato")) }
        val movie = DetailsState(film.id, data, Plays(), backgroundScope)
        runCurrent()
        assertEquals(2, (movie.cast as com.velvet.feature.api.CastInfo.NamesOnly).names.size)
        movie.onRemoteKey(RemoteKey.Down)
        assertEquals("a film with nothing else below the buttons goes straight to its cast", CAST, movie.focus.zoneId)
        movie.onRemoteKey(RemoteKey.Right)
        assertEquals(1, movie.focus.index)
        movie.onRemoteKey(RemoteKey.Up)
        assertEquals(BUTTONS, movie.focus.zoneId)

        val show = DetailsState(series.id, data, Plays(), backgroundScope)
        runCurrent()
        show.onRemoteKey(RemoteKey.Down)
        show.onRemoteKey(RemoteKey.Down)
        assertEquals(EPISODES, show.focus.zoneId)
        show.onRemoteKey(RemoteKey.Down)
        assertEquals("a series has its cast under the episodes", CAST, show.focus.zoneId)
        show.onRemoteKey(RemoteKey.Up)
        assertEquals(EPISODES, show.focus.zoneId)

        castOf = { null }
        val none = DetailsState(film.id, data, Plays(), backgroundScope)
        runCurrent()
        assertEquals(null, none.cast)
        none.onRemoteKey(RemoteKey.Down)
        assertEquals("no cast, no row to go down to", BUTTONS, none.focus.zoneId)
    }

    private val fullHd = source("s0", "1080p", 'b')
    private val ultraHd = source("s0", "4K", 'a')
    private val lowRes = source("s1", "720p", 'c')

    /** The film's screen, over addons that answer when the test sets [answers]. */
    private fun kotlinx.coroutines.test.TestScope.screenOver(answers: Flow<SourceBatch>, plays: Plays = Plays()): DetailsState {
        val titles = object : TitleRepository by data.titles {
            override fun observeSources(titleId: String, season: Int?, episode: Int?) = answers
        }
        val late = VelvetData(data.home, data.watchState, titles, data.search)
        return DetailsState(film.id, late, plays, backgroundScope).also { runCurrent() }
    }

    @Test
    fun aFastAddonsSourcesCanBeChosenWhileASlowAddonIsStillSilent() = runTest {
        val answers = MutableStateFlow(SourceBatch(emptyList(), complete = false))
        val state = screenOver(answers)
        assertEquals("nothing has answered, which is not the same as nothing found", false, state.sourcesLoaded)

        answers.value = SourceBatch(listOf(fullHd), complete = false)
        runCurrent()
        assertEquals(true, state.sourcesLoaded)
        state.focus.focus(BUTTONS, 1); state.onRemoteKey(RemoteKey.Enter)
        assertEquals(true, state.sheetOpen)
    }

    @Test
    fun aLateBetterSourceBecomesTheDefaultUntilTheViewerPicksOne() = runTest {
        val answers = MutableStateFlow(SourceBatch(listOf(fullHd), complete = false))
        val state = screenOver(answers)
        assertEquals("1080p", state.sources[state.sourceIndex].quality)
        answers.value = SourceBatch(listOf(ultraHd, fullHd.copy(id = "s1")), complete = true)
        runCurrent()
        assertEquals("4K", state.sources[state.sourceIndex].quality)
    }

    @Test
    fun aLateSourceMovesNeitherTheViewersPickNorTheFocusInTheOpenSheet() = runTest {
        val answers = MutableStateFlow(SourceBatch(listOf(fullHd, lowRes), complete = false))
        val plays = Plays()
        val state = screenOver(answers, plays)
        state.focus.focus(BUTTONS, 1); state.onRemoteKey(RemoteKey.Enter)
        state.onRemoteKey(RemoteKey.Down)
        assertEquals("720p", state.sources[state.focus.index].quality)

        // A slow addon that is installed first puts its source on top while the sheet is open.
        answers.value = SourceBatch(listOf(ultraHd, fullHd.copy(id = "s1"), lowRes.copy(id = "s2")), complete = false)
        runCurrent()
        assertEquals(SHEET, state.focus.zoneId)
        assertEquals("720p", state.sources[state.focus.index].quality)

        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        answers.value = SourceBatch(listOf(ultraHd, source("s1", "4K", 'd'), fullHd.copy(id = "s2"), lowRes.copy(id = "s3")), complete = true)
        runCurrent()
        assertEquals("720p", state.sources[state.sourceIndex].quality)
        state.focus.focus(BUTTONS, 0); state.onRemoteKey(RemoteKey.Enter)
        assertEquals("720p", plays.startedWith.single()?.quality)
        assertEquals(listOf(true), plays.chosen)
    }

    /** A series whose metadata the test upgrades while its screen is open, as a slow preferred addon would. */
    private inner class UpgradedSeries(var listed: Map<Int, List<Int>>, var idPrefix: String) {
        val metadata = MutableStateFlow(TitleMetadata(series, listed.keys.toList()))
        val askedFor = mutableListOf<String>()
        var answer: (String) -> List<SourceOption> = { offered }
        val titles = object : TitleRepository by data.titles {
            override suspend fun details(titleId: String) = TitleDetails(series, listed.keys.toList(), held.value.progress, emptyList())
            override suspend fun episodes(titleId: String, season: Int) = listed[season].orEmpty().map { Episode(season, it, "$idPrefix $it") }
            override fun observeMetadata(titleId: String) = metadata
            override fun videoId(titleId: String, season: Int?, episode: Int?) = if (season == null) titleId else "$idPrefix:$season:$episode"
            override fun observeSources(titleId: String, season: Int?, episode: Int?): Flow<SourceBatch> {
                val id = videoId(titleId, season, episode)
                askedFor += id
                return flowOf(SourceBatch(answer(id), complete = true))
            }
        }

        fun upgrade(name: String, listed: Map<Int, List<Int>>, idPrefix: String) {
            this.listed = listed
            this.idPrefix = idPrefix
            metadata.value = TitleMetadata(series.copy(name = name), listed.keys.toList())
        }
    }

    private fun kotlinx.coroutines.test.TestScope.screenOver(upgraded: UpgradedSeries, plays: Plays = Plays()) =
        DetailsState(series.id, VelvetData(data.home, data.watchState, upgraded.titles, data.search), plays, backgroundScope).also { runCurrent() }

    @Test
    fun episodesThatArriveLateAppearAndTheirSourcesReplaceTheSeriesOwn() = runTest {
        val late = UpgradedSeries(emptyMap(), "fast")
        val state = screenOver(late)
        assertEquals(null, state.current)
        assertEquals(listOf(series.id), late.askedFor)

        late.upgrade("Preferred", mapOf(1 to listOf(1, 2), 2 to listOf(1)), "good")
        runCurrent()
        assertEquals("Preferred", state.details?.title?.name)
        assertEquals(listOf(1, 2), state.details?.seasons)
        assertEquals(listOf("good 1", "good 2"), state.episodes.map { it.name })
        assertEquals(1 to 1, state.current)
        assertEquals("good 1", state.currentEpisodeName)
        assertEquals(listOf(series.id, "good:1:1"), late.askedFor)
    }

    @Test
    fun lateMetadataOpensTheSeasonTheAccountWouldResume() = runTest {
        held.value = TitleWatch(progress = WatchProgress(season = 2, episode = 3, fraction = 0.1f, remainingMinutes = 40))
        val late = UpgradedSeries(emptyMap(), "same")
        val state = screenOver(late)
        late.upgrade("Preferred", mapOf(1 to listOf(1), 2 to listOf(1, 2, 3)), "same")
        runCurrent()
        assertEquals(2, state.season)
        assertEquals(2 to 3, state.current)
        assertEquals("same 3", state.currentEpisodeName)
        assertEquals("the same video needs no second lookup", 1, late.askedFor.count { it == "same:2:3" })
    }

    @Test
    fun lateMetadataKeepsTheSeasonTheFocusedEpisodeAndTheLoadedSources() = runTest {
        val late = UpgradedSeries(mapOf(1 to listOf(1, 2), 2 to listOf(2, 3)), "same")
        val state = screenOver(late)
        state.focus.focus(SEASON); state.onRemoteKey(RemoteKey.Enter); state.onRemoteKey(RemoteKey.Down); state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        state.focus.focus(EPISODES, 1)
        assertEquals(3, state.episodes[state.focus.index].number)

        late.upgrade("Preferred", mapOf(1 to listOf(1, 2), 2 to listOf(1, 2, 3)), "same")
        runCurrent()
        assertEquals(2, state.season)
        assertEquals(EPISODES, state.focus.zoneId)
        assertEquals("focus stays on episode 3, which moved", 3, state.episodes[state.focus.index].number)
        assertEquals("Play still starts the first episode", 1 to 1, state.current)
        assertEquals(listOf("same:1:1"), late.askedFor)
    }

    @Test
    fun aChangedVideoIdReloadsSourcesAndKeepsAPickOnlyWhileItIsOffered() = runTest {
        val late = UpgradedSeries(mapOf(1 to listOf(1)), "fast")
        late.answer = { listOf(ultraHd, lowRes) }
        val plays = Plays()
        val state = screenOver(late, plays)
        state.focus.focus(BUTTONS, 1); state.onRemoteKey(RemoteKey.Enter); state.onRemoteKey(RemoteKey.Down); state.onRemoteKey(RemoteKey.Enter)
        runCurrent()

        late.answer = { listOf(ultraHd, fullHd.copy(id = "s1"), lowRes.copy(id = "s2")) }
        late.upgrade("Preferred", mapOf(1 to listOf(1)), "good")
        runCurrent()
        assertEquals(listOf("fast:1:1", "good:1:1"), late.askedFor)
        assertEquals("720p", state.sources[state.sourceIndex].quality)
        state.focus.focus(BUTTONS, 0); state.onRemoteKey(RemoteKey.Enter)
        assertEquals("720p", plays.startedWith.single()?.quality)

        late.answer = { listOf(ultraHd) }
        late.upgrade("Preferred again", mapOf(1 to listOf(1)), "other")
        runCurrent()
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals("a source nobody picked is not handed over as the viewer's choice", listOf(true, false), plays.chosen)
    }

    /** The viewer picks 720p, then late metadata renames the episode and its sources arrive as [batches]. */
    private fun kotlinx.coroutines.test.TestScope.pickThenRename(batches: Flow<SourceBatch>, plays: Plays): DetailsState {
        val late = UpgradedSeries(mapOf(1 to listOf(1)), "fast")
        val titles = object : TitleRepository by late.titles {
            override fun observeSources(titleId: String, season: Int?, episode: Int?) =
                if (late.idPrefix == "fast") flowOf(SourceBatch(listOf(ultraHd, lowRes), complete = true)) else batches
        }
        val state = DetailsState(series.id, VelvetData(data.home, data.watchState, titles, data.search), plays, backgroundScope)
        runCurrent()
        state.focus.focus(BUTTONS, 1); state.onRemoteKey(RemoteKey.Enter); state.onRemoteKey(RemoteKey.Down); state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        state.focus.focus(BUTTONS, 0)
        late.upgrade("Preferred", mapOf(1 to listOf(1)), "good")
        runCurrent()
        return state
    }

    @Test
    fun aPickSurvivesTheBatchesOfARenamedEpisodeThatDoNotHaveItYet() = runTest {
        val answers = MutableStateFlow(SourceBatch(listOf(ultraHd), complete = false))
        val plays = Plays()
        val state = pickThenRename(answers, plays)
        // Its addon has not answered: Play must not present the stand-in as what the viewer chose.
        state.onRemoteKey(RemoteKey.Enter)

        answers.value = SourceBatch(listOf(ultraHd, fullHd.copy(id = "s1")), complete = false)
        runCurrent()
        answers.value = SourceBatch(listOf(ultraHd, fullHd.copy(id = "s1"), lowRes.copy(id = "s2")), complete = true)
        runCurrent()
        assertEquals("720p", state.sources[state.sourceIndex].quality)
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(listOf(null, "720p"), plays.startedWith.map { it?.quality })
        assertEquals(listOf(false, true), plays.chosen)
    }

    @Test
    fun aPickNoAddonOffersForTheRenamedEpisodeIsNoLongerTheViewersChoice() = runTest {
        val answers = MutableStateFlow(SourceBatch(listOf(ultraHd), complete = false))
        val plays = Plays()
        val state = pickThenRename(answers, plays)
        answers.value = SourceBatch(listOf(ultraHd, fullHd.copy(id = "s1")), complete = true)
        runCurrent()
        assertEquals("4K", state.sources[state.sourceIndex].quality)
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(listOf(false), plays.chosen)
    }
}
