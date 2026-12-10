package com.velvet.feature.player

import com.velvet.core.model.StreamSource
import com.velvet.core.model.skip.ContainerChapter
import com.velvet.core.model.tracks.PlayerTracks
import com.velvet.core.model.tracks.TrackRef
import com.velvet.feature.api.CastInfo
import com.velvet.feature.api.CastPerson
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
import com.velvet.feature.api.TitleRepository
import com.velvet.feature.api.TitleWatch
import com.velvet.feature.api.VelvetData
import com.velvet.feature.api.WatchStateRepository
import com.velvet.feature.api.WriteOutcome
import com.velvet.ui.KeyTarget
import com.velvet.ui.RemoteKey
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pause cast overlay's three states, driven through the real [PlayerState] and its remote keys. */
@OptIn(ExperimentalCoroutinesApi::class)
class PlayerCastOverlayTest {

    private class Engine : PlayerEngine {
        override var playing: Boolean = true
        override val ended: Boolean = false
        override val durationMs: Long = 3_600_000L
        override val measuredDurationMs: Long = 3_600_000L
        override val startMeasuredMs: Long = 0L
        override val startRecordAtMs: Long = 0L
        override val decodingToPcm: Boolean? = null
        override val buffering: Boolean = false
        override val hasPlayed: Boolean = true
        override val endsOnStop: Boolean = false
        override val error: String? = null
        override val video: VideoOutput? = null
        override val tracks: PlayerTracks = PlayerTracks()
        override val chapters: List<ContainerChapter> = emptyList()
        override suspend fun awaitStart(): Long = 0L
        override fun bufferedMs(): Long? = null
        override fun positionMs(): Long = 60_000L
        override fun togglePlay() { playing = !playing }
        override fun seekTo(positionMs: Long) = Unit
        override fun setSubtitlesEnabled(enabled: Boolean) = Unit
        override fun selectAudioTrack(ref: TrackRef) = Unit
        override fun onStop() = Unit
        override fun release() = Unit
    }

    private val item = PlaybackItem(
        title = Title("series:tt0000001", "Fixture Show", TitleKind.Series),
        episode = Episode(1, 3, "Episode 3"),
        durationMs = 3_600_000L,
        startPositionMs = 0L,
        sources = listOf(SourceOption("s0", "1080p", "SDR", "AAC", null, "AddonA", stream = StreamSource.DirectHttp("https://media.invalid/a.mkv"))),
        audioTracks = emptyList(), subtitleTracks = emptyList(), skipSegments = emptyList(),
    )

    private val credited = CastInfo.Credited(
        listOf(
            CastPerson("Ines Vey", "The Surveyor", "https://images.invalid/p1.jpg"),
            CastPerson("Tobias Brandt", "Harbour Master", null),
            CastPerson("Mara Solano", "Ferry Captain", "https://images.invalid/p3.jpg", guestStar = true),
        ),
    )
    private val namesOnly = CastInfo.NamesOnly(listOf("Jonah Hale", "Selin Duret"))

    private class Recorder {
        val reports = mutableListOf<PlaybackReport>()
        val notAvailable = mutableListOf<String>()
        val castQueries = mutableListOf<Triple<String, Int?, Int?>>()
    }

    private fun TestScope.player(cast: CastInfo?, engine: Engine, rec: Recorder): PlayerState {
        val data = VelvetData(
            home = object : HomeRepository {
                override val featured: Flow<List<Title>> = emptyFlow()
                override fun rows(section: Section): Flow<List<HomeRow>> = emptyFlow()
            },
            watchState = object : WatchStateRepository {
                override val watchlist: StateFlow<Set<String>> = MutableStateFlow(emptySet())
                override val watched: StateFlow<Set<String>> = MutableStateFlow(emptySet())
                override suspend fun setOnWatchlist(titleId: String, on: Boolean) = WriteOutcome.Saved
                override suspend fun setWatched(titleId: String, watched: Boolean) = WriteOutcome.Saved
            },
            titles = object : TitleRepository {
                override suspend fun details(titleId: String): TitleDetails? = null
                override suspend fun episodes(titleId: String, season: Int): List<Episode> = emptyList()
                override suspend fun sources(titleId: String, season: Int?, episode: Int?): List<SourceOption> = item.sources
                override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem = item
                override fun watch(titleId: String): Flow<TitleWatch> = flowOf(TitleWatch())
                override suspend fun cast(titleId: String, season: Int?, episode: Int?): CastInfo? {
                    rec.castQueries += Triple(titleId, season, episode); return cast
                }
            },
            search = object : SearchRepository {
                override suspend fun trending() = SearchResults("", emptyList(), emptyList())
                override fun search(query: String) = flowOf(SearchResults(query, emptyList(), emptyList()))
            },
            playback = PlaybackReporter { rec.reports += it },
        )
        val nav = object : PlayerNavigator {
            override fun close(screen: KeyTarget) = Unit
            override fun message(text: String) = Unit
            override fun playNext(titleId: String, season: Int, episode: Int, sourceIndex: Int) = Unit
            override fun notAvailable(what: String) { rec.notAvailable += what }
        }
        return PlayerState(
            titleId = item.title.id, season = 1, episode = 3, initialSourceIndex = 0, data = data, nav = nav,
            scope = backgroundScope, deps = null, engines = { _, _, _, _, _, _ -> engine },
        )
    }

