package com.velvet.player

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceView
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.ui.SubtitleView
import com.velvet.core.model.AudioPlaybackMode
import com.velvet.core.model.AudioPlaybackState
import com.velvet.core.model.PlaybackResumeRecord
import com.velvet.core.model.PlaybackTelemetryReport
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.StreamSource
import com.velvet.core.model.TelemetryRedactor
import com.velvet.core.stremio.RemoteStreamingServerClient
import com.velvet.core.storage.PlaybackResumeStore
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

data class PlaybackRequest(
    val fixtureId: String,
    val contentKey: String,
    val source: StreamSource,
    val serverConfig: RemoteServerConfig? = null,
    val subtitlesEnabled: Boolean = false,
    val preferredSubtitleLanguage: String? = null,
    val preferredAudioMime: String? = null,
    val windowSec: Int = 0,
    val tailSec: Int = 10,
    val seekScheduleSec: List<Long> = emptyList(),
    val seekTargetsSec: List<Long> = emptyList(),
    val windowStartsAfterLastSeek: Boolean = false,
    val selfCheckInjectGapMs: Int = 0,
    val simulateExpiredUrl: String? = null,
    val resumeFromSaved: Boolean = true,
    val telemetryEnabled: Boolean = true,
    val loadControlConfig: LoadControlConfig = LoadControlConfig(),
)

data class PlayerUiState(
    val fixtureId: String = "idle",
    val status: String = "IDLE",
    val playbackState: Int = Player.STATE_IDLE,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val videoDecoder: String? = null,
    val videoResolution: String = "",
    val audioState: AudioPlaybackState = AudioPlaybackState(),
    val subtitlesEnabled: Boolean = false,
    val subtitleCuesObserved: Int = 0,
    val freezeCount: Int = 0,
    val maxFreezeMs: Double = 0.0,
    val eligibleDropRatePct: Double = 0.0,
    val steadyStateHttpOpens: Int = 0,
    val windowClosed: Boolean = false,
    val tailCompleted: Boolean = false,
    val reportFilePath: String? = null,
    val lastError: String? = null,
)

