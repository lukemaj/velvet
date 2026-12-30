package com.velvet.feature.player

import com.velvet.core.storage.PlaybackResumeDao
import com.velvet.core.storage.PlaybackResumeEntity
import com.velvet.feature.api.Episode
import com.velvet.feature.api.HomeRepository
import com.velvet.feature.api.HomeRow
import com.velvet.feature.api.PlaybackItem
import com.velvet.feature.api.PlaybackMoment
import com.velvet.feature.api.PlaybackReport
import com.velvet.feature.api.PlaybackReporter
import com.velvet.feature.api.SearchRepository
import com.velvet.feature.api.SearchResults
import com.velvet.feature.api.Section
import com.velvet.feature.api.SourceOption
import com.velvet.feature.api.parseSizeBytes
import com.velvet.feature.api.Title
import com.velvet.feature.api.TitleDetails
import com.velvet.feature.api.TitleKind
import com.velvet.core.model.StreamSource
import com.velvet.feature.api.TitleRepository
import com.velvet.feature.api.TitleWatch
import com.velvet.ui.RemoteKey
import com.velvet.feature.api.VelvetData
import com.velvet.feature.api.WatchStateRepository
import com.velvet.feature.api.WriteOutcome
import com.velvet.ui.KeyTarget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the player screen's state tells the data layer when an engine starts, with the engine stood in for. */
@OptIn(ExperimentalCoroutinesApi::class)
class PlayerStartReportTest {
    /** An engine that is asked to start at one place and, after reading this TV's own record, starts at another. */
    private class SlowToDecideEngine(private val askedMs: Long) : PlayerEngine {
        val decided = CompletableDeferred<Long>()

        /**
         * Set once the first frame is on screen. As with the real engine that is after it
         * has decided where to start: a new engine has shown nothing.
         */
        var pictureShown = false

        /** Where playback has got to, once it is past the place it started. */
        var nowMs: Long? = null
        var released = false
        override var playing = true
        override var ended = false
        /** What the catalog says the title runs, which is all an engine knows before it reads its stream. */
        var catalogMs = 7_200_000L

        /** The length read from the stream itself, once it is. */
        override var measuredDurationMs = 0L

        /** The length measured with the record this engine found to start from. */
        override var startMeasuredMs = 0L

        /** When that record was saved. */
        override var startRecordAtMs = 0L
        override val durationMs get() = measuredDurationMs.takeIf { it > 0L } ?: catalogMs
        override val decodingToPcm: Boolean? = null
        /** The player has buffered enough to play. That is not yet a picture. */
        var ready = false

        // As the real engine: loading until it is ready, or showing a picture, or has failed.
        override val buffering get() = !(ready || pictureShown) && error == null
        override val hasPlayed get() = pictureShown
        override val endsOnStop = true
        override var error: String? = null
        override val video: VideoOutput? = null
        override suspend fun awaitStart(): Long = decided.await()
        override fun bufferedMs(): Long? = null
        override fun positionMs(): Long = nowMs ?: if (decided.isCompleted) decided.getCompleted() else askedMs
        override fun togglePlay() {
            playing = !playing
        }
        val seeks = mutableListOf<Long>()

        // As an engine that is loading does: it knows no length but the one it was told or
        // has read, and holds a position within that.
        override fun seekTo(positionMs: Long) {
            seeks += positionMs
            nowMs = if (durationMs > 0L) positionMs.coerceAtMost(durationMs) else positionMs
        }
        override fun setSubtitlesEnabled(enabled: Boolean) = Unit
        override fun onStop() = Unit
        override fun release() {
            released = true
        }
    }

    private val film = Title("movie:fixture", "Fixture", TitleKind.Movie)

    /** When set, the lookup of a season's episodes waits here, as a slow addon makes it. */
    private var episodesGate: CompletableDeferred<Unit>? = null

    /** The length the account measured for this video when it saved the position. Zero when it has none. */
    private var accountMeasuredMs = 0L

    /** The runtime the catalog gives the title. Zero when it gives none. */
    private var catalogRuntimeMs = 7_200_000L

    /** The runtimes the catalog states for the title and for the episode, in minutes. None unless a test sets them. */
    private var catalogMinutes: Int? = null
    private var episodeMinutes: Int? = null

    /** When set, the title's sources are these instead of the usual two. */
    private var offered: List<SourceOption>? = null

    private fun data(reports: MutableList<PlaybackReport>, accountPositionMs: Long) = VelvetData(
        home = object : HomeRepository {
            override val featured: Flow<List<Title>> = flowOf(emptyList())
            override fun rows(section: Section): Flow<List<HomeRow>> = flowOf(emptyList())
        },
        watchState = object : WatchStateRepository {
            override val watchlist: StateFlow<Set<String>> = MutableStateFlow(emptySet())
            override val watched: StateFlow<Set<String>> = MutableStateFlow(emptySet())
            override suspend fun setOnWatchlist(titleId: String, on: Boolean) = WriteOutcome.Saved
            override suspend fun setWatched(titleId: String, watched: Boolean) = WriteOutcome.Saved
        },
        titles = object : TitleRepository {
            override suspend fun details(titleId: String): TitleDetails? = null
            override suspend fun episodes(titleId: String, season: Int): List<Episode> {
                episodesGate?.await()
                return listOf(Episode(season, 1, "One"), Episode(season, 2, "Two"))
            }
            // The next episode has a source of the same release as the one that played.
            override suspend fun sources(titleId: String, season: Int?, episode: Int?): List<SourceOption> =
                listOf(SourceOption("n0", "4K", "", "", null, "Relay", bingeGroup = "relay-4k"))
            override fun watch(titleId: String): Flow<TitleWatch> = flowOf(TitleWatch())
            override suspend fun playback(titleId: String, season: Int?, episode: Int?) = PlaybackItem(
                title = film.copy(runtimeMinutes = catalogMinutes), episode = episodeMinutes?.let { Episode(1, 1, "One", runtimeMinutes = it) }, durationMs = catalogRuntimeMs, startPositionMs = accountPositionMs, startPositionAtMs = 1_000L, startMeasuredMs = accountMeasuredMs,
                videoId = "tt1234567:01:02",
                sources = offered ?: listOf(
                    SourceOption("s0", "4K", "", "", null, "Relay", bingeGroup = "relay-4k"),
                    // Plays through the streaming server.
                    SourceOption("s1", "1080p", "", "", null, "Relay", stream = StreamSource.RemoteTorrent(infoHash = "a".repeat(40), fileIdx = 0)),
                ), audioTracks = emptyList(), subtitleTracks = emptyList(), skipSegments = emptyList(),
            )
        },
        search = object : SearchRepository {
            override suspend fun trending() = SearchResults("", emptyList(), emptyList())
            override fun search(query: String) = kotlinx.coroutines.flow.flowOf(SearchResults(query, emptyList(), emptyList()))
        },
        playback = PlaybackReporter { reports += it },
    )

    /** What the player asked of the navigator. */
    private val asked = mutableListOf<String>()

    /** What the player told the viewer in passing. */
    private val said = mutableListOf<String>()

    private val nav = object : PlayerNavigator {
        override fun close(screen: KeyTarget) {
            asked += "close"
        }
        override fun message(text: String) {
            said += text
        }
        override fun playNext(titleId: String, season: Int, episode: Int, sourceIndex: Int) {
            asked += "next s$season e$episode"
        }
        override fun notAvailable(what: String) = Unit
    }

    @Test
    fun startedCarriesThePlaceTheEngineChoseNotTheOneItWasAskedFor() = runTest {
        val reports = mutableListOf<PlaybackReport>()
        val engines = mutableListOf<SlowToDecideEngine>()
        // The account says 10 s. This TV holds a newer record at 90 s, which the engine finds a moment later.
        PlayerState(
            film.id, null, null, 0, data(reports, accountPositionMs = 10_000L), nav, backgroundScope, deps = null,
            engines = { _, _, _, from, _, _ -> SlowToDecideEngine(from.positionMs).also { engines += it } },
        )
        runCurrent()
        assertEquals(1, engines.size)
        assertEquals("nothing is reported while the engine has not decided", emptyList<PlaybackReport>(), reports)

        engines.single().decided.complete(90_000L)
        runCurrent()
        assertEquals(listOf(PlaybackMoment.Started to 90_000L), reports.map { it.moment to it.positionMs })
        assertEquals("progress is saved under the video that plays", "tt1234567:01:02", reports.single().videoId)
    }

    @Test
    fun leavingBeforeTheEngineDecidedReportsNoPlayAtAll() = runTest {
        val reports = mutableListOf<PlaybackReport>()
        val state = PlayerState(
            film.id, null, null, 0, data(reports, accountPositionMs = 10_000L), nav, backgroundScope, deps = null,
            engines = { _, _, _, from, _, _ -> SlowToDecideEngine(from.positionMs) },
        )
        runCurrent()
        state.release()
        runCurrent()
        assertEquals(emptyList<PlaybackReport>(), reports)
    }

    /** A table whose reads never come back, and which records what reaches it. */
    private class StuckTable : PlaybackResumeDao {
        val upserts = mutableListOf<PlaybackResumeEntity>()
        override suspend fun upsert(entity: PlaybackResumeEntity) {
            upserts += entity
        }
        override suspend fun getByContentKey(contentKey: String): PlaybackResumeEntity? = awaitCancellation()
        override suspend fun getMostRecent(): PlaybackResumeEntity? = awaitCancellation()
        override suspend fun deleteByContentKey(contentKey: String) = Unit
    }

    @Test
    fun aRowTheEngineJustWroteIsReadBackWithoutWaitingOnTheTable() = runTest {
        val table = StuckTable()
        val rows = RememberingResumeDao(table)
        rows.upsert(PlaybackResumeEntity("key", "{}", 90_000L, 7_200_000L, 5L, "http://server.invalid/SECRET"))

        // The frozen controller's first act is this read. It must not suspend: a release that
        // lands while it is suspended is swallowed by the controller, which then builds a player.
        val read = withTimeout(1_000L) { rows.getByContentKey("key") }
        assertEquals(90_000L, read?.positionMs)
        assertNull("no resolved address is kept in memory", read?.lastResolvedUrl)
        assertEquals(1, table.upserts.size)
    }

    @Test
    fun aStopBeforeAnyPictureSaysThatNothingWasShown() = runTest {
        val reports = mutableListOf<PlaybackReport>()
        val engines = mutableListOf<SlowToDecideEngine>()
        val state = PlayerState(
            film.id, null, null, 0, data(reports, accountPositionMs = 6_120_000L), nav, backgroundScope, deps = null,
            engines = { _, _, _, from, _, _ -> SlowToDecideEngine(from.positionMs).also { engines += it } },
        )
        runCurrent()
        // The engine knows it resumes at 85 percent, and is still loading the first frame.
        engines.single().decided.complete(6_120_000L)
        runCurrent()

        // The viewer backs out.
        state.release()

        assertEquals(listOf(PlaybackMoment.Started, PlaybackMoment.Stopped), reports.map { it.moment })
        assertEquals("the stop carries the saved position", 6_120_000L, reports.last().positionMs)
        assertEquals("and says no picture was shown in this play", false, reports.last().played)
    }

    @Test
    fun onceAPictureWasShownTheStopSaysSoEvenAfterASourceSwitchThatHasNotStartedYet() = runTest {
        val reports = mutableListOf<PlaybackReport>()
        val engines = mutableListOf<SlowToDecideEngine>()
        val state = PlayerState(
            film.id, null, null, 0, data(reports, accountPositionMs = 10_000L), nav, backgroundScope, deps = null,
            engines = { _, _, _, from, _, _ -> SlowToDecideEngine(from.positionMs).also { engines += it } },
            serverMissing = { false },
        )
        runCurrent()
        engines.single().decided.complete(10_000L)
        runCurrent()
        assertEquals("the start is reported before the first frame", listOf(false), reports.map { it.played })
        // The first frame comes a moment later, and no report goes out before the switch.
        engines.single().pictureShown = true

        // The viewer switches source; the new engine has not shown anything when they leave.
        chooseSecondSource(state)
        runCurrent()
        state.release()

        assertEquals(PlaybackMoment.Stopped, reports.last().moment)
        assertEquals("the play did show a picture, from its first source", true, reports.last().played)
    }

    // With the HUD up: up to the option buttons, across to Source, open the list, down to the second entry, choose it.
    private fun chooseSecondSource(state: PlayerState) =
        listOf(RemoteKey.Up, RemoteKey.Right, RemoteKey.Right, RemoteKey.Enter, RemoteKey.Down, RemoteKey.Enter).forEach { state.onRemoteKey(it) }

