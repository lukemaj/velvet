package com.velvet.tv.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.view.SurfaceView
import androidx.media3.ui.SubtitleView
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.StreamSource
import com.velvet.feature.player.ControllerEngine
import com.velvet.feature.player.PlaybackDeps
import com.velvet.feature.player.StreamController
import com.velvet.player.PlaybackRequest
import com.velvet.player.PlayerUiState
import com.velvet.tv.app.data.TemporaryResumeRows
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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
import org.robolectric.Robolectric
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
        var releasedCount = 0
        override fun start(request: PlaybackRequest) { requests += request }
        override fun togglePlayPause() = Unit
        override fun seekTo(positionMs: Long) = Unit
        override fun setSubtitlesEnabled(enabled: Boolean) = Unit
        override fun attachViews(surface: SurfaceView, subtitles: SubtitleView) = Unit
        override fun detachViews() = Unit
        override fun release() { releasedCount++ }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        BenchmarkActivity.testControllerFactory = null
    }

    @After
    fun tearDown() {
        BenchmarkActivity.testControllerFactory = null
        File(context.filesDir, "telemetry").deleteRecursively()
        Dispatchers.resetMain()
    }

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
    fun parseIgnoresHistoryRelaunch() {
        val fromHistory = Intent().apply {
            addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
            putExtra(BenchmarkLaunch.EXTRA_BENCH, true)
            putExtra(BenchmarkLaunch.EXTRA_SOURCE_TYPE, "direct_http")
            putExtra(BenchmarkLaunch.EXTRA_STREAM_URL, "https://example.invalid/video.mp4")
        }
        assertNull(BenchmarkLaunch.parse(fromHistory))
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
    fun parseRejectsRemoteTorrentWithoutExplicitServerUrl() {
        val intent = Intent().apply {
            putExtra(BenchmarkLaunch.EXTRA_BENCH, true)
            putExtra(BenchmarkLaunch.EXTRA_SOURCE_TYPE, "remote_torrent")
            putExtra(BenchmarkLaunch.EXTRA_INFO_HASH, "0123456789abcdef0123456789abcdef01234567")
        }
        assertNull(BenchmarkLaunch.parse(intent))
    }

    @Test
    fun parseRejectsDirectHttpWithoutStreamUrlEvenWhenTorrentExtrasArePresent() {
        val intent = Intent().apply {
            putExtra(BenchmarkLaunch.EXTRA_BENCH, true)
            putExtra(BenchmarkLaunch.EXTRA_SOURCE_TYPE, "direct_http")
            putExtra(BenchmarkLaunch.EXTRA_SERVER_URL, "http://192.0.2.10:11470")
            putExtra(BenchmarkLaunch.EXTRA_INFO_HASH, "0123456789abcdef0123456789abcdef01234567")
        }
        assertNull(BenchmarkLaunch.parse(intent))
    }

    @Test
    fun benchmarkActivityManifestRequiresDumpPermissionAndExcludesRecents() {
        val info: ActivityInfo = context.packageManager.getActivityInfo(
            ComponentName(context, BenchmarkActivity::class.java),
            0,
        )
        assertTrue(info.exported)
        assertEquals("android.permission.DUMP", info.permission)
        assertTrue(info.flags and ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS != 0)
    }

    @Test
    fun benchmarkActivityStartsReplacesDumpsAndDisposesWithoutTouchingRealAccount() = runTest(mainDispatcher) {
        val controllers = mutableListOf<RecordingController>()
        BenchmarkActivity.testControllerFactory = { RecordingController().also(controllers::add) }

        val firstIntent = Intent(context, BenchmarkActivity::class.java).apply {
            putExtra(BenchmarkLaunch.EXTRA_BENCH, true)
            putExtra(BenchmarkLaunch.EXTRA_FIXTURE_ID, "m4_self_check")
            putExtra(BenchmarkLaunch.EXTRA_SOURCE_TYPE, "direct_http")
            putExtra(BenchmarkLaunch.EXTRA_STREAM_URL, "https://example.invalid/sample.mp4?token=a&sig=b")
            putExtra(BenchmarkLaunch.EXTRA_SUBTITLES_ENABLED, true)
            putExtra(BenchmarkLaunch.EXTRA_SUBTITLE_LANG, "eng")
            putExtra(BenchmarkLaunch.EXTRA_WINDOW_SEC, 60)
            putExtra(BenchmarkLaunch.EXTRA_TAIL_SEC, 10)
            putExtra(BenchmarkLaunch.EXTRA_SEEK_SCHEDULE_SEC, "30")
            putExtra(BenchmarkLaunch.EXTRA_SEEK_TARGETS_SEC, "600")
            putExtra(BenchmarkLaunch.EXTRA_SELF_CHECK_INJECT_GAP_MS, 250)
            putExtra(BenchmarkLaunch.EXTRA_TELEMETRY_ENABLED, true)
        }

        val activityController = Robolectric.buildActivity(BenchmarkActivity::class.java, firstIntent).create().start().resume()
        runCurrent()

        val activity = activityController.get()
        assertFalse(activity.isFinishing)
        assertNotNull(activity.playerState)
        assertEquals(1, controllers.size)
        val firstReq = controllers[0].requests.single()
        assertEquals("m4_self_check", firstReq.fixtureId)
        assertEquals("https://example.invalid/sample.mp4?token=a&sig=b", (firstReq.source as StreamSource.DirectHttp).url)
        assertTrue(firstReq.telemetryEnabled)
        assertTrue(firstReq.subtitlesEnabled)
        assertEquals("eng", firstReq.preferredSubtitleLanguage)
        assertEquals(60, firstReq.windowSec)
        assertEquals(10, firstReq.tailSec)
        assertEquals(listOf(30L), firstReq.seekScheduleSec)
        assertEquals(listOf(600L), firstReq.seekTargetsSec)
        assertEquals(250, firstReq.selfCheckInjectGapMs)
        assertFalse(firstReq.resumeFromSaved)
        assertNull(firstReq.trackPreferences)

        // Verify release-compatible dump emits redacted telemetry JSON between markers.
        val telemetryDir = File(context.filesDir, "telemetry").apply { mkdirs() }
        File(telemetryDir, "m4_self_check.json").writeText("""{"fixtureId":"m4_self_check","freezeCount":1}""")
        val dumpOut = StringWriter()
        activity.dump("", null, PrintWriter(dumpOut), arrayOf(BenchmarkActivity.DUMP_TELEMETRY_ARG))
        val dumped = dumpOut.toString()
        assertTrue(dumped.contains(BenchmarkActivity.DUMP_BEGIN))
        assertTrue(dumped.contains(""""fixtureId":"m4_self_check""""))
        assertTrue(dumped.contains(BenchmarkActivity.DUMP_END))

        // Verify onNewIntent disposes the first controller and starts the replacement fixture cleanly.
        val secondIntent = Intent(context, BenchmarkActivity::class.java).apply {
            putExtra(BenchmarkLaunch.EXTRA_BENCH, true)
            putExtra(BenchmarkLaunch.EXTRA_FIXTURE_ID, "m4_pass_a3_r1")
            putExtra(BenchmarkLaunch.EXTRA_SOURCE_TYPE, "direct_http")
            putExtra(BenchmarkLaunch.EXTRA_STREAM_URL, "https://example.invalid/a3.mkv")
            putExtra(BenchmarkLaunch.EXTRA_TELEMETRY_ENABLED, true)
        }
        activityController.newIntent(secondIntent)
        runCurrent()

        assertEquals(1, controllers[0].releasedCount)
        assertEquals(2, controllers.size)
        assertEquals("m4_pass_a3_r1", controllers[1].requests.single().fixtureId)

        // Verify stop + destroy disposes the active controller cleanly and never creates Room DB.
        activityController.pause().stop().destroy()
        runCurrent()
        assertTrue(controllers[1].releasedCount >= 1)
        assertFalse(context.getDatabasePath("velvet.db").exists())
    }

    @Test
    fun benchmarkActivityDumpIsSilentWhenTelemetryDisabled() = runTest(mainDispatcher) {
        BenchmarkActivity.testControllerFactory = { RecordingController() }
        val intent = Intent(context, BenchmarkActivity::class.java).apply {
            putExtra(BenchmarkLaunch.EXTRA_BENCH, true)
            putExtra(BenchmarkLaunch.EXTRA_FIXTURE_ID, "m4_quiet")
            putExtra(BenchmarkLaunch.EXTRA_SOURCE_TYPE, "direct_http")
            putExtra(BenchmarkLaunch.EXTRA_STREAM_URL, "https://example.invalid/sample.mp4")
            putExtra(BenchmarkLaunch.EXTRA_TELEMETRY_ENABLED, false)
        }
        val telemetryDir = File(context.filesDir, "telemetry").apply { mkdirs() }
        File(telemetryDir, "m4_quiet.json").writeText("""{"fixtureId":"m4_quiet"}""")
        val activityController = Robolectric.buildActivity(BenchmarkActivity::class.java, intent).create().start().resume()
        runCurrent()
        val dumpOut = StringWriter()
        activityController.get().dump("", null, PrintWriter(dumpOut), arrayOf(BenchmarkActivity.DUMP_TELEMETRY_ARG))
        assertEquals("", dumpOut.toString())
        activityController.pause().stop().destroy()
    }

    @Test
    fun benchmarkActivityFinishesImmediatelyWithoutBenchFlag() {
        val badIntent = Intent(context, BenchmarkActivity::class.java).apply {
            putExtra(BenchmarkLaunch.EXTRA_SOURCE_TYPE, "direct_http")
            putExtra(BenchmarkLaunch.EXTRA_STREAM_URL, "https://example.invalid/sample.mp4")
        }
        val activity = Robolectric.buildActivity(BenchmarkActivity::class.java, badIntent).create().get()
        assertTrue(activity.isFinishing)
        assertNull(activity.playerState)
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

    @Test
    fun apkBundlesGplLicenseAndThirdPartyNoticesInAssets() {
        val gpl = context.assets.open("licenses/LICENSE").bufferedReader().use { it.readText() }
        val lgpl = context.assets.open("licenses/LGPL-2.1.txt").bufferedReader().use { it.readText() }
        val apache = context.assets.open("licenses/APACHE-2.0.txt").bufferedReader().use { it.readText() }
        val mpl = context.assets.open("licenses/MPL-2.0.txt").bufferedReader().use { it.readText() }
        val notices = context.assets.open("licenses/THIRD_PARTY_NOTICES.md").bufferedReader().use { it.readText() }
        val fonts = context.assets.open("licenses/FONTS-OFL.txt").bufferedReader().use { it.readText() }

        assertTrue(gpl.contains("GNU GENERAL PUBLIC LICENSE"))
        assertTrue(gpl.contains("Version 3, 29 June 2007"))
        assertTrue(lgpl.contains("GNU LESSER GENERAL PUBLIC LICENSE"))
        assertTrue(lgpl.contains("Version 2.1, February 1999"))
        assertTrue(apache.contains("Apache License"))
        assertTrue(apache.contains("Version 2.0, January 2004"))
        assertTrue(mpl.contains("Mozilla Public License Version 2.0"))
        assertTrue(notices.contains("org.jellyfin.media3:media3-ffmpeg-decoder:1.9.0+1"))
        assertTrue(notices.contains("publicsuffixes.gz"))
        assertTrue(fonts.contains("SIL OPEN FONT LICENSE Version 1.1"))
    }
}
