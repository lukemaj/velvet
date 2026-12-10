package com.velvet.tv.app

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.ComposeView
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.velvet.fake.FakeCatalog
import com.velvet.fake.fakeVelvetData
import com.velvet.feature.account.*
import com.velvet.feature.api.VelvetData
import com.velvet.feature.details.DetailsScreen
import com.velvet.feature.details.DetailsState
import com.velvet.feature.home.HomeScreen
import com.velvet.feature.home.HomeState
import com.velvet.feature.player.PlaybackDeps
import com.velvet.feature.player.PlayerScreen
import com.velvet.feature.player.PlayerState
import com.velvet.feature.search.SearchScreen
import com.velvet.feature.search.SearchState
import com.velvet.tv.app.data.ContentKey
import com.velvet.tv.app.data.readTorrentProgress
import com.velvet.ui.Motion
import com.velvet.ui.RemoteKey
import com.velvet.ui.Toast
import com.velvet.ui.shouldInvalidateAccessibilitySemantics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val activityJob = SupervisorJob()
    private val activityScope = CoroutineScope(activityJob + Dispatchers.Main.immediate)
    private lateinit var navigator: AppNavigator
    private var realServerConfig: () -> com.velvet.core.model.RemoteServerConfig? = { null }
    private var handledDown = false
    private var lastRepeatAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val graph = (application as VelvetApp).graph
        val debuggable = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        val versionName = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        val data: VelvetData
        if (intent?.getBooleanExtra(EXTRA_DEMO, false) == true) {
            val demoStreamUrl = intent?.getStringExtra(EXTRA_DEMO_STREAM_URL)?.takeIf { it.isNotBlank() }
            data = fakeVelvetData(demoStreamUrl) { r ->
                if (debuggable) Log.d("VelvetPlayback", "moment=${r.moment} positionMs=${r.positionMs} durationMs=${r.durationMs}")
            }
            navigator = AppNavigator(
                data, PlaybackDeps(applicationContext, { graph.demoResumeRows }, serverConfig = { null }, background = graph.background),
                activityJob, version = versionName, knowsTitle = { FakeCatalog.title(it) != null },
            )
            if (intent?.getBooleanExtra(EXTRA_PUBLISH_WATCH_NEXT, false) == true) {
                activityScope.launch { WatchNextPublisher(applicationContext).sync(FakeCatalog.continueWatching) }
            }
        } else {
            val real = graph.real
            realServerConfig = { real.serverConfig }
            data = real.data
            navigator = AppNavigator(
                data,
                PlaybackDeps(
                    applicationContext, graph::resumeRowsForEngine, serverConfig = { real.serverConfig }, background = graph.background,
                    torrentProgress = { torrent -> readTorrentProgress(real.serverConfig, torrent, client = graph.httpClient) },
                ),
                activityJob, account = graph.client.account, real = real, version = versionName,
                knowsTitle = { ContentKey.parse(it) != null },
            )
        }
        val root = object : FrameLayout(this) {
            override fun onRequestSendAccessibilityEvent(child: View, event: AccessibilityEvent): Boolean {
                val type = event.eventType
                if ((type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED || type == AccessibilityEvent.TYPE_VIEW_SCROLLED) &&
                    !shouldInvalidateAccessibilitySemantics(context)
                ) {
                    return false
                }
                return super.onRequestSendAccessibilityEvent(child, event)
            }
        }
        val composeView = ComposeView(this).apply {
            setContent { VelvetRoot(navigator, data) }
        }
        root.addView(composeView)
        setContentView(root)
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handleIntent(intent) }
    private fun handleIntent(intent: Intent?) {
        BenchmarkLaunch.parse(intent, realServerConfig)?.let { navigator.openBenchmark(it); return }
        intent?.data?.let(PlayLink::parse)?.let(navigator::openPlayback)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val key = remoteKey(event.keyCode) ?: return super.dispatchKeyEvent(event)
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount > 0) {
                    val direction = key == RemoteKey.Left || key == RemoteKey.Right || key == RemoteKey.Up || key == RemoteKey.Down
                    val okRepeat = key == RemoteKey.Enter && navigator.top?.state?.okRepeats == true
                    if ((!direction && !okRepeat) || event.eventTime - lastRepeatAt < HELD_KEY_INTERVAL_MS) return true
                }
                lastRepeatAt = event.eventTime
                val heldForMs = if (event.repeatCount > 0) (event.eventTime - event.downTime).coerceAtLeast(0L) else 0L
                handledDown = navigator.onKey(key, event.repeatCount, heldForMs)
                return handledDown || super.dispatchKeyEvent(event)
            }
            KeyEvent.ACTION_UP -> return handledDown || super.dispatchKeyEvent(event)
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onStart() { super.onStart(); navigator.onStart() }
    override fun onStop() { navigator.onStop(); super.onStop() }
    override fun onDestroy() { navigator.dispose(); activityJob.cancel(); super.onDestroy() }

    companion object {
        const val HELD_KEY_INTERVAL_MS = 90L
        const val EXTRA_DEMO = "velvet.demo"
        const val EXTRA_DEMO_STREAM_URL = "velvet.demo_stream_url"
        const val EXTRA_PUBLISH_WATCH_NEXT = "velvet.publish_watch_next"

        fun remoteKey(keyCode: Int): RemoteKey? = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> RemoteKey.Left
            KeyEvent.KEYCODE_DPAD_RIGHT -> RemoteKey.Right
            KeyEvent.KEYCODE_DPAD_UP -> RemoteKey.Up
            KeyEvent.KEYCODE_DPAD_DOWN -> RemoteKey.Down
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_BUTTON_A -> RemoteKey.Enter
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_BUTTON_B -> RemoteKey.Back
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> RemoteKey.PlayPause
            KeyEvent.KEYCODE_MEDIA_PLAY -> RemoteKey.Play
            KeyEvent.KEYCODE_MEDIA_PAUSE -> RemoteKey.Pause
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> RemoteKey.FastForward
            KeyEvent.KEYCODE_MEDIA_REWIND -> RemoteKey.Rewind
            else -> null
        }
    }
}

