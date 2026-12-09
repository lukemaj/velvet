package com.velvet.tv

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.ui.SubtitleView
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.SeriesInfo
import com.velvet.core.model.StreamSource
import com.velvet.core.model.TelemetryRedactor
import com.velvet.core.storage.DebugConfigStore
import com.velvet.core.storage.PlaybackResumeStore
import com.velvet.player.LoadControlConfig
import com.velvet.player.PlaybackRequest
import com.velvet.player.PlayerUiState
import com.velvet.player.VelvetPlayerController
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Bare unstyled Milestone 1 debug benchmark harness.
 * Accepts runtime stream/server config via `adb shell am start --es/--ei/--ez` extras
 * or app-private storage (zero hardcoded URLs or infoHashes).
 */
class MainActivity : AppCompatActivity() {
    private lateinit var resumeStore: PlaybackResumeStore
    private lateinit var debugConfigStore: DebugConfigStore
    internal lateinit var controller: VelvetPlayerController
    private val launchSequence = LaunchSequence()

    private lateinit var surfaceView: SurfaceView
    private lateinit var subtitleView: SubtitleView
    private lateinit var hudTextView: TextView
    private lateinit var pcmBadgeView: TextView
    private lateinit var manualInputContainer: LinearLayout
    private lateinit var serverUrlInput: EditText
    private lateinit var streamUrlInput: EditText

    private var hudVisible: Boolean = true

    /**
     * Launch extras of the stream this activity is playing (explicit launch or manual entry), kept
     * across recreation so a recreated activity plays its own source, not another source's Room row.
     * Null when playback came from a Room relaunch (the Room row is then its own source).
     */
    private var playingExtras: Bundle? = null
    private var stopped: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        resumeStore = AppStores.resumeStore(applicationContext)
        debugConfigStore = DebugConfigStore(applicationContext)
        controller = VelvetPlayerController(
            context = applicationContext,
            resumeStore = resumeStore,
            supportedDisplayModesCount = querySupportedDisplayModesCount(),
        )

        setContentView(buildBareHarnessView())
        controller.attachViews(surfaceView, subtitleView)

        lifecycleScope.launch {
            controller.uiState.collectLatest { state ->
                renderState(state)
            }
        }