@OptIn(UnstableApi::class)
class VelvetPlayerController(
    private val context: Context,
    private val resumeStore: PlaybackResumeStore,
    private val serverClient: RemoteStreamingServerClient = RemoteStreamingServerClient(),
    private val supportedDisplayModesCount: Int = 1,
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val json = Json { prettyPrint = true }

    private val _uiState = MutableStateFlow(PlayerUiState())
    val uiState: StateFlow<PlayerUiState> = _uiState.asStateFlow()

    private var surfaceView: SurfaceView? = null
    private var subtitleView: SubtitleView? = null

    private var player: ExoPlayer? = null
    private var trackSelector: DefaultTrackSelector? = null
    private var codecAdapterFactory: ObservingMediaCodecAdapterFactory? = null
    private var callFactory: AbortableCallFactory? = null
    private var transferListener: RedactedTransferListener? = null
    private var metricsTracker = EligibleIntervalMetricsTracker()

    private var currentRequest: PlaybackRequest? = null
    private var currentResolvedUrl: String? = null
    private var videoDecoderCounters: DecoderCounters? = null

    private var videoDecoderName: String? = null
    private var videoMimeType: String? = null
    private var videoWidth: Int = 0
    private var videoHeight: Int = 0
    private var videoColorInfo: String? = null
    private var audioState: AudioPlaybackState = AudioPlaybackState()

    private var prepareStartMonoMs: Long = 0L
    private var firstFrameRendered: Boolean = false
    private var ttffMs: Long? = null
    private var rebufferCount: Int = 0
    private var subtitleCuesObserved: Int = 0
    private var pcmRetryCount: Int = 0
    private var pcmFallbackActive: Boolean = false
    private var expiredUrlRecoveries: Int = 0
    private var selfCheckGapInjected: Boolean = false
    private var selfCheckInjectedAtNs: Long = -1L
    private val startupGate = StartupVideoGate()
    private val sessionGuard = PlaybackSessionGuard()
    private val pcmRetry = OneShotPcmRetry(
        gate = startupGate,
        tracker = { metricsTracker },
        cover = {
            cancelPendingCooldown()
            restartStartupCover()
        },
        rebuild = { positionMs ->
            val req = currentRequest
            val url = currentResolvedUrl
            if (req != null && url != null) {
                buildAndStartExoPlayer(request = req, streamUrl = url, startPositionMs = positionMs, forcePcm = true)
            }
        },
    )
    /** Media3's selection for the item being prepared; a new gate per prepare. */
    @Volatile private var mp4Gate: Mp4SelectionGate? = null
    private var mp4Pruned: Boolean = false
    @Volatile private var firstRenderNs: Long = -1L
    @Volatile private var secondRenderNs: Long = -1L
    private var audioPlayoutStartNs: Long = -1L
    private var revealTimeoutRunnable: Runnable? = null
    private var startupTimelineLogged: Boolean = false
    private var coveredAfterFirstFrameMs: Double = -1.0
    /** Reveal time while waiting for the first rendered frame (audio started before video). */
    @Volatile private var visibleRevealNs: Long = -1L
    /** Startup phase timestamps (elapsedRealtime ms), logged once at the reveal. */
    private val startupMarks = LinkedHashMap<String, Long>()
    private var revealReason: StartupVideoGate.Reason? = null
    private var windowClosed: Boolean = false
    private var windowStartMonoMs: Long = -1L
    private var windowClosedMonoMs: Long = -1L
    private var tailCompleted: Boolean = false
    private var lastSubtitleTrackAutoSelected: Boolean = false
    private var lastAudioTrackAutoSelected: Boolean = false
    private val playerErrors = mutableListOf<String>()

    private var resumeSaverJob: Job? = null
    private var scheduleJob: Job? = null
    private var windowTimerJob: Job? = null
    private var pendingCooldownRunnable: Runnable? = null
    private var pendingSeekCountRemaining: Int = 0

    fun attachViews(surfaceView: SurfaceView, subtitleView: SubtitleView) {
        this.surfaceView = surfaceView
        this.subtitleView = subtitleView
        player?.setVideoSurfaceView(surfaceView)
        applyStartupCover()
    }

    /** Covers the video plane with black while the startup gate is closed. */
    private fun applyStartupCover() {
        surfaceView?.foreground = if (startupGate.revealed) null else ColorDrawable(Color.BLACK)
    }

    /** First moment video is on screen after the reveal (monotonic clock, as logcat -v monotonic). */
    private fun logVideoVisible(visibleNs: Long) {
        visibleRevealNs = -1L
        val positionMs = player?.currentPosition ?: -1L
        logRedacted(
            "VIDEO_VISIBLE fixture=${currentRequest?.fixtureId} visibleMonoS=${"%.3f".format(visibleNs / 1e9)} positionMs=$positionMs",
        )
    }

    private fun restartStartupCover() {
        visibleRevealNs = -1L
        startupGate.reset()
        firstRenderNs = -1L
        secondRenderNs = -1L
        audioPlayoutStartNs = -1L
        startupTimelineLogged = false
        revealTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        revealTimeoutRunnable = null
        applyStartupCover()
    }

    private fun newMp4Gate() {
        mp4Gate = Mp4SelectionGate()
        mp4Pruned = false
    }

    private fun selectedFormatIds(tracks: Tracks): Set<String> =
        tracks.groups.flatMap { group ->
            (0 until group.length).filter { group.isTrackSelected(it) }.mapNotNull { group.getTrackFormat(it).id }
        }.toSet()

    /**
     * Media3 has settled its selection. The first one goes to the MP4 pruner of the current item;
     * a later change re-prepares at the current position, but only if that item was pruned
     * (MKV and unpruned MP4 already have every track and never reload on a toggle).
     */
    private fun onSelectionSettled(tracks: Tracks) {
        val gate = mp4Gate ?: return
        val selected = selectedFormatIds(tracks)
        if (selected.isEmpty()) return
        if (gate.selectedIds == null) {
            gate.offer(selected)
            return
        }
        val kept = gate.keptIds ?: return
        if (mp4Pruned && selected != kept) reprepareForSelection(selected)
    }

    private fun reprepareForSelection(selected: Set<String>) {
        val exo = player ?: return
        val url = currentResolvedUrl ?: return
        val counters = readCounters()
        metricsTracker.onSeekOrTrackSwitchStarted(
            nowNs = System.nanoTime(),
            nowMonoMs = SystemClock.elapsedRealtime(),
            countersRendered = counters.first,
            countersDropped = counters.second,
            recordSeekLatency = false,
        )
        cancelPendingCooldown()
        transferListener?.onSeekOrSwitchStarted()
        val positionMs = exo.currentPosition.coerceAtLeast(0L)
        newMp4Gate()
        exo.setMediaItem(MediaItem.fromUri(url), positionMs)
        exo.prepare()
        logRedacted("MP4_REPREPARE_FOR_SELECTION fixture=${currentRequest?.fixtureId} tracks=${selected.size} positionMs=$positionMs")
    }

    private fun markStartup(phase: String) {
        if (!startupMarks.containsKey(phase)) startupMarks[phase] = SystemClock.elapsedRealtime()
    }

    /** One line splitting startup into phases, relative to the app process start. */
    private fun logStartupPhases() {
        val processStart = android.os.Process.getStartElapsedRealtime()
        val phases = startupMarks.entries.joinToString(" ") { (k, v) -> "$k=${v - processStart}" }
        logRedacted("STARTUP_PHASES fixture=${currentRequest?.fixtureId} msSinceProcessStart: $phases")
    }

    private fun revealVideo(reason: StartupVideoGate.Reason?) {
        if (reason == null) return
        markStartup("reveal")
        logStartupPhases()
        revealTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        revealTimeoutRunnable = null
        applyStartupCover()
        val revealNs = System.nanoTime()
        val counters = readCounters()
        metricsTracker.onVideoRevealed(revealNs, counters.first, counters.second)
        // The scored window starts when the viewer can see video, so it covers its full duration.
        currentRequest?.let { req ->
            if (!req.windowStartsAfterLastSeek && req.windowSec > 0) startScoredWindowTimer(req)
        }
        val firstNs = firstRenderNs
        if (firstNs >= 0L) logVideoVisible(VideoVisibleClock.visibleAtNs(revealNs, firstNs)) else visibleRevealNs = revealNs
        val heldMs = if (firstRenderNs >= 0L) (revealNs - firstRenderNs) / 1_000_000.0 else -1.0
        coveredAfterFirstFrameMs = heldMs
        revealReason = reason
        val positionMs = player?.currentPosition ?: -1L
        logRedacted(
            "VIDEO_REVEALED fixture=${currentRequest?.fixtureId} reason=$reason " +
                "coveredAfterFirstFrameMs=${"%.1f".format(heldMs)} positionMs=$positionMs",
        )
    }

    fun detachViews() {
        player?.clearVideoSurfaceView(surfaceView)
        this.surfaceView = null
        this.subtitleView = null
    }

    fun start(request: PlaybackRequest) {
        releasePlayerInternal(saveResume = false)
        resetSessionMetrics(request)

        val safeFixtureId = TelemetryRedactor.sanitizeFixtureId(request.fixtureId)
        val sanitizedRequest = request.copy(fixtureId = safeFixtureId)
        currentRequest = sanitizedRequest
        pendingSeekCountRemaining = sanitizedRequest.seekScheduleSec.size
        metricsTracker.setScoringArmed(!sanitizedRequest.windowStartsAfterLastSeek || sanitizedRequest.seekScheduleSec.isEmpty())

        _uiState.value = PlayerUiState(
            fixtureId = safeFixtureId,
            status = "RESOLVING",
            subtitlesEnabled = sanitizedRequest.subtitlesEnabled,
        )

        val sessionToken = sessionGuard.begin()
        startupMarks.clear()
        markStartup("start")
        val flow = StartFlow(
            guard = sessionGuard,
            lookupResume = {
                val record = if (sanitizedRequest.resumeFromSaved) {
                    runCatching { resumeStore.get(sanitizedRequest.contentKey) }.getOrNull()
                } else {
                    null
                }
                markStartup("resumeLookup")
                record
            },
            resolveUrl = { savedRecord ->
                when {
                    !sanitizedRequest.simulateExpiredUrl.isNullOrBlank() -> sanitizedRequest.simulateExpiredUrl
                    savedRecord?.lastResolvedUrl != null && sanitizedRequest.source is StreamSource.RemoteTorrent ->
                        savedRecord.lastResolvedUrl!!
                    else -> resolveFreshStreamUrl(sanitizedRequest)
                }
            },
            build = { url, savedRecord ->
                markStartup("urlResolved")
                currentResolvedUrl = url
                buildAndStartExoPlayer(
                    request = sanitizedRequest,
                    streamUrl = url,
                    startPositionMs = savedRecord?.positionMs ?: 0L,
                    forcePcm = false,
                )
            },
        )
        scope.launch {
            try {
                flow.run(sessionToken)
            } catch (e: Exception) {
                if (!sessionGuard.isCurrent(sessionToken)) return@launch
                val redacted = TelemetryRedactor.redactText(e.message ?: e.javaClass.simpleName)
                playerErrors.add("resolve_failed:$redacted")
                logRedacted("ERROR fixture=$safeFixtureId resolve_failed=$redacted")
                _uiState.value = _uiState.value.copy(status = "ERROR", lastError = redacted)
                writeTelemetryReport()
            }
        }
    }

    private suspend fun resolveFreshStreamUrl(request: PlaybackRequest): String =
        when (val source = request.source) {
            is StreamSource.DirectHttp -> source.url
            is StreamSource.RemoteTorrent -> {
                val cfg = requireNotNull(request.serverConfig) {
                    "RemoteServerConfig is required for RemoteTorrent playback"
                }
                serverClient.resolveTorrent(cfg, source).url
            }
        }

    private fun buildAndStartExoPlayer(
        request: PlaybackRequest,
        streamUrl: String,
        startPositionMs: Long,
        forcePcm: Boolean,
    ) {
        releasePlayerOnly()

        val requestHeaders = (request.source as? StreamSource.DirectHttp)?.requestHeaders.orEmpty()
        val abortable = AbortableCallFactory(requestHeaders = requestHeaders)
        callFactory = abortable

        val xfer = RedactedTransferListener(isExcludedWindow = { metricsTracker.isExcluded() })
        transferListener = xfer

        val httpFactory = OkHttpDataSource.Factory(abortable)
            .setTransferListener(xfer)
        val extractorsFactory = VelvetExtractorsFactory(
            mp4Gate = { mp4Gate },
            onMp4Pruned = { keptIds, droppedTrackIds ->
                mainHandler.post {
                    mp4Pruned = true
                    logRedacted(
                        "MP4_TRACKS_PRUNED fixture=${currentRequest?.fixtureId} kept=${keptIds.size} dropped=${droppedTrackIds.size}",
                    )
                }
            },
        )
        newMp4Gate()
        val mediaSourceFactory = DefaultMediaSourceFactory(appContext, extractorsFactory)
            .setDataSourceFactory(httpFactory)
            .setLoadErrorHandlingPolicy(FailFastExpiredUrlLoadErrorHandlingPolicy())

        val observingCodecFactory = ObservingMediaCodecAdapterFactory(
            context = appContext,
            observer = { _, renderTimeNs ->
                onHardwareFrameRendered(renderTimeNs)
            },
            selfCheckInjectGapMs = if (forcePcm) 0 else request.selfCheckInjectGapMs,
            onSelfCheckGapInjected = {
                selfCheckInjectedAtNs = System.nanoTime()
                selfCheckGapInjected = true
                logRedacted("SELF_CHECK_GAP_INJECTED fixture=${request.fixtureId} gapMs=${request.selfCheckInjectGapMs}")
            },
        )
        codecAdapterFactory = observingCodecFactory

        val renderersFactory = VelvetRenderersFactory(
            context = appContext,
            codecAdapterFactory = observingCodecFactory,
            forcePcmFallback = forcePcm,
        )

        val selector = DefaultTrackSelector(appContext).apply {
            val builder = buildUponParameters()
                .setTunnelingEnabled(false)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !request.subtitlesEnabled)
            if (request.subtitlesEnabled && !request.preferredSubtitleLanguage.isNullOrBlank()) {
                builder.setPreferredTextLanguage(request.preferredSubtitleLanguage)
            }
            parameters = builder.build()
        }
        trackSelector = selector

        val loadControl = BoundedLoadControlFactory.create(request.loadControlConfig)
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        val exo = ExoPlayer.Builder(appContext, renderersFactory)
            .setMediaSourceFactory(mediaSourceFactory)
            .setTrackSelector(selector)
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .build()

        // Single-mode displays (e.g. TCL 3840x2160@60) MUST disable AFR to prevent decoder re-init flaps.
        if (supportedDisplayModesCount <= 1) {
            exo.videoChangeFrameRateStrategy = C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
        }

        surfaceView?.let { exo.setVideoSurfaceView(it) }
        exo.addListener(playerListener)
        exo.addAnalyticsListener(analyticsListener)

        player = exo
        prepareStartMonoMs = SystemClock.elapsedRealtime()
        lastSubtitleTrackAutoSelected = false
        lastAudioTrackAutoSelected = false

        val mediaItem = MediaItem.fromUri(streamUrl)
        exo.setMediaItem(mediaItem, startPositionMs.coerceAtLeast(0L))
        exo.playWhenReady = true
        exo.prepare()

        markStartup("prepare")
        logRedacted(
            "PREPARE fixture=${request.fixtureId} subs=${request.subtitlesEnabled} " +
                "forcePcm=$forcePcm startPosMs=$startPositionMs modes=$supportedDisplayModesCount",
        )
        updateUiSnapshot("PREPARING")
        startResumeSaver()
    }

    fun seekTo(positionMs: Long) {
        val exo = player ?: return
        val counters = readCounters()
        metricsTracker.onSeekOrTrackSwitchStarted(
            nowNs = System.nanoTime(),
            nowMonoMs = SystemClock.elapsedRealtime(),
            countersRendered = counters.first,
            countersDropped = counters.second,
            recordSeekLatency = true,
        )
        cancelPendingCooldown()
        transferListener?.onSeekOrSwitchStarted()
        exo.seekTo(positionMs.coerceAtLeast(0L))
        logRedacted("SEEK fixture=${currentRequest?.fixtureId} targetMs=$positionMs")
    }

    fun setSubtitlesEnabled(enabled: Boolean) {
        val selector = trackSelector ?: return
        val counters = readCounters()
        metricsTracker.onSeekOrTrackSwitchStarted(
            nowNs = System.nanoTime(),
            nowMonoMs = SystemClock.elapsedRealtime(),
            countersRendered = counters.first,
            countersDropped = counters.second,
            recordSeekLatency = false,
        )
        cancelPendingCooldown()
        transferListener?.onSeekOrSwitchStarted()
        currentRequest = currentRequest?.copy(subtitlesEnabled = enabled)
        lastSubtitleTrackAutoSelected = false
        selector.parameters = selector.buildUponParameters()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !enabled)
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .build()
        // A text-track switch usually keeps STATE_READY, so no READY transition would follow.
        // (A pruned MP4 re-prepares from onSelectionSettled when the new selection needs it.)
        if (player?.playbackState == Player.STATE_READY) {
            metricsTracker.onPlayerReady(System.nanoTime())
        }
        if (!enabled) {
            subtitleView?.setCues(emptyList())
        }
        updateUiSnapshot(_uiState.value.status)
    }

    fun togglePlayPause() {
        val exo = player ?: return
        if (exo.isPlaying) {
            val counters = readCounters()
            metricsTracker.onPausedOrStopped(System.nanoTime(), counters.first, counters.second)
            exo.pause()
            persistResumePositionNow()
        } else {
            metricsTracker.onResumed(System.nanoTime())
            exo.play()
        }
    }

    fun closeScoredWindowNow(): PlaybackTelemetryReport {
        if (!windowClosed) {
            val counters = readCounters()
            metricsTracker.onScoredWindowClosed(System.nanoTime(), counters.first, counters.second)
            windowClosed = true
            windowClosedMonoMs = SystemClock.elapsedRealtime()
            logRedacted("WINDOW_CLOSED fixture=${currentRequest?.fixtureId}")
        }
        val report = writeTelemetryReport()
        updateUiSnapshot("WINDOW_CLOSED")
        return report
    }

    fun onStop() {
        sessionGuard.end()
        val counters = readCounters()
        metricsTracker.onPausedOrStopped(System.nanoTime(), counters.first, counters.second)
        persistResumePositionNow()?.let { savedMs ->
            logRedacted("RESUME_SAVED fixture=${currentRequest?.fixtureId} positionMs=$savedMs")
        }
        releasePlayerInternal(saveResume = false)
    }

    fun release() {
        sessionGuard.end()
        persistResumePositionNow()
        releasePlayerInternal(saveResume = false)
        scope.cancel()
    }

    fun buildTelemetryReport(): PlaybackTelemetryReport {
        val req = currentRequest
        val snap = metricsTracker.snapshot()
        val http = transferListener?.snapshot() ?: com.velvet.core.model.HttpTransferSummary()
        val selfCheckDetected = isInjectedGapDetected(req?.selfCheckInjectGapMs ?: 0, snap.freezes)
        return PlaybackTelemetryReport(
            fixtureId = req?.fixtureId ?: "idle",
            windowSec = req?.windowSec ?: 0,
            eligibleDurationMs = snap.eligibleDurationMs,
            videoDecoderName = videoDecoderName,
            videoMimeType = videoMimeType,
            videoWidth = videoWidth,
            videoHeight = videoHeight,
            videoColorInfo = videoColorInfo,
            subtitlesEnabled = req?.subtitlesEnabled ?: false,
            subtitleCuesObserved = subtitleCuesObserved,
            audioState = audioState,
            onFrameRenderedCallbacks = snap.onFrameRenderedCallbacks,
            decoderCountersTotalRendered = snap.decoderCountersTotalRendered,
            decoderCountersTotalDropped = snap.decoderCountersTotalDropped,
            eligibleRenderedFrames = snap.eligibleRenderedFrames,
            eligibleDroppedFrames = snap.eligibleDroppedFrames,
            eligibleDropRatePct = snap.eligibleDropRatePct,
            freezeCount = snap.freezeCount,
            maxFreezeMs = snap.maxFreezeMs,
            freezes = snap.freezes,
            httpSummary = http,
            rebufferCount = rebufferCount,
            ttffMs = ttffMs,
            seekLatenciesMs = snap.seekLatenciesMs,
            pcmRetryCount = pcmRetryCount,
            expiredUrlRecoveries = expiredUrlRecoveries,
            selfCheckInjectedGapMs = req?.selfCheckInjectGapMs ?: 0,
            selfCheckDetected = selfCheckDetected,
            playerErrors = playerErrors.toList(),
        )
    }

    /**
     * The injected gap counts as detected only when a recorded freeze covers the moment the
     * delayed frame was released and lasts at least the injected duration, so an unrelated
     * freeze elsewhere in the run cannot satisfy the self-check.
     */
    private fun isInjectedGapDetected(injectedGapMs: Int, freezes: List<com.velvet.core.model.FreezeEvent>): Boolean {
        val injectedAtNs = selfCheckInjectedAtNs
        if (injectedGapMs <= 0 || !selfCheckGapInjected || injectedAtNs < 0L) return false
        val gapNs = injectedGapMs * 1_000_000L
        return freezes.any { freeze ->
            freeze.durationMs >= injectedGapMs &&
                freeze.startNs <= injectedAtNs - gapNs + SELF_CHECK_MATCH_SLACK_NS &&
                freeze.endNs >= injectedAtNs - SELF_CHECK_MATCH_SLACK_NS
        }
    }

    private fun onHardwareFrameRendered(renderTimeNs: Long) {
        val callbackNowNs = System.nanoTime()
        if (firstRenderNs < 0L) {
            firstRenderNs = renderTimeNs
            val pendingRevealNs = visibleRevealNs
            if (pendingRevealNs >= 0L) mainHandler.post { logVideoVisible(VideoVisibleClock.visibleAtNs(pendingRevealNs, renderTimeNs)) }
            mainHandler.post { onStartupFrame(first = true) }
        } else if (secondRenderNs < 0L) {
            secondRenderNs = renderTimeNs
            mainHandler.post { onStartupFrame(first = false) }
        }
        val counters = readCounters()
        metricsTracker.onFrameRenderedWithClock(
            renderTimeNs = renderTimeNs,
            callbackNowNs = callbackNowNs,
            nowMonoMs = SystemClock.elapsedRealtime(),
            countersRendered = counters.first,
            countersDropped = counters.second,
        )
        if (windowClosed) return
        if (metricsTracker.isEligible()) {
            maybeStartPostSeekWindowIfReady()
            return
        }
        // Schedule the counter snapshot at the tracker's own cooldown boundary (first frame after
        // STATE_READY + 2 s), not at callback delivery time, so drops are snapshotted on time.
        val cooldownEndNs = metricsTracker.pendingCooldownEndNs() ?: return
        if (pendingCooldownRunnable != null) return
        scheduleCooldownBoundary(cooldownEndNs)
    }

    /** Snapshots DecoderCounters at the cooldown boundary; a timer that fires early re-arms itself. */
    private fun scheduleCooldownBoundary(cooldownEndNs: Long) {
        val runnable = Runnable {
            pendingCooldownRunnable = null
            val nowNs = System.nanoTime()
            val c = readCounters()
            metricsTracker.onCooldownBoundaryReached(nowNs, c.first, c.second)
            if (metricsTracker.isEligible()) {
                maybeStartPostSeekWindowIfReady()
            } else if (nowNs < cooldownEndNs && metricsTracker.pendingCooldownEndNs() == cooldownEndNs) {
                scheduleCooldownBoundary(cooldownEndNs)
            }
        }
        pendingCooldownRunnable = runnable
        val delayMs = ((cooldownEndNs - System.nanoTime() + 999_999L) / 1_000_000L).coerceAtLeast(0L)
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun onStartupFrame(first: Boolean) {
        if (startupGate.revealed) {
            if (!first) logStartupTimeline()
            return
        }
        if (first) {
            val timeout = Runnable { revealVideo(startupGate.onTimeout()) }
            revealTimeoutRunnable = timeout
            mainHandler.postDelayed(timeout, StartupVideoGate.REVEAL_TIMEOUT_MS)
        }
        revealVideo(startupGate.onFrameRendered())
        if (!first) logStartupTimeline()
    }

    /** Diagnostic: first frame, audio playout start and second frame on one clock. */
    private fun logStartupTimeline() {
        val f1 = firstRenderNs
        val f2 = secondRenderNs
        if (f1 < 0L || f2 < 0L || startupTimelineLogged) return
        if (audioPlayoutStartNs < 0L && !startupGate.revealed) return
        startupTimelineLogged = true
        val audio = audioPlayoutStartNs
        val audioMs = if (audio >= 0L) "%.1f".format((audio - f1) / 1_000_000.0) else "none"
        val f2AfterAudio = if (audio >= 0L) "%.1f".format((f2 - audio) / 1_000_000.0) else "none"
        logRedacted(
            "STARTUP_TIMELINE fixture=${currentRequest?.fixtureId} frame2AfterFrame1Ms=${"%.1f".format((f2 - f1) / 1_000_000.0)} " +
                "audioPlayoutAfterFrame1Ms=$audioMs frame2AfterAudioPlayoutMs=$f2AfterAudio audio=${audioState.mimeType}",
        )
    }

    private fun maybeStartPostSeekWindowIfReady() {
        val req = currentRequest ?: return
        if (!metricsTracker.isEligible()) return
        if (req.windowStartsAfterLastSeek && pendingSeekCountRemaining <= 0 && windowTimerJob == null && req.windowSec > 0) {
            startScoredWindowTimer(req)
        }
    }

    private fun startSeekScheduleIfConfigured(request: PlaybackRequest) {
        if (request.seekScheduleSec.isEmpty() || scheduleJob != null) return
        scheduleJob = scope.launch {
            var elapsedSec = 0L
            for ((index, waitUntilSec) in request.seekScheduleSec.withIndex()) {
                val sleepSec = (waitUntilSec - elapsedSec).coerceAtLeast(1L)
                delay(sleepSec * 1_000L)
                elapsedSec = waitUntilSec
                val exo = player ?: break
                val targetMs = if (index < request.seekTargetsSec.size) {
                    request.seekTargetsSec[index] * 1_000L
                } else {
                    val dur = exo.duration.takeIf { it > 0L } ?: 0L
                    val defaultJump = exo.currentPosition + 120_000L
                    if (dur > 0L) defaultJump.coerceAtMost((dur - 30_000L).coerceAtLeast(0L)) else defaultJump
                }
                pendingSeekCountRemaining = (pendingSeekCountRemaining - 1).coerceAtLeast(0)
                if (request.windowStartsAfterLastSeek && pendingSeekCountRemaining == 0) {
                    metricsTracker.setScoringArmed(true)
                }
                seekTo(targetMs)
            }
        }
    }

    private fun startScoredWindowTimer(request: PlaybackRequest) {
        if (request.windowSec <= 0 || windowTimerJob != null) return
        windowTimerJob = scope.launch {
            windowStartMonoMs = SystemClock.elapsedRealtime()
            logRedacted("WINDOW_START fixture=${request.fixtureId} windowSec=${request.windowSec} tailSec=${request.tailSec}")
            delay(request.windowSec * 1_000L)
            closeScoredWindowNow()
            if (request.tailSec > 0) {
                logRedacted("TAIL_START fixture=${request.fixtureId} tailSec=${request.tailSec}")
                delay(request.tailSec * 1_000L)
            }
            tailCompleted = true
            writeTelemetryReport()
            val coveredMs = if (windowStartMonoMs >= 0L && windowClosedMonoMs >= 0L) windowClosedMonoMs - windowStartMonoMs else -1L
            if (ScoredWindowCoverage.isComplete(coveredMs, request.windowSec)) {
                logRedacted("BENCH_COMPLETE fixture=${request.fixtureId} windowCoveredMs=$coveredMs")
                updateUiSnapshot("BENCH_COMPLETE")
            } else {
                logRedacted("BENCH_INCOMPLETE fixture=${request.fixtureId} windowCoveredMs=$coveredMs windowSec=${request.windowSec}")
                updateUiSnapshot("BENCH_INCOMPLETE")
            }
        }
    }

    private fun startResumeSaver() {
        resumeSaverJob?.cancel()
        resumeSaverJob = scope.launch {
            while (isActive) {
                delay(3_000L)
                persistResumePositionNow()
                updateUiSnapshot(_uiState.value.status)
            }
        }
    }

    private fun persistResumePositionNow(): Long? {
        val req = currentRequest ?: return null
        val exo = player ?: return null
        val pos = exo.currentPosition.coerceAtLeast(0L)
        val dur = exo.duration.coerceAtLeast(0L)
        if (pos <= 0L) return null
        val record = PlaybackResumeRecord(
            contentKey = req.contentKey,
            source = req.source,
            positionMs = pos,
            durationMs = dur,
            updatedAtMs = System.currentTimeMillis(),
            lastResolvedUrl = currentResolvedUrl,
        )
        scope.launch(Dispatchers.IO) {
            runCatching { resumeStore.save(record) }
        }
        return pos
    }

    private fun handleExpiredUrlRecoveryIfApplicable(error: PlaybackException): Boolean {
        val req = currentRequest ?: return false
        val httpError = findCause<HttpDataSource.InvalidResponseCodeException>(error) ?: return false
        val code = httpError.responseCode
        if (code != 404 && code != 410) return false
        if (req.source !is StreamSource.RemoteTorrent) return false
        if (expiredUrlRecoveries >= 2) return false

        expiredUrlRecoveries++
        val recoveringPlayer = player
        val savedPos = recoveringPlayer?.currentPosition?.takeIf { it > 0L }
        markStartup("expiredHttp$code")
        logRedacted("EXPIRED_URL_HTTP_$code fixture=${req.fixtureId} recovering=true")
        updateUiSnapshot("RECOVERING_EXPIRED_URL")

        val sessionToken = sessionGuard.current()
        val flow = ExpiredUrlRecoveryFlow(
            guard = sessionGuard,
            savedPosition = {
                savedPos ?: runCatching { resumeStore.get(req.contentKey)?.positionMs }.getOrNull() ?: 0L
            },
            resolveUrl = { resolveFreshStreamUrl(req) },
            persist = { freshUrl, resumePos ->
                currentResolvedUrl = freshUrl
                runCatching {
                    resumeStore.save(
                        PlaybackResumeRecord(
                            contentKey = req.contentKey,
                            source = req.source,
                            positionMs = resumePos,
                            durationMs = recoveringPlayer?.duration?.coerceAtLeast(0L) ?: 0L,
                            updatedAtMs = System.currentTimeMillis(),
                            lastResolvedUrl = freshUrl,
                        ),
                    )
                }
            },
            apply = { freshUrl, resumePos ->
                val existingPlayer = recoveringPlayer
                if (existingPlayer == null || player !== existingPlayer) {
                    false
                } else {
                    currentRequest = req.copy(simulateExpiredUrl = null)
                    prepareStartMonoMs = SystemClock.elapsedRealtime()
                    newMp4Gate()
                    existingPlayer.setMediaItem(MediaItem.fromUri(freshUrl), resumePos.coerceAtLeast(0L))
                    existingPlayer.playWhenReady = true
                    existingPlayer.prepare()
                    markStartup("freshPrepare")
                    logRedacted(
                        "PREPARE fixture=${req.fixtureId} subs=${req.subtitlesEnabled} " +
                            "forcePcm=$pcmFallbackActive startPosMs=$resumePos modes=$supportedDisplayModesCount reusedPlayer=true",
                    )
                    updateUiSnapshot("PREPARING")
                    true
                }
            },
        )
        scope.launch {
            val applied = try {
                flow.run(sessionToken)
            } catch (e: Exception) {
                if (!sessionGuard.isCurrent(sessionToken)) return@launch
                val redacted = TelemetryRedactor.redactText(e.message ?: e.javaClass.simpleName)
                playerErrors.add("expired_recovery_failed:$redacted")
                updateUiSnapshot("ERROR", redacted)
                writeTelemetryReport()
                return@launch
            }
            if (!applied) logRedacted("EXPIRED_URL_RECOVERY_ABANDONED fixture=${req.fixtureId} reason=superseded")
        }
        return true
    }

    private fun handleOneShotPcmRetryIfApplicable(error: PlaybackException): Boolean {
        if (pcmFallbackActive) return false
        val audioSinkError = findCause<AudioSink.InitializationException>(error)
            ?: findCause<AudioSink.WriteException>(error)
            ?: return false
        val req = currentRequest ?: return false
        val url = currentResolvedUrl ?: return false

        pcmFallbackActive = true
        pcmRetryCount++
        val exactPosMs = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
        val reason = audioSinkError.javaClass.simpleName
        audioState = audioState.copy(
            mode = AudioPlaybackMode.PCM_FALLBACK_RETRY,
            fallbackReason = reason,
        )
        logRedacted("PCM_ONE_SHOT_RETRY fixture=${req.fixtureId} posMs=$exactPosMs reason=$reason")
        updateUiSnapshot("PCM_RETRY")
        return pcmRetry.onAudioSinkFailure(
            positionMs = exactPosMs,
            nowNs = System.nanoTime(),
            nowMonoMs = SystemClock.elapsedRealtime(),
            counters = readCounters(),
        )
    }

    private fun ensureSubtitleTrackSelectedIfEnabled(tracks: Tracks) {
        val req = currentRequest ?: return
        if (!req.subtitlesEnabled || lastSubtitleTrackAutoSelected) return
        val selector = trackSelector ?: return

        val textGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        if (textGroups.isEmpty()) return
        if (textGroups.any { it.isSelected }) {
            lastSubtitleTrackAutoSelected = true
            return
        }

        val preferredLang = req.preferredSubtitleLanguage?.lowercase()
        val chosenGroup = textGroups.firstOrNull { group ->
            preferredLang != null && (0 until group.length).any { idx ->
                group.isTrackSupported(idx) &&
                    group.getTrackFormat(idx).language?.lowercase()?.startsWith(preferredLang) == true
            }
        } ?: textGroups.firstOrNull { group ->
            (0 until group.length).any { idx -> group.isTrackSupported(idx) }
        } ?: return

        val trackIndex = (0 until chosenGroup.length).firstOrNull { idx ->
            chosenGroup.isTrackSupported(idx) &&
                (preferredLang == null || chosenGroup.getTrackFormat(idx).language?.lowercase()?.startsWith(preferredLang) == true)
        } ?: (0 until chosenGroup.length).firstOrNull { chosenGroup.isTrackSupported(it) } ?: return

        lastSubtitleTrackAutoSelected = true
        selector.parameters = selector.buildUponParameters()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .addOverride(TrackSelectionOverride(chosenGroup.mediaTrackGroup, listOf(trackIndex)))
            .build()
        logRedacted("SUBTITLE_AUTO_SELECTED fixture=${req.fixtureId} mime=${chosenGroup.getTrackFormat(trackIndex).sampleMimeType}")
    }

    private fun ensurePreferredAudioTrackSelected(tracks: Tracks) {
        val req = currentRequest ?: return
        val preferredMime = req.preferredAudioMime?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return
        if (lastAudioTrackAutoSelected) return
        val selector = trackSelector ?: return

        val audioGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        if (audioGroups.isEmpty()) return

        for (group in audioGroups) {
            for (idx in 0 until group.length) {
                val mime = group.getTrackFormat(idx).sampleMimeType?.lowercase().orEmpty()
                if (group.isTrackSupported(idx) && (mime == preferredMime || mime.contains(preferredMime))) {
                    lastAudioTrackAutoSelected = true
                    if (!group.isTrackSelected(idx)) {
                        selector.parameters = selector.buildUponParameters()
                            .addOverride(TrackSelectionOverride(group.mediaTrackGroup, listOf(idx)))
                            .build()
                        logRedacted("AUDIO_MIME_SELECTED fixture=${req.fixtureId} mime=$mime")
                    }
                    return
                }
            }
        }
    }

    private fun readCounters(): Pair<Long, Long> {
        val counters = videoDecoderCounters ?: return 0L to 0L
        counters.ensureUpdated()
        return counters.renderedOutputBufferCount.toLong() to counters.droppedBufferCount.toLong()
    }

    private fun writeTelemetryReport(): PlaybackTelemetryReport {
        val report = buildTelemetryReport()
        val req = currentRequest
        if (req?.telemetryEnabled == true) {
            runCatching {
                val dir = File(appContext.filesDir, "telemetry").apply { mkdirs() }
                val file = File(dir, "${report.fixtureId}.json")
                file.writeText(json.encodeToString(report))
                _uiState.value = _uiState.value.copy(reportFilePath = file.absolutePath)
                logRedacted(
                    "SUMMARY fixture=${report.fixtureId} decoder=${report.videoDecoderName} " +
                        "audio=${report.audioState.mode}(enc=${report.audioState.encoding},badge=${report.audioState.showPcmBadge}) " +
                        "callbacks=${report.onFrameRenderedCallbacks} countersRendered=${report.decoderCountersTotalRendered} " +
                        "eligRendered=${report.eligibleRenderedFrames} eligDropped=${report.eligibleDroppedFrames} " +
                        "dropPct=${"%.4f".format(report.eligibleDropRatePct)} freezes=${report.freezeCount} " +
                        "maxFreezeMs=${"%.1f".format(report.maxFreezeMs)} startupGapMs=${"%.1f".format(metricsTracker.startupTransitionGapMs())} " +
                        "coveredMs=${"%.1f".format(coveredAfterFirstFrameMs)} reveal=$revealReason " +
                        "seekOpens=${transferListener?.opensPerSeek()?.joinToString(",").orEmpty()} " +
                        "cbLagMs=${"%.1f".format(metricsTracker.estimatedCallbackLagMs())} " +
                        "httpSteady=${report.httpSummary.steadyStateOpens} " +
                        "httpBack=${report.httpSummary.backwardJumps} cues=${report.subtitleCuesObserved} " +
                        "ttffMs=${report.ttffMs} expiredRec=${report.expiredUrlRecoveries} pcmRetry=${report.pcmRetryCount} " +
                        "selfCheckDetected=${report.selfCheckDetected}",
                )
            }
        }
        return report
    }

    private fun updateUiSnapshot(status: String, error: String? = null) {
        val exo = player
        val snap = metricsTracker.snapshot()
        val http = transferListener?.snapshot()
        _uiState.value = _uiState.value.copy(
            fixtureId = currentRequest?.fixtureId ?: "idle",
            status = status,
            playbackState = exo?.playbackState ?: Player.STATE_IDLE,
            positionMs = exo?.currentPosition?.coerceAtLeast(0L) ?: 0L,
            durationMs = exo?.duration?.coerceAtLeast(0L) ?: 0L,
            videoDecoder = videoDecoderName,
            videoResolution = if (videoWidth > 0 && videoHeight > 0) "${videoWidth}x${videoHeight}" else "",
            audioState = audioState,
            subtitlesEnabled = currentRequest?.subtitlesEnabled ?: false,
            subtitleCuesObserved = subtitleCuesObserved,
            freezeCount = snap.freezeCount,
            maxFreezeMs = snap.maxFreezeMs,
            eligibleDropRatePct = snap.eligibleDropRatePct,
            steadyStateHttpOpens = http?.steadyStateOpens ?: 0,
            windowClosed = windowClosed,
            tailCompleted = tailCompleted,
            lastError = error ?: _uiState.value.lastError,
        )
    }

    private fun resetSessionMetrics(request: PlaybackRequest) {
        metricsTracker = EligibleIntervalMetricsTracker()
        videoDecoderCounters = null
        videoDecoderName = null
        videoMimeType = null
        videoWidth = 0
        videoHeight = 0
        videoColorInfo = null
        audioState = AudioPlaybackState()
        firstFrameRendered = false
        ttffMs = null
        rebufferCount = 0
        subtitleCuesObserved = 0
        pcmRetryCount = 0
        pcmFallbackActive = false
        expiredUrlRecoveries = 0
        selfCheckGapInjected = false
        selfCheckInjectedAtNs = -1L
        windowClosed = false
        windowStartMonoMs = -1L
        windowClosedMonoMs = -1L
        tailCompleted = false
        lastSubtitleTrackAutoSelected = false
        lastAudioTrackAutoSelected = false
        playerErrors.clear()
        cancelPendingCooldown()
        startupGate.reset()
        pcmRetry.reset()
        metricsTracker.setAwaitingReveal(true)
        firstRenderNs = -1L
        secondRenderNs = -1L
        audioPlayoutStartNs = -1L
        startupTimelineLogged = false
        coveredAfterFirstFrameMs = -1.0
        visibleRevealNs = -1L
        revealReason = null
        revealTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        revealTimeoutRunnable = null
        applyStartupCover()
    }

    private fun cancelPendingCooldown() {
        pendingCooldownRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingCooldownRunnable = null
    }

    private fun releasePlayerInternal(saveResume: Boolean) {
        if (saveResume) persistResumePositionNow()
        resumeSaverJob?.cancel()
        resumeSaverJob = null
        scheduleJob?.cancel()
        scheduleJob = null
        windowTimerJob?.cancel()
        windowTimerJob = null
        cancelPendingCooldown()
        releasePlayerOnly()
    }

    private fun releasePlayerOnly() {
        callFactory?.abortAll()
        callFactory = null
        player?.let { exo ->
            exo.removeListener(playerListener)
            exo.removeAnalyticsListener(analyticsListener)
            exo.clearVideoSurfaceView(surfaceView)
            exo.release()
        }
        player = null
        codecAdapterFactory?.release()
        codecAdapterFactory = null
        trackSelector = null
    }

    private fun logRedacted(message: String) {
        if (currentRequest?.telemetryEnabled != false) {
            Log.i(TELEMETRY_TAG, TelemetryRedactor.redactText(message))
        }
    }

    private inline fun <reified T : Throwable> findCause(error: Throwable): T? {
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth < 12) {
            if (cur is T) return cur
            cur = cur.cause
            depth++
        }
        return null
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    if (firstFrameRendered && !metricsTracker.isExcluded()) {
                        rebufferCount++
                    }
                    updateUiSnapshot("BUFFERING")
                }

                Player.STATE_READY -> {
                    markStartup("ready")
                    metricsTracker.onPlayerReady(System.nanoTime())
                    updateUiSnapshot("READY")
                }

                Player.STATE_ENDED -> {
                    closeScoredWindowNow()
                    updateUiSnapshot("ENDED")
                }

                Player.STATE_IDLE -> updateUiSnapshot("IDLE")
            }
        }

        override fun onRenderedFirstFrame() {
            val req = currentRequest ?: return
            if (!firstFrameRendered) {
                firstFrameRendered = true
                ttffMs = (SystemClock.elapsedRealtime() - prepareStartMonoMs).coerceAtLeast(0L)
                markStartup("firstFrame")
                logRedacted("FIRST_FRAME fixture=${req.fixtureId} ttffMs=$ttffMs")
                startSeekScheduleIfConfigured(req)
            }
            updateUiSnapshot("PLAYING")
        }

        override fun onTracksChanged(tracks: Tracks) {
            if (!tracks.isEmpty) markStartup("tracks")
            val before = trackSelector?.parameters
            ensureSubtitleTrackSelectedIfEnabled(tracks)
            ensurePreferredAudioTrackSelected(tracks)
            // Hand Media3's selection to the MP4 pruner only once our own preferences have settled.
            if (!tracks.isEmpty && trackSelector?.parameters == before) onSelectionSettled(tracks)
            if (!tracks.isEmpty) {
                revealVideo(startupGate.onAudioTrackSelected(tracks.isTypeSelected(C.TRACK_TYPE_AUDIO)))
            }
        }

        override fun onCues(cueGroup: CueGroup) {
            subtitleView?.setCues(cueGroup.cues)
            val hasVisibleCue = cueGroup.cues.any { !it.text.isNullOrBlank() || it.bitmap != null }
            if (hasVisibleCue) {
                subtitleCuesObserved++
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            if (handleOneShotPcmRetryIfApplicable(error)) return
            if (handleExpiredUrlRecoveryIfApplicable(error)) return

            val safeError = TelemetryRedactor.redactText(
                "${error.errorCodeName}: ${error.cause?.javaClass?.simpleName ?: error.message.orEmpty()}",
            )
            playerErrors.add(safeError)
            logRedacted("PLAYER_ERROR fixture=${currentRequest?.fixtureId} error=$safeError")
            updateUiSnapshot("ERROR", safeError)
            writeTelemetryReport()
        }
    }

    private val analyticsListener = object : AnalyticsListener {
        override fun onAudioPositionAdvancing(eventTime: AnalyticsListener.EventTime, playoutStartSystemTimeMs: Long) {
            markStartup("audioPlayout")
            if (audioPlayoutStartNs < 0L) {
                val nowNs = System.nanoTime()
                audioPlayoutStartNs = nowNs - (System.currentTimeMillis() - playoutStartSystemTimeMs) * 1_000_000L
                if (secondRenderNs >= 0L) logStartupTimeline()
            }
            revealVideo(startupGate.onAudioPositionAdvancing())
        }

        override fun onVideoEnabled(eventTime: AnalyticsListener.EventTime, decoderCounters: DecoderCounters) {
            videoDecoderCounters = decoderCounters
        }

        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            videoDecoderName = decoderName
            logRedacted("VIDEO_DECODER fixture=${currentRequest?.fixtureId} decoder=$decoderName")
            updateUiSnapshot(_uiState.value.status)
        }

        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: androidx.media3.common.Format,
            decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?,
        ) {
            videoMimeType = format.sampleMimeType
            videoWidth = format.width
            videoHeight = format.height
            videoColorInfo = format.colorInfo?.toLogString()
            logRedacted(
                "VIDEO_FORMAT fixture=${currentRequest?.fixtureId} mime=${format.sampleMimeType} " +
                    "codecs=${format.codecs} size=${format.width}x${format.height} color=${videoColorInfo}",
            )
            updateUiSnapshot(_uiState.value.status)
        }

        override fun onAudioDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            audioState = audioState.copy(decoderName = decoderName)
            logRedacted("AUDIO_DECODER fixture=${currentRequest?.fixtureId} decoder=$decoderName")
            updateUiSnapshot(_uiState.value.status)
        }

        override fun onAudioInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: androidx.media3.common.Format,
            decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?,
        ) {
            audioState = audioState.copy(
                mimeType = format.sampleMimeType,
                channelCount = format.channelCount,
            )
        }

        override fun onAudioTrackInitialized(
            eventTime: AnalyticsListener.EventTime,
            audioTrackConfig: AudioSink.AudioTrackConfig,
        ) {
            val isPcm = Util.isEncodingLinearPcm(audioTrackConfig.encoding)
            val mode = when {
                pcmFallbackActive -> AudioPlaybackMode.PCM_FALLBACK_RETRY
                isPcm -> AudioPlaybackMode.PCM_DIRECT
                else -> AudioPlaybackMode.PASSTHROUGH
            }
            audioState = audioState.copy(
                mode = mode,
                encoding = audioTrackConfig.encoding,
            )
            logRedacted(
                "AUDIO_TRACK fixture=${currentRequest?.fixtureId} mode=$mode encoding=${audioTrackConfig.encoding} " +
                    "sampleRate=${audioTrackConfig.sampleRate} badge=${audioState.showPcmBadge}",
            )
            updateUiSnapshot(_uiState.value.status)
        }
    }

    companion object {
        const val TELEMETRY_TAG = "VelvetTelemetry"
        private const val SELF_CHECK_MATCH_SLACK_NS = 50_000_000L

        init {
            // Media3 and OkHttp put stream URLs and server addresses into exception messages
            // that Media3 logs on its own; route those through the redactor too.
            RedactingMedia3Logger.install()
        }
    }
}

/**
 * Fails fast on HTTP 404/410 so expired stream URLs trigger immediate fresh re-resolution
 * instead of burning 3+ seconds in default Media3 retry backoff.
 */
@OptIn(UnstableApi::class)
internal class FailFastExpiredUrlLoadErrorHandlingPolicy : DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val ex = loadErrorInfo.exception
        if (ex is HttpDataSource.InvalidResponseCodeException && (ex.responseCode == 404 || ex.responseCode == 410)) {
            return C.TIME_UNSET
        }
        return super.getRetryDelayMsFor(loadErrorInfo)
    }
}
