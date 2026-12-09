package com.velvet.player

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceView
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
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
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.ui.SubtitleView
import com.velvet.core.model.AudioPlaybackMode
import com.velvet.core.model.AudioPlaybackState
import com.velvet.core.model.ExternalSubtitle
import com.velvet.core.model.PlaybackResumeRecord
import com.velvet.core.model.PlaybackTelemetryReport
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.StreamSource
import com.velvet.core.model.SubtitleFormat
import com.velvet.core.model.TelemetryRedactor
import com.velvet.core.model.skip.ContainerChapter
import com.velvet.core.model.subtitles.SubtitleOffsetKey
import com.velvet.core.model.tracks.AudioChoice
import com.velvet.core.model.tracks.LiveAudioTrack
import com.velvet.core.model.tracks.LiveTextTrack
import com.velvet.core.model.tracks.PlayerTracks
import com.velvet.core.model.tracks.TextChoice
import com.velvet.core.model.tracks.TitleTrackMemory
import com.velvet.core.model.tracks.TrackPreferences
import com.velvet.core.model.tracks.TrackRef
import com.velvet.core.model.tracks.TrackSelection
import com.velvet.core.model.tracks.TrackSelectionEngine
import com.velvet.core.stremio.RemoteStreamingServerClient
import com.velvet.core.storage.PlaybackResumeStore
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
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
import kotlinx.coroutines.withTimeoutOrNull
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
    /** Addon subtitles attached alongside the stream as Media3 SubtitleConfigurations. */
    val externalSubtitles: List<ExternalSubtitle> = emptyList(),
    /** When set, [TrackSelectionEngine] chooses audio and subtitles automatically on track announcement. */
    val trackPreferences: TrackPreferences? = null,
    /** Remembered manual track choices for this title (series or movie). */
    val titleTrackMemory: TitleTrackMemory? = null,
    /** Initial subtitle timing offset in milliseconds (positive = later). */
    val initialSubtitleOffsetMs: Long = 0L,
    /** Title's original language (ISO 639-1, e.g. `"ja"`, `"de"`), preferred first for audio selection (Issue #26). */
    val originalLanguage: String? = null,
)

