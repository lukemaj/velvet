package com.velvet.tv.app

import com.velvet.core.storage.PlaybackResumeDao
import com.velvet.feature.player.reportsPlayer
import com.velvet.core.storage.PlaybackResumeStore
import com.velvet.core.model.PlaybackResumeRecord
import com.velvet.feature.player.resumeKey
import com.velvet.feature.player.EngineStart
import com.velvet.core.storage.PlaybackResumeEntity
import android.content.Context
import android.view.SurfaceView
import androidx.media3.common.Player
import androidx.media3.ui.SubtitleView
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.StreamSource
import com.velvet.core.storage.VelvetDatabase
import com.velvet.feature.player.ControllerEngine
import com.velvet.feature.player.PlaybackDeps
import com.velvet.feature.player.SavedPosition
import com.velvet.feature.player.StreamController
import com.velvet.player.PlaybackRequest
import com.velvet.player.PlayerUiState
import com.velvet.tv.app.data.TemporaryResumeRows
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** When the real engine says a picture was shown, with the player underneath it stood in for. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ControllerEngineTest {
    private class Stub : StreamController {
        override val uiState = MutableStateFlow(PlayerUiState())
        val requests = mutableListOf<PlaybackRequest>()
        override fun start(request: PlaybackRequest) {
            requests += request
        }
        override fun togglePlayPause() = Unit
        /** The controller has built its player. Until then it is resolving the stream's address. */
        var built = false
        override val hasPlayer: Boolean get() = built

        // As the real controller: with no player yet, a seek is dropped without a word.
        val seeks = mutableListOf<Long>()
        override fun seekTo(positionMs: Long) {
            if (built) seeks += positionMs
        }
        override fun setSubtitlesEnabled(enabled: Boolean) = Unit
        override fun attachViews(surface: SurfaceView, subtitles: SubtitleView) = Unit
        override fun detachViews() = Unit
        override fun release() = Unit
    }

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** This TV's records, counting how often one is looked up. */
    private class CountingRows(private val held: TemporaryResumeRows = TemporaryResumeRows()) : PlaybackResumeDao by held {
        var lookups = 0
        override suspend fun getByContentKey(contentKey: String): PlaybackResumeEntity? {
            lookups++
            return held.getByContentKey(contentKey)
        }
        fun clear() = held.clear()
    }

    private val rows = CountingRows()
    private val stream = StreamSource.DirectHttp(url = "https://example.invalid/file")

    private fun TestScope.engine(player: Stub, startMs: Long, catalogMs: Long = 7_200_000L, start: EngineStart = EngineStart.Opening(SavedPosition(startMs, 1_000L))) = ControllerEngine(
        PlaybackDeps(context, resumeRows = { rows }, serverConfig = { null }, background = backgroundScope),
        titleKey = "movie:fixture", stream = stream,
        fallbackDurationMs = catalogMs, subtitlesEnabled = false, scope = backgroundScope,
        start = start, controllers = { player },
    )

    @Test
    fun aPlayerThatIsOnlyReadyHasShownNothingAndItsFirstRenderedFrameIsThePicture() = runTest(UnconfinedTestDispatcher()) {
        val player = Stub()
        val engine = engine(player, startMs = 300_000L)
        runCurrent()
        assertEquals("the stream was handed to the player", 1, player.requests.size)

        // Buffered and ready at the place it resumes: nothing has been drawn yet.
        player.uiState.value = PlayerUiState(status = "READY", playbackState = Player.STATE_READY, positionMs = 300_000L, durationMs = 7_200_000L)
        runCurrent()
        assertFalse("ready is not a picture", engine.hasPlayed)
        assertFalse(engine.buffering)

        // Media3's onRenderedFirstFrame sets PLAYING while the black startup cover is still up:
        // the viewer has not seen a picture yet.
        player.uiState.value = player.uiState.value.copy(status = "PLAYING", videoVisible = false)
        runCurrent()
        assertFalse("covered first frame is not a visible picture", engine.hasPlayed)

        // Once the cover lifts and video is visible, hasPlayed latches.
        player.uiState.value = player.uiState.value.copy(videoVisible = true)
        runCurrent()
        assertTrue(engine.hasPlayed)
        engine.release()
    }

    @Test
    fun aFirstFrameIsKeptEvenWhenItsStatusIsReplacedBeforeAnyoneCouldReadIt() = runTest(StandardTestDispatcher()) {
        val player = Stub()
        val engine = engine(player, startMs = 0L)
        runCurrent()
        // Video becomes visible and, in the same breath, a rebuffer or rebuild puts
        // another state in its place. A reader that waits its turn sees only the last one.
        player.uiState.value = PlayerUiState(status = "PLAYING", playbackState = Player.STATE_READY, videoVisible = true)
        player.uiState.value = PlayerUiState(status = "BUFFERING", playbackState = Player.STATE_BUFFERING, videoVisible = false)
        assertTrue("the picture was shown, and that is not forgotten", engine.hasPlayed)
        runCurrent()
        assertTrue(engine.hasPlayed)
        engine.release()
    }

    @Test
    fun readyAndMovingOnIsStillNoPictureWithoutAFirstFrame() = runTest(UnconfinedTestDispatcher()) {
        val player = Stub()
        val engine = engine(player, startMs = 300_000L)
        runCurrent()
        player.uiState.value = PlayerUiState(status = "READY", playbackState = Player.STATE_READY, positionMs = 320_000L, durationMs = 7_200_000L)
        runCurrent()
        assertFalse(engine.hasPlayed)
        engine.release()
    }

    @Test
    fun aFailureIsReadFromItsMessageAfterThePlayerHasGoneIdle() = runTest(UnconfinedTestDispatcher()) {
        val player = Stub()
        val engine = engine(player, startMs = 0L)
        runCurrent()
        // The decoder fails; the player reports the error and at once goes idle, which is the
        // status a reader finds. The message is still there.
        player.uiState.value = PlayerUiState(status = "IDLE", playbackState = Player.STATE_IDLE, lastError = "ERROR_CODE_DECODING_FAILED: MediaCodecVideoDecoderException")
        runCurrent()
        assertEquals("ERROR_CODE_DECODING_FAILED: MediaCodecVideoDecoderException", engine.error)
        assertFalse("it is not still loading", engine.buffering)
        engine.release()
    }

    @Test
    fun aJumpBeforeThePlayerIsReadyWaitsForItAndIsNotBoundByTheCatalogsRuntime() = runTest(UnconfinedTestDispatcher()) {
        val player = Stub()
        val minute = 60_000L
        // The catalog says 52 minutes; the stream, not read yet, is 65.
        val engine = engine(player, startMs = 44 * minute, catalogMs = 52 * minute)
        runCurrent()
        assertEquals(0L, engine.measuredDurationMs)

        engine.seekTo(54 * minute)
        assertEquals("a player that is not ready would drop it", emptyList<Long>(), player.seeks)
        assertEquals("where the viewer asked to be, past the catalog's runtime", 54 * minute, engine.positionMs())

        // The player comes up where it was told to start. That is not where the viewer is.
        player.built = true
        player.uiState.value = PlayerUiState(status = "BUFFERING", playbackState = Player.STATE_BUFFERING, positionMs = 44 * minute, durationMs = 65 * minute)
        runCurrent()
        assertEquals(54 * minute, engine.positionMs())
        assertEquals(65 * minute, engine.measuredDurationMs)

        // Ready: now it is sent there, once.
        player.uiState.value = player.uiState.value.copy(status = "READY", playbackState = Player.STATE_READY)
        runCurrent()
        assertEquals(listOf(54 * minute), player.seeks)
        player.uiState.value = player.uiState.value.copy(positionMs = 54 * minute + 500L)
        runCurrent()
        assertEquals(1, player.seeks.size)
        engine.release()
    }

    private val minute = 60_000L

    @Test
    fun anEngineThatCarriesAPlayOnStartsWhereThePlayIsWhateverElseIsOnRecord() = runTest(UnconfinedTestDispatcher()) {
        // This TV holds a newer record for the source, ten minutes in. An engine that opens a
        // play finds it and starts there: the record is a real one.
        val key = resumeKey("movie:fixture", stream, null)
        val record = PlaybackResumeRecord(key, stream, positionMs = 10 * minute, durationMs = 42 * minute, updatedAtMs = System.currentTimeMillis() + 60_000L, lastResolvedUrl = null)
        PlaybackResumeStore(rows).save(record)
        val opening = engine(Stub(), startMs = 0L, catalogMs = 52 * minute, start = EngineStart.Opening(SavedPosition(58 * minute, 1_000L)))
        runCurrent()
        assertEquals(10 * minute, opening.awaitStart())
        assertEquals("it looked this TV's record up", 1, rows.lookups)
        opening.release()
        PlaybackResumeStore(rows).save(record)
        rows.lookups = 0

        // The play is at 58:00 of a 65 minute episode the catalog calls 52. A replacement starts.
        val engine = engine(Stub(), startMs = 0L, catalogMs = 52 * minute, start = EngineStart.Continuing(58 * minute))
        runCurrent()
        assertEquals("not the record, and not the start because 58:00 is past the catalog's end", 58 * minute, engine.awaitStart())
        assertEquals("this TV's record was not looked up at all", 0, rows.lookups)
        assertEquals(58 * minute, engine.positionMs())
        engine.release()
    }

    @Test
    fun aPlayBeingOpenedStartsOverOnlyAtTheEndOfTheLengthMeasuredWithItsPosition() = runTest(UnconfinedTestDispatcher()) {
        // The account says 58:00, of an episode it measured at 65 minutes. The catalog says 52.
        val resumed = engine(Stub(), startMs = 0L, catalogMs = 52 * minute, start = EngineStart.Opening(SavedPosition(58 * minute, 1_000L, measuredMs = 65 * minute)))
        runCurrent()
        assertEquals(58 * minute, resumed.awaitStart())
        resumed.release()
        rows.clear()

        // Two seconds from the end of those 65 minutes is the end: start over.
        val over = engine(Stub(), startMs = 0L, catalogMs = 52 * minute, start = EngineStart.Opening(SavedPosition(65 * minute - 2_000L, 1_000L, measuredMs = 65 * minute)))
        runCurrent()
        assertEquals(0L, over.awaitStart())
        over.release()
        rows.clear()

        // With no length measured there is no end to be near.
        val unmeasured = engine(Stub(), startMs = 0L, catalogMs = 52 * minute, start = EngineStart.Opening(SavedPosition(52 * minute - 2_000L, 1_000L)))
        runCurrent()
        assertEquals(52 * minute - 2_000L, unmeasured.awaitStart())
        unmeasured.release()
    }

    @Test
    fun aSeekGoesStraightToAPlayerThatExistsAlsoWhileItBuffers() = runTest(UnconfinedTestDispatcher()) {
        val player = Stub()
        val engine = engine(player, startMs = 0L)
        runCurrent()
        // The player is built and preparing: not ready, and it can already be sent somewhere.
        player.built = true
        player.uiState.value = PlayerUiState(status = "PREPARING", playbackState = Player.STATE_BUFFERING)
        runCurrent()
        engine.seekTo(5 * minute)
        assertEquals(listOf(5 * minute), player.seeks)

        // Mid-play, rebuffering after a picture: the same.
        player.uiState.value = PlayerUiState(status = "READY", playbackState = Player.STATE_READY, positionMs = 5 * minute, durationMs = 65 * minute)
        player.uiState.value = PlayerUiState(status = "BUFFERING", playbackState = Player.STATE_BUFFERING, positionMs = 6 * minute, durationMs = 65 * minute)
        runCurrent()
        engine.seekTo(20 * minute)
        assertEquals(listOf(5 * minute, 20 * minute), player.seeks)
        engine.release()
    }

    @Test
    fun aJumpMadeBeforeThereIsAPlayerIsHeldWithinTheStreamOnceItsLengthIsKnown() = runTest(UnconfinedTestDispatcher()) {
        val player = Stub()
        val engine = engine(player, startMs = 0L, catalogMs = 0L, start = EngineStart.Continuing(44 * minute))
        runCurrent()
        engine.seekTo(44 * minute + 10_000L)
        assertEquals(emptyList<Long>(), player.seeks)
        // This cut of the episode turns out to be 42 minutes long.
        player.built = true
        player.uiState.value = PlayerUiState(status = "READY", playbackState = Player.STATE_READY, positionMs = 42 * minute, durationMs = 42 * minute)
        runCurrent()
        assertEquals(listOf(42 * minute), player.seeks)
        engine.release()
    }

    @Test
    fun aRecordReadThatFinishesAfterAJumpDoesNotTakeTheViewerBack() = runTest(StandardTestDispatcher()) {
        val player = Stub()
        // The engine has been built; its read of this TV's record has not run yet.
        val engine = engine(player, startMs = 44 * minute)
        engine.seekTo(44 * minute + 10_000L)
        runCurrent()
        assertEquals(44 * minute + 10_000L, engine.positionMs())
        engine.release()
    }

    @Test
    fun aJumpMadeWhileTheStreamsAddressIsStillBeingResolvedIsSentOnceThereIsAPlayer() = runTest(UnconfinedTestDispatcher()) {
        val player = Stub()
        val engine = engine(player, startMs = 0L)
        runCurrent()
        // The controller is resolving: it says so, and has no player to seek.
        player.uiState.value = PlayerUiState(status = "RESOLVING", playbackState = Player.STATE_IDLE)
        runCurrent()
        engine.seekTo(5 * minute)
        assertEquals(5 * minute, engine.positionMs())
        player.uiState.value = PlayerUiState(status = "RESOLVING", playbackState = Player.STATE_IDLE, fixtureId = "app")
        runCurrent()
        assertEquals("nothing was sent to a controller that would have dropped it", emptyList<Long>(), player.seeks)

        // The player is built: now the jump is sent, once.
        player.built = true
        player.uiState.value = PlayerUiState(status = "PREPARING", playbackState = Player.STATE_BUFFERING)
        runCurrent()
        assertEquals(listOf(5 * minute), player.seeks)
        engine.release()
    }

    @Test
    fun theControllerHasAPlayerOnceItPreparesOneNotWhileItResolves() {
        assertFalse(reportsPlayer(PlayerUiState()))
        assertFalse(reportsPlayer(PlayerUiState(status = "RESOLVING", playbackState = Player.STATE_IDLE)))
        assertFalse("a stream whose address could not be resolved never had a player", reportsPlayer(PlayerUiState(status = "ERROR", playbackState = Player.STATE_IDLE, lastError = "resolve")))
        assertTrue(reportsPlayer(PlayerUiState(status = "PREPARING", playbackState = Player.STATE_IDLE)))
        assertTrue(reportsPlayer(PlayerUiState(status = "BUFFERING", playbackState = Player.STATE_BUFFERING)))
        assertTrue(reportsPlayer(PlayerUiState(status = "PLAYING", playbackState = Player.STATE_READY)))
    }

    @Test
    fun thisTvsRecordKeepsOnlyALengthReadFromTheStreamNeverTheCatalogs() = runTest(UnconfinedTestDispatcher()) {
        val player = Stub()
        val key = resumeKey("movie:fixture", stream, null)
        val engine = engine(player, startMs = 0L, catalogMs = 52 * minute)
        runCurrent()
        assertNull("nothing has been read from the stream yet", PlaybackResumeStore(rows).get(key)!!.durationMs)

        // The stream is 65 minutes; it plays to the 44th, and the viewer leaves.
        player.built = true
        player.uiState.value = PlayerUiState(status = "PLAYING", playbackState = Player.STATE_READY, positionMs = 44 * minute, durationMs = 65 * minute, videoVisible = true)
        runCurrent()
        engine.release()
        runCurrent()
        val kept = PlaybackResumeStore(rows).get(key)!!
        assertEquals(44 * minute, kept.positionMs)
        assertEquals(65 * minute, kept.durationMs)

        // Reopening that title and failing before a picture must keep the stored durationMs (never zero it).
        val failedReopen = engine(Stub(), startMs = 0L, catalogMs = 52 * minute, start = EngineStart.Opening(SavedPosition(0L, 1_000L)))
        runCurrent()
        failedReopen.release()
        runCurrent()
        assertEquals("failed reopen preserves stored durationMs", 65 * minute, PlaybackResumeStore(rows).get(key)!!.durationMs)

        // A stream that never says how long it is leaves no length, not the catalog's 52 minutes.
        rows.clear()
        val other = Stub()
        val unmeasured = engine(other, startMs = 0L, catalogMs = 52 * minute)
        runCurrent()
        other.built = true
        other.uiState.value = PlayerUiState(status = "PLAYING", playbackState = Player.STATE_READY, positionMs = 10 * minute, durationMs = 0L, videoVisible = true)
        runCurrent()
        unmeasured.release()
        runCurrent()
        assertNull(PlaybackResumeStore(rows).get(key)!!.durationMs)
    }

    @Test
    fun whatIsWrittenDownForTheSourceIsTheViewersJumpNotThePlaceTheEngineFoundAfterIt() = runTest(StandardTestDispatcher()) {
        val key = resumeKey("movie:fixture", stream, null)
        // The engine is built; before its read of this TV's record has run, the viewer jumps.
        val engine = engine(Stub(), startMs = 10 * minute)
        engine.seekTo(10 * minute + 10_000L)
        runCurrent()
        // The engine then writes the source's record, later than the jump was made. It holds the jump.
        assertEquals(10 * minute + 10_000L, PlaybackResumeStore(rows).get(key)!!.positionMs)
        engine.release()
    }

    @Test
    fun anOpeningEngineSaysWhichLengthWasMeasuredWithTheRecordItChose() = runTest(UnconfinedTestDispatcher()) {
        val key = resumeKey("movie:fixture", stream, null)
        // This TV's record is the newer one: 58:00 of a measured 65 minutes.
        PlaybackResumeStore(rows).save(PlaybackResumeRecord(key, stream, positionMs = 58 * minute, durationMs = 65 * minute, updatedAtMs = System.currentTimeMillis() + 60_000L, lastResolvedUrl = null))
        val engine = engine(Stub(), startMs = 0L, catalogMs = 52 * minute, start = EngineStart.Opening(SavedPosition(10 * minute, 1_000L, measuredMs = 48 * minute)))
        runCurrent()
        assertEquals(58 * minute, engine.awaitStart())
        assertEquals(65 * minute, engine.startMeasuredMs)
        engine.release()
    }

    @Test
    fun aPlaceTakenFromARecordIsWrittenDownAsOldAsThatRecord() = runTest(UnconfinedTestDispatcher()) {
        val key = resumeKey("movie:fixture", stream, null)
        // This TV left the video at 44:00 on this source, at a time on record.
        PlaybackResumeStore(rows).save(PlaybackResumeRecord(key, stream, positionMs = 44 * minute, durationMs = 65 * minute, updatedAtMs = 5_000L, lastResolvedUrl = null))
        // The play is opened with nothing from the account, older still.
        val engine = engine(Stub(), startMs = 0L, start = EngineStart.Opening(SavedPosition(0L, updatedAtMs = 1_000L)))
        runCurrent()
        assertEquals(44 * minute, engine.awaitStart())
        assertEquals(5_000L, engine.startRecordAtMs)
        val written = PlaybackResumeStore(rows).get(key)!!
        assertEquals(44 * minute, written.positionMs)
        assertEquals("choosing the place did not make it newer", 5_000L, written.updatedAtMs)
        engine.release()

        // A source with no record of its own starts from the account's, and is as old as that.
        rows.clear()
        val bare = engine(Stub(), startMs = 0L, start = EngineStart.Opening(SavedPosition(0L, updatedAtMs = 1_000L)))
        runCurrent()
        assertEquals(1_000L, bare.startRecordAtMs)
        assertEquals(1_000L, PlaybackResumeStore(rows).get(key)!!.updatedAtMs)
        bare.release()

        // A play under way is where it is now.
        rows.clear()
        val before = System.currentTimeMillis()
        val carrying = engine(Stub(), startMs = 0L, start = EngineStart.Continuing(44 * minute))
        runCurrent()
        assertTrue(PlaybackResumeStore(rows).get(key)!!.updatedAtMs >= before)
        carrying.release()
    }

    @Test
    fun sourceRowsSharingAVideoUrlKeepTheirOwnBundledSubtitles() = runTest(UnconfinedTestDispatcher()) {
        val sharedStream = StreamSource.DirectHttp("https://cdn.invalid/shared-video.mp4")
        val subFromRow0 = com.velvet.core.model.ExternalSubtitle(
            id = "row0-sub",
            lang = "en",
            url = "https://subs.invalid/row0.srt",
            addonId = "addon0",
            format = com.velvet.core.model.SubtitleFormat.SRT,
        )
        val subFromRow1 = com.velvet.core.model.ExternalSubtitle(
            id = "row1-sub",
            lang = "pl",
            url = "https://subs.invalid/row1.srt",
            addonId = "addon1",
            format = com.velvet.core.model.SubtitleFormat.SRT,
        )
        val addonGlobalSub = com.velvet.core.model.ExternalSubtitle(
            id = "global-sub",
            lang = "de",
            url = "https://subs.invalid/global.srt",
            addonId = "opensubs",
            format = com.velvet.core.model.SubtitleFormat.SRT,
        )
        val source0 = com.velvet.feature.api.SourceOption(
            id = "src-0", quality = "1080p", dynamicRange = "", audio = "AAC", sizeBytes = 1000L,
            addonName = "Addon0", stream = sharedStream, externalSubtitles = listOf(subFromRow0),
        )
        val source1 = com.velvet.feature.api.SourceOption(
            id = "src-1", quality = "1080p", dynamicRange = "", audio = "AAC", sizeBytes = 1000L,
            addonName = "Addon1", stream = sharedStream, externalSubtitles = listOf(subFromRow1),
        )
        val item = com.velvet.feature.api.PlaybackItem(
            title = com.velvet.feature.api.Title("movie:tt1", "Shared URL", com.velvet.feature.api.TitleKind.Movie),
            episode = null,
            durationMs = 60 * minute,
            startPositionMs = 0L,
            sources = listOf(source0, source1),
            audioTracks = emptyList(),
            subtitleTracks = emptyList(),
            skipSegments = emptyList(),
            externalSubtitles = listOf(addonGlobalSub),
        )

        var chosenSource = source1
        val stub = Stub()
        val factory = com.velvet.feature.player.engineFactory(
            deps = PlaybackDeps(context, { rows }, { null }, background = backgroundScope),
            selectedSource = { chosenSource },
            controllers = { stub },
        )
        val created = factory.create("movie:tt1", sharedStream, item, EngineStart.Continuing(0L), false, backgroundScope)
        runCurrent()
        assertEquals(
            "selecting source row 1 must carry row 1's bundled subtitles, not row 0's",
            listOf("row1-sub", "global-sub"),
            stub.requests.single().externalSubtitles.map { it.id },
        )
        created.release()

        // Selecting source row 0 carries row 0's bundled subtitles.
        chosenSource = source0
        val stub0 = Stub()
        val factory0 = com.velvet.feature.player.engineFactory(
            deps = PlaybackDeps(context, { rows }, { null }, background = backgroundScope),
            selectedSource = { chosenSource },
            controllers = { stub0 },
        )
        val created0 = factory0.create("movie:tt1", sharedStream, item, EngineStart.Continuing(0L), false, backgroundScope)
        runCurrent()
        assertEquals(
            listOf("row0-sub", "global-sub"),
            stub0.requests.single().externalSubtitles.map { it.id },
        )
        created0.release()
    }

    @Test
    fun remoteTorrentAllowsFull60SecondCreateBeforeStartTimeout() = runTest(StandardTestDispatcher()) {
        val torrent = StreamSource.RemoteTorrent(
            infoHash = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            fileIdx = null,
            sources = listOf("tracker:udp://tracker.example:80/announce"),
        )
        val player = Stub()
        val engine = ControllerEngine(
            PlaybackDeps(context, resumeRows = { rows }, serverConfig = { null }, background = backgroundScope),
            titleKey = "movie:slow_torrent",
            stream = torrent,
            fallbackDurationMs = 7_200_000L,
            subtitlesEnabled = false,
            scope = backgroundScope,
            start = EngineStart.Opening(SavedPosition(0L, 1_000L)),
            controllers = { player },
        )
        runCurrent()

        // 55s elapsed (past the old 45s timeout, inside the 60s /create allowance): must still wait.
        advanceTimeBy(55_000L)
        runCurrent()
        assertEquals("remote torrent must not time out before the 60s /create allowance", null, engine.error)

        // First visible frame at 55s succeeds and cancels the timeout.
        player.uiState.value = PlayerUiState(status = "PLAYING", playbackState = Player.STATE_READY, videoVisible = true)
        runCurrent()
        assertTrue(engine.hasPlayed)
        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals(null, engine.error)
        engine.release()

        // A dead torrent still times out once past the torrent timeout window (> 60s).
        val deadPlayer = Stub()
        val deadEngine = ControllerEngine(
            PlaybackDeps(context, resumeRows = { rows }, serverConfig = { null }, background = backgroundScope),
            titleKey = "movie:dead_torrent",
            stream = torrent,
            fallbackDurationMs = 7_200_000L,
            subtitlesEnabled = false,
            scope = backgroundScope,
            start = EngineStart.Opening(SavedPosition(0L, 1_000L)),
            controllers = { deadPlayer },
        )
        runCurrent()
        advanceTimeBy(76_000L)
        runCurrent()
        assertTrue("dead torrent must eventually time out", deadEngine.error?.contains("did not start") == true)
        deadEngine.release()
    }

    @Test
    fun controllerEngineForwardsContainerChaptersFromControllerUiState() = runTest(UnconfinedTestDispatcher()) {
        val player = Stub()
        val engine = engine(player, startMs = 0L)
        runCurrent()
        assertEquals(emptyList<com.velvet.core.model.skip.ContainerChapter>(), engine.chapters)

        val expected = listOf(
            com.velvet.core.model.skip.ContainerChapter.fromMs("Opening", 0L, 4_000L),
            com.velvet.core.model.skip.ContainerChapter.fromMs("Episode", 4_000L, 20_000L),
        )
        player.uiState.value = PlayerUiState(
            status = "READY",
            playbackState = Player.STATE_READY,
            durationMs = 20_000L,
            chapters = expected,
        )
        runCurrent()
        assertEquals(expected, engine.chapters)
        assertEquals(20_000L, engine.measuredDurationMs)
        engine.release()
    }

    @Test
    fun controllerEnginePassesExternalSubtitlesIntoPlaybackRequestEvenWhenInitiallyDisabled() = runTest(UnconfinedTestDispatcher()) {
        val player = Stub()
        val subs = listOf(
            com.velvet.core.model.ExternalSubtitle("s1", "eng", "https://subs.invalid/en.srt", label = "English"),
            com.velvet.core.model.ExternalSubtitle("s2", "pol", "https://subs.invalid/pl.vtt", label = "Polish"),
        )
        val engine = ControllerEngine(
            PlaybackDeps(context, resumeRows = { rows }, serverConfig = { null }, background = backgroundScope),
            titleKey = "movie:fixture",
            stream = stream,
            fallbackDurationMs = 7_200_000L,
            subtitlesEnabled = false,
            scope = backgroundScope,
            start = EngineStart.Opening(SavedPosition(0L, 1_000L)),
            externalSubtitles = subs,
            controllers = { player },
        )
        runCurrent()
        assertEquals(subs, player.requests.single().externalSubtitles)
        engine.release()
    }

    @Test
    fun engineFactoryDeduplicatesDuplicateAddonSubtitleUrlsWhenStreamHasNoBundledSubtitles() = runTest(UnconfinedTestDispatcher()) {
        val fromAddonA = com.velvet.core.model.ExternalSubtitle(
            id = "addon-a-en",
            lang = "eng",
            url = "https://subs.invalid/dup.srt",
            addonId = "addon.a",
            format = com.velvet.core.model.SubtitleFormat.SRT,
        )
        val fromAddonB = com.velvet.core.model.ExternalSubtitle(
            id = "addon-b-en",
            lang = "eng",
            url = "https://subs.invalid/dup.srt",
            addonId = "addon.b",
            format = com.velvet.core.model.SubtitleFormat.SRT,
        )
        val sourceNoSubs = com.velvet.feature.api.SourceOption(
            id = "s0", quality = "1080p", dynamicRange = "", audio = "AAC", sizeBytes = 1000L,
            addonName = "StreamAddon", stream = stream, externalSubtitles = emptyList(),
        )
        val item = com.velvet.feature.api.PlaybackItem(
            title = com.velvet.feature.api.Title("movie:tt2", "Dup Addon Subs", com.velvet.feature.api.TitleKind.Movie),
            episode = null,
            durationMs = 60 * minute,
            startPositionMs = 0L,
            sources = listOf(sourceNoSubs),
            audioTracks = emptyList(),
            subtitleTracks = emptyList(),
            skipSegments = emptyList(),
            externalSubtitles = listOf(fromAddonA, fromAddonB),
        )
        val stub = Stub()
        val factory = com.velvet.feature.player.engineFactory(
            deps = PlaybackDeps(context, { rows }, { null }, background = backgroundScope),
            selectedSource = { sourceNoSubs },
            controllers = { stub },
        )
        val created = factory.create("movie:tt2", stream, item, EngineStart.Continuing(0L), false, backgroundScope)
        runCurrent()
        assertEquals(listOf(fromAddonA), stub.requests.single().externalSubtitles)
        created.release()
    }

    @Test
    fun firstPlaySeekWhileTorrentIsResolvingSurvivesHomeAndReopensAtLastSeekWithRealControllerAndFileRoom() = runBlocking {
        val hash = "0123456789abcdef0123456789abcdef01234567"
        val torrent = StreamSource.RemoteTorrent(infoHash = hash, fileIdx = 0, sources = listOf("dht:$hash"))
        val createStarted = CountDownLatch(1)
        val releaseCreate = CountDownLatch(1)
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path?.contains("/create") == true) {
                        createStarted.countDown()
                        releaseCreate.await(10, TimeUnit.SECONDS)
                        return MockResponse().setResponseCode(200).setBody("""{"infoHash":"$hash"}""")
                    }
                    return MockResponse().setResponseCode(404)
                }
            }
            start()
        }
        val serverCfg = RemoteServerConfig.requireValid(server.url("/").toString())
        val dbName = VelvetDatabase.DB_NAME
        context.deleteDatabase(dbName)
        var db = VelvetDatabase.create(context)
        val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val uiScope1 = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val uiScope2 = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val key = resumeKey("movie:first-play-torrent", torrent, serverCfg)
            val deps1 = PlaybackDeps(context, resumeRows = { db.playbackResumeDao() }, serverConfig = { serverCfg }, background = bgScope)
            val engine1 = ControllerEngine(
                deps = deps1,
                titleKey = "movie:first-play-torrent",
                stream = torrent,
                fallbackDurationMs = 52 * minute,
                subtitlesEnabled = false,
                scope = uiScope1,
                start = EngineStart.Opening(SavedPosition(0L, 0L)),
            )

            val createDeadline = System.currentTimeMillis() + 5_000L
            while (!createStarted.await(20, TimeUnit.MILLISECONDS) && System.currentTimeMillis() < createDeadline) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
            }
            assertTrue("torrent /create request started", createStarted.count == 0L)
            assertFalse("still resolving before first frame", engine1.hasPlayed)

            // Viewer seeks to 20s, rewinds to 10s, then presses Home before first frame.
            engine1.seekTo(20_000L)
            engine1.seekTo(10_000L)
            engine1.onStop()
            releaseCreate.countDown()

            val deadline = System.currentTimeMillis() + 5_000L
            var saved = PlaybackResumeStore(db.playbackResumeDao()).get(key)
            while ((saved == null || saved.positionMs != 10_000L) && System.currentTimeMillis() < deadline) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(20)
                saved = PlaybackResumeStore(db.playbackResumeDao()).get(key)
            }
            assertEquals("last explicit seek (10s) saved", 10_000L, saved?.positionMs)
            assertNull("unknown duration saved as null", saved?.durationMs)
            assertTrue("stamped with current time", (saved?.updatedAtMs ?: 0L) > 0L)

            // Close and reopen file-backed Room, then reopen the title with the production controller.
            db.close()
            db = VelvetDatabase.create(context)
            val deps2 = PlaybackDeps(context, resumeRows = { db.playbackResumeDao() }, serverConfig = { serverCfg }, background = bgScope)
            val engine2 = ControllerEngine(
                deps = deps2,
                titleKey = "movie:first-play-torrent",
                stream = torrent,
                fallbackDurationMs = 52 * minute,
                subtitlesEnabled = false,
                scope = uiScope2,
                start = EngineStart.Opening(SavedPosition(0L, 0L)),
            )
            var reopenedStart: Long? = null
            val waitStartJob = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch { reopenedStart = engine2.awaitStart() }
            val reopenDeadline = System.currentTimeMillis() + 5_000L
            while (reopenedStart == null && System.currentTimeMillis() < reopenDeadline) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(20)
            }
            waitStartJob.cancel()
            assertEquals("reopening starts at last explicit seek (10s)", 10_000L, reopenedStart)
            assertEquals(10_000L, engine2.positionMs())
            engine2.onStop()
        } finally {
            releaseCreate.countDown()
            uiScope1.cancel()
            uiScope2.cancel()
            bgScope.cancel()
            db.close()
            context.deleteDatabase(dbName)
            server.shutdown()
        }
    }

    @Test
    fun leavingBeforePlaybackWithoutSeekingStillSkipsTheWrite() = runTest(UnconfinedTestDispatcher()) {
        val key = resumeKey("movie:fixture", stream, null)
        // Existing stored row: leaving before first frame without seeking performs zero stop-time writes.
        val prior = PlaybackResumeRecord(key, stream, positionMs = 44 * minute, durationMs = 65 * minute, updatedAtMs = 1_234L, lastResolvedUrl = null)
        PlaybackResumeStore(rows).save(prior)
        var upserts = 0
        val countingRows = object : PlaybackResumeDao by rows {
            override suspend fun upsert(entity: PlaybackResumeEntity) {
                upserts++
                rows.upsert(entity)
            }
        }
        val engine = ControllerEngine(
            PlaybackDeps(context, { countingRows }, { null }, background = backgroundScope),
            "movie:fixture", stream, 52 * minute, false, backgroundScope, EngineStart.Opening(SavedPosition(0L, 0L)), { Stub() },
        )
        runCurrent()
        val upsertsBeforeStop = upserts
        engine.onStop()
        runCurrent()
        assertEquals("onStop without seek or first frame must not write", upsertsBeforeStop, upserts)
        val after = PlaybackResumeStore(rows).get(key)!!
        assertEquals(44 * minute, after.positionMs)
        assertEquals(65 * minute, after.durationMs)
        assertEquals(1_234L, after.updatedAtMs)

        // First play with no prior row: stopping before init writes anything persists nothing.
        rows.clear()
        val pendingScope = TestScope(StandardTestDispatcher())
        val early = ControllerEngine(
            PlaybackDeps(context, { rows }, { null }, background = pendingScope),
            "movie:fixture", stream, 52 * minute, false, pendingScope, EngineStart.Opening(SavedPosition(0L, 0L)), { Stub() },
        )
        early.onStop()
        pendingScope.runCurrent()
        assertNull("leaving before playback without seeking writes no resume row", PlaybackResumeStore(rows).get(key))
    }

    @Test
    fun updateOriginalLanguageAppliesBeforeAndAfterControllerStart() = runTest {
        val resumeGate = kotlinx.coroutines.CompletableDeferred<com.velvet.core.storage.PlaybackResumeEntity?>()
        val blockingRows = object : com.velvet.core.storage.PlaybackResumeDao {
            override suspend fun upsert(entity: com.velvet.core.storage.PlaybackResumeEntity) = Unit
            override suspend fun getByContentKey(contentKey: String): com.velvet.core.storage.PlaybackResumeEntity? = resumeGate.await()
            override suspend fun getMostRecent(): com.velvet.core.storage.PlaybackResumeEntity? = null
            override suspend fun deleteByContentKey(contentKey: String) = Unit
        }
        val startedRequests = mutableListOf<PlaybackRequest>()
        val lateUpdates = mutableListOf<String?>()
        val stub = object : StreamController {
            override val uiState: kotlinx.coroutines.flow.StateFlow<PlayerUiState> = MutableStateFlow(PlayerUiState())
            override val hasPlayer: Boolean = false
            override fun start(request: PlaybackRequest) { startedRequests += request }
            override fun togglePlayPause() = Unit
            override fun seekTo(positionMs: Long) = Unit
            override fun setSubtitlesEnabled(enabled: Boolean) = Unit
            override fun updateOriginalLanguage(language: String?) { lateUpdates += language }
            override fun attachViews(surface: android.view.SurfaceView, subtitles: androidx.media3.ui.SubtitleView) = Unit
            override fun detachViews() = Unit
            override fun release() = Unit
        }
        val engine = ControllerEngine(
            PlaybackDeps(context, { blockingRows }, { null }, background = backgroundScope),
            "series:tt9999051:1:1",
            stream,
            52 * minute,
            false,
            backgroundScope,
            controllers = { stub },
            originalLanguage = null,
        )
        runCurrent()
        assertTrue("controller.start should still be waiting on resume lookup", startedRequests.isEmpty())

        engine.updateOriginalLanguage("ja")
        resumeGate.complete(null)
        runCurrent()

        assertEquals(1, startedRequests.size)
        assertEquals("ja", startedRequests.single().originalLanguage)

        engine.updateOriginalLanguage("ko")
        engine.updateOriginalLanguage(null)
        assertEquals(listOf<String?>("ja", "ko", null), lateUpdates)
        engine.release()
    }
}