    @Test
    fun aSourceSwitchThatCannotStartFinishesThePlayThatWasOpen() = runTest {
        val reports = mutableListOf<PlaybackReport>()
        val engines = mutableListOf<SlowToDecideEngine>()
        // No streaming server is set, so the second source, a torrent, cannot play.
        val state = PlayerState(
            film.id, null, null, 0, data(reports, accountPositionMs = 10_000L), nav, backgroundScope, deps = null,
            engines = { _, _, _, from, _, _ -> SlowToDecideEngine(from.positionMs).also { engines += it } },
            serverMissing = { true },
        )
        runCurrent()
        engines.single().decided.complete(90_000L)
        runCurrent()
        assertEquals(listOf(PlaybackMoment.Started), reports.map { it.moment })

        chooseSecondSource(state)
        runCurrent()

        assertEquals("no engine was built for the source that cannot play", 1, engines.size)
        assertTrue(engines.single().released)
        assertTrue("the viewer is told why nothing plays", state.failure?.contains("streaming server") == true)
        // The play that was open is finished, where its engine stood.
        assertEquals(listOf(PlaybackMoment.Started to 90_000L, PlaybackMoment.Stopped to 90_000L), reports.map { it.moment to it.positionMs })

        // Leaving afterwards reports nothing more.
        state.release()
        assertEquals(2, reports.size)
    }

    @Test
    fun aSourceSwitchLeftBeforeItsFirstPictureComesBackWhereTheViewerWas() = runTest {
        val reports = mutableListOf<PlaybackReport>()
        val engines = mutableListOf<SlowToDecideEngine>()
        val started = mutableListOf<Long>()
        val state = PlayerState(
            film.id, null, null, 0, data(reports, accountPositionMs = 10_000L), nav, backgroundScope, deps = null,
            engines = { _, _, _, from, _, _ -> started += from.positionMs; SlowToDecideEngine(from.positionMs).also { engines += it } },
            serverMissing = { false },
        )
        runCurrent()
        // Opened at the account's 10 s, and watched on to the tenth minute.
        engines.single().decided.complete(10_000L)
        engines.single().pictureShown = true
        engines.single().nowMs = 600_000L
        runCurrent()

        // Another source is chosen, and the app is left before that source has a position of its own.
        chooseSecondSource(state)
        runCurrent()
        assertEquals(listOf(10_000L, 600_000L), started)
        state.onStop()
        state.onStart()

        assertEquals("the stream starts over where the viewer was, not where the title was opened", listOf(10_000L, 600_000L, 600_000L), started)
    }

    @Test
    fun theNextEpisodeDoesNotStartBehindTheLauncher() = runTest {
        val reports = mutableListOf<PlaybackReport>()
        val engines = mutableListOf<SlowToDecideEngine>()
        episodesGate = CompletableDeferred()
        val state = PlayerState(
            "series:fixture", 1, 1, 0, data(reports, accountPositionMs = 0L), nav, backgroundScope, deps = null,
            engines = { _, _, _, from, _, _ -> SlowToDecideEngine(from.positionMs).also { engines += it } },
        )
        runCurrent()
        engines.single().decided.complete(0L)
        engines.single().pictureShown = true
        runCurrent()

        // The episode ends, and while the next one is looked up the viewer goes to the launcher.
        engines.single().ended = true
        state.hiddenPoll()
        runCurrent()
        state.onStop()
        episodesGate!!.complete(Unit)
        runCurrent()

        assertEquals("no player is opened for the next episode; this one closes", listOf("close"), asked)
    }

    @Test
    fun theNextEpisodeStartsWhenTheViewerIsStillThere() = runTest {
        val reports = mutableListOf<PlaybackReport>()
        val engines = mutableListOf<SlowToDecideEngine>()
        val state = PlayerState(
            "series:fixture", 1, 1, 0, data(reports, accountPositionMs = 0L), nav, backgroundScope, deps = null,
            engines = { _, _, _, from, _, _ -> SlowToDecideEngine(from.positionMs).also { engines += it } },
        )
        runCurrent()
        engines.single().decided.complete(0L)
        engines.single().pictureShown = true
        runCurrent()
        engines.single().ended = true
        state.hiddenPoll()
        runCurrent()
        assertEquals(listOf("next s1 e2"), asked)
    }

    private fun torrent(id: String, seeders: Int) = SourceOption(
        id, "1080p", "", "", null, "Relay", stream = StreamSource.RemoteTorrent(infoHash = id.first().toString().repeat(40), fileIdx = 0), seeders = seeders,
    )

    @Test
    fun aTorrentThatShowsNoPictureIsGivenUpForTheNextBestThreeTimesThenTheListIsShown() = runTest {
        val reports = mutableListOf<PlaybackReport>()
        val started = mutableListOf<String>()
        val engines = mutableListOf<SlowToDecideEngine>()
        // In the addon's order; by seeders the order to try is c, a, d, b.
        offered = listOf(torrent("a", 40), torrent("b", 6), torrent("c", 90), torrent("d", 20))
        val state = PlayerState(
            film.id, null, null, null, data(reports, accountPositionMs = 0L), nav, backgroundScope, deps = null,
            engines = { _, stream, _, from, _, _ ->
                started += (stream as StreamSource.RemoteTorrent).infoHash.take(1)
                SlowToDecideEngine(from.positionMs).also { engines += it }
            },
            serverMissing = { false },
        )
        runCurrent()
        assertEquals(listOf("c"), started)

        // Nothing is given up early.
        advanceTimeBy(NO_PICTURE_MS - 1)
        assertEquals(listOf("c"), started)
        advanceTimeBy(2)
        assertEquals(listOf("c", "a"), started)
        assertTrue("the source that showed nothing is let go", engines.first().released)
        assertEquals(listOf("Trying another source"), said)

        advanceTimeBy(NO_PICTURE_MS + 1)
        assertEquals(listOf("c", "a", "d"), started)

        // The third try shows nothing either: no fourth, the viewer chooses.
        advanceTimeBy(NO_PICTURE_MS + 1)
        assertEquals("three tries and no more", listOf("c", "a", "d"), started)
        assertEquals(2, said.size)
        assertNull(state.engine)
        assertTrue(state.failure?.contains("3 sources") == true)
        assertTrue("the source list is in front of the viewer", state.menu.isOpen)
        assertEquals("on the best source not tried yet", 1, state.focus.index)
        assertEquals("while the tick stays on the source that was last tried, the current one", 3, state.menu.menu!!.selected)
        assertEquals("Choose another source", state.chooseSourceLabel)

        // And nothing more happens by itself.
        advanceTimeBy(5 * NO_PICTURE_MS)
        assertEquals(3, started.size)
    }

    @Test
    fun aSourceThatShowsItsPictureInTimeIsKept() = runTest {
        val reports = mutableListOf<PlaybackReport>()
        val engines = mutableListOf<SlowToDecideEngine>()
        offered = listOf(torrent("a", 40), torrent("b", 30))
        PlayerState(
            film.id, null, null, null, data(reports, accountPositionMs = 0L), nav, backgroundScope, deps = null,
            engines = { _, _, _, from, _, _ -> SlowToDecideEngine(from.positionMs).also { engines += it } },
            serverMissing = { false },
        )
        runCurrent()
        advanceTimeBy(NO_PICTURE_MS - 1_000L)
        engines.single().decided.complete(0L)
        engines.single().pictureShown = true
        advanceTimeBy(10 * NO_PICTURE_MS)
        assertEquals(1, engines.size)
        assertEquals(emptyList<String>(), said)
    }

    @Test
    fun aSourceTheViewerPickedIsNotReplacedBehindTheirBack() = runTest {
        val reports = mutableListOf<PlaybackReport>()
        val engines = mutableListOf<SlowToDecideEngine>()
        offered = listOf(torrent("a", 40), torrent("b", 30), torrent("c", 20))
        val state = PlayerState(
            film.id, null, null, null, data(reports, accountPositionMs = 0L), nav, backgroundScope, deps = null,
            engines = { _, _, _, from, _, _ -> SlowToDecideEngine(from.positionMs).also { engines += it } },
            serverMissing = { false },
        )
        runCurrent()
        chooseSecondSource(state)
        runCurrent()
        assertEquals(2, engines.size)

        advanceTimeBy(10 * NO_PICTURE_MS)
        assertEquals("their source is left to start or fail by itself", 2, engines.size)

        // Nor after the app was left and opened again, which starts their stream over.
        state.onStop()
        state.onStart()
        assertEquals(3, engines.size)
        advanceTimeBy(10 * NO_PICTURE_MS)
        assertEquals(3, engines.size)
        assertEquals(emptyList<String>(), said)
    }

    @Test
    fun aDirectlyServedSourceIsNotHurried() = runTest {
        val reports = mutableListOf<PlaybackReport>()
        val engines = mutableListOf<SlowToDecideEngine>()
        offered = listOf(
            SourceOption("h", "1080p", "", "", null, "Harbor", stream = StreamSource.DirectHttp(url = "https://example.invalid/file")),
            torrent("a", 40),
        )
        PlayerState(
            film.id, null, null, null, data(reports, accountPositionMs = 0L), nav, backgroundScope, deps = null,
            engines = { _, _, _, from, _, _ -> SlowToDecideEngine(from.positionMs).also { engines += it } },
            serverMissing = { false },
        )
        runCurrent()
        advanceTimeBy(10 * NO_PICTURE_MS)
        assertEquals(1, engines.size)
    }

    private fun grouped(id: String, seeders: Int, group: String) = torrent(id, seeders).copy(bingeGroup = group)

    private fun player(reports: MutableList<PlaybackReport>, engines: MutableList<SlowToDecideEngine>, started: MutableList<String>, scope: kotlinx.coroutines.CoroutineScope,
        accountPositionMs: Long = 0L, sourceIndex: Int? = null, chosen: Boolean = false, binge: Boolean = false,
        progress: suspend (StreamSource.RemoteTorrent) -> TorrentProgress? = { null }) = PlayerState(
        film.id, null, null, sourceIndex, data(reports, accountPositionMs), nav, scope, deps = null,
        engines = { _, stream, _, from, _, _ ->
            started += (stream as StreamSource.RemoteTorrent).infoHash.take(1) + "@" + from.positionMs
            SlowToDecideEngine(from.positionMs).also { engines += it }
        },
        serverMissing = { false }, sourceChosenByViewer = chosen, continuesBinge = binge, torrentProgress = progress,
    )

    @Test
    fun everyTryStartsWhereTheFirstOneChoseNotBackAtTheAccountsOlderPosition() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val started = mutableListOf<String>()
        offered = listOf(torrent("a", 90), torrent("b", 40), torrent("c", 20))
        // The account says 10 s; this TV holds a newer record at 90 s, which the first engine finds.
        player(mutableListOf(), engines, started, backgroundScope, accountPositionMs = 10_000L)
        runCurrent()
        engines.single().decided.complete(90_000L)
        runCurrent()