    /** From the timeline: Up to the options row, then Right to the button at [index]. */
    private fun PlayerState.focusOption(index: Int) {
        onRemoteKey(RemoteKey.Up)
        repeat(index) { onRemoteKey(RemoteKey.Right) }
    }

    @Test
    fun creditedCastOpensPausedOverlayWalksPeopleAndBackReturnsToPlayer() = runTest {
        val engine = Engine(); val rec = Recorder()
        val state = player(credited, engine, rec)
        runCurrent()
        assertEquals("the episode's own cast is requested", listOf(Triple("series:tt0000001", 1, 3)), rec.castQueries)
        assertEquals(credited, state.cast)

        state.focusOption(CAST_OPTION)
        assertEquals(OPTIONS to CAST_OPTION, state.focus.zoneId to state.focus.index)
        state.onRemoteKey(RemoteKey.Enter)

        assertTrue(state.castOpen)
        assertFalse("opening the overlay pauses playback", engine.playing)
        assertEquals(PlaybackMoment.Paused, rec.reports.last().moment)
        assertEquals(CAST to 0, state.focus.zoneId to state.focus.index)
        repeat(5) { state.onRemoteKey(RemoteKey.Right) }
        assertEquals("focus stops on the last person", CAST to 2, state.focus.zoneId to state.focus.index)
        state.onRemoteKey(RemoteKey.Down); state.onRemoteKey(RemoteKey.Up)
        assertEquals("the overlay traps focus", CAST, state.focus.zoneId)

        assertTrue(state.onRemoteKey(RemoteKey.Back))
        assertFalse(state.castOpen)
        assertTrue(state.hudVisible)
        assertEquals("Back returns to the Cast button", OPTIONS to CAST_OPTION, state.focus.zoneId to state.focus.index)
        assertFalse("playback stays paused after closing", engine.playing)
        assertTrue(rec.notAvailable.isEmpty())
        state.release()
    }

    @Test
    fun namesOnlyCastOpensTheSameOverlayWithNames() = runTest {
        val engine = Engine(); val rec = Recorder()
        val state = player(namesOnly, engine, rec)
        runCurrent()
        state.focusOption(CAST_OPTION)
        state.onRemoteKey(RemoteKey.Enter)
        assertTrue(state.castOpen)
        assertFalse(engine.playing)
        state.onRemoteKey(RemoteKey.Right)
        assertEquals(CAST to 1, state.focus.zoneId to state.focus.index)
        state.onRemoteKey(RemoteKey.Right)
        assertEquals("two names, two stops", CAST to 1, state.focus.zoneId to state.focus.index)
        state.onRemoteKey(RemoteKey.Back)
        assertFalse(state.castOpen)
        state.release()
    }

    @Test
    fun playKeyInsideTheOverlayClosesItAndResumes() = runTest {
        val engine = Engine(); val rec = Recorder()
        val state = player(credited, engine, rec)
        runCurrent()
        state.focusOption(CAST_OPTION)
        state.onRemoteKey(RemoteKey.Enter)
        assertFalse(engine.playing)
        state.onRemoteKey(RemoteKey.PlayPause)
        assertFalse(state.castOpen)
        assertTrue(engine.playing)
        assertEquals(PlaybackMoment.Resumed, rec.reports.last().moment)
        state.release()
    }

    @Test
    fun seekKeysAndLeavingThePlayerCloseTheOverlay() = runTest {
        val engine = Engine(); val rec = Recorder()
        val state = player(credited, engine, rec)
        runCurrent()
        state.focusOption(CAST_OPTION)
        state.onRemoteKey(RemoteKey.Enter)
        state.onRemoteKey(RemoteKey.FastForward)
        assertFalse("fast-forward closes the overlay", state.castOpen)
        assertEquals("and focus is back on the HUD", OPTIONS to CAST_OPTION, state.focus.zoneId to state.focus.index)

        state.onRemoteKey(RemoteKey.Enter)
        assertTrue(state.castOpen)
        state.onStop()
        assertFalse("leaving the player closes the overlay", state.castOpen)
        assertNull("and releases the focus trap", state.focus.trap)
        state.release()
    }

    @Test
    fun noCastMetadataHidesTheCastAction() = runTest {
        for (cast in listOf(null, CastInfo.NamesOnly(emptyList()), CastInfo.Credited(emptyList()))) {
            val engine = Engine(); val rec = Recorder()
            val state = player(cast, engine, rec)
            runCurrent()
            assertNull("empty cast counts as none: $cast", state.cast)
            state.focusOption(CAST_OPTION)
            assertEquals("the options row ends at Source", OPTIONS to 2, state.focus.zoneId to state.focus.index)
            state.onRemoteKey(RemoteKey.Enter) // opens Source, never a cast overlay
            assertFalse(state.castOpen)
            assertTrue(engine.playing)
            assertTrue("no 'not available' stub for Cast", rec.notAvailable.none { it == "Cast" })
            state.release()
        }
    }
}
