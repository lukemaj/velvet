package com.velvet.tv.app

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import com.velvet.fake.FakeCatalog
import com.velvet.tv.app.data.ContentKey
import com.velvet.tv.app.data.readTorrentProgress
import com.velvet.feature.account.AboutScreen
import com.velvet.feature.account.AboutState
import com.velvet.feature.account.AddonsScreen
import com.velvet.feature.account.AddonsState
import com.velvet.feature.account.FinishingSignOutScreen
import com.velvet.feature.account.FinishingSignOutState
import com.velvet.feature.account.SettingsScreen
import com.velvet.feature.account.SettingsState
import com.velvet.feature.account.SignInScreen
import com.velvet.feature.account.SignInState
import com.velvet.feature.account.TextEntryScreen
import com.velvet.feature.account.TextEntryState
import com.velvet.feature.account.TrackSettingsScreen
import com.velvet.feature.account.TrackSettingsState
import com.velvet.feature.account.TraktConnectScreen
import com.velvet.feature.account.TraktConnectState
import com.velvet.feature.account.TraktListsScreen
import com.velvet.feature.account.TraktListsState
import com.velvet.fake.fakeVelvetData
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
import com.velvet.ui.Motion
import com.velvet.ui.RemoteKey
import com.velvet.ui.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    // Everything a screen starts is a child of this job and ends with the activity.
    private val activityJob = SupervisorJob()
    private val activityScope = CoroutineScope(activityJob + Dispatchers.Main.immediate)
    private lateinit var navigator: AppNavigator
    private var handledDown = false
    private var lastRepeatAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val graph = (application as VelvetApp).graph
        val debuggable = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        val data: VelvetData
        if (intent?.getBooleanExtra(EXTRA_DEMO, false) == true) {
            // Demo mode: the synthetic catalog, no account, nothing leaves the TV. Used for
            // screenshots, the Baseline Profile run and benchmarks:
            //   am start -n com.velvet.tv/.app.MainActivity --ez velvet.demo true
            // A stream to exercise real playback can ride along: --es velvet.demo_stream_url <url>
            val demoStreamUrl = intent?.getStringExtra(EXTRA_DEMO_STREAM_URL)?.takeIf { it.isNotBlank() }
            data = fakeVelvetData(demoStreamUrl) { report ->
                // Debuggable builds log playback moments (never titles) so the hook can be checked by hand.
                if (debuggable) Log.d("VelvetPlayback", "moment=${report.moment} positionMs=${report.positionMs} durationMs=${report.durationMs}")
            }
            navigator = AppNavigator(
                data, PlaybackDeps(applicationContext, { graph.demoResumeRows }, serverConfig = { null }, background = graph.background),
                activityJob, version = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty(),
                knowsTitle = { FakeCatalog.title(it) != null },
            )
            if (intent?.getBooleanExtra(EXTRA_PUBLISH_WATCH_NEXT, false) == true) {
                // Synthetic titles stay off the launcher unless a test asks for them.
                activityScope.launch { WatchNextPublisher(applicationContext).sync(FakeCatalog.continueWatching) }
            }
        } else {
            // The account's own addons, library and watchlist through :core:data.
            val real = graph.real
            data = real.data
            navigator = AppNavigator(
                data,
                PlaybackDeps(
                    applicationContext,
                    // Positions are the signed-in account's; the graph decides which table an engine may use.
                    resumeRows = graph::resumeRowsForEngine,
                    serverConfig = { real.serverConfig }, background = graph.background,
                    torrentProgress = { torrent -> readTorrentProgress(real.serverConfig, torrent) },
                ),
                activityJob, knowsTitle = { ContentKey.parse(it) != null },
                account = graph.client.account, real = real, version = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty(),
            )
        }

        setContent { VelvetRoot(navigator, data) }

        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        val link = intent?.data?.let(PlayLink::parse) ?: return
        navigator.openPlayback(link)
    }

    /**
     * The remote goes straight to the screen on top. Focus is state the
     * screens own, so no key waits on a focus search through the view tree.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val key = remoteKey(event.keyCode) ?: return super.dispatchKeyEvent(event)
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount > 0) {
                    // A held direction repeats at a pace the eye can follow. A held OK repeats
                    // only where the screen asks for it (backspace); nothing else repeats.
                    val direction = key == RemoteKey.Left || key == RemoteKey.Right || key == RemoteKey.Up || key == RemoteKey.Down
                    val okRepeat = key == RemoteKey.Enter && navigator.top?.state?.okRepeats == true
                    if (!direction && !okRepeat) return true
                    if (event.eventTime - lastRepeatAt < HELD_KEY_INTERVAL_MS) return true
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

    override fun onStart() {
        super.onStart()
        navigator.onStart()
    }

    override fun onStop() {
        navigator.onStop()
        super.onStop()
    }

    override fun onDestroy() {
        // Screens first (a player releases its decoder), then whatever they started.
        navigator.dispose()
        activityJob.cancel()
        super.onDestroy()
    }

    companion object {
        /** At most one move per this many milliseconds while a key is held: about 11 a second. */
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

/** The screen on top of the stack, with the prototype's 220 ms crossfade between screens. */
@Composable
private fun VelvetRoot(navigator: AppNavigator, data: VelvetData) {
    Box(Modifier.fillMaxSize().drawBehind { drawRect(Color.Black) }) {
        AnimatedContent(
            targetState = navigator.top,
            contentKey = { it?.id },
            transitionSpec = {
                val spec = tween<Float>(Motion.PAGE_MS, easing = Motion.Ease)
                // Forward: the new screen settles in from slightly large. Back: the reverse.
                val enterFrom = if (navigator.popping) 0.985f else 1.03f
                val exitTo = if (navigator.popping) 1.03f else 0.985f
                (fadeIn(tween(Motion.PAGE_MS)) + scaleIn(spec, initialScale = enterFrom)) togetherWith
                    (fadeOut(tween(Motion.PAGE_MS)) + scaleOut(spec, targetScale = exitTo))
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
