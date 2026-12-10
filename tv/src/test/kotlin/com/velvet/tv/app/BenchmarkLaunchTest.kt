package com.velvet.tv.app

import android.content.Context
import android.content.Intent
import android.view.SurfaceView
import androidx.media3.ui.SubtitleView
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.StreamSource
import com.velvet.core.storage.PlaybackResumeDao
import com.velvet.core.storage.PlaybackResumeEntity
import com.velvet.fake.fakeVelvetData
import com.velvet.feature.api.PlaybackReport
import com.velvet.feature.player.ControllerEngine
import com.velvet.feature.player.PlaybackDeps
import com.velvet.feature.player.PlayerState
import com.velvet.feature.player.StreamController
import com.velvet.player.PlaybackRequest
import com.velvet.player.PlayerUiState
import com.velvet.tv.app.data.TemporaryResumeRows
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BenchmarkLaunchTest {
    private val mainDispatcher = UnconfinedTestDispatcher()
    private val context: Context = ApplicationProvider.getApplicationContext()

    private class RecordingController : StreamController {
        override val uiState = MutableStateFlow(PlayerUiState())
        override val hasPlayer: Boolean = false
        val requests = mutableListOf<PlaybackRequest>()
        override fun start(request: PlaybackRequest) { requests += request }
        override fun togglePlayPause() = Unit
        override fun seekTo(positionMs: Long) = Unit
        override fun setSubtitlesEnabled(enabled: Boolean) = Unit
        override fun attachViews(surface: SurfaceView, subtitles: SubtitleView) = Unit
        override fun detachViews() = Unit
        override fun release() = Unit
    }

    private class SpyResumeDao : PlaybackResumeDao {
        var writes = 0
        var reads = 0
        override suspend fun upsert(entity: PlaybackResumeEntity) { writes++ }
        override suspend fun getByContentKey(contentKey: String): PlaybackResumeEntity? { reads++; return null }
        override suspend fun getMostRecent(): PlaybackResumeEntity? { reads++; return null }
        override suspend fun deleteByContentKey(contentKey: String) { writes++ }
    }

    @Before fun setUp() { Dispatchers.setMain(mainDispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    @Test
    fun parseRequiresExplicitDeveloperBenchFlag() {
        val withoutFlag = Intent().apply {
            putExtra(BenchmarkLaunch.EXTRA_SOURCE_TYPE, "direct_http")
            putExtra(BenchmarkLaunch.EXTRA_STREAM_URL, "https://example.invalid/video.mp4")
            putExtra(BenchmarkLaunch.EXTRA_TELEMETRY_ENABLED, true)
        }
        assertNull(BenchmarkLaunch.parse(withoutFlag))
    }

    @Test
    fun parseReadsRemoteTorrentAndBenchmarkTimingExtras() {
        val intent = Intent().apply {
            putExtra(BenchmarkLaunch.EXTRA_BENCH, true)
            putExtra(BenchmarkLaunch.EXTRA_FIXTURE_ID, "m4_pass_a2_r1")
            putExtra(BenchmarkLaunch.EXTRA_SOURCE_TYPE, "remote_torrent")
            putExtra(BenchmarkLaunch.EXTRA_SERVER_URL, "http://server.invalid:11470")
            putExtra(BenchmarkLaunch.EXTRA_INFO_HASH, "0123456789abcdef0123456789abcdef01234567")
            putExtra(BenchmarkLaunch.EXTRA_FILE_IDX, 2)
            putExtra(BenchmarkLaunch.EXTRA_SOURCES, "tracker:udp://a.invalid:80, dht:0123456789abcdef0123456789abcdef01234567")
            putExtra(BenchmarkLaunch.EXTRA_SUBTITLES_ENABLED, true)
            putExtra(BenchmarkLaunch.EXTRA_SUBTITLE_LANG, "eng")
            putExtra(BenchmarkLaunch.EXTRA_PREFERRED_AUDIO_MIME, "audio/eac3-joc")
            putExtra(BenchmarkLaunch.EXTRA_WINDOW_SEC, 90)
            putExtra(BenchmarkLaunch.EXTRA_TAIL_SEC, 10)
            putExtra(BenchmarkLaunch.EXTRA_SEEK_SCHEDULE_SEC, "60,105,150")
            putExtra(BenchmarkLaunch.EXTRA_SEEK_TARGETS_SEC, "600,1200,1800")
            putExtra(BenchmarkLaunch.EXTRA_WINDOW_AFTER_LAST_SEEK, false)
            putExtra(BenchmarkLaunch.EXTRA_SELF_CHECK_INJECT_GAP_MS, 250)
            putExtra(BenchmarkLaunch.EXTRA_TELEMETRY_ENABLED, true)
            putExtra(BenchmarkLaunch.EXTRA_TARGET_BUFFER_MB, 48)
        }
        val parsed = BenchmarkLaunch.parse(intent)
        assertNotNull(parsed)
        parsed!!
        assertEquals("m4_pass_a2_r1", parsed.fixtureId)
        val torrent = parsed.source as StreamSource.RemoteTorrent
        assertEquals("0123456789abcdef0123456789abcdef01234567", torrent.infoHash)
        assertEquals(2, torrent.fileIdx)
        assertEquals(listOf("tracker:udp://a.invalid:80", "dht:0123456789abcdef0123456789abcdef01234567"), torrent.sources)
        assertEquals("http://server.invalid:11470", parsed.serverConfig?.baseUrl)
        assertTrue(parsed.subtitlesEnabled)
        assertEquals("eng", parsed.preferredSubtitleLanguage)
        assertEquals("audio/eac3-joc", parsed.preferredAudioMime)
        assertEquals(90, parsed.windowSec)
        assertEquals(10, parsed.tailSec)
        assertEquals(listOf(60L, 105L, 150L), parsed.seekScheduleSec)
        assertEquals(listOf(600L, 1200L, 1800L), parsed.seekTargetsSec)
        assertFalse(parsed.windowStartsAfterLastSeek)
        assertEquals(250, parsed.selfCheckInjectGapMs)
        assertTrue(parsed.telemetryEnabled)
        assertEquals(48, parsed.targetBufferMb)
    }

    @Test
    fun parseRejectsRemoteTorrentWithoutServerConfig() {
        val intent = Intent().apply {
            putExtra(BenchmarkLaunch.EXTRA_BENCH, true)
            putExtra(BenchmarkLaunch.EXTRA_SOURCE_TYPE, "remote_torrent")
            putExtra(BenchmarkLaunch.EXTRA_INFO_HASH, "0123456789abcdef0123456789abcdef01234567")
        }
        assertNull(BenchmarkLaunch.parse(intent))
    }

    @Test
    fun openBenchmarkStartsIsolatedPlayerWithTelemetryAndZeroAccountOrRoomWrites() = runTest(mainDispatcher) {
        val reports = mutableListOf<PlaybackReport>()
        val realData = fakeVelvetData { reports += it }
        val spyDao = SpyResumeDao()
        val stubController = RecordingController()
        val parentJob = SupervisorJob()
        val deps = PlaybackDeps(context, resumeRows = { spyDao }, serverConfig = { null }, background = backgroundScope)
        val navigator = AppNavigator(
            data = realData,
            playbackDeps = deps,
            parentJob = parentJob,
            benchmarkControllers = { stubController },
        )

        val bench = BenchmarkLaunch(
            fixtureId = "m4_self_check",
            source = StreamSource.DirectHttp(url = "https://example.invalid/sample.mp4"),
            serverConfig = RemoteServerConfig.parse("http://server.invalid:11470").getOrThrow(),
            subtitlesEnabled = true,
            preferredSubtitleLanguage = "eng",
            preferredAudioMime = null,
            windowSec = 60,
            tailSec = 10,
            seekScheduleSec = listOf(30L),
            seekTargetsSec = listOf(600L),
            windowStartsAfterLastSeek = false,
            selfCheckInjectGapMs = 250,
            telemetryEnabled = true,
            targetBufferMb = 0,
        )

        navigator.openBenchmark(bench)
        runCurrent()

        assertTrue(navigator.top?.state is PlayerState)
        assertEquals(1, stubController.requests.size)
        val req = stubController.requests.single()
        assertEquals("m4_self_check", req.fixtureId)
        assertTrue(req.telemetryEnabled)
        assertTrue(req.subtitlesEnabled)
        assertEquals("eng", req.preferredSubtitleLanguage)
        assertEquals(60, req.windowSec)
        assertEquals(10, req.tailSec)
        assertEquals(listOf(30L), req.seekScheduleSec)
        assertEquals(listOf(600L), req.seekTargetsSec)
        assertEquals(250, req.selfCheckInjectGapMs)
        assertFalse(req.resumeFromSaved)
        assertNull(req.trackPreferences)
        assertEquals(0, reports.size)
        assertEquals(0, spyDao.writes)
        assertEquals(0, spyDao.reads)

        navigator.dispose()
        parentJob.cancel()
    }

    @Test
    fun normalControllerEngineKeepsTelemetryDisabledByDefault() = runTest(mainDispatcher) {
        val stubController = RecordingController()
        val deps = PlaybackDeps(context, resumeRows = { TemporaryResumeRows() }, serverConfig = { null }, background = backgroundScope)
        val engine = ControllerEngine(
            deps = deps,
            titleKey = "movie:normal",
            stream = StreamSource.DirectHttp(url = "https://example.invalid/movie.mp4"),
            fallbackDurationMs = 60_000L,
            subtitlesEnabled = false,
            scope = backgroundScope,
            controllers = { stubController },
        )
        runCurrent()

        assertEquals(1, stubController.requests.size)
        assertFalse(stubController.requests.single().telemetryEnabled)
        engine.release()
    }
}
