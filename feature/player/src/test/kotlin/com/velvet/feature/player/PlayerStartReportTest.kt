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
        override val playing = true
        override var ended = false
        override val durationMs = 7_200_000L
        override val decodingToPcm: Boolean? = null
        override val buffering = false
        override val hasPlayed get() = pictureShown
        override val endsOnStop = true
        override val error: String? = null
        override val video: VideoOutput? = null
        override suspend fun awaitStart(): Long = decided.await()
        override fun bufferedMs(): Long? = null
        override fun positionMs(): Long = nowMs ?: if (decided.isCompleted) decided.getCompleted() else askedMs
        override fun togglePlay() = Unit
        override fun seekTo(positionMs: Long) = Unit
        override fun setSubtitlesEnabled(enabled: Boolean) = Unit
        override fun onStop() = Unit
        override fun release() {
            released = true
        }
    }

    private val film = Title("movie:fixture", "Fixture", TitleKind.Movie)

    /** When set, the lookup of a season's episodes waits here, as a slow addon makes it. */
    private var episodesGate: CompletableDeferred<Unit>? = null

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
                listOf(SourceOption("n0", "4K", "", "", "", "Relay", bingeGroup = "relay-4k"))
            override fun watch(titleId: String): Flow<TitleWatch> = flowOf(TitleWatch())
            override suspend fun playback(titleId: String, season: Int?, episode: Int?) = PlaybackItem(
                title = film, episode = null, durationMs = 7_200_000L, startPositionMs = accountPositionMs, startPositionAtMs = 1_000L,
                sources = offered ?: listOf(
                    SourceOption("s0", "4K", "", "", "", "Relay", bingeGroup = "relay-4k"),
                    // Plays through the streaming server.
                    SourceOption("s1", "1080p", "", "", "", "Relay", stream = StreamSource.RemoteTorrent(infoHash = "a".repeat(40), fileIdx = 0)),
                ), audioTracks = emptyList(), subtitleTracks = emptyList(), skipSegments = emptyList(),
            )
        },
        search = object : SearchRepository {
            override suspend fun trending() = SearchResults("", emptyList(), emptyList())
            override suspend fun search(query: String) = SearchResults(query, emptyList(), emptyList())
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
        id, "1080p", "", "", "", "Relay", stream = StreamSource.RemoteTorrent(infoHash = id.first().toString().repeat(40), fileIdx = 0), seeders = seeders,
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
            SourceOption("h", "1080p", "", "", "", "Harbor", stream = StreamSource.DirectHttp(url = "https://example.invalid/file")),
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
}