@Composable
private fun VelvetRoot(navigator: AppNavigator, data: VelvetData) {
    Box(Modifier.fillMaxSize()) {
        AnimatedContent(
            targetState = navigator.top,
            contentKey = { it?.id },
            transitionSpec = {
                val spec = tween<Float>(Motion.PAGE_MS, easing = Motion.Ease)
                val enterFrom = if (navigator.popping) 0.985f else 1.03f
                val exitTo = if (navigator.popping) 1.03f else 0.985f
                (fadeIn(tween(Motion.PAGE_MS)) + scaleIn(spec, enterFrom)) togetherWith
                    (fadeOut(tween(Motion.PAGE_MS)) + scaleOut(spec, exitTo))
            },
            label = "screen",
        ) { entry ->
            when (val state = entry?.state) {
                is HomeState -> HomeScreen(state, data.watchState)
                is DetailsState -> DetailsScreen(state, data.watchState)
                is SearchState -> SearchScreen(state)
                is PlayerState -> PlayerScreen(state)
                is SignInState -> SignInScreen(state)
                is FinishingSignOutState -> FinishingSignOutScreen(state)
                is SettingsState -> SettingsScreen(state)
                is AddonsState -> AddonsScreen(state)
                is TraktConnectState -> TraktConnectScreen(state)
                is TextEntryState -> TextEntryScreen(state)
                is AboutState -> AboutScreen(state)
                is TraktListsState -> TraktListsScreen(state)
                is TrackSettingsState -> TrackSettingsScreen(state)
                else -> Box(Modifier.fillMaxSize())
            }
        }
        Toast(navigator.toast)
    }
}