        // A recreated activity (configuration change, or restored after process death) still carries
        // its original launch intent; replaying it would restart at 0 with the launch defaults.
        // Treat it as a relaunch: resume from Room with the content's saved subtitle choice. With
        // no Room row yet (nothing was shown before the recreate), start the launch intent again.
        // A recreated activity keeps the source it was playing; Room supplies only position and the
        // saved subtitle choice. Without a known source it resumes the Room row, else the launch intent.
        val playing = savedInstanceState?.getBundle(STATE_PLAYING_EXTRAS)
        when {
            playing != null -> startFromExtras(playing, recreated = true)
            savedInstanceState != null ->
                relaunchFromSaved(extras = relaunchExtrasForResume(intent?.extras), none = { handleLaunchIntent(intent, keepSavedSubtitles = true) })
            else -> handleLaunchIntent(intent)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        playingExtras?.let { outState.putBundle(STATE_PLAYING_EXTRAS, it) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        stopped = false
        handleLaunchIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        if (!stopped) return
        stopped = false
        val playing = playingExtras
        when {
            playing != null -> startFromExtras(playing, recreated = true)
            manualInputContainer.visibility != View.VISIBLE ->
                relaunchFromSaved(extras = relaunchExtrasForResume(intent?.extras), none = { showManualInput() })
        }
    }

    override fun onStop() {
        super.onStop()
        stopped = true
        controller.onStop()
    }

    override fun onDestroy() {
        controller.detachViews()
        controller.release()
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (manualInputContainer.visibility == View.VISIBLE) {
            return super.onKeyDown(keyCode, event)
        }
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            -> {
                controller.togglePlayPause()
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                controller.seekTo(controller.uiState.value.positionMs + 30_000L)
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                controller.seekTo((controller.uiState.value.positionMs - 30_000L).coerceAtLeast(0L))
                true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                val enabled = !controller.uiState.value.subtitlesEnabled
                controller.setSubtitlesEnabled(enabled)
                debugConfigStore.getLastContentKey()?.let { key ->
                    val language = debugConfigStore.getSubtitleChoice(key)?.language
                    debugConfigStore.saveSubtitleChoice(key, enabled, language)
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                hudVisible = !hudVisible
                hudTextView.visibility = if (hudVisible) View.VISIBLE else View.GONE
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    /** [keepSavedSubtitles]: a recreated activity keeps the viewer's saved subtitle choice over the intent's. */
    private fun handleLaunchIntent(intent: Intent?, keepSavedSubtitles: Boolean = false) {
        val extras = intent?.extras
        if (extras != null && hasPlaybackExtras(extras) && startFromExtras(extras, recreated = keepSavedSubtitles)) return
        relaunchFromSaved(extras, none = { showManualInput() })
    }

    /**
     * Starts the stream described by launch [extras]. A [recreated] activity keeps that source but
     * takes the position from Room (the controller's resume lookup) and the saved subtitle choice.
     * Returns false when the extras do not describe a playable stream.
     */
    private fun startFromExtras(extras: Bundle, recreated: Boolean): Boolean {
        val parsed = parsePlaybackRequest(extras) ?: return false
        val saved = debugConfigStore.getSubtitleChoice(parsed.contentKey)
        val request = if (recreated) {
            parsed.copy(
                subtitlesEnabled = saved?.enabled ?: parsed.subtitlesEnabled,
                preferredSubtitleLanguage = if (saved != null) saved.language else parsed.preferredSubtitleLanguage,
                resumeFromSaved = true,
                simulateExpiredUrl = null,
            )
        } else {
            parsed
        }
        playingExtras = velvetExtras(extras)
        manualInputContainer.visibility = View.GONE
        request.serverConfig?.let { debugConfigStore.saveServerConfig(it) }
        debugConfigStore.saveLastContentKey(request.contentKey)
        debugConfigStore.saveSubtitleChoice(request.contentKey, request.subtitlesEnabled, request.preferredSubtitleLanguage)
        launchSequence.startNow { controller.start(request) }
        return true
    }

    /**
     * Process-death relaunch recovery: resume the last content from Room. [extras] may override
     * bench settings; [none] runs when there is nothing to resume.
     */
    private fun relaunchFromSaved(extras: Bundle?, none: () -> Unit) {
        val lastKey = debugConfigStore.getLastContentKey()
        if (lastKey != null) {
            lifecycleScope.launch {
                launchSequence.resumeThenStart(
                    // Through the save queue (an immediate reopen after a source switch sees that switch),
                    // patient enough for a slow first Room open on a cold relaunch.
                    lookup = { controller.readResumeRecord(lastKey, RELAUNCH_LOOKUP_DEADLINE_MS) },
                    none = none,
                    start = start@{ saved ->
                    // A lookup that completes after onStop must not start playback in the background.
                    if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) return@start
                    val serverCfg = debugConfigStore.getServerConfig()
                    val simulateExpired = extras?.getString(EXTRA_SIMULATE_EXPIRED_URL)
                    val telemetryEnabled = extras?.getBoolean(
                        EXTRA_TELEMETRY_ENABLED,
                        debugConfigStore.isDeveloperTelemetryEnabled(BuildConfig.DEBUG),
                    ) ?: debugConfigStore.isDeveloperTelemetryEnabled(BuildConfig.DEBUG)
                    manualInputContainer.visibility = View.GONE
                    playingExtras = null // the Room row is this playback's own source
                    // An explicit extra wins; otherwise the relaunch restores the content's last subtitle choice.
                    val savedSubtitles = debugConfigStore.getSubtitleChoice(lastKey)
                    controller.start(
                        PlaybackRequest(
                            fixtureId = TelemetryRedactor.sanitizeFixtureId(extras?.getString(EXTRA_FIXTURE_ID) ?: lastKey),
                            contentKey = lastKey,
                            source = saved.source,
                            serverConfig = serverCfg,
                            subtitlesEnabled = extras?.takeIf { it.containsKey(EXTRA_SUBTITLES_ENABLED) }
                                ?.getBoolean(EXTRA_SUBTITLES_ENABLED)
                                ?: savedSubtitles?.enabled
                                ?: false,
                            preferredSubtitleLanguage = extras?.getString(EXTRA_SUBTITLE_LANG) ?: savedSubtitles?.language,
                            windowSec = extras?.getInt(EXTRA_WINDOW_SEC, 0) ?: 0,
                            tailSec = extras?.getInt(EXTRA_TAIL_SEC, 10) ?: 10,
                            simulateExpiredUrl = simulateExpired,
                            resumeFromSaved = true,
                            telemetryEnabled = telemetryEnabled,
                        ),
                        // One record: this row's source and its position together (no second Room read).
                        saved,
                    )
                    },
                )
            }
        } else {
            none()
        }
    }

    private fun hasPlaybackExtras(extras: Bundle): Boolean =
        extras.containsKey(EXTRA_STREAM_URL) ||
            extras.containsKey(EXTRA_INFO_HASH) ||
            extras.containsKey(EXTRA_SOURCE_TYPE)

    /**
     * Launch extras to carry across an `onStop` -> `onStart` or recreated Room relaunch: keeps
     * benchmark fixture, scoring window, tail, and telemetry settings while dropping one-shot
     * expired-URL simulation and letting the viewer's saved subtitle toggle win.
     */
    private fun relaunchExtrasForResume(raw: Bundle?): Bundle? = raw?.let {
        velvetExtras(it).apply {
            remove(EXTRA_SIMULATE_EXPIRED_URL)
            remove(EXTRA_SUBTITLES_ENABLED)
        }
    }

    private fun parsePlaybackRequest(extras: Bundle): PlaybackRequest? {
        val rawServerUrl = extras.getString(EXTRA_SERVER_URL)
        val serverConfig = if (!rawServerUrl.isNullOrBlank()) {
            RemoteServerConfig.parse(rawServerUrl).getOrNull()
        } else {
            debugConfigStore.getServerConfig()
        }

        val sourceType = extras.getString(EXTRA_SOURCE_TYPE)?.lowercase()
        val infoHash = extras.getString(EXTRA_INFO_HASH)?.trim()
        val streamUrl = extras.getString(EXTRA_STREAM_URL)?.trim()

        val source: StreamSource = when {
            sourceType == "remote_torrent" || (!infoHash.isNullOrBlank() && streamUrl.isNullOrBlank()) -> {
                if (infoHash.isNullOrBlank() || serverConfig == null) return null
                val rawFileIdx = extras.getInt(EXTRA_FILE_IDX, -1)
                val fileIdx = if (rawFileIdx >= 0) rawFileIdx else null
                val rawSources = extras.getString(EXTRA_SOURCES).orEmpty()
                    .split(",")
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                val season = extras.getInt(EXTRA_SEASON, -1).takeIf { it >= 0 }
                val episode = extras.getInt(EXTRA_EPISODE, -1).takeIf { it >= 0 }
                val seriesInfo = if (season != null || episode != null) SeriesInfo(season, episode) else null
                StreamSource.RemoteTorrent(
                    infoHash = infoHash,
                    fileIdx = fileIdx,
                    sources = rawSources,
                    seriesInfo = seriesInfo,
                )
            }
            !streamUrl.isNullOrBlank() -> {
                runCatching { StreamSource.DirectHttp(url = streamUrl) }.getOrNull() ?: return null
            }
            else -> return null
        }

        val fixtureId = TelemetryRedactor.sanitizeFixtureId(extras.getString(EXTRA_FIXTURE_ID) ?: "debug_run")
        val contentKey = TelemetryRedactor.sanitizeFixtureId(extras.getString(EXTRA_CONTENT_KEY) ?: fixtureId)
        val telemetryDefault = debugConfigStore.isDeveloperTelemetryEnabled(BuildConfig.DEBUG)
        val telemetryEnabled = extras.getBoolean(EXTRA_TELEMETRY_ENABLED, telemetryDefault)
        val targetBufferMb = extras.getInt(EXTRA_TARGET_BUFFER_MB, 0)
        val loadControlConfig = if (targetBufferMb > 0) {
            LoadControlConfig(targetBufferBytes = targetBufferMb * 1024 * 1024)
        } else {
            LoadControlConfig()
        }
        hudVisible = extras.getBoolean(EXTRA_SHOW_HUD, true)
        hudTextView.visibility = if (hudVisible) View.VISIBLE else View.GONE

        return PlaybackRequest(
            fixtureId = fixtureId,
            contentKey = contentKey,
            source = source,
            serverConfig = serverConfig,
            subtitlesEnabled = extras.getBoolean(EXTRA_SUBTITLES_ENABLED, false),
            preferredSubtitleLanguage = extras.getString(EXTRA_SUBTITLE_LANG),
            preferredAudioMime = extras.getString(EXTRA_PREFERRED_AUDIO_MIME),
            windowSec = extras.getInt(EXTRA_WINDOW_SEC, 0),
            tailSec = extras.getInt(EXTRA_TAIL_SEC, 10),
            seekScheduleSec = parseLongCsv(extras.getString(EXTRA_SEEK_SCHEDULE_SEC)),
            seekTargetsSec = parseLongCsv(extras.getString(EXTRA_SEEK_TARGETS_SEC)),
            windowStartsAfterLastSeek = extras.getBoolean(EXTRA_WINDOW_AFTER_LAST_SEEK, false),
            selfCheckInjectGapMs = extras.getInt(EXTRA_SELF_CHECK_INJECT_GAP_MS, 0),
            simulateExpiredUrl = extras.getString(EXTRA_SIMULATE_EXPIRED_URL),
            resumeFromSaved = extras.getBoolean(EXTRA_RESUME_FROM_SAVED, false),
            telemetryEnabled = telemetryEnabled,
            loadControlConfig = loadControlConfig,
        )
    }

    private fun parseLongCsv(raw: String?): List<Long> =
        raw.orEmpty()
            .split(",")
            .mapNotNull { it.trim().toLongOrNull() }
            .filter { it >= 0L }

    private fun showManualInput() {
        manualInputContainer.visibility = View.VISIBLE
        serverUrlInput.setText(debugConfigStore.getServerConfig()?.baseUrl.orEmpty())
    }

    private fun renderState(state: PlayerUiState) {
        pcmBadgeView.visibility = if (state.audioState.showPcmBadge) View.VISIBLE else View.GONE
        pcmBadgeView.text = if (state.audioState.fallbackReason != null) {
            "PCM FALLBACK"
        } else {
            "PCM"
        }

        if (!hudVisible) return
        val lines = buildString {
            appendLine("Velvet M1 | ${state.fixtureId} | ${state.status}")
            appendLine("Pos: ${state.positionMs / 1000}s / ${state.durationMs / 1000}s | Subs: ${state.subtitlesEnabled} (cues=${state.subtitleCuesObserved})")
            appendLine("Video: ${state.videoDecoder ?: "-"} ${state.videoResolution}")
            appendLine("Audio: ${state.audioState.mode} enc=${state.audioState.encoding} dec=${state.audioState.decoderName ?: "-"}")
            appendLine(
                "Freezes: ${state.freezeCount} (max=${"%.1f".format(state.maxFreezeMs)}ms) | " +
                    "Drops: ${"%.3f".format(state.eligibleDropRatePct)}% | SteadyGETs: ${state.steadyStateHttpOpens}",
            )
            state.lastError?.let { appendLine("Err: $it") }
        }
        hudTextView.text = lines
    }

    private fun buildBareHarnessView(): View {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        // The video plane keeps the stream's aspect ratio (set by the controller) and is letterboxed
        // or pillarboxed on the black root, never stretched to the screen.
        surfaceView = SurfaceView(this)
        val videoFrame = androidx.media3.ui.AspectRatioFrameLayout(this).apply {
            resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
            addView(
                surfaceView,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
            )
        }
        root.addView(
            videoFrame,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            ),
        )

        subtitleView = SubtitleView(this)
        root.addView(
            subtitleView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        hudTextView = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0x88000000.toInt())
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setPadding(16, 12, 16, 12)
        }
        root.addView(
            hudTextView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START,
            ).apply {
                setMargins(24, 24, 24, 24)
            },
        )

        pcmBadgeView = TextView(this).apply {
            text = "PCM"
            setTextColor(Color.BLACK)
            setBackgroundColor(Color.YELLOW)
            typeface = Typeface.DEFAULT_BOLD
            textSize = 14f
            setPadding(18, 10, 18, 10)
            visibility = View.GONE
        }
        root.addView(
            pcmBadgeView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END,
            ).apply {
                setMargins(24, 24, 24, 24)
            },
        )

        manualInputContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xEE111111.toInt())
            setPadding(48, 48, 48, 48)
            visibility = View.GONE
        }

        val heading = TextView(this).apply {
            text = "Velvet M1 Debug Harness (Runtime Config Only)"
            setTextColor(Color.WHITE)
            textSize = 18f
        }
        serverUrlInput = EditText(this).apply {
            hint = "Remote server base URL (http://host:11470)"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY)
            isSingleLine = true
        }
        streamUrlInput = EditText(this).apply {
            hint = "Direct HTTP stream URL"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY)
            isSingleLine = true
        }
        val playButton = Button(this).apply {
            text = "Play Stream"
            setOnClickListener {
                val rawServer = serverUrlInput.text?.toString().orEmpty().trim()
                val cfg = RemoteServerConfig.parse(rawServer).getOrNull()
                if (cfg != null) debugConfigStore.saveServerConfig(cfg)
                val rawUrl = streamUrlInput.text?.toString().orEmpty().trim()
                runCatching { StreamSource.DirectHttp(url = rawUrl) }.getOrNull() ?: return@setOnClickListener
                val manual = Bundle().apply {
                    putString(EXTRA_STREAM_URL, rawUrl)
                    putString(EXTRA_FIXTURE_ID, "manual_debug")
                    putString(EXTRA_CONTENT_KEY, "manual_debug")
                    if (cfg != null) putString(EXTRA_SERVER_URL, cfg.baseUrl)
                    putBoolean(EXTRA_TELEMETRY_ENABLED, true)
                }
                startFromExtras(manual, recreated = false)
            }
        }
        manualInputContainer.addView(heading)
        manualInputContainer.addView(serverUrlInput)
        manualInputContainer.addView(streamUrlInput)
        manualInputContainer.addView(playButton)

        root.addView(
            manualInputContainer,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ).apply {
                setMargins(96, 48, 96, 48)
            },
        )
        return root
    }

    @Suppress("DEPRECATION")
    private fun querySupportedDisplayModesCount(): Int {
        val currentDisplay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display
        } else {
            windowManager.defaultDisplay
        }
        return currentDisplay?.supportedModes?.size ?: 1
    }

    companion object {
        internal const val STATE_PLAYING_EXTRAS = "velvet_playing_extras"
        /** A cold relaunch may wait this long for a slow first Room open before giving up on resume. */
        internal const val RELAUNCH_LOOKUP_DEADLINE_MS = 10_000L
        const val EXTRA_SERVER_URL = "server_url"
        const val EXTRA_SOURCE_TYPE = "source_type"
        const val EXTRA_STREAM_URL = "stream_url"
        const val EXTRA_INFO_HASH = "info_hash"
        const val EXTRA_FILE_IDX = "file_idx"
        const val EXTRA_SOURCES = "sources"
        const val EXTRA_SEASON = "season"
        const val EXTRA_EPISODE = "episode"
        const val EXTRA_FIXTURE_ID = "fixture_id"
        const val EXTRA_CONTENT_KEY = "content_key"
        const val EXTRA_SUBTITLES_ENABLED = "subtitles_enabled"
        const val EXTRA_SUBTITLE_LANG = "subtitle_lang"
        const val EXTRA_PREFERRED_AUDIO_MIME = "preferred_audio_mime"
        const val EXTRA_WINDOW_SEC = "window_sec"
        const val EXTRA_TAIL_SEC = "tail_sec"
        const val EXTRA_SEEK_SCHEDULE_SEC = "seek_schedule_sec"
        const val EXTRA_SEEK_TARGETS_SEC = "seek_targets_sec"
        const val EXTRA_WINDOW_AFTER_LAST_SEEK = "window_after_last_seek"
        const val EXTRA_SELF_CHECK_INJECT_GAP_MS = "self_check_inject_gap_ms"
        const val EXTRA_SIMULATE_EXPIRED_URL = "simulate_expired_url"
        const val EXTRA_RESUME_FROM_SAVED = "resume_from_saved"
        const val EXTRA_TELEMETRY_ENABLED = "telemetry_enabled"
        const val EXTRA_TARGET_BUFFER_MB = "target_buffer_mb"
        /** Velvet's own launch extras: the only keys kept in saved state (never foreign extras). */
        private val VELVET_EXTRAS by lazy {
            listOf(
                EXTRA_SERVER_URL, EXTRA_SOURCE_TYPE, EXTRA_STREAM_URL, EXTRA_INFO_HASH, EXTRA_FILE_IDX, EXTRA_SOURCES,
                EXTRA_SEASON, EXTRA_EPISODE, EXTRA_FIXTURE_ID, EXTRA_CONTENT_KEY, EXTRA_SUBTITLES_ENABLED,
                EXTRA_SUBTITLE_LANG, EXTRA_PREFERRED_AUDIO_MIME, EXTRA_WINDOW_SEC, EXTRA_TAIL_SEC,
                EXTRA_SEEK_SCHEDULE_SEC, EXTRA_SEEK_TARGETS_SEC, EXTRA_WINDOW_AFTER_LAST_SEEK,
                EXTRA_SELF_CHECK_INJECT_GAP_MS, EXTRA_SIMULATE_EXPIRED_URL, EXTRA_RESUME_FROM_SAVED,
                EXTRA_TELEMETRY_ENABLED, EXTRA_TARGET_BUFFER_MB, EXTRA_SHOW_HUD,
            )
        }

        /** Copies only Velvet's own keys (String, Int or Boolean values) out of launch [extras]. */
        @Suppress("DEPRECATION")
        internal fun velvetExtras(extras: Bundle): Bundle = Bundle().apply {
            for (key in VELVET_EXTRAS) {
                if (!extras.containsKey(key)) continue
                when (val value = extras.get(key)) {
                    is String -> putString(key, value)
                    is Int -> putInt(key, value)
                    is Boolean -> putBoolean(key, value)
                }
            }
        }

        const val EXTRA_SHOW_HUD = "show_hud"
    }
}