        advanceTimeBy(NO_PICTURE_MS + 1)
        engines.last().decided.complete(90_000L)
        runCurrent()
        advanceTimeBy(NO_PICTURE_MS + 1)
        assertEquals("no try goes back to the account's older position", listOf("a@10000", "b@90000", "c@90000"), started)
    }

    @Test
    fun aPlayerContinuingABingeTriesOnlyThatReleaseThenLetsTheViewerChoose() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val started = mutableListOf<String>()
        // The episode before played release "one". Release "two" is better seeded.
        offered = listOf(grouped("a", 40, "one"), grouped("b", 90, "two"), grouped("c", 30, "one"), grouped("d", 80, "two"))
        val state = player(mutableListOf(), engines, started, backgroundScope, sourceIndex = 0, binge = true)
        runCurrent()
        advanceTimeBy(NO_PICTURE_MS + 1)
        assertEquals("the other source of the same release, not the better seeded one of another", listOf("a@0", "c@0"), started)

        // That release has nothing left: no switch to another one, the viewer chooses.
        advanceTimeBy(NO_PICTURE_MS + 1)
        assertEquals(2, started.size)
        assertTrue(state.menu.isOpen)
        assertEquals("the list is on the best source not tried, of any release", 1, state.focus.index)
    }

    @Test
    fun aSourceChosenOnTheTitleScreenIsNotReplaced() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val started = mutableListOf<String>()
        offered = listOf(torrent("a", 40), torrent("b", 90))
        player(mutableListOf(), engines, started, backgroundScope, sourceIndex = 0, chosen = true)
        runCurrent()
        advanceTimeBy(10 * NO_PICTURE_MS)
        assertEquals(listOf("a@0"), started)
        assertEquals(emptyList<String>(), said)

        // The same source handed in without the viewer having picked it is only a place to begin.
        started.clear()
        player(mutableListOf(), engines, started, backgroundScope, sourceIndex = 0)
        runCurrent()
        advanceTimeBy(NO_PICTURE_MS + 1)
        assertEquals(listOf("a@0", "b@0"), started)
    }

    // With the HUD up: up to the option buttons, across to Source, open the list.
    private fun openSourceList(state: PlayerState) = listOf(RemoteKey.Up, RemoteKey.Right, RemoteKey.Right, RemoteKey.Enter).forEach { state.onRemoteKey(it) }

    @Test
    fun confirmingTheSourceThatIsLoadingMakesItTheViewersOwn() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val started = mutableListOf<String>()
        offered = listOf(torrent("a", 90), torrent("b", 40))
        val state = player(mutableListOf(), engines, started, backgroundScope)
        runCurrent()
        // The list opens on the source that is loading; the viewer presses OK on it.
        openSourceList(state)
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals("it is not started a second time", 1, engines.size)

        advanceTimeBy(10 * NO_PICTURE_MS)
        assertEquals("and nothing is tried in its place", listOf("a@0"), started)
    }

    @Test
    fun withAMenuOpenNothingIsSwitchedUntilItIsClosed() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val started = mutableListOf<String>()
        offered = listOf(torrent("a", 90), torrent("b", 40))
        val state = player(mutableListOf(), engines, started, backgroundScope)
        runCurrent()
        openSourceList(state)
        assertTrue(state.menu.isOpen)

        advanceTimeBy(3 * NO_PICTURE_MS)
        assertEquals("the list is not pulled from under the viewer's hands", listOf("a@0"), started)

        // Closed without a choice: the source still shows nothing, so the next one is tried now.
        state.onRemoteKey(RemoteKey.Back)
        advanceTimeBy(1_000L)
        assertEquals(listOf("a@0", "b@0"), started)
    }

    @Test
    fun awayFromTheScreenNothingIsTriedAndComingBackStartsTheWatchAgain() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val started = mutableListOf<String>()
        offered = listOf(torrent("a", 90), torrent("b", 40))
        val state = player(mutableListOf(), engines, started, backgroundScope)
        runCurrent()
        advanceTimeBy(NO_PICTURE_MS - 1_000L)
        state.onStop()
        advanceTimeBy(10 * NO_PICTURE_MS)
        assertEquals("nothing is started behind the launcher", listOf("a@0"), started)
        assertEquals(emptyList<String>(), said)

        // Back in the app the same source is started over and given its full time again.
        state.onStart()
        assertEquals(listOf("a@0", "a@0"), started)
        advanceTimeBy(NO_PICTURE_MS - 1)
        assertEquals(2, started.size)
        advanceTimeBy(2)
        assertEquals(listOf("a@0", "a@0", "b@0"), started)
    }

    @Test
    fun theOnlySourceIsOfferedAgainAndOkStartsItAfresh() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val started = mutableListOf<String>()
        offered = listOf(torrent("a", 90))
        val state = player(mutableListOf(), engines, started, backgroundScope)
        runCurrent()
        advanceTimeBy(NO_PICTURE_MS + 1)
        assertNull(state.engine)
        assertEquals("This source would not start.", state.failure)
        assertEquals("Try this source again", state.chooseSourceLabel)
        assertTrue("the list is shown, with the one source to try again", state.menu.isOpen)
        assertEquals(0, state.focus.index)

        // Back closes the list; OK on the screen behind it brings it up again.
        state.onRemoteKey(RemoteKey.Back)
        assertEquals(false, state.menu.isOpen)
        state.onRemoteKey(RemoteKey.Enter)
        assertTrue("a title with one source can still be tried again", state.menu.isOpen)

        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(listOf("a@0", "a@0"), started)
        assertNull(state.failure)
        // Asked for by the viewer, it is left to start or fail by itself.
        advanceTimeBy(10 * NO_PICTURE_MS)
        assertEquals(2, started.size)
    }

    @Test
    fun theFirstPictureIsReportedAtOnceNotWithTheNextTenSeconds() = runTest {
        val reports = mutableListOf<PlaybackReport>()
        val engines = mutableListOf<SlowToDecideEngine>()
        val state = PlayerState(
            film.id, null, null, 0, data(reports, accountPositionMs = 0L), nav, backgroundScope, deps = null,
            engines = { _, _, _, from, _, _ -> SlowToDecideEngine(from.positionMs).also { engines += it } },
        )
        runCurrent()
        engines.single().decided.complete(0L)
        runCurrent()
        assertEquals(listOf(PlaybackMoment.Started to false), reports.map { it.moment to it.played })

        // The first frame is on screen; the HUD's next look at playback tells the data layer.
        engines.single().pictureShown = true
        state.refresh()
        assertEquals(listOf(PlaybackMoment.Started to false, PlaybackMoment.Progress to true), reports.map { it.moment to it.played })
        // Once told, it is not told again at every look.
        state.refresh()
        assertEquals(2, reports.size)
    }


    @Test
    fun aPausePressedWhileASourceLoadsHoldsForTheSourceTriedNext() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val started = mutableListOf<String>()
        offered = listOf(torrent("a", 90), torrent("b", 40))
        val state = player(mutableListOf(), engines, started, backgroundScope)
        runCurrent()
        advanceTimeBy(5_000L)
        // Still loading; the viewer presses Pause.
        state.onRemoteKey(RemoteKey.Pause)
        assertEquals(false, engines.single().playing)

        advanceTimeBy(NO_PICTURE_MS)
        assertEquals(listOf("a@0", "b@0"), started)
        assertEquals("the next source does not start playing against the viewer's Pause", false, engines.last().playing)
    }

    @Test
    fun aSourceTriedNextPlaysWhenNobodyPaused() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        offered = listOf(torrent("a", 90), torrent("b", 40))
        player(mutableListOf(), engines, mutableListOf(), backgroundScope)
        runCurrent()
        advanceTimeBy(NO_PICTURE_MS + 1)
        assertEquals(true, engines.last().playing)
    }

    @Test
    fun aSourcePickedAfterEveryTryFailedHidesItsControlsOnceItsPictureIsUp() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val started = mutableListOf<String>()
        offered = listOf(torrent("a", 90), torrent("b", 40))
        val state = player(mutableListOf(), engines, started, backgroundScope)
        runCurrent()
        advanceTimeBy(2 * NO_PICTURE_MS + 2)
        assertNull("both were tried and given up", state.engine)
        assertTrue(state.menu.isOpen)

        // The viewer picks the first one again, and this time it starts.
        state.onRemoteKey(RemoteKey.Up)
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(listOf("a@0", "b@0", "a@0"), started)

        // While it loads the controls stay up.
        advanceTimeBy(HUD_HIDE_MS + 1)
        assertTrue(state.hudVisible)
        // With its picture up they fade, as after any start.
        engines.last().decided.complete(0L)
        engines.last().pictureShown = true
        advanceTimeBy(HUD_HIDE_MS + 1)
        assertEquals(false, state.hudVisible)
    }

    @Test
    fun aTorrentThatIsDownloadingIsNotGivenUpAtTwentySeconds() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val started = mutableListOf<String>()
        offered = listOf(torrent("a", 90), torrent("b", 40))
        // The server has peers for it and the bytes keep coming.
        var bytes = 0L
        var coming = true
        val state = player(mutableListOf(), engines, started, backgroundScope, progress = {
            if (coming) bytes += 10_000_000L
            TorrentProgress(peers = 6, downloadedBytes = bytes)
        })
        runCurrent()
        advanceTimeBy(NO_PICTURE_MS + 1)
        assertEquals("still loading, and getting somewhere", listOf("a@0"), started)
        advanceTimeBy(2 * PROGRESS_STEP_MS)
        assertEquals(listOf("a@0"), started)

        // Then the download stops. One reading later it is given up.
        coming = false
        advanceTimeBy(PROGRESS_STEP_MS + 1)
        assertEquals(listOf("a@0", "b@0"), started)
        assertEquals(listOf("Trying another source"), said)
        assertTrue(state.engine === engines.last())
    }

    @Test
    fun aTorrentWithNoPeersIsGivenUpAtTwentySeconds() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val started = mutableListOf<String>()
        offered = listOf(torrent("a", 90), torrent("b", 40))
        var bytes = 0L
        player(mutableListOf(), engines, started, backgroundScope, progress = { TorrentProgress(peers = 0, downloadedBytes = ++bytes) })
        runCurrent()
        advanceTimeBy(NO_PICTURE_MS - 1)
        assertEquals(1, started.size)
        advanceTimeBy(2)
        assertEquals(listOf("a@0", "b@0"), started)
    }

    @Test
    fun aDownloadingTorrentIsLeftUntilItsEngineGivesUp() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val started = mutableListOf<String>()
        offered = listOf(torrent("a", 90), torrent("b", 40))
        var bytes = 0L
        player(mutableListOf(), engines, started, backgroundScope, progress = { bytes += 1_000_000L; TorrentProgress(3, bytes) })
        runCurrent()
        advanceTimeBy(44_000L)
        assertEquals(listOf("a@0"), started)
        // The engine's own limit: it fails the stream and stops.
        engines.single().error = "The stream did not start within 45 seconds."
        engines.single().playing = false
        advanceTimeBy(WATCH_STEP_MS + 1)
        assertEquals(listOf("a@0", "b@0"), started)
        assertEquals("the next source plays: nobody pressed Pause", true, engines.last().playing)
    }

    @Test
    fun aSourceTheTvCannotDecodeIsGivenUpAtOnce() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val started = mutableListOf<String>()
        offered = listOf(torrent("a", 90), torrent("b", 40))
        var bytes = 0L
        player(mutableListOf(), engines, started, backgroundScope, progress = { bytes += 1_000_000L; TorrentProgress(3, bytes) })
        runCurrent()
        advanceTimeBy(2_500L)
        engines.single().error = "ERROR_CODE_DECODING_FAILED: MediaCodecVideoDecoderException"
        advanceTimeBy(WATCH_STEP_MS)
        assertEquals("no twenty seconds on a screen that says Loading", listOf("a@0", "b@0"), started)
    }

    @Test
    fun aDirectSourceThatFailsOutrightIsFollowedByTheNextOne() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        offered = listOf(
            SourceOption("h", "4K", "", "", null, "Harbor", stream = StreamSource.DirectHttp(url = "https://example.invalid/file")),
            torrent("a", 40),
        )
        val state = PlayerState(
            film.id, null, null, null, data(mutableListOf(), accountPositionMs = 0L), nav, backgroundScope, deps = null,
            engines = { _, _, _, from, _, _ -> SlowToDecideEngine(from.positionMs).also { engines += it } },
            serverMissing = { false },
        )
        runCurrent()
        assertEquals(0, state.sourceIndex)
        engines.single().error = "ERROR_CODE_DECODING_FORMAT_UNSUPPORTED"
        advanceTimeBy(WATCH_STEP_MS + 1)
        assertEquals(2, engines.size)
        assertEquals(1, state.sourceIndex)
    }

    @Test
    fun aListLeftOpenPastTheEnginesLimitDoesNotStartTheNextSourcePaused() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val started = mutableListOf<String>()
        offered = listOf(torrent("a", 90), torrent("b", 40))
        val state = player(mutableListOf(), engines, started, backgroundScope)
        runCurrent()
        openSourceList(state)
        // The viewer leaves the list open. At 45 seconds the engine fails its stream and stops.
        advanceTimeBy(45_000L)
        engines.single().error = "The stream did not start within 45 seconds."
        engines.single().playing = false
        advanceTimeBy(5_000L)
        assertEquals(listOf("a@0"), started)

        state.onRemoteKey(RemoteKey.Back)
        advanceTimeBy(WATCH_STEP_MS + 1)
        assertEquals(listOf("a@0", "b@0"), started)
        assertEquals("an engine that stopped itself is not a viewer who paused", true, engines.last().playing)
    }

    @Test
    fun theControlsStayUntilAFrameIsOnScreenNotUntilThePlayerIsReady() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        offered = listOf(torrent("a", 90))
        val state = player(mutableListOf(), engines, mutableListOf(), backgroundScope, sourceIndex = 0, chosen = true)
        runCurrent()
        engines.single().decided.complete(0L)
        // Buffered and ready; the screen is still black.
        engines.single().ready = true
        advanceTimeBy(3 * HUD_HIDE_MS)
        assertTrue("controls over a black screen are all the viewer has", state.hudVisible)

        engines.single().pictureShown = true
        advanceTimeBy(HUD_HIDE_MS + 1)
        assertEquals(false, state.hudVisible)
    }

    @Test
    fun aJumpMadeWhileTheSourceLoadsIsWhereTheNextTryStarts() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val started = mutableListOf<String>()
        offered = listOf(torrent("a", 90), torrent("b", 40))
        val state = player(mutableListOf(), engines, started, backgroundScope)
        runCurrent()
        engines.single().decided.complete(0L)
        runCurrent()
        // Nothing on screen yet; the viewer skips ahead three times.
        repeat(3) { state.onRemoteKey(RemoteKey.FastForward) }

        advanceTimeBy(NO_PICTURE_MS + 1)
        assertEquals("the next source starts where the viewer asked to be", listOf("a@0", "b@30000"), started)
    }

    private val minute = 60_000L

    @Test
    fun aStopWhileAReplacementLoadsIsMeasuredAgainstTheLengthThePlayHadNotTheCatalogs() = runTest {
        val reports = mutableListOf<PlaybackReport>()
        val engines = mutableListOf<SlowToDecideEngine>()
        // The catalog says 52 minutes. The episode is 65.
        catalogRuntimeMs = 52 * minute
        offered = listOf(torrent("a", 90), torrent("b", 40))
        val state = PlayerState(
            film.id, null, null, 0, data(reports, accountPositionMs = 0L), nav, backgroundScope, deps = null,
            engines = { _, _, item, from, _, _ -> SlowToDecideEngine(from.positionMs).also { it.catalogMs = item.durationMs; engines += it } },
            serverMissing = { false },
        )
        runCurrent()
        engines.single().decided.complete(0L)
        engines.single().measuredDurationMs = 65 * minute
        engines.single().pictureShown = true
        engines.single().nowMs = 44 * minute
        runCurrent()
        state.refresh()
        assertEquals(65 * minute, state.durationMs)

        // Another source is chosen. It knows only the catalog's runtime; the viewer backs out.
        chooseSecondSource(state)
        runCurrent()
        assertEquals("the play is no shorter for the switch", 65 * minute, state.durationMs)
        state.release()

        val stop = reports.last()
        assertEquals(PlaybackMoment.Stopped, stop.moment)
        assertEquals(44 * minute, stop.positionMs)
        assertEquals("44 of 65 minutes is 67 percent; against the catalog's 52 it would read 84", 65 * minute, stop.durationMs)
    }

    @Test
    fun theCatalogsRuntimeStandsOnlyUntilSomethingIsMeasured() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        catalogRuntimeMs = 52 * minute
        offered = listOf(torrent("a", 90))
        val state = PlayerState(
            film.id, null, null, 0, data(mutableListOf(), accountPositionMs = 0L), nav, backgroundScope, deps = null,
            engines = { _, _, item, from, _, _ -> SlowToDecideEngine(from.positionMs).also { it.catalogMs = item.durationMs; engines += it } },
            serverMissing = { false }, sourceChosenByViewer = true,
        )
        runCurrent()
        assertEquals(52 * minute, state.durationMs)
        // The stream's length is read before its first frame is shown: it counts once a picture is up.
        engines.single().measuredDurationMs = 65 * minute
        assertEquals("a loading source's word is not taken yet", 52 * minute, state.durationMs)
        engines.single().pictureShown = true
        assertEquals(65 * minute, state.durationMs)
    }

    @Test
    fun aJumpWhileAReplacementLoadsIsNotSentBackToTheStart() = runTest {
        val reports = mutableListOf<PlaybackReport>()
        val engines = mutableListOf<SlowToDecideEngine>()
        // The catalog gives no runtime at all.
        catalogRuntimeMs = 0L
        offered = listOf(torrent("a", 90), torrent("b", 40))
        val state = PlayerState(
            film.id, null, null, 0, data(reports, accountPositionMs = 0L), nav, backgroundScope, deps = null,
            engines = { _, _, item, from, _, _ -> SlowToDecideEngine(from.positionMs).also { it.catalogMs = item.durationMs; engines += it } },
            serverMissing = { false },
        )
        runCurrent()
        engines.single().decided.complete(0L)
        engines.single().measuredDurationMs = 65 * minute
        engines.single().pictureShown = true
        engines.single().nowMs = 44 * minute
        runCurrent()
        state.refresh()

        chooseSecondSource(state)
        runCurrent()
        assertEquals(0L, engines.last().durationMs)
        // The replacement knows no length yet. The viewer skips ten seconds on, then backs out.
        state.onRemoteKey(RemoteKey.FastForward)
        state.release()

        val stop = reports.last()
        assertEquals("44:10, not the start", 44 * minute + 10_000L, stop.positionMs)
        assertEquals(65 * minute, stop.durationMs)
    }

    @Test
    fun aJumpCannotGoPastTheEndOfThePlay() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        catalogRuntimeMs = 0L
        offered = listOf(torrent("a", 90))
        val state = PlayerState(
            film.id, null, null, 0, data(mutableListOf(), accountPositionMs = 0L), nav, backgroundScope, deps = null,
            engines = { _, _, item, from, _, _ -> SlowToDecideEngine(from.positionMs).also { it.catalogMs = item.durationMs; engines += it } },
            serverMissing = { false }, sourceChosenByViewer = true,
        )
        runCurrent()
        engines.single().decided.complete(0L)
        engines.single().measuredDurationMs = 65 * minute
        engines.single().pictureShown = true
        engines.single().nowMs = 65 * minute - 3_000L
        state.onRemoteKey(RemoteKey.FastForward)
        assertEquals(65 * minute, engines.single().positionMs())
    }

    @Test
    fun readingsGoOnWhileAMenuIsOpenAndOnlyTheSwitchWaitsForItToClose() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val started = mutableListOf<String>()
        offered = listOf(torrent("a", 90), torrent("b", 40))
        var readings = 0
        var bytes = 0L
        var coming = false
        val state = player(mutableListOf(), engines, started, backgroundScope, progress = {
            readings++
            if (coming) bytes += 1_000_000L
            TorrentProgress(peers = 4, downloadedBytes = bytes)
        })
        runCurrent()
        openSourceList(state)
        advanceTimeBy(NO_PICTURE_MS + 2 * PROGRESS_STEP_MS + 1)
        assertEquals("read at 15, 20, 25 and 30 seconds, menu or no menu", 4, readings)
        assertEquals("nothing is switched under an open menu", listOf("a@0"), started)

        // The torrent gets going while the list is still open. Closed after the next reading,
        // the decision is made on that one: it is left alone.
        coming = true
        advanceTimeBy(2 * PROGRESS_STEP_MS)
        state.onRemoteKey(RemoteKey.Back)
        advanceTimeBy(3 * WATCH_STEP_MS)
        assertEquals(listOf("a@0"), started)
    }

    @Test
    fun aTorrentFoundGoingNowhereUnderAnOpenMenuIsGivenUpWhenTheMenuCloses() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val started = mutableListOf<String>()
        offered = listOf(torrent("a", 90), torrent("b", 40))
        val state = player(mutableListOf(), engines, started, backgroundScope, progress = { TorrentProgress(peers = 4, downloadedBytes = 0L) })
        runCurrent()
        openSourceList(state)
        advanceTimeBy(NO_PICTURE_MS + 2_000L)
        assertEquals(listOf("a@0"), started)
        state.onRemoteKey(RemoteKey.Back)
        advanceTimeBy(WATCH_STEP_MS + 1)
        assertEquals("not at the next five-second reading: at once", listOf("a@0", "b@0"), started)
    }

    @Test
    fun aPauseFromBeforeTheAppWasLeftDoesNotHoldTheNextSource() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val started = mutableListOf<String>()
        offered = listOf(torrent("a", 90), torrent("b", 40))
        val state = player(mutableListOf(), engines, started, backgroundScope)
        runCurrent()
        // Paused while it loads; then Home, and back. The stream starts over, playing.
        state.onRemoteKey(RemoteKey.Pause)
        state.onStop()
        state.onStart()
        assertEquals(true, engines.last().playing)

        advanceTimeBy(NO_PICTURE_MS + 1)
        assertEquals(listOf("a@0", "a@0", "b@0"), started)
        assertEquals("playback had resumed, so the next source plays too", true, engines.last().playing)
    }

    @Test
    fun aPauseTakenBackDoesNotHoldTheNextSource() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        offered = listOf(torrent("a", 90), torrent("b", 40))
        val state = player(mutableListOf(), engines, mutableListOf(), backgroundScope)
        runCurrent()
        state.onRemoteKey(RemoteKey.Pause)
        state.onRemoteKey(RemoteKey.Play)
        advanceTimeBy(NO_PICTURE_MS + 1)
        assertEquals(2, engines.size)
        assertEquals(true, engines.last().playing)
    }

    @Test
    fun aLengthReadJustBeforeASwitchStillCountsForThePlay() = runTest {
        val reports = mutableListOf<PlaybackReport>()
        val engines = mutableListOf<SlowToDecideEngine>()
        catalogRuntimeMs = 52 * minute
        offered = listOf(torrent("a", 90), torrent("b", 40))
        val state = PlayerState(
            film.id, null, null, 0, data(reports, accountPositionMs = 0L), nav, backgroundScope, deps = null,
            engines = { _, _, item, from, _, _ -> SlowToDecideEngine(from.positionMs).also { it.catalogMs = item.durationMs; engines += it } },
            serverMissing = { false },
        )
        runCurrent()
        engines.single().decided.complete(0L)
        runCurrent()
        // The picture and the stream's length arrive, and before anything is reported the viewer switches source.
        engines.single().measuredDurationMs = 65 * minute
        engines.single().pictureShown = true
        chooseSecondSource(state)
        runCurrent()
        state.release()
        assertEquals(65 * minute, reports.last().durationMs)
    }

    private fun episode(reports: MutableList<PlaybackReport>, engines: MutableList<SlowToDecideEngine>, starts: MutableList<EngineStart>, scope: kotlinx.coroutines.CoroutineScope) = PlayerState(
        film.id, null, null, 0, data(reports, accountPositionMs = 0L), nav, scope, deps = null,
        engines = { _, _, item, from, _, _ -> starts += from; SlowToDecideEngine(from.positionMs).also { it.catalogMs = item.durationMs; engines += it } },
        serverMissing = { false },
    )

    // The first source shows its picture, is measured at 65 minutes, and has played to [atMs].
    private fun kotlinx.coroutines.test.TestScope.watchedTo(state: PlayerState, engine: SlowToDecideEngine, atMs: Long) {
        engine.decided.complete(0L)
        engine.measuredDurationMs = 65 * minute
        engine.pictureShown = true
        engine.nowMs = atMs
        runCurrent()
        state.refresh()
    }

    @Test
    fun onlyTheEngineThatOpensThePlayChoosesWhereToStartTheRestCarryItOn() = runTest {
        val reports = mutableListOf<PlaybackReport>()
        val engines = mutableListOf<SlowToDecideEngine>()
        val starts = mutableListOf<EngineStart>()
        // First watch. The catalog says 52 minutes; the stream is 65.
        catalogRuntimeMs = 52 * minute
        offered = listOf(torrent("a", 90), torrent("b", 40))
        val state = episode(reports, engines, starts, backgroundScope)
        runCurrent()
        assertTrue("the engine that opens the play may choose", starts.single() is EngineStart.Opening)
        watchedTo(state, engines.single(), 58 * minute)

        // A source switch at 58:00, past the catalog's end.
        chooseSecondSource(state)
        runCurrent()
        assertEquals(EngineStart.Continuing(58 * minute), starts.last())

        // Home, and back.
        state.onStop()
        state.onStart()
        assertEquals(EngineStart.Continuing(58 * minute), starts.last())
        assertEquals(3, starts.size)
        assertEquals("the stop when the app was left: 58 of 65 minutes", 58 * minute to 65 * minute, reports.last { it.moment == PlaybackMoment.Stopped }.let { it.positionMs to it.durationMs })
    }

    @Test
    fun aRetryBeforeAnyPictureStillOpensThePlayAtThePlaceTheFirstEngineChose() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val starts = mutableListOf<EngineStart>()
        offered = listOf(torrent("a", 90), torrent("b", 40))
        PlayerState(
            film.id, null, null, null, data(mutableListOf(), accountPositionMs = 10 * minute), nav, backgroundScope, deps = null,
            engines = { _, _, _, from, _, _ -> starts += from; SlowToDecideEngine(from.positionMs).also { engines += it } },
            serverMissing = { false },
        )
        runCurrent()
        // This TV holds a newer place than the account's, and the first engine finds it.
        engines.single().decided.complete(54 * minute)
        runCurrent()
        advanceTimeBy(NO_PICTURE_MS + 1)
        // Nothing has been shown, so the play is still being opened: by the next source, from
        // the place that was chosen, not from the account's older one.
        val retry = starts.last()
        assertTrue(retry is EngineStart.Opening)
        assertEquals(54 * minute, retry.positionMs)
    }

    @Test
    fun untilTheReplacementShowsAPictureThePlaysPositionIsNotTheLoadingEngines() = runTest {
        val reports = mutableListOf<PlaybackReport>()
        val engines = mutableListOf<SlowToDecideEngine>()
        catalogRuntimeMs = 52 * minute
        offered = listOf(torrent("a", 90), torrent("b", 40))
        val state = episode(reports, engines, mutableListOf(), backgroundScope)
        runCurrent()
        watchedTo(state, engines.single(), 44 * minute)

        chooseSecondSource(state)
        runCurrent()
        // The replacement is another cut, 42 minutes long, and holds its position within that.
        engines.last().measuredDurationMs = 42 * minute
        engines.last().nowMs = 42 * minute
        engines.last().decided.complete(42 * minute)
        runCurrent()
        state.refresh()
        assertEquals("the timeline shows where the play is", 44 * minute, state.shownPositionMs)
        assertEquals("against the play's length", 65 * minute, state.durationMs)

        state.release()
        val stop = reports.last()
        assertEquals("44:00 of 65: 67 percent", 44 * minute to 65 * minute, stop.positionMs to stop.durationMs)
    }

    @Test
    fun aJumpMadeWhileTheReplacementIsStillChoosingItsStartStands() = runTest {
        val reports = mutableListOf<PlaybackReport>()
        val engines = mutableListOf<SlowToDecideEngine>()
        catalogRuntimeMs = 0L
        offered = listOf(torrent("a", 90), torrent("b", 40))
        val state = episode(reports, engines, mutableListOf(), backgroundScope)
        runCurrent()
        watchedTo(state, engines.single(), 44 * minute)

        chooseSecondSource(state)
        runCurrent()
        state.onRemoteKey(RemoteKey.FastForward)
        // Only now does the replacement finish reading its own record and say where it starts.
        engines.last().decided.complete(44 * minute)
        runCurrent()
        assertEquals(44 * minute + 10_000L, state.positionMs)
        assertEquals("what is reported for the switch is where the viewer jumped to", 44 * minute + 10_000L, reports.last().positionMs)

        state.release()
        assertEquals(44 * minute + 10_000L, reports.last().positionMs)
    }

    @Test
    fun aJumpPastTheCatalogsRuntimeWhileAReplacementLoadsIsKept() = runTest {
        val reports = mutableListOf<PlaybackReport>()
        val engines = mutableListOf<SlowToDecideEngine>()
        // The catalog says 52 minutes. The play was measured at 65 and stands at 60:00.
        catalogRuntimeMs = 52 * minute
        offered = listOf(torrent("a", 90), torrent("b", 40))
        val state = episode(reports, engines, mutableListOf(), backgroundScope)
        runCurrent()
        watchedTo(state, engines.single(), 60 * minute)

        chooseSecondSource(state)
        runCurrent()
        assertEquals("the loading engine knows only the catalog's 52 minutes", 52 * minute, engines.last().durationMs)
        state.onRemoteKey(RemoteKey.FastForward)

        assertEquals("the engine is asked for 60:10, within the play's 65 minutes", listOf(60 * minute + 10_000L), engines.last().seeks)
        state.refresh()
        assertEquals("and the timeline stands there, not at the 52 the engine can hold", 60 * minute + 10_000L, state.shownPositionMs)
        assertEquals(65 * minute, state.durationMs)
        state.release()
        assertEquals(60 * minute + 10_000L to 65 * minute, reports.last().let { it.positionMs to it.durationMs })
    }

    @Test
    fun theEngineThatOpensThePlayIsGivenTheAccountsPositionWithTheLengthMeasuredForIt() = runTest {
        val starts = mutableListOf<EngineStart>()
        catalogRuntimeMs = 52 * minute
        accountMeasuredMs = 65 * minute
        offered = listOf(torrent("a", 90))
        PlayerState(
            film.id, null, null, 0, data(mutableListOf(), accountPositionMs = 58 * minute), nav, backgroundScope, deps = null,
            engines = { _, _, _, from, _, _ -> starts += from; SlowToDecideEngine(from.positionMs) },
            serverMissing = { false },
        )
        runCurrent()
        assertEquals(EngineStart.Opening(SavedPosition(58 * minute, 1_000L, measuredMs = 65 * minute)), starts.single())
    }

    @Test
    fun aJumpMadeBeforeTheFirstEngineHasChosenItsStartStandsToo() = runTest {
        val reports = mutableListOf<PlaybackReport>()
        val engines = mutableListOf<SlowToDecideEngine>()
        offered = listOf(torrent("a", 90))
        val state = PlayerState(
            film.id, null, null, 0, data(reports, accountPositionMs = 10 * minute), nav, backgroundScope, deps = null,
            engines = { _, _, _, from, _, _ -> SlowToDecideEngine(from.positionMs).also { engines += it } },
            serverMissing = { false }, sourceChosenByViewer = true,
        )
        runCurrent()
        state.onRemoteKey(RemoteKey.FastForward)
        // The engine's read of this TV's record comes back only now, with an older place.
        engines.single().decided.complete(10 * minute)
        runCurrent()
        assertEquals(10 * minute + 10_000L, state.positionMs)
        assertEquals("the play is reported as starting where the viewer jumped to", 10 * minute + 10_000L, reports.single().positionMs)
    }

    private val home = SourceOption("h", "1080p", "", "", null, "Harbor", stream = StreamSource.DirectHttp(url = "https://example.invalid/file"))

    @Test
    fun aSourceThatCannotBeTriedLeavesThePlayWhereItWasForTheSourcePickedNext() = runTest {
        val reports = mutableListOf<PlaybackReport>()
        val engines = mutableListOf<SlowToDecideEngine>()
        val starts = mutableListOf<EngineStart>()
        // A directly served source and a torrent; no streaming server is set.
        offered = listOf(home, torrent("a", 90))
        val state = PlayerState(
            film.id, null, null, 0, data(reports, accountPositionMs = 0L), nav, backgroundScope, deps = null,
            engines = { _, _, _, from, _, _ -> starts += from; SlowToDecideEngine(from.positionMs).also { engines += it } },
            serverMissing = { true },
        )
        runCurrent()
        watchedTo(state, engines.single(), 44 * minute)

        // The torrent is chosen and cannot play: the failure screen.
        chooseSecondSource(state)
        runCurrent()
        assertNull(state.engine)
        assertTrue(state.failure?.contains("streaming server") == true)

        // From its list the viewer goes back to the source that was playing.
        state.onRemoteKey(RemoteKey.Enter)
        state.onRemoteKey(RemoteKey.Up)
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals("it carries the play on, from where the viewer was", EngineStart.Continuing(44 * minute), starts.last())
        engines.last().decided.complete(44 * minute)
        runCurrent()
        assertEquals(PlaybackMoment.Started to 44 * minute, reports.last().let { it.moment to it.positionMs })
    }

    @Test
    fun aPlayThatHasShownNothingIsStillBeingOpenedByTheSourcePickedOnTheFailureScreen() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val starts = mutableListOf<EngineStart>()
        accountMeasuredMs = 65 * minute
        offered = listOf(torrent("a", 90), home)
        val state = PlayerState(
            film.id, null, null, 0, data(mutableListOf(), accountPositionMs = 58 * minute), nav, backgroundScope, deps = null,
            engines = { _, _, _, from, _, _ -> starts += from; SlowToDecideEngine(from.positionMs).also { engines += it } },
            serverMissing = { true },
        )
        runCurrent()
        assertEquals("the torrent could not even be tried", emptyList<EngineStart>(), starts)
        assertTrue(state.failure != null)

        state.onRemoteKey(RemoteKey.Enter)
        state.onRemoteKey(RemoteKey.Down)
        state.onRemoteKey(RemoteKey.Enter)
        // Nothing of this play has been seen: the engine opens it, with this TV's record and
        // the check for a title that was at its end, and the length the account measured.
        assertEquals(EngineStart.Opening(SavedPosition(58 * minute, 1_000L, measuredMs = 65 * minute)), starts.single())
    }

    @Test
    fun aStreamThatEndsBeforeAnyPictureIsAFailedTryNotAFinishedTitle() = runTest {
        val reports = mutableListOf<PlaybackReport>()
        val engines = mutableListOf<SlowToDecideEngine>()
        val started = mutableListOf<String>()
        offered = listOf(torrent("a", 90), torrent("b", 40))
        val state = player(reports, engines, started, backgroundScope)
        runCurrent()
        engines.single().decided.complete(0L)
        runCurrent()
        // The stream ends at once, having shown nothing: an empty or broken file.
        engines.single().ended = true
        state.refresh()
        runCurrent()

        assertEquals("the next source is tried", listOf("a@0", "b@0"), started)
        assertTrue("nothing is reported finished", reports.none { it.moment == PlaybackMoment.Finished })
        assertEquals("and no next episode is asked for, nor the player closed", emptyList<String>(), asked)
    }

    @Test
    fun aViewersOwnSourceThatEndsBeforeAnyPictureIsShownAsFailed() = runTest {
        val reports = mutableListOf<PlaybackReport>()
        val engines = mutableListOf<SlowToDecideEngine>()
        val started = mutableListOf<String>()
        offered = listOf(torrent("a", 90), torrent("b", 40))
        val state = player(reports, engines, started, backgroundScope, sourceIndex = 0, chosen = true)
        runCurrent()
        engines.single().ended = true
        state.hiddenPoll()
        runCurrent()
        assertEquals("nothing is tried in its place", listOf("a@0"), started)
        assertNull(state.engine)
        assertEquals("This source would not start.", state.failure)
        assertTrue(reports.none { it.moment == PlaybackMoment.Finished })
        assertEquals(emptyList<String>(), asked)
    }

    @Test
    fun aJumpIsCountedFromWhereThePlayIsNotFromWhereTheLoadingEngineStands() = runTest {
        val reports = mutableListOf<PlaybackReport>()
        val engines = mutableListOf<SlowToDecideEngine>()
        catalogRuntimeMs = 52 * minute
        offered = listOf(torrent("a", 90), torrent("b", 40))
        val state = episode(reports, engines, mutableListOf(), backgroundScope)
        runCurrent()
        watchedTo(state, engines.single(), 44 * minute)

        chooseSecondSource(state)
        runCurrent()
        // The replacement stands somewhere else entirely while it loads.
        engines.last().nowMs = 5 * minute
        state.onRemoteKey(RemoteKey.FastForward)
        assertEquals("ten seconds on from 44:00", listOf(44 * minute + 10_000L), engines.last().seeks)
        assertEquals(44 * minute + 10_000L, state.positionMs)
    }

    @Test
    fun aPictureShownJustBeforeASwitchMakesTheReplacementCarryThePlayOn() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val starts = mutableListOf<EngineStart>()
        offered = listOf(torrent("a", 90), torrent("b", 40))
        val state = episode(mutableListOf(), engines, starts, backgroundScope)
        runCurrent()
        engines.single().decided.complete(0L)
        runCurrent()
        // The first frame comes up, the viewer is at once three minutes in by a jump, and
        // before anything is reported the source is switched.
        engines.single().pictureShown = true
        engines.single().nowMs = 3 * minute
        chooseSecondSource(state)
        runCurrent()
        assertEquals(EngineStart.Continuing(3 * minute), starts.last())
    }

    @Test
    fun aShorterCutSwitchedToPastItsEndIsAFailedSourceNotAFinishedTitle() = runTest {
        val reports = mutableListOf<PlaybackReport>()
        val engines = mutableListOf<SlowToDecideEngine>()
        offered = listOf(torrent("a", 90), torrent("b", 40))
        val state = PlayerState(
            "series:fixture", 1, 1, 0, data(reports, accountPositionMs = 0L), nav, backgroundScope, deps = null,
            engines = { _, _, _, from, _, _ -> SlowToDecideEngine(from.positionMs).also { engines += it } },
            serverMissing = { false },
        )
        runCurrent()
        watchedTo(state, engines.single(), 44 * minute)

        // The viewer switches to another cut. It is 42 minutes long: told to start at 44:00,
        // it is at its end at once, and has drawn nothing.
        chooseSecondSource(state)
        runCurrent()
        engines.last().measuredDurationMs = 42 * minute
        engines.last().ended = true
        state.refresh()
        runCurrent()

        assertTrue("the episode is not reported finished", reports.none { it.moment == PlaybackMoment.Finished })
        assertEquals("no next episode, and the player is not closed", emptyList<String>(), asked)
        assertNull(state.engine)
        assertTrue("the viewer chooses another source", state.menu.isOpen)
    }

    @Test
    fun aJumpIsNeverHeldToTheCatalogsRuntimeAndARetryTakesItAsItIs() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val starts = mutableListOf<EngineStart>()
        // The catalog says 52 minutes. This TV holds a newer record, 58:00 of a measured 65.
        catalogRuntimeMs = 52 * minute
        offered = listOf(torrent("a", 90), torrent("b", 40))
        val state = PlayerState(
            film.id, null, null, null, data(mutableListOf(), accountPositionMs = 10 * minute), nav, backgroundScope, deps = null,
            engines = { _, _, item, from, _, _ -> starts += from; SlowToDecideEngine(from.positionMs).also { it.catalogMs = item.durationMs; engines += it } },
            serverMissing = { false },
        )
        runCurrent()
        engines.single().startMeasuredMs = 65 * minute
        engines.single().decided.complete(58 * minute)
        runCurrent()

        // Fast Forward before any picture.
        state.onRemoteKey(RemoteKey.FastForward)
        assertEquals("58:10, past the 52 minutes the catalog gives it", listOf(58 * minute + 10_000L), engines.single().seeks)

        // The source shows nothing; the next one is tried, from where the viewer asked to be.
        advanceTimeBy(NO_PICTURE_MS + 1)
        assertEquals(EngineStart.Continuing(58 * minute + 10_000L), starts.last())
    }

    @Test
    fun aJumpIsHeldWithinTheLengthMeasuredWithTheRecordThePlayStartedFrom() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        catalogRuntimeMs = 52 * minute
        offered = listOf(torrent("a", 90))
        val state = PlayerState(
            film.id, null, null, 0, data(mutableListOf(), accountPositionMs = 10 * minute), nav, backgroundScope, deps = null,
            engines = { _, _, item, from, _, _ -> SlowToDecideEngine(from.positionMs).also { it.catalogMs = item.durationMs; engines += it } },
            serverMissing = { false }, sourceChosenByViewer = true,
        )
        runCurrent()
        engines.single().startMeasuredMs = 65 * minute
        // Six seconds before the end: a place a play may be opened at, and ten seconds on is past the end.
        engines.single().decided.complete(65 * minute - 6_000L)
        runCurrent()
        state.onRemoteKey(RemoteKey.FastForward)
        assertEquals(listOf(65 * minute), engines.single().seeks)
        // And again: the bound came with the record, and a jump does not lose it.
        state.onRemoteKey(RemoteKey.FastForward)
        assertEquals(listOf(65 * minute, 65 * minute), engines.single().seeks)
    }

    @Test
    fun withNoLengthMeasuredAJumpHasNoBoundUntilTheStreamGivesOne() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        catalogRuntimeMs = 52 * minute
        offered = listOf(torrent("a", 90))
        val state = PlayerState(
            film.id, null, null, 0, data(mutableListOf(), accountPositionMs = 51 * minute + 55_000L), nav, backgroundScope, deps = null,
            engines = { _, _, item, from, _, _ -> SlowToDecideEngine(from.positionMs).also { it.catalogMs = item.durationMs; engines += it } },
            serverMissing = { false }, sourceChosenByViewer = true,
        )
        runCurrent()
        engines.single().decided.complete(51 * minute + 55_000L)
        runCurrent()
        state.onRemoteKey(RemoteKey.FastForward)
        assertEquals("not stopped at the catalog's 52:00", listOf(52 * minute + 5_000L), engines.single().seeks)
    }

    @Test
    fun aRewindToTwoSecondsInIsWhereTheRetryStartsNotTheBeginning() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val starts = mutableListOf<EngineStart>()
        offered = listOf(torrent("a", 90), torrent("b", 40))
        val state = PlayerState(
            film.id, null, null, null, data(mutableListOf(), accountPositionMs = 12_000L), nav, backgroundScope, deps = null,
            engines = { _, _, _, from, _, _ -> starts += from; SlowToDecideEngine(from.positionMs).also { engines += it } },
            serverMissing = { false },
        )
        runCurrent()
        engines.single().decided.complete(12_000L)
        runCurrent()
        // Resumed twelve seconds in; the viewer rewinds ten while it loads.
        state.onRemoteKey(RemoteKey.Rewind)
        assertEquals(2_000L, state.positionMs)

        advanceTimeBy(NO_PICTURE_MS + 1)
        // A stored position two seconds in would be dropped as no resume point. This is not
        // a stored position: the viewer asked for it.
        assertEquals(EngineStart.Continuing(2_000L), starts.last())
    }

    @Test
    fun aJumpMadeWhileLoadingIsWhereTheStreamStartsAfterHomeAndBack() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val starts = mutableListOf<EngineStart>()
        offered = listOf(torrent("a", 90))
        val state = PlayerState(
            film.id, null, null, 0, data(mutableListOf(), accountPositionMs = 10 * minute), nav, backgroundScope, deps = null,
            engines = { _, _, _, from, _, _ -> starts += from; SlowToDecideEngine(from.positionMs).also { engines += it } },
            serverMissing = { false }, sourceChosenByViewer = true,
        )
        runCurrent()
        engines.single().decided.complete(10 * minute)
        runCurrent()
        state.onRemoteKey(RemoteKey.FastForward)
        // The engine wrote its own record for this source a moment ago, at 10:00. Home, and back.
        state.onStop()
        state.onStart()
        assertEquals("not weighed against that record: the jump is the viewer's", EngineStart.Continuing(10 * minute + 10_000L), starts.last())
    }

    @Test
    fun thePlaceAnEngineChoseIsAsOldAsTheRecordItCameFrom() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val starts = mutableListOf<EngineStart>()
        // Episode 1 was left at 44:00 on source A, and this TV has that on record for A. The
        // account has since moved on to episode 2, so it holds no place for episode 1.
        offered = listOf(torrent("a", 90), torrent("b", 40))
        val state = PlayerState(
            film.id, null, null, 1, data(mutableListOf(), accountPositionMs = 0L), nav, backgroundScope, deps = null,
            engines = { _, _, _, from, _, _ -> starts += from; SlowToDecideEngine(from.positionMs).also { engines += it } },
            serverMissing = { false }, sourceChosenByViewer = true,
        )
        runCurrent()
        // Source B has no record of its own. It starts from the account's nothing, saved long ago.
        engines.single().startRecordAtMs = 1_000L
        engines.single().decided.complete(0L)
        runCurrent()
        // B fails before any picture, and the viewer picks A.
        engines.single().error = "ERROR_CODE_IO_UNSPECIFIED"
        state.onRemoteKey(RemoteKey.Enter)
        state.onRemoteKey(RemoteKey.Up)
        state.onRemoteKey(RemoteKey.Enter)

        // A opens the play with what B started from, as old as it was: A's own record of
        // 44:00, saved since, is the newer one. Stamped now, B's nothing would have won.
        assertEquals(EngineStart.Opening(SavedPosition(0L, updatedAtMs = 1_000L)), starts.last())
    }

    @Test
    fun comingBackAfterTheStreamHadEndedGoesOnAsAfterAnyEnd() = runTest {
        val reports = mutableListOf<PlaybackReport>()
        val engines = mutableListOf<SlowToDecideEngine>()
        offered = listOf(torrent("a", 90).copy(bingeGroup = "relay-4k"), torrent("b", 40))
        val state = PlayerState(
            "series:fixture", 1, 1, 0, data(reports, accountPositionMs = 0L), nav, backgroundScope, deps = null,
            engines = { _, _, _, from, _, _ -> SlowToDecideEngine(from.positionMs).also { engines += it } },
            serverMissing = { false },
        )
        runCurrent()
        watchedTo(state, engines.single(), 65 * minute)
        // The episode has run to its end. Before the screen has acted on that, Home is pressed.
        engines.single().ended = true
        state.onStop()
        assertEquals("the stop settles the episode at its end", 65 * minute to 65 * minute, reports.last().let { it.positionMs to it.durationMs })

        state.onStart()
        runCurrent()
        assertEquals("the stream is not started over at its end", 1, engines.size)
        assertNull(state.failure)
        assertEquals("the next episode follows, as after any end", listOf("next s1 e2"), asked)
    }

    @Test
    fun comingBackToAStreamThatHadNotEndedStartsItOver() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        offered = listOf(torrent("a", 90))
        val state = PlayerState(
            "series:fixture", 1, 1, 0, data(mutableListOf(), accountPositionMs = 0L), nav, backgroundScope, deps = null,
            engines = { _, _, _, from, _, _ -> SlowToDecideEngine(from.positionMs).also { engines += it } },
            serverMissing = { false },
        )
        runCurrent()
        watchedTo(state, engines.single(), 44 * minute)
        state.onStop()
        state.onStart()
        assertEquals(2, engines.size)
        assertEquals(emptyList<String>(), asked)
    }

    private fun kotlinx.coroutines.test.TestScope.seriesEpisode(reports: MutableList<PlaybackReport>, engines: MutableList<SlowToDecideEngine>): PlayerState {
        offered = listOf(torrent("a", 90).copy(bingeGroup = "relay-4k"), torrent("b", 40))
        return PlayerState(
            "series:fixture", 1, 1, 0, data(reports, accountPositionMs = 0L), nav, backgroundScope, deps = null,
            engines = { _, _, _, from, _, _ -> SlowToDecideEngine(from.positionMs).also { engines += it } },
            serverMissing = { false },
        )
    }

    @Test
    fun aStreamLeftStandingAtItsMeasuredEndHadEndedThoughItsEngineHadNotSaidSo() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val state = seriesEpisode(mutableListOf(), engines)
        runCurrent()
        // Played to the last frame; the engine has not yet reported the end when Home is pressed.
        watchedTo(state, engines.single(), 65 * minute)
        assertEquals(false, engines.single().ended)
        state.onStop()
        state.onStart()
        runCurrent()
        assertEquals("not started over at its end", 1, engines.size)
        assertEquals(listOf("next s1 e2"), asked)
    }

    @Test
    fun aStreamWhoseEngineSaidItEndedHadEndedWhateverLengthWasMeasured() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val state = seriesEpisode(mutableListOf(), engines)
        runCurrent()
        // The engine reports the end. Its position stands short of the length it measured,
        // as it does for a file whose header says more than it holds.
        watchedTo(state, engines.single(), 64 * minute)
        engines.single().ended = true
        state.onStop()
        state.onStart()
        runCurrent()
        assertEquals(1, engines.size)
        assertEquals(listOf("next s1 e2"), asked)
    }

    @Test
    fun leavingAndComingBackWhileTheNextEpisodeIsLookedUpOpensItOnce() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val state = seriesEpisode(mutableListOf(), engines)
        runCurrent()
        watchedTo(state, engines.single(), 65 * minute)
        // The episode ends in front of the viewer, and the look-up of the next one begins.
        episodesGate = CompletableDeferred()
        engines.single().ended = true
        state.refresh()
        runCurrent()
        assertEquals(emptyList<String>(), asked)

        // Home, and back, before that look-up has answered.
        state.onStop()
        state.onStart()
        runCurrent()
        episodesGate!!.complete(Unit)
        runCurrent()
        assertEquals("one look-up, one next episode", listOf("next s1 e2"), asked)
        assertEquals(1, engines.size)
    }

    @Test
    fun theSourceThePlayerPicksAndTheOnesItTriesNextAreRankedForTheRuntime() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val started = mutableListOf<String>()
        // One hour. 40 GB is about 89 Mbit/s, over the cap, so that source is tried last although
        // its picture is the best and its size alone would pass; the two within the cap go by picture.
        // The play's own length, two hours here as an earlier source measured it, is not what counts:
        // the title page has no such length, and the two must choose alike.
        catalogMinutes = 60
        catalogRuntimeMs = 120 * minute
        fun sized(id: String, quality: String, size: String) = torrent(id, 90).copy(quality = quality, sizeBytes = parseSizeBytes(size))
        offered = listOf(sized("a", "4K", "40 GB"), sized("b", "1080p", "8 GB"), sized("c", "4K", "20 GB"))
        player(mutableListOf(), engines, started, backgroundScope)
        runCurrent()
        assertEquals(listOf("c@0"), started)
        advanceTimeBy(NO_PICTURE_MS + 1)
        advanceTimeBy(NO_PICTURE_MS + 1)
        assertEquals(listOf("c@0", "b@0", "a@0"), started)
    }

    @Test
    fun anEpisodeIsRankedByItsOwnRuntimeNotTheSeries() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val started = mutableListOf<String>()
        // The series says two hours, which would let the 40 GB source pass; this episode says one.
        catalogMinutes = 120
        episodeMinutes = 60
        fun sized(id: String, quality: String, size: String) = torrent(id, 90).copy(quality = quality, sizeBytes = parseSizeBytes(size))
        offered = listOf(sized("a", "4K", "40 GB"), sized("b", "1080p", "8 GB"), sized("c", "4K", "20 GB"))
        player(mutableListOf(), engines, started, backgroundScope)
        runCurrent()
        assertEquals(listOf("c@0"), started)
        advanceTimeBy(NO_PICTURE_MS + 1)
        advanceTimeBy(NO_PICTURE_MS + 1)
        assertEquals(listOf("c@0", "b@0", "a@0"), started)
    }

    @Test
    fun expiredSoleDirectUrlInvalidatesAndReResolvesOnFailureAndRetry() = runTest {
        var urlVersion = 1
        var invalidations = 0
        var refreshes = 0
        val startedUrls = mutableListOf<String>()
        val engines = mutableListOf<SlowToDecideEngine>()
        fun directOption(ver: Int) = SourceOption(
            "d$ver", "1080p", "", "", null, "Direct",
            stream = StreamSource.DirectHttp("https://cdn.invalid/movie.mp4?token=v$ver"),
        )
        val base = data(mutableListOf(), accountPositionMs = 0L)
        val titles = object : TitleRepository by base.titles {
            override suspend fun playback(titleId: String, season: Int?, episode: Int?) =
                base.titles.playback(titleId, season, episode)?.copy(sources = listOf(directOption(urlVersion)))
            override fun invalidateSources(titleId: String, season: Int?, episode: Int?) {
                invalidations++
            }
            override suspend fun refreshSources(titleId: String, season: Int?, episode: Int?): List<SourceOption> {
                refreshes++
                return listOf(directOption(urlVersion))
            }
        }
        val d = VelvetData(base.home, base.watchState, titles, base.search, base.playback, base.sourcePicks)
        val state = PlayerState(
            film.id, null, null, null, d, nav, backgroundScope, deps = null,
            engines = { _, stream, _, from, _, _ ->
                startedUrls += (stream as StreamSource.DirectHttp).url
                SlowToDecideEngine(from.positionMs).also { engines += it }
            },
            serverMissing = { false },
        )
        runCurrent()
        assertEquals(listOf("https://cdn.invalid/movie.mp4?token=v1"), startedUrls)

        // Addon now serves a fresh token; the cached v1 URL fails with HTTP 403/410.
        urlVersion = 2
        engines.last().error = "ERROR_CODE_IO_BAD_HTTP_STATUS: 403"
        advanceTimeBy(WATCH_STEP_MS + 1)
        runCurrent()

        assertEquals("cached stream list was invalidated", 1, invalidations)
        assertEquals("addon was asked for fresh streams", 1, refreshes)
        assertEquals(
            listOf("https://cdn.invalid/movie.mp4?token=v1", "https://cdn.invalid/movie.mp4?token=v2"),
            startedUrls,
        )

        // If v2 also fails (no second auto-refresh), viewer pressing retry re-resolves v3 from the addon.
        urlVersion = 3
        engines.last().error = "ERROR_CODE_IO_BAD_HTTP_STATUS: 410"
        advanceTimeBy(WATCH_STEP_MS + 1)
        runCurrent()
        assertTrue("failure screen opened after auto-refresh also failed", state.failure != null)
        // Source menu is open on source 0; OK retries it with fresh v3 URL.
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertEquals(2, refreshes)
        assertEquals("https://cdn.invalid/movie.mp4?token=v3", startedUrls.last())
    }

    @Test
    fun homeDuringInFlightDirectUrlRefreshDoesNotStartBehindLauncherOrDoubleStart() = runTest {
        var urlVersion = 1
        var refreshGate = CompletableDeferred<Unit>()
        val startedUrls = mutableListOf<String>()
        val engines = mutableListOf<SlowToDecideEngine>()
        fun directOption(ver: Int) = SourceOption(
            "d$ver", "1080p", "", "", null, "Direct",
            stream = StreamSource.DirectHttp("https://cdn.invalid/movie.mp4?token=v$ver"),
        )
        val base = data(mutableListOf(), accountPositionMs = 0L)
        val titles = object : TitleRepository by base.titles {
            override suspend fun playback(titleId: String, season: Int?, episode: Int?) =
                base.titles.playback(titleId, season, episode)?.copy(sources = listOf(directOption(urlVersion)))
            override suspend fun refreshSources(titleId: String, season: Int?, episode: Int?): List<SourceOption> {
                refreshGate.await()
                return listOf(directOption(urlVersion))
            }
        }
        val d = VelvetData(base.home, base.watchState, titles, base.search, base.playback, base.sourcePicks)
        val state = PlayerState(
            film.id, null, null, null, d, nav, backgroundScope, deps = null,
            engines = { _, stream, _, from, _, _ ->
                startedUrls += (stream as StreamSource.DirectHttp).url
                SlowToDecideEngine(from.positionMs).also { engines += it }
            },
            serverMissing = { false },
        )
        runCurrent()
        assertEquals(listOf("https://cdn.invalid/movie.mp4?token=v1"), startedUrls)

        // Direct source fails and starts an async refresh; viewer presses Home before it completes.
        urlVersion = 2
        engines.last().error = "ERROR_CODE_IO_BAD_HTTP_STATUS: 403"
        advanceTimeBy(WATCH_STEP_MS + 1)
        runCurrent()
        state.onStop()
        refreshGate.complete(Unit)
        runCurrent()

        assertEquals("nothing starts behind the launcher while stopped", 1, startedUrls.size)
        assertEquals(1, engines.size)

        // Returning to the app runs a single refresh and starts one fresh engine (never two).
        refreshGate = CompletableDeferred<Unit>().apply { complete(Unit) }
        state.onStart()
        runCurrent()
        assertEquals(
            listOf("https://cdn.invalid/movie.mp4?token=v1", "https://cdn.invalid/movie.mp4?token=v2"),
            startedUrls,
        )
        assertEquals(2, engines.size)
    }

    @Test
    fun manualRetryAfterAutoRefreshReturnedSameExpiredUrlQueriesAddonAgainAndEvictsCache() = runTest {
        var urlVersion = 1
        var refreshes = 0
        var invalidations = 0
        val startedUrls = mutableListOf<String>()
        val engines = mutableListOf<SlowToDecideEngine>()
        fun directOption(ver: Int) = SourceOption(
            "d$ver", "1080p", "", "", null, "Direct",
            stream = StreamSource.DirectHttp("https://cdn.invalid/movie.mp4?token=v$ver"),
        )
        val base = data(mutableListOf(), accountPositionMs = 0L)
        val titles = object : TitleRepository by base.titles {
            override suspend fun playback(titleId: String, season: Int?, episode: Int?) =
                base.titles.playback(titleId, season, episode)?.copy(sources = listOf(directOption(urlVersion)))
            override fun invalidateSources(titleId: String, season: Int?, episode: Int?) {
                invalidations++
            }
            override suspend fun refreshSources(titleId: String, season: Int?, episode: Int?): List<SourceOption> {
                refreshes++
                return listOf(directOption(urlVersion))
            }
        }
        val d = VelvetData(base.home, base.watchState, titles, base.search, base.playback, base.sourcePicks)
        val state = PlayerState(
            film.id, null, null, null, d, nav, backgroundScope, deps = null,
            engines = { _, stream, _, from, _, _ ->
                startedUrls += (stream as StreamSource.DirectHttp).url
                SlowToDecideEngine(from.positionMs).also { engines += it }
            },
            serverMissing = { false },
        )
        runCurrent()

        // v1 fails; automatic refresh still gets v1 back.
        engines.last().error = "ERROR_CODE_IO_BAD_HTTP_STATUS: 403"
        advanceTimeBy(WATCH_STEP_MS + 1)
        runCurrent()

        assertEquals(1, refreshes)
        assertTrue("auto-refresh stops on same failing URL", state.failure != null)
        assertEquals("did not loop on v1", listOf("https://cdn.invalid/movie.mp4?token=v1"), startedUrls)
        assertTrue("same failing URL was evicted from cache instead of staying cached", invalidations >= 2)

        // Addon later rotates to v2; pressing OK on the failure screen must ask the addon again.
        urlVersion = 2
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()

        assertEquals("manual retry re-queried the addon", 2, refreshes)
        assertEquals(
            listOf("https://cdn.invalid/movie.mp4?token=v1", "https://cdn.invalid/movie.mp4?token=v2"),
            startedUrls,
        )
    }

    @Test
    fun directUrlRefreshMatchesStableIdentityAfterReorderAndFallsBackToRankingWhenMissing() = runTest {
        val startedUrls = mutableListOf<String>()
        val engines = mutableListOf<SlowToDecideEngine>()
        val harborOld = SourceOption(
            "s0", "1080p", "", "AAC", 2_000_000_000L, "Harbor",
            stream = StreamSource.DirectHttp("https://cdn.invalid/harbor.mp4?token=v1"),
            bingeGroup = "harbor-1080",
            refreshKey = "stable-harbor",
        )
        val otherInserted = SourceOption(
            "s0", "4K", "HDR10", "TrueHD", 20_000_000_000L, "Other",
            stream = StreamSource.DirectHttp("https://cdn.invalid/other.mp4?token=x1"),
            bingeGroup = "other-4k",
            refreshKey = "stable-other",
        )
        val harborFresh = harborOld.copy(
            id = "s1",
            stream = StreamSource.DirectHttp("https://cdn.invalid/harbor.mp4?token=v2"),
        )
        val low720 = SourceOption(
            "s0", "720p", "", "AAC", 800_000_000L, "Harbor",
            stream = StreamSource.DirectHttp("https://cdn.invalid/low.mp4"),
            bingeGroup = "harbor-1080",
            refreshKey = "stable-harbor-low",
        )
        val best4k = SourceOption(
            "s1", "4K", "HDR10", "E-AC-3 5.1", 12_000_000_000L, "FallbackBest",
            stream = StreamSource.DirectHttp("https://cdn.invalid/best4k.mp4"),
            refreshKey = "stable-best",
        )
        var refreshedList = listOf(otherInserted, harborFresh)
        val base = data(mutableListOf(), accountPositionMs = 0L)
        val titles = object : TitleRepository by base.titles {
            override suspend fun playback(titleId: String, season: Int?, episode: Int?) =
                base.titles.playback(titleId, season, episode)?.copy(sources = listOf(harborOld))
            override suspend fun refreshSources(titleId: String, season: Int?, episode: Int?): List<SourceOption> = refreshedList
        }
        val d = VelvetData(base.home, base.watchState, titles, base.search, base.playback, base.sourcePicks)
        val state = PlayerState(
            film.id, null, null, null, d, nav, backgroundScope, deps = null,
            engines = { _, stream, _, from, _, _ ->
                startedUrls += (stream as StreamSource.DirectHttp).url
                SlowToDecideEngine(from.positionMs).also { engines += it }
            },
            serverMissing = { false },
        )
        runCurrent()
        assertEquals(listOf("https://cdn.invalid/harbor.mp4?token=v1"), startedUrls)

        // Addon inserted another source at index 0 and rotated Harbor's token at index 1.
        engines.last().error = "ERROR_CODE_IO_BAD_HTTP_STATUS: 403"
        advanceTimeBy(WATCH_STEP_MS + 1)
        runCurrent()
        assertEquals(
            "matched Harbor by stable identity instead of blind index 0",
            "https://cdn.invalid/harbor.mp4?token=v2",
            startedUrls.last(),
        )

        // Both refreshed sources fail -> failure screen opens; on manual retry neither old source exists,
        // so refresh falls back to ranking (best4k at index 1), not blind index 0.
        refreshedList = listOf(low720, best4k)
        engines.last().error = "ERROR_CODE_IO_BAD_HTTP_STATUS: 410"
        advanceTimeBy(WATCH_STEP_MS + 1)
        runCurrent()
        assertEquals("https://cdn.invalid/other.mp4?token=x1", startedUrls.last())
        engines.last().error = "ERROR_CODE_IO_BAD_HTTP_STATUS: 410"
        advanceTimeBy(WATCH_STEP_MS + 1)
        runCurrent()
        assertTrue(state.failure != null)
        // Confirming the failed source in the menu re-queries the addon and falls back to ranking.
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertEquals(
            "fell back to ranked best source instead of blind index 0",
            "https://cdn.invalid/best4k.mp4",
            startedUrls.last(),
        )
    }

    @Test
    fun initialSourceFromDetailsResolvesByStableIdentityAgainstFreshReorderedList() = runTest {
        val startedUrls = mutableListOf<String>()
        val harborV1 = SourceOption(
            "s0", "1080p", "", "AAC", 2_000_000_000L, "Harbor",
            stream = StreamSource.DirectHttp("https://cdn.invalid/harbor.mp4?token=expired"),
            bingeGroup = "harbor-1080",
            refreshKey = "stable-harbor",
        )
        val inserted720 = SourceOption(
            "s0", "720p", "", "AAC", 800_000_000L, "Harbor",
            stream = StreamSource.DirectHttp("https://cdn.invalid/720.mp4"),
            bingeGroup = "harbor-1080",
            refreshKey = "stable-harbor-720",
        )
        val harborV2 = harborV1.copy(
            id = "s1",
            stream = StreamSource.DirectHttp("https://cdn.invalid/harbor.mp4?token=fresh"),
        )
        val best4k = SourceOption(
            "s1", "4K", "HDR10", "E-AC-3 5.1", 12_000_000_000L, "Best",
            stream = StreamSource.DirectHttp("https://cdn.invalid/best4k.mp4"),
            refreshKey = "stable-best4k",
        )
        offered = listOf(inserted720, harborV2)
        PlayerState(
            film.id, null, null, null, data(mutableListOf(), accountPositionMs = 0L), nav, backgroundScope, deps = null,
            engines = { _, stream, _, from, _, _ ->
                startedUrls += (stream as StreamSource.DirectHttp).url
                SlowToDecideEngine(from.positionMs)
            },
            serverMissing = { false },
            sourceChosenByViewer = true,
            initialSource = harborV1,
        )
        runCurrent()
        assertEquals(listOf("https://cdn.invalid/harbor.mp4?token=fresh"), startedUrls)

        // When harborV1 is gone, ranking chooses best4k (index 1) ahead of same-group 720p (index 0).
        offered = listOf(inserted720, best4k)
        PlayerState(
            film.id, null, null, null, data(mutableListOf(), accountPositionMs = 0L), nav, backgroundScope, deps = null,
            engines = { _, stream, _, from, _, _ ->
                startedUrls += (stream as StreamSource.DirectHttp).url
                SlowToDecideEngine(from.positionMs)
            },
            serverMissing = { false },
            sourceChosenByViewer = true,
            initialSource = harborV1,
        )
        runCurrent()
        assertEquals(listOf("https://cdn.invalid/harbor.mp4?token=fresh", "https://cdn.invalid/best4k.mp4"), startedUrls)

        // Unchanged list with two identical-metadata direct streams (distinct URLs): picking the second starts its own URL.
        val mirror1 = harborV1.copy(id = "s0", stream = StreamSource.DirectHttp("https://cdn.invalid/mirror1.mp4?token=v1"))
        val mirror2 = harborV1.copy(id = "s1", stream = StreamSource.DirectHttp("https://cdn.invalid/mirror2.mp4?token=v1"))
        offered = listOf(mirror1, mirror2)
        PlayerState(
            film.id, null, null, null, data(mutableListOf(), accountPositionMs = 0L), nav, backgroundScope, deps = null,
            engines = { _, stream, _, from, _, _ ->
                startedUrls += (stream as StreamSource.DirectHttp).url
                SlowToDecideEngine(from.positionMs)
            },
            serverMissing = { false },
            sourceChosenByViewer = true,
            initialSource = mirror2,
        )
        runCurrent()
        assertEquals("https://cdn.invalid/mirror2.mp4?token=v1", startedUrls.last())
    }

    @Test
    fun rotatedSecondMirrorWithUnchangedFirstMirrorResolvesSecondMirrorOnLaunchAndRefresh() = runTest {
        val mirror1 = SourceOption(
            "s0", "1080p", "", "AAC", 2_000_000_000L, "Harbor",
            stream = StreamSource.DirectHttp("https://cdn.invalid/mirror1.mp4?token=v1"),
            bingeGroup = "harbor-1080",
            refreshKey = "harbor-key",
        )
        val mirror2V1 = mirror1.copy(id = "s1", stream = StreamSource.DirectHttp("https://cdn.invalid/mirror2.mp4?token=v1"))
        val mirror2V2 = mirror1.copy(id = "s1", stream = StreamSource.DirectHttp("https://cdn.invalid/mirror2.mp4?token=v2"))
        val mirror2V3 = mirror1.copy(id = "s1", stream = StreamSource.DirectHttp("https://cdn.invalid/mirror2.mp4?token=v3"))

        // 1. Launch from Details where mirror2 rotated before playback loaded, while mirror1 stayed unchanged.
        val startedUrls = mutableListOf<String>()
        var activeEngine: SlowToDecideEngine? = null
        offered = listOf(mirror1, mirror2V2)
        val base = data(mutableListOf(), accountPositionMs = 0L)
        val titles = object : TitleRepository by base.titles {
            override suspend fun refreshSources(titleId: String, season: Int?, episode: Int?): List<SourceOption> {
                val refreshed = listOf(mirror1, mirror2V3)
                offered = refreshed
                return refreshed
            }
        }
        val d = VelvetData(base.home, base.watchState, titles, base.search, base.playback, base.sourcePicks)
        val state = PlayerState(
            film.id, null, null, null, d, nav, backgroundScope, deps = null,
            engines = { _, stream, _, from, _, _ ->
                startedUrls += (stream as StreamSource.DirectHttp).url
                SlowToDecideEngine(from.positionMs).also { activeEngine = it }
            },
            serverMissing = { false },
            sourceChosenByViewer = true,
            initialSource = mirror2V1,
            initialSources = listOf(mirror1, mirror2V1),
        )
        runCurrent()
        assertEquals("launch excludes unchanged mirror1 and picks rotated mirror2", 1, state.sourceIndex)
        assertEquals(listOf("https://cdn.invalid/mirror2.mp4?token=v2"), startedUrls)

        // 2. Direct failure on viewer-chosen mirror2V2 opens the source sheet; re-picking mirror2
        // triggers a refresh where only mirror2 rotates to v3 while mirror1 stays unchanged.
        activeEngine!!.error = "ERROR_CODE_IO_BAD_HTTP_STATUS: 403"
        advanceTimeBy(WATCH_STEP_MS + 1)
        runCurrent()
        assertTrue(state.failure != null)
        state.onRemoteKey(RemoteKey.Enter) // open source list focused on failed mirror2 (index 1)
        state.onRemoteKey(RemoteKey.Enter) // re-pick failed mirror2 -> refreshFailedDirectSource
        runCurrent()
        assertEquals("refresh excludes unchanged mirror1 and picks rotated mirror2", 1, state.sourceIndex)
        assertEquals(
            listOf("https://cdn.invalid/mirror2.mp4?token=v2", "https://cdn.invalid/mirror2.mp4?token=v3"),
            startedUrls,
        )
    }

    @Test
    fun releasingPlayerDuringSuspendedPlaybackLookupNeverConstructsAnEngine() = runTest {
        val gate = CompletableDeferred<Unit>()
        var enginesBuilt = 0
        val base = data(mutableListOf(), accountPositionMs = 0L)
        val titles = object : TitleRepository by base.titles {
            override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem? {
                // Simulate a lookup that finishes right across cancellation (non-cancellable return).
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { gate.await() }
                return base.titles.playback(titleId, season, episode)
            }
        }
        val d = VelvetData(base.home, base.watchState, titles, base.search, base.playback, base.sourcePicks)
        val state = PlayerState(
            film.id, null, null, 0, d, nav, backgroundScope, deps = null,
            engines = { _, _, _, from, _, _ ->
                enginesBuilt++
                SlowToDecideEngine(from.positionMs)
            },
            serverMissing = { false },
        )
        runCurrent()
        state.release()
        gate.complete(Unit)
        runCurrent()
        assertEquals("cancelled/released start must never construct an engine", 0, enginesBuilt)
    }

    @Test
    fun midPlaybackFatalErrorOnAutoChosenSourceMovesToNextWorkingSourceAndShowsHud() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val started = mutableListOf<String>()
        offered = listOf(torrent("a", 90), torrent("b", 40))
        val state = player(mutableListOf(), engines, started, backgroundScope)
        runCurrent()
        // Source A plays long enough for the HUD to auto-hide, then fails mid-stream.
        engines.single().decided.complete(0L)
        engines.single().pictureShown = true
        engines.single().nowMs = 12_000L
        advanceTimeBy(HUD_HIDE_MS + 1)
        assertEquals("HUD hid during playback", false, state.hudVisible)

        engines.single().error = "ERROR_CODE_IO_UNSPECIFIED: IllegalStateException"
        advanceTimeBy(WATCH_STEP_MS + 1)

        assertEquals("automatically moved to next ranked source carrying playback position", listOf("a@0", "b@12000"), started)
        assertEquals(1, state.sourceIndex)
        assertNull("no error screen left up after fallback started", state.failure)
        assertTrue("HUD is visible while the fallback source buffers", state.hudVisible)
    }

    @Test
    fun choosingAnotherSourceFromMidPlaybackErrorFocusesAlternativeAndShowsLoadingHud() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val started = mutableListOf<String>()
        offered = listOf(torrent("a", 90), torrent("b", 40))
        val state = player(mutableListOf(), engines, started, backgroundScope, sourceIndex = 0, chosen = true)
        runCurrent()
        // Viewer-chosen source A plays, HUD hides, then A fails mid-stream.
        engines.single().decided.complete(0L)
        engines.single().pictureShown = true
        engines.single().nowMs = 18_000L
        advanceTimeBy(HUD_HIDE_MS + 1)
        assertEquals(false, state.hudVisible)

        engines.single().error = "ERROR_CODE_IO_UNSPECIFIED: IllegalStateException"
        assertTrue(state.failure != null)

        // Pressing OK on "Choose another source" opens the source list focused on the alternative, not the failed source.
        state.onRemoteKey(RemoteKey.Enter)
        assertTrue("source list opened from error screen", state.menu.isOpen)
        assertEquals("focus starts on the best untried alternative rather than the failed source", 1, state.focus.index)
        assertEquals("checkmark remains on the current failed source", 0, state.menu.menu!!.selected)

        // Back closes the picker; Back again leaves the player.
        assertTrue(state.onRemoteKey(RemoteKey.Back))
        assertEquals(false, state.menu.isOpen)
        assertEquals(false, state.onRemoteKey(RemoteKey.Back))

        // Re-opening and confirming starts source B with HUD visible (not a blank black screen).
        state.onRemoteKey(RemoteKey.Enter)
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(listOf("a@0", "b@18000"), started)
        assertEquals(1, state.sourceIndex)
        assertNull(state.failure)
        assertTrue("loading HUD is shown while the newly picked source buffers", state.hudVisible)
    }

    @Test
    fun firstFrameDuringSuspendedTorrentProgressKeepsWatchingForLaterFatalError() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val started = mutableListOf<String>()
        val secondReadGate = CompletableDeferred<TorrentProgress?>()
        var progressReads = 0
        offered = listOf(torrent("a", 90), torrent("b", 40))
        val state = player(
            mutableListOf(), engines, started, backgroundScope,
            progress = {
                progressReads++
                if (progressReads == 1) TorrentProgress(1, 100L) else secondReadGate.await()
            },
        )
        runCurrent()
        // Reach the 20 s second progress read and suspend inside it.
        advanceTimeBy(NO_PICTURE_MS)
        runCurrent()
        assertEquals(2, progressReads)

        // First frame arrives while the stats read is still in flight; then stats returns 0 progress.
        engines.single().decided.complete(0L)
        engines.single().pictureShown = true
        engines.single().nowMs = 25_000L
        secondReadGate.complete(TorrentProgress(0, 100L))
        runCurrent()

        // No fallback yet, and no further progress reads after first frame.
        advanceTimeBy(2 * PROGRESS_STEP_MS)
        assertEquals(listOf("a@0"), started)
        assertEquals("no further stats reads after picture appeared", 2, progressReads)

        // A later mid-playback fatal error still triggers automatic fallback.
        engines.single().error = "ERROR_CODE_IO_UNSPECIFIED: IllegalStateException"
        advanceTimeBy(WATCH_STEP_MS + 1)
        assertEquals(listOf("a@0", "b@25000"), started)
        assertEquals(1, state.sourceIndex)
        assertEquals("no extra stats reads triggered by the error on source A", 2, progressReads)
    }

    @Test
    fun exhaustingAutoFallbackAfterMidPlaybackPreservesPositionForManualRetry() = runTest {
        val engines = mutableListOf<SlowToDecideEngine>()
        val starts = mutableListOf<EngineStart>()
        offered = listOf(torrent("a", 90))
        val state = PlayerState(
            film.id, null, null, null, data(mutableListOf(), accountPositionMs = 0L), nav, backgroundScope, deps = null,
            engines = { _, _, _, from, _, _ -> starts += from; SlowToDecideEngine(from.positionMs).also { engines += it } },
            serverMissing = { false },
        )
        runCurrent()
        engines.single().decided.complete(0L)
        engines.single().pictureShown = true
        engines.single().nowMs = 12 * minute
        advanceTimeBy(HUD_HIDE_MS + 1)

        // Single source fails mid-playback -> giveUpOnSources releases engine, preserves 12 min position, opens picker.
        engines.single().error = "ERROR_CODE_IO_UNSPECIFIED: IllegalStateException"
        advanceTimeBy(WATCH_STEP_MS + 1)
        assertNull(state.engine)
        assertTrue("copy reflects mid-playback stop rather than never starting", state.failure?.contains("Playback stopped") == true)
        assertTrue(state.menu.isOpen)

        // Viewer confirms retry in picker: next engine resumes at 12 minutes, not 0.
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(2, starts.size)
        assertEquals(EngineStart.Continuing(12 * minute), starts.last())
    }
}
