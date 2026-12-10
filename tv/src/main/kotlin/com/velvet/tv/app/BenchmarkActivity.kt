package com.velvet.tv.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import com.velvet.core.storage.PlaybackResumeStore
import com.velvet.feature.player.PlaybackDeps
import com.velvet.feature.player.PlayerNavigator
import com.velvet.feature.player.PlayerScreen
import com.velvet.feature.player.PlayerState
import com.velvet.feature.player.StreamController
import com.velvet.tv.app.data.TemporaryResumeRows
import com.velvet.ui.KeyTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.io.File
import java.io.FileDescriptor
import java.io.PrintWriter

/**
 * Developer-only full-app release gate host protected by `android.permission.DUMP`.
 * Runs the real [PlayerScreen], [PlayerState], and Media3 pipeline inside `com.velvet.tv`
 * without initializing [AppGraph.real], Stremio/Trakt sync, Watch Next, or Room resume rows.
 */
class BenchmarkActivity : ComponentActivity() {
    private val activityJob = SupervisorJob()
    private val backgroundScope = CoroutineScope(SupervisorJob(activityJob) + Dispatchers.IO)
    private var sessionScope: CoroutineScope? = null
    internal var playerState by mutableStateOf<PlayerState?>(null)
        private set
    private var activeFixtureId: String? = null
    private var activeTelemetryEnabled: Boolean = false
    private var started: Boolean = true

    private val nav = object : PlayerNavigator {
        override fun close(screen: KeyTarget) { finish() }
        override fun message(text: String) = Unit
        override fun playNext(titleId: String, season: Int, episode: Int, sourceIndex: Int) = Unit
        override fun notAvailable(what: String) = Unit
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bench = BenchmarkLaunch.parse(intent)
        if (bench == null) {
            finish()
            return
        }
        setContentView(
            ComposeView(this).apply {
                setContent {
                    val state = playerState
                    if (state != null) {
                        PlayerScreen(state)
                    } else {
                        Box(Modifier.fillMaxSize().background(Color.Black))
                    }
                }
            },
        )
        startBenchmark(bench)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val bench = BenchmarkLaunch.parse(intent) ?: return
        startBenchmark(bench)
    }

    override fun onStart() {
        super.onStart()
        started = true
        playerState?.onStart()
    }

    override fun onStop() {
        started = false
        playerState?.onStop()
        super.onStop()
    }

    override fun onDestroy() {
        disposeActive()
        backgroundScope.cancel()
        activityJob.cancel()
        super.onDestroy()
    }

    override fun dump(prefix: String, fd: FileDescriptor?, writer: PrintWriter, args: Array<out String>?) {
        if (args?.contains(DUMP_TELEMETRY_ARG) == true) {
            val fixture = activeFixtureId
            if (fixture != null && activeTelemetryEnabled) {
                val reportFile = File(File(applicationContext.filesDir, "telemetry"), "$fixture.json")
                if (reportFile.isFile) {
                    writer.println(DUMP_BEGIN)
                    writer.println(reportFile.readText())
                    writer.println(DUMP_END)
                }
            }
            return
        }
        super.dump(prefix, fd, writer, args)
    }

    private fun startBenchmark(bench: BenchmarkLaunch) {
        disposeActive()
        val scope = CoroutineScope(SupervisorJob(activityJob) + Dispatchers.Main.immediate)
        sessionScope = scope
        activeFixtureId = bench.fixtureId
        activeTelemetryEnabled = bench.telemetryEnabled
        // Remove any prior run's report for this fixture id so an incomplete retry can never dump stale evidence.
        runCatching { File(File(applicationContext.filesDir, "telemetry"), "${bench.fixtureId}.json").delete() }
        val deps = PlaybackDeps(
            context = applicationContext,
            resumeRows = { TemporaryResumeRows() },
            serverConfig = { bench.serverConfig },
            background = backgroundScope,
        )
        playerState = PlayerState(
            titleId = bench.fixtureId,
            season = null,
            episode = null,
            initialSourceIndex = 0,
            data = bench.data(),
            nav = nav,
            scope = scope,
            deps = deps,
            engines = bench.engineFactory(deps, testControllerFactory),
            serverMissing = { false },
            sourceChosenByViewer = true,
            initiallyStarted = started,
        )
    }

    private fun disposeActive() {
        playerState?.release()
        playerState = null
        sessionScope?.cancel()
        sessionScope = null
        activeFixtureId = null
        activeTelemetryEnabled = false
    }

    companion object {
        const val DUMP_TELEMETRY_ARG = "--velvet-telemetry"
        const val DUMP_BEGIN = "VELVET_TELEMETRY_JSON_BEGIN"
        const val DUMP_END = "VELVET_TELEMETRY_JSON_END"

        @Volatile
        internal var testControllerFactory: ((PlaybackResumeStore) -> StreamController)? = null
    }
}