/** Viewer input a rebuilt player inherits from the one it replaces. */
internal data class ViewerChoice(
    val playWhenReady: Boolean = true,
    val textParameters: androidx.media3.exoplayer.trackselection.DefaultTrackSelector.Parameters? = null,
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
    val videoVisible: Boolean = false,
    val reportFilePath: String? = null,
    val lastError: String? = null,
    val tracks: PlayerTracks = PlayerTracks(),
    val chapters: List<ContainerChapter> = emptyList(),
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
    /** Where cues are shown (the attached SubtitleView); replaceable in tests. */
    internal var cueDisplay: (List<androidx.media3.common.text.Cue>) -> Unit = { subtitleView?.setCues(it) }

    private var player: ExoPlayer? = null
    private var trackSelector: DefaultTrackSelector? = null
    private var codecAdapterFactory: ObservingMediaCodecAdapterFactory? = null
    private var callFactory: AbortableCallFactory? = null
    private var subtitleCallFactory: AbortableCallFactory? = null
    private var dataSourceFactory: androidx.media3.datasource.DataSource.Factory? = null
    private var subtitleParserFactory: androidx.media3.extractor.text.SubtitleParser.Factory? = null
    private var transferListener: RedactedTransferListener? = null
    private var metricsTracker = EligibleIntervalMetricsTracker()

    private var currentRequest: PlaybackRequest? = null
    private var currentResolvedUrl: String? = null
    @Volatile private var videoDecoderCounters: DecoderCounters? = null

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
    private val cueCounter = SubtitleCueCounter()
    private var pcmRetryCount: Int = 0
    private var pcmFallbackActive: Boolean = false
    private var expiredUrlRecoveries: Int = 0
    @Volatile private var selfCheckGapInjected: Boolean = false
    @Volatile private var selfCheckInjectedAtNs: Long = -1L
    private val sessionGuard = PlaybackSessionGuard()
    private val startup = StartupCoordinator(StartupEffects())
    private val pcmRetry = OneShotPcmRetry(
        // Retire the failing player first, so none of its frames lands in the restarted startup.
        retirePlayer = { playerGeneration++ },
        tracker = { metricsTracker },
        restartStartup = {
            cancelPendingCooldown()
            resetStartupDiagnostics()
            startup.reset()
        },
        rebuild = { positionMs ->
            val req = currentRequest
            val url = currentResolvedUrl
            if (req != null && url != null) {
                // The rebuilt player keeps the viewer's pause and subtitle choice.
                buildAndStartExoPlayer(
                    request = req,
                    streamUrl = url,
                    startPositionMs = positionMs,
                    forcePcm = true,
                    viewer = ViewerChoice(
                        playWhenReady = player?.playWhenReady ?: true,
                        textParameters = trackSelector?.parameters,
                    ),
                )
            }
        },
    )
    /** Bumped whenever the player is released, so callbacks from an older player are ignored. */
    @Volatile private var playerGeneration: Int = 0
    @Volatile private var firstRenderNs: Long = -1L
    @Volatile private var secondRenderNs: Long = -1L
    private var audioPlayoutStartNs: Long = -1L
    private var revealTimeoutRunnable: Runnable? = null
    private var windowStartNs: Long = -1L
    /**
     * Resume saves start at the current source's first visible frame. Before it the player only
     * holds the requested start position, and saving that with a fresh timestamp would overwrite
     * the real record (for example a longer position saved on another source).
     */
    private var resumeSaveArmed: Boolean = false
    /** The viewer sought on the current source: its position is a real position even before a frame. */
    private var viewerSought: Boolean = false
    private var windowClosedNs: Long = -1L
    private var startupTimelineLogged: Boolean = false
    private var coveredAfterFirstFrameMs: Double = -1.0
    /** Startup phase timestamps (elapsedRealtime ms), logged once at the reveal. */
    private val startupMarks = LinkedHashMap<String, Long>()
    private var revealReason: StartupVideoGate.Reason? = null
    private var windowClosed: Boolean = false
    private var tailCompleted: Boolean = false
    private var videoVisible: Boolean = false
    private var lastSubtitleTrackAutoSelected: Boolean = false
    private var lastAudioTrackAutoSelected: Boolean = false
    private var smartTrackSelectionApplied: Boolean = false
    private var lastAnnouncedTracks: Tracks? = null
    private var currentTracks: PlayerTracks = PlayerTracks()
    private var currentChaptersRef: AtomicReference<List<ContainerChapter>> = AtomicReference(emptyList())
    private var currentSubtitleOffsetMs: Long = 0L
    private var addonOffsetKeysByFormatId: Map<String, String> = emptyMap()
    private var addonUriByFormatId: Map<String, String> = emptyMap()
    @Volatile private var addonSubtitleUris: Set<String> = emptySet()
    private val subtitleContentTypes = ConcurrentHashMap<String, String>()
    private val playerErrors = mutableListOf<String>()

    /** Checks whether [format] can pass through bit-exact on this device; replaceable in tests. */
    internal var passthroughCheck: (Format) -> Boolean = ::defaultPassthroughCheck

    private var resumeSaverJob: Job? = null
    private var scheduleJob: Job? = null
    private var windowTimerJob: Job? = null
    private var pendingCooldownRunnable: Runnable? = null
    private var pendingSeekCountRemaining: Int = 0

    fun attachViews(surfaceView: SurfaceView, subtitleView: SubtitleView) {
        this.surfaceView = surfaceView
        this.subtitleView = subtitleView
        VideoPresentation.styleSubtitles(subtitleView)
        applyVideoAspect()
        player?.setVideoSurfaceView(surfaceView)
        surfaceView.foreground = if (startup.revealed) null else ColorDrawable(Color.BLACK)
    }

    /** Performs what [StartupCoordinator] decides (main thread). */
    private inner class StartupEffects : StartupCoordinator.Effects {
        override fun setCovered(covered: Boolean) {
            if (covered) this@VelvetPlayerController.videoVisible = false
            surfaceView?.foreground = if (covered) ColorDrawable(Color.BLACK) else null
        }

        override fun scheduleRevealTimeout(delayMs: Long) {
            cancelRevealTimeout()
            val timeout = Runnable { startup.onRevealTimeout(System.nanoTime()) }
            revealTimeoutRunnable = timeout
            mainHandler.postDelayed(timeout, delayMs)
        }

        override fun cancelRevealTimeout() {
            revealTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            revealTimeoutRunnable = null
        }

        override fun revealed(revealNs: Long, reason: StartupVideoGate.Reason, coveredAfterFirstFrameMs: Double) {
            markStartup("reveal")
            logStartupPhases()
            val counters = readCounters()
            metricsTracker.onVideoRevealed(revealNs, counters.first, counters.second)
            this@VelvetPlayerController.coveredAfterFirstFrameMs = coveredAfterFirstFrameMs
            revealReason = reason
            logRedacted(
                "VIDEO_REVEALED fixture=${currentRequest?.fixtureId} reason=$reason " +
                    "coveredAfterFirstFrameMs=${TelemetryNumbers.fixed(coveredAfterFirstFrameMs, 1)} positionMs=${player?.currentPosition ?: -1L}",
            )
        }

        override fun videoVisible(visibleNs: Long) {
            resumeSaveArmed = true
            this@VelvetPlayerController.videoVisible = true
            updateUiSnapshot(_uiState.value.status)
            // First moment video is on screen after the reveal (monotonic clock, as logcat -v monotonic).
            logRedacted(
                "VIDEO_VISIBLE fixture=${currentRequest?.fixtureId} visibleMonoS=${TelemetryNumbers.fixed(visibleNs / 1e9, 3)} " +
                    "positionMs=${player?.currentPosition ?: -1L}",
            )
            // The scored window starts where the viewer first sees video, so it covers its full duration.
            currentRequest?.let { req ->
                if (!req.windowStartsAfterLastSeek && req.windowSec > 0) startScoredWindowTimer(req, visibleNs)
            }
        }
    }

    /** Clears the startup timeline diagnostics for a new startup. */
    private fun resetStartupDiagnostics() {
        firstRenderNs = -1L
        secondRenderNs = -1L
        audioPlayoutStartNs = -1L
        startupTimelineLogged = false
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

    fun detachViews() {
        player?.clearVideoSurfaceView(surfaceView)
        this.surfaceView = null
        this.subtitleView = null
    }

    fun start(request: PlaybackRequest) = startWith(request, offered = null)

    /**
     * Starts [request] at [resumeRecord]'s position. The caller already read the record (for its
     * source); Room is not read again, so a relaunch never pairs one row's source with another's
     * position.
     */
    fun start(request: PlaybackRequest, resumeRecord: PlaybackResumeRecord) = startWith(request, offered = resumeRecord)

    private fun startWith(original: PlaybackRequest, offered: PlaybackResumeRecord?) {
        // A record for another content or another source is rejected: it would pair this source
        // with someone else's position. The start then uses the requested start, not Room.
        val providedResume = offered?.takeIf { it.contentKey == original.contentKey && it.source == original.source }
        val recordRejected = offered != null && providedResume == null
        val request = if (recordRejected) original.copy(resumeFromSaved = false) else original
        val outgoingContentKey = currentRequest?.contentKey
        // Save the outgoing stream's position to Room, and keep it in memory across consecutive
        // starts of the same content (even if the next switch happens before a first frame) until
        // a newer viewer position exists or another content starts.
        val outgoingSavedPos = releasePlayerInternal(saveResume = true)
        if (providedResume != null) {
            carriedContentKey = null
            carriedPositionMs = null
        } else {
            if (outgoingSavedPos != null && outgoingContentKey != null) {
                carriedContentKey = outgoingContentKey
                carriedPositionMs = outgoingSavedPos
            }
            if (carriedContentKey != request.contentKey) {
                carriedContentKey = null
                carriedPositionMs = null
            }
        }
        val carriedForStart = if (carriedContentKey == request.contentKey) carriedPositionMs else null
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

        if (recordRejected) logRedacted("RESUME_RECORD_REJECTED fixture=${request.fixtureId} reason=content_or_source_mismatch")
        val sessionToken = sessionGuard.begin()
        startupMarks.clear()
        markStartup("start")
        val flow = StartFlow(
            guard = sessionGuard,
            lookupResume = {
                val positionMs = when {
                    providedResume != null -> providedResume.positionMs
                    !sanitizedRequest.resumeFromSaved -> null
                    carriedForStart != null -> carriedForStart
                    else -> readResumeRecord(sanitizedRequest.contentKey)?.positionMs
                }
                markStartup("resumeLookup")
                positionMs
            },
            resolveUrl = { _ ->
                when {
                    // The resume record supplies only the position; the stream URL always comes from
                    // the requested source (a stored URL may belong to another source).
                    !sanitizedRequest.simulateExpiredUrl.isNullOrBlank() -> sanitizedRequest.simulateExpiredUrl
                    else -> resolveFreshStreamUrl(sanitizedRequest)
                }
            },
            build = { url, startPositionMs ->
                markStartup("urlResolved")
                currentResolvedUrl = url
                buildAndStartExoPlayer(
                    // currentRequest carries choices made while resolving (subtitle toggle).
                    request = currentRequest ?: sanitizedRequest,
                    streamUrl = url,
                    startPositionMs = (startPositionMs ?: 0L).also { sessionStartPositionMs = it },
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
        viewer: ViewerChoice = ViewerChoice(),
    ) {
        releasePlayerOnly()
        val generation = playerGeneration

        val xfer = transferListener?.also { if (forcePcm) it.onPlayerRebuilt() }
            ?: RedactedTransferListener(isExcludedWindow = { metricsTracker.isExcluded() }).also { transferListener = it }
        val subAbortable = AbortableCallFactory(requestHeaders = emptyMap())
        subtitleCallFactory = subAbortable

        val requestHeaders = (request.source as? StreamSource.DirectHttp)?.requestHeaders.orEmpty()
        val abortable = AbortableCallFactory(
            requestHeaders = requestHeaders,
            networkInterceptors = listOf(xfer.networkInterceptor(), EofRange200Interceptor()),
        )
        callFactory = abortable

        val videoHttpFactory = OkHttpDataSource.Factory(abortable)
            .setTransferListener(xfer)
        val subtitleHttpFactory = OkHttpDataSource.Factory(subAbortable)
        val isolatedDataSourceFactory = HeaderIsolatingDataSourceFactory(
            videoFactory = videoHttpFactory,
            subtitleFactory = subtitleHttpFactory,
            isSubtitleUri = { uri -> uri.toString() in addonSubtitleUris },
            subtitleContentTypes = subtitleContentTypes,
        )
        dataSourceFactory = isolatedDataSourceFactory
        val subtitleParserFactory = SniffingSubtitleParserFactory(
            contentTypeForFormatId = { formatId ->
                val canonical = extractAddonFormatId(formatId) ?: formatId
                canonical?.let { addonUriByFormatId[it] }?.let { subtitleContentTypes[it] }
            },
        )
        this.subtitleParserFactory = subtitleParserFactory
        val chaptersRef = AtomicReference<List<ContainerChapter>>(emptyList())
        currentChaptersRef = chaptersRef
        val mediaSourceFactory = createVelvetMediaSourceFactoryWithSubtitles(
            videoDataSourceFactory = videoHttpFactory,
            subtitleDataSourceFactory = isolatedDataSourceFactory,
            subtitleParserFactory = subtitleParserFactory,
            extractorsFactory = VelvetExtractorsFactory(
                onChapters = { extracted -> onChaptersExtracted(generation, chaptersRef, extracted) },
            ),
        )

        val observingCodecFactory = ObservingMediaCodecAdapterFactory(
            context = appContext,
            observer = { _, renderTimeNs ->
                onHardwareFrameRendered(generation, renderTimeNs)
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
                // When smart track selection owns the choice, start with text disabled until
                // onTracksChanged lets TrackSelectionEngine pick a forced/full track or Off.
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, if (request.trackPreferences != null) true else !request.subtitlesEnabled)
            if (request.trackPreferences == null && request.subtitlesEnabled && !request.preferredSubtitleLanguage.isNullOrBlank()) {
                builder.setPreferredTextLanguage(request.preferredSubtitleLanguage)
            }
            // Text choices carried from a replaced player (on/off and an explicit track). Audio
            // overrides are not carried: the rebuilt player may decode audio differently.
            viewer.textParameters?.let { old ->
                builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, old.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT))
                old.overrides.values.filter { it.type == C.TRACK_TYPE_TEXT }.forEach { builder.addOverride(it) }
            }
            parameters = builder.build()
        }
        trackSelector = selector

        val loadControl = BoundedLoadControlFactory.create(request.loadControlConfig)
        val audioAttributes = MEDIA_AUDIO_ATTRIBUTES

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
        ShiftedTextRenderer.setSubtitleOffsetMs(exo, currentSubtitleOffsetMs)
        prepareStartMonoMs = SystemClock.elapsedRealtime()
        lastSubtitleTrackAutoSelected = false
        lastAudioTrackAutoSelected = false
        smartTrackSelectionApplied = false
        lastAnnouncedTracks = null

        val mediaItem = buildMediaItem(streamUrl, request)
        exo.setMediaItem(mediaItem, startPositionMs.coerceAtLeast(0L))
        exo.playWhenReady = viewer.playWhenReady
        exo.prepare()
        if (!viewer.playWhenReady) {
            // Rebuilt while the viewer is paused: no audio will start, so the first frame is shown at
            // once (not after the reveal timeout), and scoring stays paused until the viewer resumes.
            val counters = readCounters()
            metricsTracker.onPausedOrStopped(System.nanoTime(), counters.first, counters.second)
            startup.onPausedStartup(System.nanoTime())
        }

        markStartup("prepare")
        logRedacted(
            "PREPARE fixture=${request.fixtureId} subs=${request.subtitlesEnabled} subLang=${request.preferredSubtitleLanguage} " +
                "stream=${TelemetryRedactor.redactUrl(streamUrl)} " +
                "forcePcm=$forcePcm startPosMs=$startPositionMs modes=$supportedDisplayModesCount",
        )
        updateUiSnapshot("PREPARING")
        startResumeSaver()
    }

    fun seekTo(positionMs: Long) {
        val exo = player ?: return
        viewerSought = true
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
        cueCounter.onSeekStarted()
        exo.seekTo(positionMs.coerceAtLeast(0L))
        logRedacted("SEEK fixture=${currentRequest?.fixtureId} targetMs=$positionMs")
    }

    fun setSubtitlesEnabled(enabled: Boolean) {
        if (trackSelector == null) {
            // Still resolving: keep the choice in the request; the player is built from it.
            val req = currentRequest ?: return
            currentRequest = req.copy(subtitlesEnabled = enabled)
            _uiState.value = _uiState.value.copy(subtitlesEnabled = enabled)
            if (!enabled) {
                currentRawCues = emptyList()
                cueDisplay(emptyList())
            }
            return
        }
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
        subtitleToggle.set(enabled, currentRequest?.preferredSubtitleLanguage)
        // A text-track switch usually keeps STATE_READY, so no READY transition would follow.
        if (player?.playbackState == Player.STATE_READY) {
            metricsTracker.onPlayerReady(System.nanoTime())
        }
        if (!enabled) {
            currentRawCues = emptyList()
            cueDisplay(emptyList())
        }
        updateUiSnapshot(_uiState.value.status)
    }

    /** Manually selects an audio track from the player's current tracks through [DefaultTrackSelector]. */
    fun selectAudioTrack(ref: TrackRef) {
        val selector = trackSelector ?: return
        val tracks = lastAnnouncedTracks ?: player?.currentTracks ?: return
        val group = tracks.groups.getOrNull(ref.groupIndex) ?: return
        if (group.type != C.TRACK_TYPE_AUDIO || ref.trackIndex !in 0 until group.length) return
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
        smartTrackSelectionApplied = true
        lastAudioTrackAutoSelected = true
        val picked = currentTracks.audio.firstOrNull { it.ref == ref }
        val req = currentRequest
        val rerunTextChoice: TextChoice? = if (picked != null && req?.trackPreferences != null) {
            TrackSelectionEngine.select(
                audio = listOf(picked.candidate),
                text = currentTracks.text.map { it.candidate },
                preferences = req.trackPreferences,
                memory = req.titleTrackMemory?.subtitle?.let { TitleTrackMemory(subtitle = it) },
            ).text
        } else {
            null
        }
        val paramBuilder = selector.buildUponParameters()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, ref.trackIndex))
        when (rerunTextChoice) {
            TextChoice.Off -> {
                paramBuilder
                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                currentRawCues = emptyList()
                cueDisplay(emptyList())
            }
            is TextChoice.Track -> {
                val textGroup = tracks.groups.getOrNull(rerunTextChoice.ref.groupIndex)
                if (textGroup != null && textGroup.type == C.TRACK_TYPE_TEXT && rerunTextChoice.ref.trackIndex in 0 until textGroup.length) {
                    paramBuilder
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                        .setOverrideForType(TrackSelectionOverride(textGroup.mediaTrackGroup, rerunTextChoice.ref.trackIndex))
                }
            }
            null -> Unit
        }
        selector.setParameters(paramBuilder.build())
        currentTracks = currentTracks.copy(
            audio = currentTracks.audio.map { it.copy(selected = it.ref == ref) },
            text = when (rerunTextChoice) {
                TextChoice.Off -> currentTracks.text.map { it.copy(selected = false) }
                is TextChoice.Track -> currentTracks.text.map { it.copy(selected = it.ref == rerunTextChoice.ref) }
                null -> currentTracks.text
            },
        )
        picked?.let { chosen ->
            val audioMem = TrackSelectionEngine.rememberAudio(currentTracks.audio.map { it.candidate }, chosen.candidate)
            currentRequest = currentRequest?.let { cur ->
                cur.copy(
                    subtitlesEnabled = when (rerunTextChoice) {
                        TextChoice.Off -> false
                        is TextChoice.Track -> true
                        null -> cur.subtitlesEnabled
                    },
                    titleTrackMemory = (cur.titleTrackMemory ?: TitleTrackMemory()).copy(audio = audioMem),
                )
            }
            logRedacted("AUDIO_SELECTED fixture=${currentRequest?.fixtureId} language=${chosen.candidate.language} codec=${chosen.candidate.codec}")
        }
        updateUiSnapshot(_uiState.value.status)
    }

    /** Manually selects a subtitle track ([ref]) or turns subtitles off (`null`) through [DefaultTrackSelector]. */
    fun selectSubtitleTrack(ref: TrackRef?) {
        val selector = trackSelector ?: return
        val tracks = lastAnnouncedTracks ?: player?.currentTracks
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
        smartTrackSelectionApplied = true
        lastSubtitleTrackAutoSelected = true
        val builder = selector.buildUponParameters()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
        if (ref == null) {
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            currentRawCues = emptyList()
            cueDisplay(emptyList())
        } else {
            val group = tracks?.groups?.getOrNull(ref.groupIndex)
            if (group == null || group.type != C.TRACK_TYPE_TEXT || ref.trackIndex !in 0 until group.length) return
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            builder.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, ref.trackIndex))
        }
        selector.parameters = builder.build()
        if (player?.playbackState == Player.STATE_READY) {
            metricsTracker.onPlayerReady(System.nanoTime())
        }
        currentTracks = currentTracks.copy(
            text = currentTracks.text.map { it.copy(selected = it.ref == ref) },
        )
        val pickedCandidate = ref?.let { r -> currentTracks.text.firstOrNull { it.ref == r }?.candidate }
        val subMem = TrackSelectionEngine.rememberSubtitle(currentTracks.text.map { it.candidate }, pickedCandidate)
        currentRequest = currentRequest?.let { req ->
            req.copy(
                subtitlesEnabled = ref != null,
                titleTrackMemory = (req.titleTrackMemory ?: TitleTrackMemory()).copy(subtitle = subMem),
            )
        }
        logRedacted("SUBTITLE_SELECTED fixture=${currentRequest?.fixtureId} language=${pickedCandidate?.language ?: "off"}")
        updateUiSnapshot(_uiState.value.status)
    }

    /** Sets the live subtitle timing offset on [ShiftedTextRenderer] (ms; positive = later). */
    fun setSubtitleOffsetMs(offsetMs: Long) {
        currentSubtitleOffsetMs = offsetMs
        currentRequest = currentRequest?.copy(initialSubtitleOffsetMs = offsetMs)
        player?.let { ShiftedTextRenderer.setSubtitleOffsetMs(it, offsetMs) }
    }

    fun togglePlayPause() {
        val exo = player ?: return
        // playWhenReady is the user's intent; isPlaying is false while buffering, so it would
        // turn a pause request during buffering into a play.
        if (exo.playWhenReady) {
            val counters = readCounters()
            metricsTracker.onPausedOrStopped(System.nanoTime(), counters.first, counters.second)
            cancelPendingCooldown()
            if (!startup.revealed) startup.onPausedStartup(System.nanoTime())
            exo.pause()
            persistResumePositionNow()
        } else {
            metricsTracker.onResumed(System.nanoTime())
            startup.onPlaybackResumed()
            exo.play()
        }
    }

    fun closeScoredWindowNow(): PlaybackTelemetryReport {
        if (!windowClosed) {
            val counters = readCounters()
            metricsTracker.onScoredWindowClosed(System.nanoTime(), counters.first, counters.second)
            windowClosed = true
            windowClosedNs = System.nanoTime()
            cueCounter.onWindowClosed()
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
        carriedContentKey = null
        carriedPositionMs = null
        releasePlayerInternal(saveResume = false)
    }

    /**
     * The content's resume record as of every save queued before this call (reopening right after
     * leaving or switching source sees the last save). Bounded: after [RESUME_LOOKUP_DEADLINE_MS]
     * it takes what Room returns now (bounded too), else null, which starts at the requested start.
     */
    suspend fun readResumeRecord(contentKey: String, deadlineMs: Long = RESUME_LOOKUP_DEADLINE_MS): PlaybackResumeRecord? =
        withTimeoutOrNull(deadlineMs) {
            runCatching { ResumeSaveQueue.afterPendingWrites { resumeStore.get(contentKey) } }.getOrNull()
        } ?: withTimeoutOrNull(RESUME_LOOKUP_FALLBACK_MS) { runCatching { resumeStore.get(contentKey) }.getOrNull() }

    fun release() {
        sessionGuard.end()
        persistResumePositionNow()
        carriedContentKey = null
        carriedPositionMs = null
        releasePlayerInternal(saveResume = false)
        scope.cancel()
        // Pending resume saves stay queued on the process-lifetime ResumeSaveQueue: never cancelled
        // or waited for here, so the store must outlive the activity (the app holds one per process).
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

    /**
     * Codec callback thread: captures delivery timestamps and decoder counters together at the
     * exact callback moment (so a drop recorded before main dispatch cannot be attributed to the
     * earlier timestamp), then posts all controller and timer work to [mainHandler] so cooldowns,
     * startup, and window state stay single-threaded. Frames from an older player generation are
     * ignored.
     */
    internal fun onHardwareFrameRendered(generation: Int, renderTimeNs: Long) {
        if (generation != playerGeneration) return
        val callbackNowNs = System.nanoTime()
        val callbackMonoMs = SystemClock.elapsedRealtime()
        val counters = readCounters()
        mainHandler.post {
            handleHardwareFrameRenderedOnMain(
                generation = generation,
                renderTimeNs = renderTimeNs,
                callbackNowNs = callbackNowNs,
                callbackMonoMs = callbackMonoMs,
                countersRendered = counters.first,
                countersDropped = counters.second,
            )
        }
    }

    private fun handleHardwareFrameRenderedOnMain(
        generation: Int,
        renderTimeNs: Long,
        callbackNowNs: Long,
        callbackMonoMs: Long,
        countersRendered: Long,
        countersDropped: Long,
    ) {
        if (generation != playerGeneration) return
        if (firstRenderNs < 0L) {
            firstRenderNs = renderTimeNs
            startup.onFrameRendered(renderTimeNs, System.nanoTime())
        } else if (secondRenderNs < 0L) {
            secondRenderNs = renderTimeNs
            startup.onFrameRendered(renderTimeNs, System.nanoTime())
            logStartupTimeline()
        }
        metricsTracker.onFrameRenderedWithClock(
            renderTimeNs = renderTimeNs,
            callbackNowNs = callbackNowNs,
            nowMonoMs = callbackMonoMs,
            countersRendered = countersRendered,
            countersDropped = countersDropped,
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

    /** Diagnostic: first frame, audio playout start and second frame on one clock. */
    private fun logStartupTimeline() {
        val f1 = firstRenderNs
        val f2 = secondRenderNs
        if (f1 < 0L || f2 < 0L || startupTimelineLogged) return
        if (audioPlayoutStartNs < 0L && !startup.revealed) return
        startupTimelineLogged = true
        val audio = audioPlayoutStartNs
        val audioMs = if (audio >= 0L) TelemetryNumbers.fixed((audio - f1) / 1_000_000.0, 1) else "none"
        val f2AfterAudio = if (audio >= 0L) TelemetryNumbers.fixed((f2 - audio) / 1_000_000.0, 1) else "none"
        logRedacted(
            "STARTUP_TIMELINE fixture=${currentRequest?.fixtureId} frame2AfterFrame1Ms=${TelemetryNumbers.fixed((f2 - f1) / 1_000_000.0, 1)} " +
                "audioPlayoutAfterFrame1Ms=$audioMs frame2AfterAudioPlayoutMs=$f2AfterAudio audio=${audioState.mimeType}",
        )
    }

    private fun maybeStartPostSeekWindowIfReady() {
        val req = currentRequest ?: return
        if (!metricsTracker.isEligible()) return
        if (req.windowStartsAfterLastSeek && pendingSeekCountRemaining <= 0 && windowTimerJob == null && req.windowSec > 0) {
            startScoredWindowTimer(req, System.nanoTime())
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

    /** Starts the scored window at [startNs] (System.nanoTime clock); completion is judged from there. */
    private fun startScoredWindowTimer(request: PlaybackRequest, startNs: Long) {
        if (request.windowSec <= 0 || windowTimerJob != null) return
        windowStartNs = startNs
        cueCounter.onWindowStarted()
        windowTimerJob = scope.launch {
            logRedacted("WINDOW_START fixture=${request.fixtureId} windowSec=${request.windowSec} tailSec=${request.tailSec}")
            delay(request.windowSec * 1_000L)
            closeScoredWindowNow()
            if (request.tailSec > 0) {
                logRedacted("TAIL_START fixture=${request.fixtureId} tailSec=${request.tailSec}")
                delay(request.tailSec * 1_000L)
            }
            tailCompleted = true
            writeTelemetryReport()
            val coveredMs = if (windowStartNs >= 0L && windowClosedNs >= 0L) (windowClosedNs - windowStartNs) / 1_000_000L else -1L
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
        val exo = player ?: return null
        return saveResume(exo.currentPosition, exo.duration)
    }

    /**
     * The one resume write. Nothing is saved before the current source's first visible frame,
     * nor without a known position and duration (a 0 duration would corrupt the record).
     */
    private fun saveResume(positionMs: Long, durationMs: Long): Long? {
        // A viewer seek is a viewer position even before the first frame; the bare requested start
        // position is not.
        if (!resumeSaveArmed && !viewerSought) return null
        val req = currentRequest ?: return null
        val pos = positionMs
        val dur = durationMs
        // 0 is a real position (the viewer rewound to the start). A save without a known duration is
        // kept only when the viewer caused it (a seek); it then carries the content's stored duration.
        if (pos < 0L) return null
        val viewerCaused = viewerSought
        if (dur <= 0L && !viewerCaused) return null
        val record = PlaybackResumeRecord(
            contentKey = req.contentKey,
            source = req.source,
            positionMs = pos,
            durationMs = dur,
            updatedAtMs = System.currentTimeMillis(),
            // No lastResolvedUrl: the stream URL always comes from the requested source.
        )
        ResumeSaveQueue.enqueue {
            val duration = if (dur > 0L) dur else resumeStore.get(record.contentKey)?.durationMs?.takeIf { it > 0L }
            // Never store a 0 duration: with no known duration anywhere there is nothing to save.
            if (duration != null) resumeStore.save(record.copy(durationMs = duration))
        }
        return pos
    }

    private fun handleExpiredUrlRecoveryIfApplicable(error: PlaybackException): Boolean {
        val req = currentRequest ?: return false
        val httpError = findCause<HttpDataSource.InvalidResponseCodeException>(error) ?: return false
        val code = httpError.responseCode
        if (code != 404 && code != 410) return false
        if (req.source !is StreamSource.RemoteTorrent) return false
        val failedUri = httpError.dataSpec.uri
        if (failedUri.toString() in addonSubtitleUris) return false
        val videoUri = currentResolvedUrl?.let(Uri::parse)
        if (videoUri != null && !sameOrigin(failedUri, videoUri)) return false
        if (expiredUrlRecoveries >= 2) return false

        expiredUrlRecoveries++
        val recoveringPlayer = player
        val savedPos = viewerPosition(recoveringPlayer)
        markStartup("expiredHttp$code")
        logRedacted("EXPIRED_URL_HTTP_$code fixture=${req.fixtureId} recovering=true")
        updateUiSnapshot("RECOVERING_EXPIRED_URL")

        val sessionToken = sessionGuard.current()
        val flow = ExpiredUrlRecoveryFlow(
            guard = sessionGuard,
            // The session's own position: the latest viewer position, else where this session
            // started (0 with resume off). Room is not read: it may hold another source's row.
            savedPosition = { savedPos ?: sessionStartPositionMs },
            resolveUrl = { resolveFreshStreamUrl(req) },
            persist = { freshUrl, resumePos ->
                currentResolvedUrl = freshUrl
                saveResume(viewerPosition(recoveringPlayer) ?: resumePos, recoveringPlayer?.duration ?: C.TIME_UNSET)
            },
            apply = { freshUrl, resumePos ->
                RecoveryTarget.applyIfSame(current = player, recovering = recoveringPlayer) { existingPlayer ->
                    // Keep viewer input made while recovery was pending (subtitles, pause): only the URL changes.
                    val now = (currentRequest ?: req).copy(simulateExpiredUrl = null)
                    currentRequest = now
                    prepareStartMonoMs = SystemClock.elapsedRealtime()
                    // A seek made while the fresh URL was resolving wins over the position at the 404/410.
                    val startPos = viewerPosition(existingPlayer) ?: resumePos.coerceAtLeast(0L)
                    existingPlayer.setMediaItem(buildMediaItem(freshUrl, now), startPos)
                    ShiftedTextRenderer.setSubtitleOffsetMs(existingPlayer, currentSubtitleOffsetMs)
                    existingPlayer.prepare()
                    markStartup("freshPrepare")
                    logRedacted(
                        "PREPARE fixture=${now.fixtureId} subs=${now.subtitlesEnabled} " +
                            "forcePcm=$pcmFallbackActive startPosMs=$startPos modes=$supportedDisplayModesCount reusedPlayer=true",
                    )
                    updateUiSnapshot("PREPARING")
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

    /**
     * The viewer's position on [player], or null when there is none yet: nothing of this source was
     * shown and the viewer has not sought, so the player only holds the requested start position.
     * 0 is a real position (the start). The player's position follows seeks even after an error.
     */
    private fun viewerPosition(player: ExoPlayer?): Long? {
        val exo = player ?: return null
        if (!resumeSaveArmed && !viewerSought) return null
        return exo.currentPosition.coerceAtLeast(0L)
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

    private fun buildMediaItem(streamUrl: String, request: PlaybackRequest): MediaItem {
        val keyMap = LinkedHashMap<String, String>()
        val uriMap = LinkedHashMap<String, String>()
        val subUris = LinkedHashSet<String>()
        val configs = request.externalSubtitles.mapIndexedNotNull { index, sub ->
            val mimeType = when (sub.format) {
                SubtitleFormat.SRT -> MimeTypes.APPLICATION_SUBRIP
                SubtitleFormat.WEBVTT -> MimeTypes.TEXT_VTT
                SubtitleFormat.SSA_ASS -> MimeTypes.TEXT_SSA
                SubtitleFormat.UNSUPPORTED -> SniffingSubtitleParserFactory.AUTO_SUBTITLE_MIME
                SubtitleFormat.PGS, SubtitleFormat.TX3G -> return@mapIndexedNotNull null
            }
            val offsetKey = SubtitleOffsetKey.addonTrack(addonSubtitleIdentity(sub))
            // Distinct id per addon SubtitleConfiguration so two same-language addon tracks never
            // share cue history in ShiftedTextRenderer (PR #18 follow-up).
            val formatId = "$ADDON_TRACK_PREFIX$index:${offsetKey.removePrefix("addon:")}"
            keyMap[formatId] = offsetKey
            val uri = Uri.parse(sub.url)
            val uriString = uri.toString()
            uriMap[formatId] = uriString
            subUris += uriString
            MediaItem.SubtitleConfiguration.Builder(uri)
                .setId(formatId)
                .setMimeType(mimeType)
                .setLanguage(sub.lang.takeIf { it.isNotBlank() })
                .setLabel(sub.label?.takeIf { it.isNotBlank() })
                .build()
        }
        addonOffsetKeysByFormatId = keyMap
        addonUriByFormatId = uriMap
        addonSubtitleUris = subUris
        return MediaItem.Builder()
            .setUri(streamUrl)
            .setSubtitleConfigurations(configs)
            .build()
    }

    private fun isAddonSubtitleFormat(format: Format): Boolean =
        extractAddonFormatId(format.id) != null

    private fun addonOffsetKeyForFormat(format: Format): String? {
        val canonical = extractAddonFormatId(format.id) ?: return null
        addonOffsetKeysByFormatId[canonical]?.let { return it }
        val withoutPrefix = canonical.removePrefix(ADDON_TRACK_PREFIX)
        val colon = withoutPrefix.indexOf(':')
        return if (colon > 0 && withoutPrefix.substring(0, colon).all(Char::isDigit)) {
            "$ADDON_TRACK_PREFIX${withoutPrefix.substring(colon + 1)}"
        } else {
            SubtitleOffsetKey.addonTrack(withoutPrefix)
        }
    }

    private fun isAudioPassthrough(format: Format): Boolean {
        if (pcmFallbackActive) return false
        return passthroughCheck(format)
    }

    private fun defaultPassthroughCheck(format: Format): Boolean {
        val mime = format.sampleMimeType
        if ((mime == MimeTypes.AUDIO_DTS_HD || mime == MimeTypes.AUDIO_DTS_X) && isRoutedStrictlyToBuiltinSpeaker(appContext)) {
            return false
        }
        return runCatching {
            AudioCapabilities.getCapabilities(appContext, MEDIA_AUDIO_ATTRIBUTES, null)
                .isPassthroughPlaybackSupported(format, MEDIA_AUDIO_ATTRIBUTES)
        }.getOrDefault(false)
    }

    private fun applySmartTrackSelectionIfNeeded(tracks: Tracks): TrackSelection? {
        val req = currentRequest ?: return null
        val prefs = req.trackPreferences ?: return null
        if (smartTrackSelectionApplied || tracks.isEmpty) return null
        val selector = trackSelector ?: return null
        smartTrackSelectionApplied = true
        val candidates = Media3TrackSelection.candidates(
            tracks = tracks,
            isPassthrough = ::isAudioPassthrough,
            isExternal = ::isAddonSubtitleFormat,
            externalIdentity = ::addonOffsetKeyForFormat,
        )
        val selection = TrackSelectionEngine.select(
            audio = candidates.audio,
            text = candidates.text,
            preferences = prefs,
            memory = req.titleTrackMemory,
            originalLanguage = req.originalLanguage,
        )
        selector.setParameters(Media3TrackSelection.applyTo(selector.parameters, tracks, selection))
        currentRequest = req.copy(subtitlesEnabled = selection.text is TextChoice.Track)
        logRedacted(
            "SMART_TRACKS fixture=${req.fixtureId} audio=${selection.audio} text=${selection.text}",
        )
        return selection
    }

    private fun buildPlayerTracks(tracks: Tracks, applied: TrackSelection? = null): PlayerTracks {
        val candidates = Media3TrackSelection.candidates(
            tracks = tracks,
            isPassthrough = ::isAudioPassthrough,
            isExternal = ::isAddonSubtitleFormat,
            externalIdentity = ::addonOffsetKeyForFormat,
        )
        val audio = candidates.audio.map { candidate ->
            val selected = when (val choice = applied?.audio) {
                is AudioChoice.Track -> candidate.ref == choice.ref
                AudioChoice.PlayerDefault, null -> tracks.groups[candidate.ref.groupIndex].isTrackSelected(candidate.ref.trackIndex)
            }
            LiveAudioTrack(candidate.ref, candidate, selected)
        }
        val text = candidates.text.map { candidate ->
            val group = tracks.groups[candidate.ref.groupIndex]
            val format = group.getTrackFormat(candidate.ref.trackIndex)
            val selected = when (val choice = applied?.text) {
                TextChoice.Off -> false
                is TextChoice.Track -> candidate.ref == choice.ref
                null -> group.isTrackSelected(candidate.ref.trackIndex)
            }
            val offsetKey = addonOffsetKeyForFormat(format)
                ?: if (candidate.external) {
                    SubtitleOffsetKey.addonTrack(format.id ?: "${candidate.ref.groupIndex}:${candidate.ref.trackIndex}")
                } else {
                    SubtitleOffsetKey.embeddedTrack(format.id ?: "${candidate.ref.groupIndex}:${candidate.ref.trackIndex}")
                }
            val mime = format.codecs?.takeIf { format.sampleMimeType == MimeTypes.APPLICATION_MEDIA3_CUES } ?: format.sampleMimeType
            LiveTextTrack(
                ref = candidate.ref,
                candidate = candidate,
                selected = selected,
                offsetAdjustable = ShiftedTextRenderer.isOffsetAdjustable(format),
                offsetTrackKey = offsetKey,
                mimeType = mime,
            )
        }
        return PlayerTracks(audio = audio, text = text)
    }

    private fun ensureSubtitleTrackSelectedIfEnabled(tracks: Tracks) {
        val req = currentRequest ?: return
        if (!req.subtitlesEnabled || lastSubtitleTrackAutoSelected) return
        val textGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        if (textGroups.isEmpty()) return
        if (textGroups.any { it.isSelected }) {
            lastSubtitleTrackAutoSelected = true
            return
        }
        val choice = SubtitleToggle.choose(textTrackOptions(tracks), req.preferredSubtitleLanguage) ?: return
        applySubtitleSelection(enabled = true, choice = choice, tracks = tracks)
    }

    internal var subtitleToggle = SubtitleToggle(
        currentTextTracks = { textTrackOptions(player?.currentTracks) },
        apply = { enabled, choice -> applySubtitleSelection(enabled, choice, player?.currentTracks) },
    )

    private fun textTrackOptions(tracks: Tracks?): List<TextTrackOption> =
        tracks?.groups.orEmpty().withIndex().filter { it.value.type == C.TRACK_TYPE_TEXT }.flatMap { (groupIndex, group) ->
            (0 until group.length).map { i ->
                TextTrackOption(groupIndex, i, group.getTrackFormat(i).language, group.isTrackSupported(i))
            }
        }

    /** Enables or disables text and, when a track was chosen, selects it as an override in the same update. */
    private fun applySubtitleSelection(enabled: Boolean, choice: TextTrackOption?, tracks: Tracks?) {
        val selector = trackSelector ?: return
        val builder = selector.buildUponParameters()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !enabled)
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
        val group = choice?.let { tracks?.groups?.getOrNull(it.groupIndex) }
        if (choice != null && group != null) {
            builder.addOverride(TrackSelectionOverride(group.mediaTrackGroup, listOf(choice.trackIndex)))
            lastSubtitleTrackAutoSelected = true
            logRedacted("SUBTITLE_SELECTED fixture=${currentRequest?.fixtureId} language=${choice.language}")
        }
        selector.parameters = builder.build()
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
                        "dropPct=${TelemetryNumbers.fixed(report.eligibleDropRatePct, 4)} freezes=${report.freezeCount} " +
                        "maxFreezeMs=${TelemetryNumbers.fixed(report.maxFreezeMs, 1)} startupGapMs=${TelemetryNumbers.fixed(metricsTracker.startupTransitionGapMs(), 1)} " +
                        "coveredMs=${TelemetryNumbers.fixed(coveredAfterFirstFrameMs, 1)} reveal=$revealReason " +
                        "seekOpens=${transferListener?.opensPerSeek()?.joinToString(",").orEmpty()} " +
                        "pcmRetryOpens=${transferListener?.rebuiltOpensPerExclusion()?.joinToString(",").orEmpty()} " +
                        "cbLagMs=${TelemetryNumbers.fixed(metricsTracker.estimatedCallbackLagMs(), 1)} " +
                        "httpSteady=${report.httpSummary.steadyStateOpens} " +
                        "httpBack=${report.httpSummary.backwardJumps} cues=${report.subtitleCuesObserved} " +
                        "cuesWindow=${cueCounter.inWindow} cuesAfterSeek=${cueCounter.inWindowAfterSeek} " +
                        "ttffMs=${report.ttffMs} expiredRec=${report.expiredUrlRecoveries} pcmRetry=${report.pcmRetryCount} " +
                        "selfCheckDetected=${report.selfCheckDetected}",
                )
            }
        }
        return report
    }

    private fun onChaptersExtracted(
        generation: Int,
        chaptersRef: AtomicReference<List<ContainerChapter>>,
        chapters: List<ContainerChapter>,
    ) {
        if (chapters.isEmpty() || generation != playerGeneration) return
        chaptersRef.set(chapters)
        mainHandler.post {
            if (generation == playerGeneration && currentChaptersRef === chaptersRef) {
                updateUiSnapshot(_uiState.value.status)
            }
        }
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
            videoVisible = videoVisible,
            lastError = error ?: _uiState.value.lastError,
            tracks = currentTracks,
            chapters = currentChaptersRef.get(),
        )
    }

    private fun resetSessionMetrics(request: PlaybackRequest) {
        metricsTracker = EligibleIntervalMetricsTracker()
        transferListener = RedactedTransferListener(isExcludedWindow = { metricsTracker.isExcluded() })
        videoDecoderCounters = null
        videoDecoderName = null
        videoMimeType = null
        videoWidth = 0
        videoHeight = 0
        videoColorInfo = null
        videoAspectRatio = 0f
        videoStorageAspect = 0f
        currentRawCues = emptyList()
        audioState = AudioPlaybackState()
        firstFrameRendered = false
        ttffMs = null
        rebufferCount = 0
        subtitleCuesObserved = 0
        cueCounter.reset()
        pcmRetryCount = 0
        pcmFallbackActive = false
        expiredUrlRecoveries = 0
        selfCheckGapInjected = false
        selfCheckInjectedAtNs = -1L
        windowClosed = false
        windowStartNs = -1L
        windowClosedNs = -1L
        resumeSaveArmed = false
        viewerSought = false
        tailCompleted = false
        videoVisible = false
        lastSubtitleTrackAutoSelected = false
        lastAudioTrackAutoSelected = false
        smartTrackSelectionApplied = false
        lastAnnouncedTracks = null
        currentTracks = PlayerTracks()
        currentChaptersRef = AtomicReference(emptyList())
        currentSubtitleOffsetMs = request.initialSubtitleOffsetMs
        addonOffsetKeysByFormatId = emptyMap()
        addonUriByFormatId = emptyMap()
        addonSubtitleUris = emptySet()
        subtitleContentTypes.clear()
        playerErrors.clear()
        cancelPendingCooldown()
        pcmRetry.reset()
        metricsTracker.setAwaitingReveal(true)
        resetStartupDiagnostics()
        coveredAfterFirstFrameMs = -1.0
        revealReason = null
        startup.reset()
    }

    private fun cancelPendingCooldown() {
        pendingCooldownRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingCooldownRunnable = null
    }

    private fun releasePlayerInternal(saveResume: Boolean): Long? {
        val savedPositionMs = if (saveResume) persistResumePositionNow() else null
        resumeSaverJob?.cancel()
        resumeSaverJob = null
        scheduleJob?.cancel()
        scheduleJob = null
        windowTimerJob?.cancel()
        windowTimerJob = null
        cancelPendingCooldown()
        releasePlayerOnly()
        return savedPositionMs
    }

    private fun releasePlayerOnly() {
        playerGeneration++
        // The old source's cues, chapters and counters must not carry into a rebuilt or next player.
        currentRawCues = emptyList()
        currentChaptersRef = AtomicReference(emptyList())
        cueDisplay(emptyList())
        videoDecoderCounters = null
        callFactory?.abortAll()
        callFactory = null
        subtitleCallFactory?.abortAll()
        subtitleCallFactory = null
        dataSourceFactory = null
        subtitleParserFactory = null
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

    // Test seams: tests drive the controller's own listeners and read the state they set.
    internal val playerListenerForTest: Player.Listener get() = playerListener
    internal val analyticsListenerForTest: AnalyticsListener get() = analyticsListener
    internal val playerForTest: ExoPlayer? get() = player
    internal val trackSelectorForTest: DefaultTrackSelector? get() = trackSelector
    internal val dataSourceFactoryForTest: androidx.media3.datasource.DataSource.Factory? get() = dataSourceFactory
    internal val subtitleParserFactoryForTest: androidx.media3.extractor.text.SubtitleParser.Factory? get() = subtitleParserFactory
    internal val playerGenerationForTest: Int get() = playerGeneration
    internal val firstRenderNsForTest: Long get() = firstRenderNs
    internal val startupRevealedForTest: Boolean get() = startup.revealed
    internal val scoredWindowStartNsForTest: Long get() = windowStartNs
    internal val cueCounterForTest: SubtitleCueCounter get() = cueCounter
    internal val networkReadsForTest: Long get() = transferListener?.networkReads() ?: 0L
    internal val opensPerSeekForTest: List<Int> get() = transferListener?.opensPerSeek().orEmpty()
    internal val rebuiltOpensPerExclusionForTest: List<Int> get() = transferListener?.rebuiltOpensPerExclusion().orEmpty()
    internal val totalBytesTransferredForTest: Long get() = transferListener?.snapshot()?.totalBytesTransferred ?: 0L
    internal val subtitleCuesObservedForTest: Int get() = subtitleCuesObserved
    internal val scoringEligibleForTest: Boolean get() = metricsTracker.isEligible()
    internal val videoDecoderCountersForTest: DecoderCounters? get() = videoDecoderCounters
    internal val callFactoryForTest: AbortableCallFactory? get() = callFactory
    internal val transferListenerForTest: RedactedTransferListener? get() = transferListener
    internal val hasPendingCooldownForTest: Boolean get() = pendingCooldownRunnable != null

    private fun subtitleViewAspect(): Float {
        val view = subtitleView ?: return 0f
        return if (view.width > 0 && view.height > 0) view.width.toFloat() / view.height else 0f
    }

    /** Where the current session started playing (the resume position, or 0). */
    private var sessionStartPositionMs: Long = 0L

    /** In-memory resume position carried across consecutive starts of the same content. */
    private var carriedContentKey: String? = null
    private var carriedPositionMs: Long? = null

    /** Last known storage aspect (coded width / height, before the pixel aspect ratio; 0 = unknown). */
    private var videoStorageAspect: Float = 0f

    /** Last known display aspect ratio of the playing stream (0 = unknown). */
    private var videoAspectRatio: Float = 0f

    /** Last raw cues delivered by the player, retained so bitmap cues can be re-placed on aspect change. */
    private var currentRawCues: List<androidx.media3.common.text.Cue> = emptyList()

    /**
     * Keeps the video plane at the stream's display aspect ratio. The surface's parent, when it is an
     * [androidx.media3.ui.AspectRatioFrameLayout], letterboxes or pillarboxes it inside the screen.
     */
    private fun applyVideoAspect() {
        if (videoAspectRatio <= 0f) return
        (surfaceView?.parent as? androidx.media3.ui.AspectRatioFrameLayout)?.setAspectRatio(videoAspectRatio)
    }

    private val playerListener = object : Player.Listener {
        override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
            val ratio = VideoPresentation.displayAspectRatio(videoSize)
            if (ratio > 0f) {
                videoAspectRatio = ratio
                videoStorageAspect = videoSize.width.toFloat() / videoSize.height
                applyVideoAspect()
                if (currentRequest?.subtitlesEnabled == true && currentRawCues.any { it.bitmap != null }) {
                    cueDisplay(TvCues.forDisplay(currentRawCues, videoAspectRatio, subtitleViewAspect(), videoStorageAspect))
                }
            }
        }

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
            lastAnnouncedTracks = tracks
            val applied = if (currentRequest?.trackPreferences != null) {
                applySmartTrackSelectionIfNeeded(tracks)
            } else {
                ensureSubtitleTrackSelectedIfEnabled(tracks)
                ensurePreferredAudioTrackSelected(tracks)
                null
            }
            currentTracks = buildPlayerTracks(tracks, applied)
            updateUiSnapshot(_uiState.value.status)
            if (!tracks.isEmpty) {
                startup.onAudioTrackSelected(tracks.isTypeSelected(C.TRACK_TYPE_AUDIO), System.nanoTime())
            }
        }

        override fun onCues(cueGroup: CueGroup) {
            currentRawCues = cueGroup.cues
            val shown = TvCues.forDisplay(cueGroup.cues, videoAspectRatio, subtitleViewAspect(), videoStorageAspect)
            cueDisplay(shown)
            // Counted from what is drawn (after cleaning), so an invisible cue cannot pass the gate.
            // Bitmap pixels are scanned only while a scored window is open (the gate counts only there).
            val inWindow = cueCounter.isWindowOpen
            val hasVisibleCue = shown.any { TvCues.isVisible(it, scanPixels = inWindow) }
            if (hasVisibleCue) {
                subtitleCuesObserved++
            }
            cueCounter.onCues(hasVisibleCue)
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
            startup.onAudioPlayoutStarted(System.nanoTime())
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
        internal const val RESUME_LOOKUP_DEADLINE_MS = 2_000L
        private const val RESUME_LOOKUP_FALLBACK_MS = 500L
        private const val SELF_CHECK_MATCH_SLACK_NS = 50_000_000L
        private const val ADDON_TRACK_PREFIX = "addon:"

        /**
         * Strips Media3's `MergingMediaPeriod` child-period prefix (`"<periodIndex>:"`) if present
         * and returns the canonical addon format ID (`"addon:..."`), or null for embedded tracks.
         */
        internal fun extractAddonFormatId(formatId: String?): String? {
            if (formatId.isNullOrEmpty()) return null
            if (formatId.startsWith(ADDON_TRACK_PREFIX)) return formatId
            val colon = formatId.indexOf(':')
            if (colon > 0 && formatId.substring(0, colon).all(Char::isDigit)) {
                val tail = formatId.substring(colon + 1)
                if (tail.startsWith(ADDON_TRACK_PREFIX)) return tail
            }
            return null
        }

        /**
         * Stable identity for an addon subtitle combining addon id, subtitle id, and URL so two
         * addons returning the same subtitle id never share timing offsets.
         */
        internal fun addonSubtitleIdentity(sub: ExternalSubtitle): String =
            "${sub.addonId.orEmpty()}|${sub.id}|${sub.url.trim()}"

        private fun sameOrigin(a: Uri, b: Uri): Boolean =
            a.scheme.equals(b.scheme, ignoreCase = true) &&
                a.host.equals(b.host, ignoreCase = true) &&
                a.port == b.port
        private val MEDIA_AUDIO_ATTRIBUTES = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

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
