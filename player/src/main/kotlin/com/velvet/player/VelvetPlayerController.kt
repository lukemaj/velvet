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
import androidx.media3.common.*
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecDecoderException
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.Loader
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.SubtitleView
import com.velvet.core.model.*
import com.velvet.core.model.skip.ContainerChapter
import com.velvet.core.model.subtitles.SubtitleOffsetKey
import com.velvet.core.model.tracks.*
import com.velvet.core.stremio.RemoteStreamingServerClient
import com.velvet.core.storage.PlaybackResumeStore
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    val externalSubtitles: List<ExternalSubtitle> = emptyList(),
    val trackPreferences: TrackPreferences? = null,
    val titleTrackMemory: TitleTrackMemory? = null,
    val initialSubtitleOffsetMs: Long = 0L,
    val originalLanguage: String? = null,
)

internal data class ViewerChoice(
    val playWhenReady: Boolean = true,
    val textParameters: DefaultTrackSelector.Parameters? = null,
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
    private class SessionState(var subtitleOffsetMs: Long = 0L) {
        var videoDecoderName: String? = null; var videoMimeType: String? = null; var videoColorInfo: String? = null
        var videoWidth = 0; var videoHeight = 0; var videoAspectRatio = 0f; var videoStorageAspect = 0f
        var rawCues: List<Cue> = emptyList()
        var audioState = AudioPlaybackState()
        var prepareStartMonoMs = 0L; var startPositionMs = 0L; var pendingSeekCountRemaining = 0
        var firstFrameRendered = false; var ttffMs: Long? = null; var rebufferCount = 0; var subtitleCuesObserved = 0
        var pcmRetryCount = 0; var pcmFallbackActive = false; var expiredUrlRecoveries = 0
        var corruptStreamRecoveries = 0; var lastCorruptRecoveryPosMs = -1L
        @Volatile var selfCheckGapInjected = false
        @Volatile var selfCheckInjectedAtNs = -1L
        @Volatile var firstRenderNs = -1L
        @Volatile var secondRenderNs = -1L
        var audioPlayoutStartNs = -1L; var startupTimelineLogged = false; var coveredAfterFirstFrameMs = -1.0
        var revealReason: StartupVideoGate.Reason? = null
        var windowStartNs = -1L; var windowClosedNs = -1L; var windowClosed = false; var tailCompleted = false
        var videoVisible = false; var resumeSaveArmed = false; var viewerSought = false
        var lastSubtitleTrackAutoSelected = false; var lastAudioTrackAutoSelected = false; var smartTrackSelectionApplied = false
        var viewerSelectedAudio = false; var pendingOriginalLanguageReselection = false
        var lastAnnouncedTracks: Tracks? = null; var tracks = PlayerTracks()
        var chaptersRef = AtomicReference<List<ContainerChapter>>(emptyList())
        var addonOffsetKeysByFormatId: Map<String, String> = emptyMap()
        var addonUriByFormatId: Map<String, String> = emptyMap()
        @Volatile var addonSubtitleUris: Set<String> = emptySet()
        val subtitleContentTypes = ConcurrentHashMap<String, String>()
        val playerErrors = mutableListOf<String>()

        fun resetStartupDiagnostics() {
            firstRenderNs = -1L; secondRenderNs = -1L; audioPlayoutStartNs = -1L; startupTimelineLogged = false
        }
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val json = Json { prettyPrint = true }

    private val _uiState = MutableStateFlow(PlayerUiState())
    val uiState: StateFlow<PlayerUiState> = _uiState.asStateFlow()

    private var surfaceView: SurfaceView? = null
    private var subtitleView: SubtitleView? = null
    internal var cueDisplay: (List<Cue>) -> Unit = { subtitleView?.setCues(it) }

    private var player: ExoPlayer? = null
    private var trackSelector: DefaultTrackSelector? = null
    private var codecAdapterFactory: ObservingMediaCodecAdapterFactory? = null
    private var callFactory: AbortableCallFactory? = null
    private var subtitleCallFactory: AbortableCallFactory? = null
    private var dataSourceFactory: DataSource.Factory? = null
    private var subtitleParserFactory: SubtitleParser.Factory? = null
    private var transferListener: RedactedTransferListener? = null
    private var metricsTracker = EligibleIntervalMetricsTracker()

    private var currentRequest: PlaybackRequest? = null
    private var currentResolvedUrl: String? = null
    @Volatile private var videoDecoderCounters: DecoderCounters? = null
    @Volatile private var playerGeneration = 0
    private var session = SessionState()
    private val cueCounter = SubtitleCueCounter()
    private val sessionGuard = PlaybackSessionGuard()
    private val startupMarks = LinkedHashMap<String, Long>()
    private var revealTimeoutRunnable: Runnable? = null
    private var pendingCooldownRunnable: Runnable? = null
    private var carriedContentKey: String? = null
    private var carriedPositionMs: Long? = null
    private var resumeSaverJob: Job? = null
    private var scheduleJob: Job? = null
    private var windowTimerJob: Job? = null

    private val startup = StartupCoordinator(StartupEffects())
    private val pcmRetry = OneShotPcmRetry(
        retirePlayer = { playerGeneration++ },
        tracker = { metricsTracker },
        restartStartup = { cancelPendingCooldown(); session.resetStartupDiagnostics(); startup.reset() },
        rebuild = { positionMs ->
            val req = currentRequest; val url = currentResolvedUrl
            if (req != null && url != null) {
                buildAndStartExoPlayer(req, url, positionMs, forcePcm = true, viewer = ViewerChoice(player?.playWhenReady ?: true, trackSelector?.parameters))
            }
        },
    )

    internal var passthroughCheck: (Format) -> Boolean = ::defaultPassthroughCheck
    internal var subtitleToggle = SubtitleToggle(
        currentTextTracks = { textTrackOptions(player?.currentTracks) },
        apply = { enabled, choice -> applySubtitleSelection(enabled, choice, player?.currentTracks) },
    )

    fun attachViews(surfaceView: SurfaceView, subtitleView: SubtitleView) {
        this.surfaceView = surfaceView
        this.subtitleView = subtitleView
        VideoPresentation.styleSubtitles(subtitleView)
        applyVideoAspect()
        player?.setVideoSurfaceView(surfaceView)
        surfaceView.foreground = if (startup.revealed) null else ColorDrawable(Color.BLACK)
    }

    fun detachViews() {
        player?.clearVideoSurfaceView(surfaceView)
        surfaceView = null
        subtitleView = null
    }

    fun start(request: PlaybackRequest) = startWith(request, offered = null)
    fun start(request: PlaybackRequest, resumeRecord: PlaybackResumeRecord) = startWith(request, offered = resumeRecord)

    private fun startWith(original: PlaybackRequest, offered: PlaybackResumeRecord?) {
        val providedResume = offered?.takeIf { it.contentKey == original.contentKey && it.source == original.source }
        val recordRejected = offered != null && providedResume == null
        val request = if (recordRejected) original.copy(resumeFromSaved = false) else original
        val outgoingContentKey = currentRequest?.contentKey
        val outgoingSavedPos = releasePlayerInternal(saveResume = true)
        if (providedResume != null) {
            carriedContentKey = null; carriedPositionMs = null
        } else {
            if (outgoingSavedPos != null && outgoingContentKey != null) {
                carriedContentKey = outgoingContentKey; carriedPositionMs = outgoingSavedPos
            }
            if (carriedContentKey != request.contentKey) {
                carriedContentKey = null; carriedPositionMs = null
            }
        }
        val carriedForStart = if (carriedContentKey == request.contentKey) carriedPositionMs else null
        resetSessionMetrics(request)

        val safeFixtureId = TelemetryRedactor.sanitizeFixtureId(request.fixtureId)
        val sanitizedRequest = request.copy(fixtureId = safeFixtureId)
        currentRequest = sanitizedRequest
        session.pendingSeekCountRemaining = sanitizedRequest.seekScheduleSec.size
        metricsTracker.setScoringArmed(!sanitizedRequest.windowStartsAfterLastSeek || sanitizedRequest.seekScheduleSec.isEmpty())
        _uiState.value = PlayerUiState(fixtureId = safeFixtureId, status = "RESOLVING", subtitlesEnabled = sanitizedRequest.subtitlesEnabled)

        if (recordRejected) logRedacted("RESUME_RECORD_REJECTED fixture=${request.fixtureId} reason=content_or_source_mismatch")
        val sessionToken = sessionGuard.begin()
        startupMarks.clear()
        markStartup("start")
        val flow = StartFlow(
            guard = sessionGuard,
            lookupResume = {
                val pos = when {
                    providedResume != null -> providedResume.positionMs
                    !sanitizedRequest.resumeFromSaved -> null
                    carriedForStart != null -> carriedForStart
                    else -> readResumeRecord(sanitizedRequest.contentKey)?.positionMs
                }
                markStartup("resumeLookup")
                pos
            },
            resolveUrl = { _ ->
                val url = if (!sanitizedRequest.simulateExpiredUrl.isNullOrBlank()) sanitizedRequest.simulateExpiredUrl
                else resolveFreshStreamUrl(sanitizedRequest)
                markStartup("urlResolved")
                url
            },
            build = { url, startPositionMs ->
                currentResolvedUrl = url
                buildAndStartExoPlayer(
                    request = currentRequest ?: sanitizedRequest,
                    streamUrl = url,
                    startPositionMs = (startPositionMs ?: 0L).also { session.startPositionMs = it },
                    forcePcm = false,
                )
            },
        )
        scope.launch {
            try {
                flow.run(sessionToken)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!sessionGuard.isCurrent(sessionToken)) return@launch
                val redacted = TelemetryRedactor.redactText(e.message ?: e.javaClass.simpleName)
                session.playerErrors.add("resolve_failed:$redacted")
                logRedacted("ERROR fixture=$safeFixtureId resolve_failed=$redacted")
                _uiState.value = _uiState.value.copy(status = "ERROR", lastError = redacted)
                writeTelemetryReport()
            }
        }
    }

    private suspend fun resolveFreshStreamUrl(request: PlaybackRequest): String = when (val source = request.source) {
        is StreamSource.DirectHttp -> source.url
        is StreamSource.RemoteTorrent -> serverClient.resolveTorrent(
            requireNotNull(request.serverConfig) { "RemoteServerConfig is required for RemoteTorrent playback" },
            source,
        ).url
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
        val s = session

        val xfer = transferListener?.also { if (forcePcm) it.onPlayerRebuilt() }
            ?: RedactedTransferListener(isExcludedWindow = { metricsTracker.isExcluded() }).also { transferListener = it }
        val subAbortable = AbortableCallFactory(requestHeaders = emptyMap()).also { subtitleCallFactory = it }
        val abortable = AbortableCallFactory(
            requestHeaders = (request.source as? StreamSource.DirectHttp)?.requestHeaders.orEmpty(),
            networkInterceptors = listOf(xfer.networkInterceptor(), EofRange200Interceptor()),
        ).also { callFactory = it }

        val videoHttpFactory = OkHttpDataSource.Factory(abortable).setTransferListener(xfer)
        val isolatedDataSourceFactory = HeaderIsolatingDataSourceFactory(
            videoHttpFactory, OkHttpDataSource.Factory(subAbortable), { it.toString() in s.addonSubtitleUris }, s.subtitleContentTypes,
        ).also { dataSourceFactory = it }
        val subParserFactory = SniffingSubtitleParserFactory(
            contentTypeForFormatId = { id -> (extractAddonFormatId(id) ?: id)?.let(s.addonUriByFormatId::get)?.let(s.subtitleContentTypes::get) },
        ).also { subtitleParserFactory = it }

        val chaptersRef = AtomicReference<List<ContainerChapter>>(emptyList()).also { s.chaptersRef = it }
        val mediaSourceFactory = createVelvetMediaSourceFactoryWithSubtitles(
            videoHttpFactory, isolatedDataSourceFactory, subParserFactory,
            VelvetExtractorsFactory(onChapters = { onChaptersExtracted(generation, chaptersRef, it) }),
        )
        val observingCodecFactory = ObservingMediaCodecAdapterFactory(
            context = appContext,
            observer = { _, renderTimeNs -> onHardwareFrameRendered(generation, renderTimeNs) },
            selfCheckInjectGapMs = if (forcePcm) 0 else request.selfCheckInjectGapMs,
            onSelfCheckGapInjected = {
                s.selfCheckInjectedAtNs = System.nanoTime()
                s.selfCheckGapInjected = true
                logRedacted("SELF_CHECK_GAP_INJECTED fixture=${request.fixtureId} gapMs=${request.selfCheckInjectGapMs}")
            },
        ).also { codecAdapterFactory = it }

        val selector = DefaultTrackSelector(appContext).apply {
            val builder = buildUponParameters()
                .setTunnelingEnabled(false) // Tunneled playback crashes audioserver on reference TV firmware.
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, if (request.trackPreferences != null) true else !request.subtitlesEnabled)
            if (request.trackPreferences == null && request.subtitlesEnabled && !request.preferredSubtitleLanguage.isNullOrBlank()) {
                builder.setPreferredTextLanguage(request.preferredSubtitleLanguage)
            }
            viewer.textParameters?.let { old ->
                builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, old.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT))
                old.overrides.values.filter { it.type == C.TRACK_TYPE_TEXT }.forEach(builder::addOverride)
            }
            parameters = builder.build()
        }.also { trackSelector = it }

        val exo = ExoPlayer.Builder(appContext, VelvetRenderersFactory(appContext, observingCodecFactory, forcePcm))
            .setMediaSourceFactory(mediaSourceFactory)
            .setTrackSelector(selector)
            .setLoadControl(BoundedLoadControlFactory.create(request.loadControlConfig))
            .setAudioAttributes(MEDIA_AUDIO_ATTRIBUTES, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
        if (supportedDisplayModesCount <= 1) exo.videoChangeFrameRateStrategy = C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF

        surfaceView?.let(exo::setVideoSurfaceView)
        exo.addListener(playerListener)
        exo.addAnalyticsListener(analyticsListener)
        player = exo
        ShiftedTextRenderer.setSubtitleOffsetMs(exo, s.subtitleOffsetMs)
        s.prepareStartMonoMs = SystemClock.elapsedRealtime()
        s.lastSubtitleTrackAutoSelected = false; s.lastAudioTrackAutoSelected = false
        s.smartTrackSelectionApplied = false; s.lastAnnouncedTracks = null

        exo.setMediaItem(buildMediaItem(streamUrl, request), startPositionMs.coerceAtLeast(0L))
        exo.playWhenReady = viewer.playWhenReady
        exo.prepare()
        if (!viewer.playWhenReady) {
            val c = readCounters()
            metricsTracker.onPausedOrStopped(System.nanoTime(), c.first, c.second)
            startup.onPausedStartup(System.nanoTime())
        }

        markStartup("prepare")
        logRedacted(
            "PREPARE fixture=${request.fixtureId} subs=${request.subtitlesEnabled} subLang=${request.preferredSubtitleLanguage} " +
                "stream=${TelemetryRedactor.redactUrl(streamUrl)} forcePcm=$forcePcm startPosMs=$startPositionMs modes=$supportedDisplayModesCount",
        )
        updateUiSnapshot("PREPARING")
        startResumeSaver()
    }

    private fun beginTransition(recordSeekLatency: Boolean = false) {
        val c = readCounters()
        metricsTracker.onSeekOrTrackSwitchStarted(System.nanoTime(), SystemClock.elapsedRealtime(), c.first, c.second, recordSeekLatency)
        cancelPendingCooldown()
        transferListener?.onSeekOrSwitchStarted()
    }

    private fun clearDisplayedCues() {
        session.rawCues = emptyList()
        cueDisplay(emptyList())
    }

    fun seekTo(positionMs: Long) {
        val exo = player ?: return
        session.viewerSought = true
        beginTransition(recordSeekLatency = true)
        cueCounter.onSeekStarted()
        exo.seekTo(positionMs.coerceAtLeast(0L))
        logRedacted("SEEK fixture=${currentRequest?.fixtureId} targetMs=$positionMs")
    }

    fun setSubtitlesEnabled(enabled: Boolean) {
        if (trackSelector == null) {
            val req = currentRequest ?: return
            currentRequest = req.copy(subtitlesEnabled = enabled)
            _uiState.value = _uiState.value.copy(subtitlesEnabled = enabled)
            if (!enabled) clearDisplayedCues()
            return
        }
        beginTransition()
        currentRequest = currentRequest?.copy(subtitlesEnabled = enabled)
        session.lastSubtitleTrackAutoSelected = false
        subtitleToggle.set(enabled, currentRequest?.preferredSubtitleLanguage)
        if (player?.playbackState == Player.STATE_READY) metricsTracker.onPlayerReady(System.nanoTime())
        if (!enabled) clearDisplayedCues()
        updateUiSnapshot(_uiState.value.status)
    }

    fun selectAudioTrack(ref: TrackRef) {
        val selector = trackSelector ?: return
        val tracks = session.lastAnnouncedTracks ?: player?.currentTracks ?: return
        val group = tracks.groups.getOrNull(ref.groupIndex) ?: return
        if (group.type != C.TRACK_TYPE_AUDIO || ref.trackIndex !in 0 until group.length) return
        beginTransition()
        session.smartTrackSelectionApplied = true
        session.lastAudioTrackAutoSelected = true
        session.viewerSelectedAudio = true
        session.pendingOriginalLanguageReselection = false
        val picked = session.tracks.audio.firstOrNull { it.ref == ref }
        val req = currentRequest
        val rerunTextChoice = if (picked != null && req?.trackPreferences != null) {
            TrackSelectionEngine.select(
                listOf(picked.candidate), session.tracks.text.map { it.candidate },
                req.trackPreferences, req.titleTrackMemory?.subtitle?.let { TitleTrackMemory(subtitle = it) },
            ).text
        } else null

        val validTextChoice = when (rerunTextChoice) {
            TextChoice.Off -> { clearDisplayedCues(); rerunTextChoice }
            is TextChoice.Track -> rerunTextChoice.takeIf {
                tracks.groups.getOrNull(it.ref.groupIndex)?.let { tg -> tg.type == C.TRACK_TYPE_TEXT && it.ref.trackIndex in 0 until tg.length } == true
            }
            null -> null
        }
        val params = if (validTextChoice != null) {
            Media3TrackSelection.applyTo(selector.parameters, tracks, TrackSelection(AudioChoice.Track(ref), validTextChoice))
        } else {
            selector.buildUponParameters().clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, ref.trackIndex)).build()
        }
        selector.setParameters(params)
        session.tracks = session.tracks.copy(
            audio = session.tracks.audio.map { it.copy(selected = it.ref == ref) },
            text = when (rerunTextChoice) {
                TextChoice.Off -> session.tracks.text.map { it.copy(selected = false) }
                is TextChoice.Track -> session.tracks.text.map { it.copy(selected = it.ref == rerunTextChoice.ref) }
                null -> session.tracks.text
            },
        )
        picked?.let { chosen ->
            val audioMem = TrackSelectionEngine.rememberAudio(session.tracks.audio.map { it.candidate }, chosen.candidate)
            currentRequest = currentRequest?.let { cur ->
                cur.copy(
                    subtitlesEnabled = when (rerunTextChoice) { TextChoice.Off -> false; is TextChoice.Track -> true; null -> cur.subtitlesEnabled },
                    titleTrackMemory = (cur.titleTrackMemory ?: TitleTrackMemory()).copy(audio = audioMem),
                )
            }
            logRedacted("AUDIO_SELECTED fixture=${currentRequest?.fixtureId} language=${chosen.candidate.language} codec=${chosen.candidate.codec}")
        }
        updateUiSnapshot(_uiState.value.status)
    }

    fun selectSubtitleTrack(ref: TrackRef?) {
        val selector = trackSelector ?: return
        val tracks = session.lastAnnouncedTracks ?: player?.currentTracks
        beginTransition()
        session.smartTrackSelectionApplied = true
        session.lastSubtitleTrackAutoSelected = true
        val builder = selector.buildUponParameters().clearOverridesOfType(C.TRACK_TYPE_TEXT)
        if (ref == null) {
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            clearDisplayedCues()
        } else {
            val group = tracks?.groups?.getOrNull(ref.groupIndex)
            if (group == null || group.type != C.TRACK_TYPE_TEXT || ref.trackIndex !in 0 until group.length) return
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, ref.trackIndex))
        }
        selector.parameters = builder.build()
        if (player?.playbackState == Player.STATE_READY) metricsTracker.onPlayerReady(System.nanoTime())
        session.tracks = session.tracks.copy(text = session.tracks.text.map { it.copy(selected = it.ref == ref) })
        val pickedCandidate = ref?.let { r -> session.tracks.text.firstOrNull { it.ref == r }?.candidate }
        val subMem = TrackSelectionEngine.rememberSubtitle(session.tracks.text.map { it.candidate }, pickedCandidate)
        currentRequest = currentRequest?.let { req ->
            req.copy(subtitlesEnabled = ref != null, titleTrackMemory = (req.titleTrackMemory ?: TitleTrackMemory()).copy(subtitle = subMem))
        }
        logRedacted("SUBTITLE_SELECTED fixture=${currentRequest?.fixtureId} language=${pickedCandidate?.language ?: "off"}")
        updateUiSnapshot(_uiState.value.status)
    }

    /** Applies a late-arriving original language (or clears an invalidated fallback) without overriding a user's audio pick for this title. */
    fun updateOriginalLanguage(language: String?) {
        val normalized = if (language == null) null else (LanguageCodes.normalizeMetadata(language) ?: return)
        val req = currentRequest ?: return
        if (LanguageCodes.normalizeMetadata(req.originalLanguage) == normalized) return
        val updatedReq = req.copy(originalLanguage = normalized)
        currentRequest = updatedReq
        if (session.viewerSelectedAudio || updatedReq.titleTrackMemory?.audio != null) return
        val prefs = updatedReq.trackPreferences ?: return
        if (!session.smartTrackSelectionApplied) return
        val tracks = session.lastAnnouncedTracks ?: player?.currentTracks
        if (tracks == null || tracks.isEmpty) {
            session.pendingOriginalLanguageReselection = true
            return
        }
        applyLateOriginalLanguageSelection(tracks, updatedReq, prefs, normalized)
    }

    private fun applyLateOriginalLanguageSelection(
        tracks: Tracks,
        req: PlaybackRequest,
        prefs: TrackPreferences,
        normalized: String?,
    ): TrackSelection? {
        session.pendingOriginalLanguageReselection = false
        val selector = trackSelector ?: return null
        val candidates = Media3TrackSelection.candidates(tracks, ::isAudioPassthrough, ::isAddonSubtitleFormat, ::addonOffsetKeyForFormat)
        val selection = TrackSelectionEngine.select(candidates.audio, candidates.text, prefs, req.titleTrackMemory, normalized)
        val nextAudioRef = (selection.audio as? AudioChoice.Track)?.ref ?: return null
        val currentAudioRef = session.tracks.audio.firstOrNull { it.selected }?.ref
            ?: candidates.audio.firstOrNull { tracks.groups[it.ref.groupIndex].isTrackSelected(it.ref.trackIndex) }?.ref
        if (nextAudioRef == currentAudioRef) return null
        beginTransition()
        if (selection.text == TextChoice.Off) clearDisplayedCues()
        selector.setParameters(Media3TrackSelection.applyTo(selector.parameters, tracks, selection))
        session.tracks = buildPlayerTracks(tracks, selection)
        currentRequest = req.copy(subtitlesEnabled = selection.text is TextChoice.Track)
        logRedacted("LATE_ORIGINAL_AUDIO fixture=${req.fixtureId} language=${normalized ?: "unknown"} audio=${selection.audio} text=${selection.text}")
        updateUiSnapshot(_uiState.value.status)
        return selection
    }

    fun setSubtitleOffsetMs(offsetMs: Long) {
        session.subtitleOffsetMs = offsetMs
        currentRequest = currentRequest?.copy(initialSubtitleOffsetMs = offsetMs)
        player?.let { ShiftedTextRenderer.setSubtitleOffsetMs(it, offsetMs) }
    }

    fun togglePlayPause() {
        val exo = player ?: return
        if (exo.playWhenReady) {
            val c = readCounters()
            metricsTracker.onPausedOrStopped(System.nanoTime(), c.first, c.second)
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
        if (!session.windowClosed) {
            val c = readCounters(); val now = System.nanoTime()
            metricsTracker.onScoredWindowClosed(now, c.first, c.second)
            session.windowClosed = true; session.windowClosedNs = now
            cueCounter.onWindowClosed()
            logRedacted("WINDOW_CLOSED fixture=${currentRequest?.fixtureId}")
        }
        return writeTelemetryReport().also { updateUiSnapshot("WINDOW_CLOSED") }
    }

    fun onStop() {
        sessionGuard.end()
        val c = readCounters()
        metricsTracker.onPausedOrStopped(System.nanoTime(), c.first, c.second)
        persistResumePositionNow()?.let { logRedacted("RESUME_SAVED fixture=${currentRequest?.fixtureId} positionMs=$it") }
        carriedContentKey = null; carriedPositionMs = null
        releasePlayerInternal(saveResume = false)
    }

    suspend fun readResumeRecord(contentKey: String, deadlineMs: Long = RESUME_LOOKUP_DEADLINE_MS): PlaybackResumeRecord? =
        withTimeoutOrNull(deadlineMs) {
            runCatching { ResumeSaveQueue.afterPendingWrites { resumeStore.get(contentKey) } }.getOrNull()
        } ?: withTimeoutOrNull(RESUME_LOOKUP_FALLBACK_MS) { runCatching { resumeStore.get(contentKey) }.getOrNull() }

    fun release() {
        sessionGuard.end()
        persistResumePositionNow()
        carriedContentKey = null; carriedPositionMs = null
        releasePlayerInternal(saveResume = false)
        scope.cancel()
    }

    fun buildTelemetryReport(): PlaybackTelemetryReport {
        val req = currentRequest; val s = session; val snap = metricsTracker.snapshot()
        return PlaybackTelemetryReport(
            fixtureId = req?.fixtureId ?: "idle", windowSec = req?.windowSec ?: 0,
            eligibleDurationMs = snap.eligibleDurationMs, videoDecoderName = s.videoDecoderName,
            videoMimeType = s.videoMimeType, videoWidth = s.videoWidth, videoHeight = s.videoHeight,
            videoColorInfo = s.videoColorInfo, subtitlesEnabled = req?.subtitlesEnabled ?: false,
            subtitleCuesObserved = s.subtitleCuesObserved, audioState = s.audioState,
            onFrameRenderedCallbacks = snap.onFrameRenderedCallbacks,
            decoderCountersTotalRendered = snap.decoderCountersTotalRendered,
            decoderCountersTotalDropped = snap.decoderCountersTotalDropped,
            eligibleRenderedFrames = snap.eligibleRenderedFrames, eligibleDroppedFrames = snap.eligibleDroppedFrames,
            eligibleDropRatePct = snap.eligibleDropRatePct, freezeCount = snap.freezeCount,
            maxFreezeMs = snap.maxFreezeMs, freezes = snap.freezes,
            httpSummary = transferListener?.snapshot() ?: HttpTransferSummary(),
            rebufferCount = s.rebufferCount, ttffMs = s.ttffMs, seekLatenciesMs = snap.seekLatenciesMs,
            pcmRetryCount = s.pcmRetryCount, expiredUrlRecoveries = s.expiredUrlRecoveries,
            selfCheckInjectedGapMs = req?.selfCheckInjectGapMs ?: 0,
            selfCheckDetected = isInjectedGapDetected(req?.selfCheckInjectGapMs ?: 0, snap.freezes),
            playerErrors = s.playerErrors.toList(),
        )
    }

    private fun isInjectedGapDetected(injectedGapMs: Int, freezes: List<FreezeEvent>): Boolean {
        val injectedAtNs = session.selfCheckInjectedAtNs
        if (injectedGapMs <= 0 || !session.selfCheckGapInjected || injectedAtNs < 0L) return false
        val gapNs = injectedGapMs * 1_000_000L
        return freezes.any {
            it.durationMs >= injectedGapMs &&
                it.startNs <= injectedAtNs - gapNs + SELF_CHECK_MATCH_SLACK_NS &&
                it.endNs >= injectedAtNs - SELF_CHECK_MATCH_SLACK_NS
        }
    }

    internal fun onHardwareFrameRendered(generation: Int, renderTimeNs: Long) {
        if (generation != playerGeneration) return
        val callbackNowNs = System.nanoTime(); val callbackMonoMs = SystemClock.elapsedRealtime(); val c = readCounters()
        mainHandler.post {
            if (generation != playerGeneration) return@post
            if (session.firstRenderNs < 0L) {
                session.firstRenderNs = renderTimeNs
                startup.onFrameRendered(renderTimeNs, System.nanoTime())
            } else if (session.secondRenderNs < 0L) {
                session.secondRenderNs = renderTimeNs
                startup.onFrameRendered(renderTimeNs, System.nanoTime())
                logStartupTimeline()
            }
            metricsTracker.onFrameRenderedWithClock(renderTimeNs, callbackNowNs, callbackMonoMs, c.first, c.second)
            if (session.windowClosed) return@post
            if (metricsTracker.isEligible()) maybeStartPostSeekWindowIfReady()
            else if (pendingCooldownRunnable == null) metricsTracker.pendingCooldownEndNs()?.let(::scheduleCooldownBoundary)
        }
    }

    private fun scheduleCooldownBoundary(cooldownEndNs: Long) {
        val runnable = Runnable {
            pendingCooldownRunnable = null
            val nowNs = System.nanoTime(); val c = readCounters()
            metricsTracker.onCooldownBoundaryReached(nowNs, c.first, c.second)
            if (metricsTracker.isEligible()) maybeStartPostSeekWindowIfReady()
            else if (nowNs < cooldownEndNs && metricsTracker.pendingCooldownEndNs() == cooldownEndNs) scheduleCooldownBoundary(cooldownEndNs)
        }
        pendingCooldownRunnable = runnable
        mainHandler.postDelayed(runnable, ((cooldownEndNs - System.nanoTime() + 999_999L) / 1_000_000L).coerceAtLeast(0L))
    }

    private fun logStartupTimeline() {
        val s = session
        if (s.firstRenderNs < 0L || s.secondRenderNs < 0L || s.startupTimelineLogged) return
        if (s.audioPlayoutStartNs < 0L && !startup.revealed) return
        s.startupTimelineLogged = true
        val f1 = s.firstRenderNs; val audio = s.audioPlayoutStartNs
        val audioMs = if (audio >= 0L) TelemetryNumbers.fixed((audio - f1) / 1e6, 1) else "none"
        val f2AfterAudio = if (audio >= 0L) TelemetryNumbers.fixed((s.secondRenderNs - audio) / 1e6, 1) else "none"
        logRedacted(
            "STARTUP_TIMELINE fixture=${currentRequest?.fixtureId} frame2AfterFrame1Ms=${TelemetryNumbers.fixed((s.secondRenderNs - f1) / 1e6, 1)} " +
                "audioPlayoutAfterFrame1Ms=$audioMs frame2AfterAudioPlayoutMs=$f2AfterAudio audio=${s.audioState.mimeType}",
        )
    }

    private fun maybeStartPostSeekWindowIfReady() {
        val req = currentRequest ?: return
        if (metricsTracker.isEligible() && req.windowStartsAfterLastSeek && session.pendingSeekCountRemaining <= 0 && windowTimerJob == null && req.windowSec > 0) {
            startScoredWindowTimer(req, System.nanoTime())
        }
    }

    private fun startSeekScheduleIfConfigured(request: PlaybackRequest) {
        if (request.seekScheduleSec.isEmpty() || scheduleJob != null) return
        scheduleJob = scope.launch {
            var elapsedSec = 0L
            for ((index, waitUntilSec) in request.seekScheduleSec.withIndex()) {
                delay((waitUntilSec - elapsedSec).coerceAtLeast(1L) * 1_000L)
                elapsedSec = waitUntilSec
                val exo = player ?: break
                val targetMs = if (index < request.seekTargetsSec.size) request.seekTargetsSec[index] * 1_000L else {
                    val dur = exo.duration.takeIf { it > 0L } ?: 0L
                    val jump = exo.currentPosition + 120_000L
                    if (dur > 0L) jump.coerceAtMost((dur - 30_000L).coerceAtLeast(0L)) else jump
                }
                session.pendingSeekCountRemaining = (session.pendingSeekCountRemaining - 1).coerceAtLeast(0)
                if (request.windowStartsAfterLastSeek && session.pendingSeekCountRemaining == 0) metricsTracker.setScoringArmed(true)
                seekTo(targetMs)
            }
        }
    }

    private fun startScoredWindowTimer(request: PlaybackRequest, startNs: Long) {
        if (request.windowSec <= 0 || windowTimerJob != null) return
        session.windowStartNs = startNs
        cueCounter.onWindowStarted()
        windowTimerJob = scope.launch {
            logRedacted("WINDOW_START fixture=${request.fixtureId} windowSec=${request.windowSec} tailSec=${request.tailSec}")
            delay(request.windowSec * 1_000L)
            closeScoredWindowNow()
            if (request.tailSec > 0) {
                logRedacted("TAIL_START fixture=${request.fixtureId} tailSec=${request.tailSec}")
                delay(request.tailSec * 1_000L)
            }
            session.tailCompleted = true
            writeTelemetryReport()
            val coveredMs = if (session.windowStartNs >= 0L && session.windowClosedNs >= 0L) (session.windowClosedNs - session.windowStartNs) / 1_000_000L else -1L
            val complete = ScoredWindowCoverage.isComplete(coveredMs, request.windowSec)
            logRedacted(
                if (complete) "BENCH_COMPLETE fixture=${request.fixtureId} windowCoveredMs=$coveredMs"
                else "BENCH_INCOMPLETE fixture=${request.fixtureId} windowCoveredMs=$coveredMs windowSec=${request.windowSec}",
            )
            updateUiSnapshot(if (complete) "BENCH_COMPLETE" else "BENCH_INCOMPLETE")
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

    private fun persistResumePositionNow(): Long? = player?.let { saveResume(it.currentPosition, it.duration) }

    private fun saveResume(positionMs: Long, durationMs: Long): Long? {
        if (!session.resumeSaveArmed && !session.viewerSought) return null
        val req = currentRequest ?: return null
        if (positionMs < 0L || (durationMs <= 0L && !session.viewerSought)) return null
        val knownDuration = durationMs.takeIf { it > 0L }
        val record = PlaybackResumeRecord(req.contentKey, req.source, positionMs, knownDuration, System.currentTimeMillis())
        ResumeSaveQueue.enqueue {
            val dur = knownDuration ?: resumeStore.get(record.contentKey)?.durationMs?.takeIf { it > 0L }
            resumeStore.save(record.copy(durationMs = dur))
        }
        return positionMs
    }

    private fun handleExpiredUrlRecoveryIfApplicable(error: PlaybackException): Boolean {
        val req = currentRequest ?: return false
        val httpError = findCause<HttpDataSource.InvalidResponseCodeException>(error) ?: return false
        val code = httpError.responseCode
        if ((code != 404 && code != 410) || req.source !is StreamSource.RemoteTorrent) return false
        val failedUri = httpError.dataSpec.uri
        if (failedUri.toString() in session.addonSubtitleUris) return false
        val videoUri = currentResolvedUrl?.let(Uri::parse)
        if ((videoUri != null && !sameOrigin(failedUri, videoUri)) || session.expiredUrlRecoveries >= 2) return false

        session.expiredUrlRecoveries++
        val recoveringPlayer = player
        val savedPos = viewerPosition(recoveringPlayer)
        markStartup("expiredHttp$code")
        logRedacted("EXPIRED_URL_HTTP_$code fixture=${req.fixtureId} recovering=true")
        updateUiSnapshot("RECOVERING_EXPIRED_URL")

        val sessionToken = sessionGuard.current()
        val flow = ExpiredUrlRecoveryFlow(
            guard = sessionGuard,
            savedPosition = { savedPos ?: session.startPositionMs },
            resolveUrl = { resolveFreshStreamUrl(req) },
            persist = { freshUrl, resumePos ->
                currentResolvedUrl = freshUrl
                saveResume(viewerPosition(recoveringPlayer) ?: resumePos, recoveringPlayer?.duration ?: C.TIME_UNSET)
            },
            apply = { freshUrl, resumePos ->
                RecoveryTarget.applyIfSame(current = player, recovering = recoveringPlayer) { existing ->
                    val now = (currentRequest ?: req).copy(simulateExpiredUrl = null)
                    currentRequest = now
                    session.prepareStartMonoMs = SystemClock.elapsedRealtime()
                    val startPos = viewerPosition(existing) ?: resumePos.coerceAtLeast(0L)
                    existing.setMediaItem(buildMediaItem(freshUrl, now), startPos)
                    ShiftedTextRenderer.setSubtitleOffsetMs(existing, session.subtitleOffsetMs)
                    existing.prepare()
                    markStartup("freshPrepare")
                    logRedacted("PREPARE fixture=${now.fixtureId} subs=${now.subtitlesEnabled} forcePcm=${session.pcmFallbackActive} startPosMs=$startPos modes=$supportedDisplayModesCount reusedPlayer=true")
                    updateUiSnapshot("PREPARING")
                }
            },
        )
        scope.launch {
            val applied = try {
                flow.run(sessionToken)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!sessionGuard.isCurrent(sessionToken)) return@launch
                val redacted = TelemetryRedactor.redactText(e.message ?: e.javaClass.simpleName)
                session.playerErrors.add("expired_recovery_failed:$redacted")
                updateUiSnapshot("ERROR", redacted)
                writeTelemetryReport()
                return@launch
            }
            if (!applied) logRedacted("EXPIRED_URL_RECOVERY_ABANDONED fixture=${req.fixtureId} reason=superseded")
        }
        return true
    }

    private fun handleCorruptStreamRecoveryIfApplicable(error: PlaybackException): Boolean {
        val req = currentRequest ?: return false
        val url = currentResolvedUrl ?: return false
        if (req.source !is StreamSource.RemoteTorrent) return false
        val isCorruptStream = (error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED) &&
            (findCause<Loader.UnexpectedLoaderException>(error) != null || findCause<ParserException>(error) != null)
        if (!isCorruptStream) return false
        val httpError = findCause<HttpDataSource.HttpDataSourceException>(error)
        if (httpError != null && httpError.dataSpec.uri.toString() in session.addonSubtitleUris) return false

        val recoveringPlayer = player ?: return false
        val resumePos = (viewerPosition(recoveringPlayer) ?: session.startPositionMs).coerceAtLeast(0L)
        if (session.corruptStreamRecoveries >= MAX_CORRUPT_STREAM_RECOVERIES) return false
        if (session.lastCorruptRecoveryPosMs >= 0L && resumePos - session.lastCorruptRecoveryPosMs < MIN_CORRUPT_RECOVERY_ADVANCE_MS) {
            return false
        }

        session.corruptStreamRecoveries++
        session.lastCorruptRecoveryPosMs = resumePos
        val sessionToken = sessionGuard.current()
        markStartup("corruptStream")
        logRedacted("CORRUPT_STREAM_RECOVERY fixture=${req.fixtureId} attempt=${session.corruptStreamRecoveries} posMs=$resumePos")
        updateUiSnapshot("RECOVERING_CORRUPT_STREAM")

        scope.launch {
            delay(CORRUPT_STREAM_RETRY_DELAY_MS)
            if (!sessionGuard.isCurrent(sessionToken)) return@launch
            val applied = RecoveryTarget.applyIfSame(current = player, recovering = recoveringPlayer) { existing ->
                val now = currentRequest ?: req
                session.prepareStartMonoMs = SystemClock.elapsedRealtime()
                val startPos = (viewerPosition(existing) ?: resumePos).coerceAtLeast(0L)
                existing.setMediaItem(buildMediaItem(url, now), startPos)
                ShiftedTextRenderer.setSubtitleOffsetMs(existing, session.subtitleOffsetMs)
                existing.prepare()
                markStartup("corruptRecoverPrepare")
                logRedacted("PREPARE fixture=${now.fixtureId} subs=${now.subtitlesEnabled} forcePcm=${session.pcmFallbackActive} startPosMs=$startPos modes=$supportedDisplayModesCount reusedPlayer=true corruptRecover=true")
                updateUiSnapshot("PREPARING")
            }
            if (!applied) logRedacted("CORRUPT_STREAM_RECOVERY_ABANDONED fixture=${req.fixtureId} reason=superseded")
        }
        return true
    }

    private fun viewerPosition(player: ExoPlayer?): Long? =
        if (player != null && (session.resumeSaveArmed || session.viewerSought)) player.currentPosition.coerceAtLeast(0L) else null

    private fun handleOneShotPcmRetryIfApplicable(error: PlaybackException): Boolean {
        if (session.pcmFallbackActive) return false
        val audioSinkError = findCause<AudioSink.InitializationException>(error)
            ?: findCause<AudioSink.WriteException>(error) ?: return false
        val req = currentRequest ?: return false
        if (currentResolvedUrl == null) return false
        session.pcmFallbackActive = true; session.pcmRetryCount++
        val exactPosMs = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
        val reason = audioSinkError.javaClass.simpleName
        session.audioState = session.audioState.copy(mode = AudioPlaybackMode.PCM_FALLBACK_RETRY, fallbackReason = reason)
        logRedacted("PCM_ONE_SHOT_RETRY fixture=${req.fixtureId} posMs=$exactPosMs reason=$reason")
        updateUiSnapshot("PCM_RETRY")
        return pcmRetry.onAudioSinkFailure(exactPosMs, System.nanoTime(), SystemClock.elapsedRealtime(), readCounters())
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
            val formatId = "$ADDON_TRACK_PREFIX$index:${offsetKey.removePrefix("addon:")}"
            val uri = Uri.parse(sub.url); val uriStr = uri.toString()
            keyMap[formatId] = offsetKey; uriMap[formatId] = uriStr; subUris += uriStr
            MediaItem.SubtitleConfiguration.Builder(uri).setId(formatId).setMimeType(mimeType)
                .setLanguage(sub.lang.takeIf { it.isNotBlank() }).setLabel(sub.label?.takeIf { it.isNotBlank() }).build()
        }
        session.addonOffsetKeysByFormatId = keyMap; session.addonUriByFormatId = uriMap; session.addonSubtitleUris = subUris
        return MediaItem.Builder().setUri(streamUrl).setSubtitleConfigurations(configs).build()
    }

    private fun isAddonSubtitleFormat(format: Format): Boolean = extractAddonFormatId(format.id) != null

    private fun addonOffsetKeyForFormat(format: Format): String? {
        val canonical = extractAddonFormatId(format.id) ?: return null
        session.addonOffsetKeysByFormatId[canonical]?.let { return it }
        val withoutPrefix = canonical.removePrefix(ADDON_TRACK_PREFIX)
        val colon = withoutPrefix.indexOf(':')
        return if (colon > 0 && withoutPrefix.substring(0, colon).all(Char::isDigit)) "$ADDON_TRACK_PREFIX${withoutPrefix.substring(colon + 1)}"
        else SubtitleOffsetKey.addonTrack(withoutPrefix)
    }

    private fun isAudioPassthrough(format: Format): Boolean = !session.pcmFallbackActive && passthroughCheck(format)

    private fun defaultPassthroughCheck(format: Format): Boolean {
        val mime = format.sampleMimeType
        if ((mime == MimeTypes.AUDIO_DTS_HD || mime == MimeTypes.AUDIO_DTS_X) && isRoutedStrictlyToBuiltinSpeaker(appContext)) return false
        return runCatching {
            AudioCapabilities.getCapabilities(appContext, MEDIA_AUDIO_ATTRIBUTES, null).isPassthroughPlaybackSupported(format, MEDIA_AUDIO_ATTRIBUTES)
        }.getOrDefault(false)
    }

    private fun applySmartTrackSelectionIfNeeded(tracks: Tracks): TrackSelection? {
        val req = currentRequest ?: return null; val prefs = req.trackPreferences ?: return null
        if (tracks.isEmpty) return null
        if (session.smartTrackSelectionApplied) {
            if (!session.pendingOriginalLanguageReselection || session.viewerSelectedAudio || req.titleTrackMemory?.audio != null) return null
            return applyLateOriginalLanguageSelection(tracks, req, prefs, LanguageCodes.normalizeMetadata(req.originalLanguage))
        }
        val selector = trackSelector ?: return null
        session.smartTrackSelectionApplied = true
        session.pendingOriginalLanguageReselection = false
        val candidates = Media3TrackSelection.candidates(tracks, ::isAudioPassthrough, ::isAddonSubtitleFormat, ::addonOffsetKeyForFormat)
        val selection = TrackSelectionEngine.select(candidates.audio, candidates.text, prefs, req.titleTrackMemory, req.originalLanguage)
        selector.setParameters(Media3TrackSelection.applyTo(selector.parameters, tracks, selection))
        currentRequest = req.copy(subtitlesEnabled = selection.text is TextChoice.Track)
        logRedacted("SMART_TRACKS fixture=${req.fixtureId} audio=${selection.audio} text=${selection.text}")
        return selection
    }

    private fun buildPlayerTracks(tracks: Tracks, applied: TrackSelection? = null): PlayerTracks {
        val candidates = Media3TrackSelection.candidates(tracks, ::isAudioPassthrough, ::isAddonSubtitleFormat, ::addonOffsetKeyForFormat)
        val audio = candidates.audio.map { c ->
            val selected = when (val ch = applied?.audio) {
                is AudioChoice.Track -> c.ref == ch.ref
                AudioChoice.PlayerDefault, null -> tracks.groups[c.ref.groupIndex].isTrackSelected(c.ref.trackIndex)
            }
            LiveAudioTrack(c.ref, c, selected)
        }
        val text = candidates.text.map { c ->
            val group = tracks.groups[c.ref.groupIndex]; val format = group.getTrackFormat(c.ref.trackIndex)
            val selected = when (val ch = applied?.text) {
                TextChoice.Off -> false; is TextChoice.Track -> c.ref == ch.ref; null -> group.isTrackSelected(c.ref.trackIndex)
            }
            val fallbackId = format.id ?: "${c.ref.groupIndex}:${c.ref.trackIndex}"
            val offsetKey = addonOffsetKeyForFormat(format)
                ?: if (c.external) SubtitleOffsetKey.addonTrack(fallbackId) else SubtitleOffsetKey.embeddedTrack(fallbackId)
            val mime = format.codecs?.takeIf { format.sampleMimeType == MimeTypes.APPLICATION_MEDIA3_CUES } ?: format.sampleMimeType
            LiveTextTrack(c.ref, c, selected, ShiftedTextRenderer.isOffsetAdjustable(format), offsetKey, mime)
        }
        return PlayerTracks(audio, text)
    }

    private fun ensureSubtitleTrackSelectedIfEnabled(tracks: Tracks) {
        val req = currentRequest ?: return
        if (!req.subtitlesEnabled || session.lastSubtitleTrackAutoSelected) return
        val textGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        if (textGroups.isEmpty()) return
        if (textGroups.any { it.isSelected }) { session.lastSubtitleTrackAutoSelected = true; return }
        SubtitleToggle.choose(textTrackOptions(tracks), req.preferredSubtitleLanguage)?.let { applySubtitleSelection(true, it, tracks) }
    }

    private fun textTrackOptions(tracks: Tracks?): List<TextTrackOption> =
        tracks?.groups.orEmpty().withIndex().filter { it.value.type == C.TRACK_TYPE_TEXT }.flatMap { (gIdx, group) ->
            (0 until group.length).map { i -> TextTrackOption(gIdx, i, group.getTrackFormat(i).language, group.isTrackSupported(i)) }
        }

    private fun applySubtitleSelection(enabled: Boolean, choice: TextTrackOption?, tracks: Tracks?) {
        val selector = trackSelector ?: return
        val builder = selector.buildUponParameters().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !enabled).clearOverridesOfType(C.TRACK_TYPE_TEXT)
        val group = choice?.let { tracks?.groups?.getOrNull(it.groupIndex) }
        if (choice != null && group != null) {
            builder.addOverride(TrackSelectionOverride(group.mediaTrackGroup, listOf(choice.trackIndex)))
            session.lastSubtitleTrackAutoSelected = true
            logRedacted("SUBTITLE_SELECTED fixture=${currentRequest?.fixtureId} language=${choice.language}")
        }
        selector.parameters = builder.build()
    }

    private fun ensurePreferredAudioTrackSelected(tracks: Tracks) {
        val req = currentRequest ?: return
        val preferredMime = req.preferredAudioMime?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return
        if (session.lastAudioTrackAutoSelected) return
        val selector = trackSelector ?: return
        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_AUDIO) continue
            for (idx in 0 until group.length) {
                val mime = group.getTrackFormat(idx).sampleMimeType?.lowercase().orEmpty()
                if (group.isTrackSupported(idx) && (mime == preferredMime || mime.contains(preferredMime))) {
                    session.lastAudioTrackAutoSelected = true
                    if (!group.isTrackSelected(idx)) {
                        selector.parameters = selector.buildUponParameters().addOverride(TrackSelectionOverride(group.mediaTrackGroup, listOf(idx))).build()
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
        if (currentRequest?.telemetryEnabled == true) {
            runCatching {
                val file = File(File(appContext.filesDir, "telemetry").apply { mkdirs() }, "${report.fixtureId}.json")
                file.writeText(json.encodeToString(report))
                _uiState.value = _uiState.value.copy(reportFilePath = file.absolutePath)
                logRedacted(
                    "SUMMARY fixture=${report.fixtureId} decoder=${report.videoDecoderName} " +
                        "audio=${report.audioState.mode}(enc=${report.audioState.encoding},badge=${report.audioState.showPcmBadge}) " +
                        "callbacks=${report.onFrameRenderedCallbacks} countersRendered=${report.decoderCountersTotalRendered} " +
                        "eligRendered=${report.eligibleRenderedFrames} eligDropped=${report.eligibleDroppedFrames} " +
                        "dropPct=${TelemetryNumbers.fixed(report.eligibleDropRatePct, 4)} freezes=${report.freezeCount} " +
                        "maxFreezeMs=${TelemetryNumbers.fixed(report.maxFreezeMs, 1)} startupGapMs=${TelemetryNumbers.fixed(metricsTracker.startupTransitionGapMs(), 1)} " +
                        "coveredMs=${TelemetryNumbers.fixed(session.coveredAfterFirstFrameMs, 1)} reveal=${session.revealReason} " +
                        "seekOpens=${transferListener?.opensPerSeek()?.joinToString(",").orEmpty()} " +
                        "pcmRetryOpens=${transferListener?.rebuiltOpensPerExclusion()?.joinToString(",").orEmpty()} " +
                        "cbLagMs=${TelemetryNumbers.fixed(metricsTracker.estimatedCallbackLagMs(), 1)} " +
                        "httpSteady=${report.httpSummary.steadyStateOpens} httpBack=${report.httpSummary.backwardJumps} " +
                        "cues=${report.subtitleCuesObserved} cuesWindow=${cueCounter.inWindow} cuesAfterSeek=${cueCounter.inWindowAfterSeek} " +
                        "ttffMs=${report.ttffMs} expiredRec=${report.expiredUrlRecoveries} pcmRetry=${report.pcmRetryCount} " +
                        "selfCheckDetected=${report.selfCheckDetected}",
                )
            }
        }
        return report
    }

    private fun onChaptersExtracted(generation: Int, chaptersRef: AtomicReference<List<ContainerChapter>>, chapters: List<ContainerChapter>) {
        if (chapters.isEmpty() || generation != playerGeneration) return
        chaptersRef.set(chapters)
        mainHandler.post { if (generation == playerGeneration && session.chaptersRef === chaptersRef) updateUiSnapshot(_uiState.value.status) }
    }

    private fun updateUiSnapshot(status: String, error: String? = null) {
        val exo = player; val s = session; val snap = metricsTracker.snapshot()
        _uiState.value = _uiState.value.copy(
            fixtureId = currentRequest?.fixtureId ?: "idle", status = status,
            playbackState = exo?.playbackState ?: Player.STATE_IDLE,
            positionMs = exo?.currentPosition?.coerceAtLeast(0L) ?: 0L,
            durationMs = exo?.duration?.coerceAtLeast(0L) ?: 0L,
            videoDecoder = s.videoDecoderName,
            videoResolution = if (s.videoWidth > 0 && s.videoHeight > 0) "${s.videoWidth}x${s.videoHeight}" else "",
            audioState = s.audioState, subtitlesEnabled = currentRequest?.subtitlesEnabled ?: false,
            subtitleCuesObserved = s.subtitleCuesObserved, freezeCount = snap.freezeCount,
            maxFreezeMs = snap.maxFreezeMs, eligibleDropRatePct = snap.eligibleDropRatePct,
            steadyStateHttpOpens = transferListener?.snapshot()?.steadyStateOpens ?: 0,
            windowClosed = s.windowClosed, tailCompleted = s.tailCompleted, videoVisible = s.videoVisible,
            lastError = error ?: _uiState.value.lastError, tracks = s.tracks, chapters = s.chaptersRef.get(),
        )
    }

    private fun resetSessionMetrics(request: PlaybackRequest) {
        metricsTracker = EligibleIntervalMetricsTracker().apply { setAwaitingReveal(true) }
        transferListener = RedactedTransferListener(isExcludedWindow = { metricsTracker.isExcluded() })
        videoDecoderCounters = null
        session = SessionState(subtitleOffsetMs = request.initialSubtitleOffsetMs)
        cueCounter.reset(); cancelPendingCooldown(); pcmRetry.reset(); startup.reset()
    }

    private fun cancelPendingCooldown() {
        pendingCooldownRunnable?.let(mainHandler::removeCallbacks)
        pendingCooldownRunnable = null
    }

    private fun releasePlayerInternal(saveResume: Boolean): Long? {
        val saved = if (saveResume) persistResumePositionNow() else null
        resumeSaverJob?.cancel(); resumeSaverJob = null
        scheduleJob?.cancel(); scheduleJob = null
        windowTimerJob?.cancel(); windowTimerJob = null
        cancelPendingCooldown()
        releasePlayerOnly()
        return saved
    }

    private fun releasePlayerOnly() {
        playerGeneration++
        clearDisplayedCues()
        session.chaptersRef = AtomicReference(emptyList())
        videoDecoderCounters = null
        callFactory?.abortAll(); callFactory = null
        subtitleCallFactory?.abortAll(); subtitleCallFactory = null
        dataSourceFactory = null; subtitleParserFactory = null
        player?.let {
            it.removeListener(playerListener); it.removeAnalyticsListener(analyticsListener)
            it.clearVideoSurfaceView(surfaceView); it.release()
        }
        player = null
        codecAdapterFactory?.release(); codecAdapterFactory = null
        trackSelector = null
    }

    private fun markStartup(phase: String) { if (!startupMarks.containsKey(phase)) startupMarks[phase] = SystemClock.elapsedRealtime() }

    private fun logStartupPhases() {
        val start = android.os.Process.getStartElapsedRealtime()
        logRedacted("STARTUP_PHASES fixture=${currentRequest?.fixtureId} msSinceProcessStart: ${startupMarks.entries.joinToString(" ") { (k, v) -> "$k=${v - start}" }}")
    }

    private fun logRedacted(message: String) { if (currentRequest?.telemetryEnabled != false) Log.i(TELEMETRY_TAG, TelemetryRedactor.redactText(message)) }

    private inline fun <reified T : Throwable> findCause(error: Throwable): T? {
        var cur: Throwable? = error; var depth = 0
        while (cur != null && depth++ < 12) { if (cur is T) return cur; cur = cur.cause }
        return null
    }

    private fun subtitleViewAspect(): Float = subtitleView?.takeIf { it.width > 0 && it.height > 0 }?.let { it.width.toFloat() / it.height } ?: 0f

    private fun applyVideoAspect() {
        if (session.videoAspectRatio > 0f) (surfaceView?.parent as? AspectRatioFrameLayout)?.setAspectRatio(session.videoAspectRatio)
    }

    private inner class StartupEffects : StartupCoordinator.Effects {
        override fun setCovered(covered: Boolean) {
            if (covered) session.videoVisible = false
            surfaceView?.foreground = if (covered) ColorDrawable(Color.BLACK) else null
        }

        override fun scheduleRevealTimeout(delayMs: Long) {
            cancelRevealTimeout()
            revealTimeoutRunnable = Runnable { startup.onRevealTimeout(System.nanoTime()) }.also { mainHandler.postDelayed(it, delayMs) }
        }

        override fun cancelRevealTimeout() { revealTimeoutRunnable?.let(mainHandler::removeCallbacks); revealTimeoutRunnable = null }

        override fun revealed(revealNs: Long, reason: StartupVideoGate.Reason, coveredAfterFirstFrameMs: Double) {
            markStartup("reveal"); logStartupPhases()
            val c = readCounters()
            metricsTracker.onVideoRevealed(revealNs, c.first, c.second)
            session.coveredAfterFirstFrameMs = coveredAfterFirstFrameMs; session.revealReason = reason
            logRedacted("VIDEO_REVEALED fixture=${currentRequest?.fixtureId} reason=$reason coveredAfterFirstFrameMs=${TelemetryNumbers.fixed(coveredAfterFirstFrameMs, 1)} positionMs=${player?.currentPosition ?: -1L}")
        }

        override fun videoVisible(visibleNs: Long) {
            session.resumeSaveArmed = true; session.videoVisible = true
            updateUiSnapshot(_uiState.value.status)
            logRedacted("VIDEO_VISIBLE fixture=${currentRequest?.fixtureId} visibleMonoS=${TelemetryNumbers.fixed(visibleNs / 1e9, 3)} positionMs=${player?.currentPosition ?: -1L}")
            currentRequest?.let { req -> if (!req.windowStartsAfterLastSeek && req.windowSec > 0) startScoredWindowTimer(req, visibleNs) }
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onVideoSizeChanged(videoSize: VideoSize) {
            val ratio = VideoPresentation.displayAspectRatio(videoSize)
            if (ratio <= 0f) return
            session.videoAspectRatio = ratio; session.videoStorageAspect = videoSize.width.toFloat() / videoSize.height
            applyVideoAspect()
            if (currentRequest?.subtitlesEnabled == true && session.rawCues.any { it.bitmap != null }) {
                cueDisplay(TvCues.forDisplay(session.rawCues, session.videoAspectRatio, subtitleViewAspect(), session.videoStorageAspect))
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) = when (playbackState) {
            Player.STATE_BUFFERING -> {
                if (session.firstFrameRendered && !metricsTracker.isExcluded()) session.rebufferCount++
                updateUiSnapshot("BUFFERING")
            }
            Player.STATE_READY -> { markStartup("ready"); metricsTracker.onPlayerReady(System.nanoTime()); updateUiSnapshot("READY") }
            Player.STATE_ENDED -> { closeScoredWindowNow(); updateUiSnapshot("ENDED") }
            Player.STATE_IDLE -> updateUiSnapshot("IDLE")
            else -> Unit
        }

        override fun onRenderedFirstFrame() {
            val req = currentRequest ?: return
            if (!session.firstFrameRendered) {
                session.firstFrameRendered = true
                session.ttffMs = (SystemClock.elapsedRealtime() - session.prepareStartMonoMs).coerceAtLeast(0L)
                markStartup("firstFrame")
                logRedacted("FIRST_FRAME fixture=${req.fixtureId} ttffMs=${session.ttffMs}")
                startSeekScheduleIfConfigured(req)
            }
            updateUiSnapshot("PLAYING")
        }

        override fun onTracksChanged(tracks: Tracks) {
            if (!tracks.isEmpty) markStartup("tracks")
            session.lastAnnouncedTracks = tracks
            val applied = if (currentRequest?.trackPreferences != null) applySmartTrackSelectionIfNeeded(tracks) else {
                ensureSubtitleTrackSelectedIfEnabled(tracks); ensurePreferredAudioTrackSelected(tracks); null
            }
            session.tracks = buildPlayerTracks(tracks, applied)
            updateUiSnapshot(_uiState.value.status)
            if (!tracks.isEmpty) startup.onAudioTrackSelected(tracks.isTypeSelected(C.TRACK_TYPE_AUDIO), System.nanoTime())
        }

        override fun onCues(cueGroup: CueGroup) {
            session.rawCues = cueGroup.cues
            val shown = TvCues.forDisplay(cueGroup.cues, session.videoAspectRatio, subtitleViewAspect(), session.videoStorageAspect)
            cueDisplay(shown)
            val hasVisible = shown.any { TvCues.isVisible(it, scanPixels = cueCounter.isWindowOpen) }
            if (hasVisible) session.subtitleCuesObserved++
            cueCounter.onCues(hasVisible)
        }

        override fun onPlayerError(error: PlaybackException) {
            if (handleOneShotPcmRetryIfApplicable(error) ||
                handleExpiredUrlRecoveryIfApplicable(error) ||
                handleCorruptStreamRecoveryIfApplicable(error)
            ) return
            val safeError = formatPlayerError(error)
            session.playerErrors.add(safeError)
            logRedacted("PLAYER_ERROR fixture=${currentRequest?.fixtureId} error=$safeError")
            updateUiSnapshot("ERROR", safeError)
            writeTelemetryReport()
        }
    }

    private val analyticsListener = object : AnalyticsListener {
        override fun onAudioPositionAdvancing(e: AnalyticsListener.EventTime, playoutStartSystemTimeMs: Long) {
            markStartup("audioPlayout")
            if (session.audioPlayoutStartNs < 0L) {
                session.audioPlayoutStartNs = System.nanoTime() - (System.currentTimeMillis() - playoutStartSystemTimeMs) * 1_000_000L
                if (session.secondRenderNs >= 0L) logStartupTimeline()
            }
            startup.onAudioPlayoutStarted(System.nanoTime())
        }

        override fun onVideoEnabled(e: AnalyticsListener.EventTime, decoderCounters: DecoderCounters) { videoDecoderCounters = decoderCounters }

        override fun onVideoDecoderInitialized(e: AnalyticsListener.EventTime, decoderName: String, ts: Long, dur: Long) {
            session.videoDecoderName = decoderName
            logRedacted("VIDEO_DECODER fixture=${currentRequest?.fixtureId} decoder=$decoderName")
            updateUiSnapshot(_uiState.value.status)
        }

        override fun onVideoInputFormatChanged(e: AnalyticsListener.EventTime, format: Format, eval: DecoderReuseEvaluation?) {
            session.videoMimeType = format.sampleMimeType; session.videoWidth = format.width
            session.videoHeight = format.height; session.videoColorInfo = format.colorInfo?.toLogString()
            logRedacted("VIDEO_FORMAT fixture=${currentRequest?.fixtureId} mime=${format.sampleMimeType} codecs=${format.codecs} size=${format.width}x${format.height} color=${session.videoColorInfo}")
            updateUiSnapshot(_uiState.value.status)
        }

        override fun onAudioDecoderInitialized(e: AnalyticsListener.EventTime, decoderName: String, ts: Long, dur: Long) {
            session.audioState = session.audioState.copy(decoderName = decoderName)
            logRedacted("AUDIO_DECODER fixture=${currentRequest?.fixtureId} decoder=$decoderName")
            updateUiSnapshot(_uiState.value.status)
        }

        override fun onAudioInputFormatChanged(e: AnalyticsListener.EventTime, format: Format, eval: DecoderReuseEvaluation?) {
            session.audioState = session.audioState.copy(mimeType = format.sampleMimeType, channelCount = format.channelCount)
        }

        override fun onAudioTrackInitialized(e: AnalyticsListener.EventTime, cfg: AudioSink.AudioTrackConfig) {
            val mode = when {
                session.pcmFallbackActive -> AudioPlaybackMode.PCM_FALLBACK_RETRY
                Util.isEncodingLinearPcm(cfg.encoding) -> AudioPlaybackMode.PCM_DIRECT
                else -> AudioPlaybackMode.PASSTHROUGH
            }
            session.audioState = session.audioState.copy(mode = mode, encoding = cfg.encoding)
            logRedacted("AUDIO_TRACK fixture=${currentRequest?.fixtureId} mode=$mode encoding=${cfg.encoding} sampleRate=${cfg.sampleRate} badge=${session.audioState.showPcmBadge}")
            updateUiSnapshot(_uiState.value.status)
        }
    }

    internal val playerListenerForTest: Player.Listener get() = playerListener
    internal val analyticsListenerForTest: AnalyticsListener get() = analyticsListener
    internal val playerForTest: ExoPlayer? get() = player
    internal val trackSelectorForTest: DefaultTrackSelector? get() = trackSelector
    internal val dataSourceFactoryForTest: DataSource.Factory? get() = dataSourceFactory
    internal val subtitleParserFactoryForTest: SubtitleParser.Factory? get() = subtitleParserFactory
    internal val playerGenerationForTest: Int get() = playerGeneration
    internal val firstRenderNsForTest: Long get() = session.firstRenderNs
    internal val startupRevealedForTest: Boolean get() = startup.revealed
    internal val scoredWindowStartNsForTest: Long get() = session.windowStartNs
    internal val cueCounterForTest: SubtitleCueCounter get() = cueCounter
    internal val networkReadsForTest: Long get() = transferListener?.networkReads() ?: 0L
    internal val opensPerSeekForTest: List<Int> get() = transferListener?.opensPerSeek().orEmpty()
    internal val rebuiltOpensPerExclusionForTest: List<Int> get() = transferListener?.rebuiltOpensPerExclusion().orEmpty()
    internal val totalBytesTransferredForTest: Long get() = transferListener?.snapshot()?.totalBytesTransferred ?: 0L
    internal val subtitleCuesObservedForTest: Int get() = session.subtitleCuesObserved
    internal val scoringEligibleForTest: Boolean get() = metricsTracker.isEligible()
    internal val videoDecoderCountersForTest: DecoderCounters? get() = videoDecoderCounters
    internal val callFactoryForTest: AbortableCallFactory? get() = callFactory
    internal val transferListenerForTest: RedactedTransferListener? get() = transferListener
    internal val hasPendingCooldownForTest: Boolean get() = pendingCooldownRunnable != null

    companion object {
        const val TELEMETRY_TAG = "VelvetTelemetry"
        internal const val RESUME_LOOKUP_DEADLINE_MS = 2_000L
        private const val RESUME_LOOKUP_FALLBACK_MS = 500L
        private const val SELF_CHECK_MATCH_SLACK_NS = 50_000_000L
        private const val ADDON_TRACK_PREFIX = "addon:"
        private const val MAX_CORRUPT_STREAM_RECOVERIES = 2
        private const val MIN_CORRUPT_RECOVERY_ADVANCE_MS = 5_000L
        private const val CORRUPT_STREAM_RETRY_DELAY_MS = 1_500L

        internal fun formatPlayerError(error: PlaybackException): String {
            val rawCause = error.cause
            val detail = when (rawCause) {
                is Loader.UnexpectedLoaderException -> describeCause(rawCause.cause) ?: "UnexpectedLoaderException"
                else -> describeCause(rawCause)
            }
            return TelemetryRedactor.redactText(if (detail != null) "${error.errorCodeName}: $detail" else error.errorCodeName)
        }

        private fun describeCause(cause: Throwable?): String? = when (cause) {
            null -> null
            is HttpDataSource.InvalidResponseCodeException -> "HTTP ${cause.responseCode}"
            is HttpDataSource.HttpDataSourceException -> describeCause(cause.cause) ?: "HttpDataSourceException"
            is ParserException -> "ParserException"
            is AudioSink.ConfigurationException -> "AudioSinkConfigurationException"
            is AudioSink.InitializationException -> "AudioSinkInitializationException"
            is AudioSink.WriteException -> "AudioSinkWriteException"
            is MediaCodecRenderer.DecoderInitializationException -> "DecoderInitializationException"
            is MediaCodecDecoderException -> "MediaCodecDecoderException"
            else -> cause.javaClass.simpleName.takeIf { it.length > 2 && it.first().isUpperCase() }
        }

        internal fun extractAddonFormatId(formatId: String?): String? {
            if (formatId.isNullOrEmpty()) return null
            if (formatId.startsWith(ADDON_TRACK_PREFIX)) return formatId
            val colon = formatId.indexOf(':')
            return if (colon > 0 && formatId.substring(0, colon).all(Char::isDigit)) {
                formatId.substring(colon + 1).takeIf { it.startsWith(ADDON_TRACK_PREFIX) }
            } else null
        }

        internal fun addonSubtitleIdentity(sub: ExternalSubtitle): String = "${sub.addonId.orEmpty()}|${sub.id}|${sub.url.trim()}"

        private fun sameOrigin(a: Uri, b: Uri): Boolean =
            a.scheme.equals(b.scheme, ignoreCase = true) && a.host.equals(b.host, ignoreCase = true) && a.port == b.port

        private val MEDIA_AUDIO_ATTRIBUTES = AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build()

        init { RedactingMedia3Logger.install() }
    }
}

@OptIn(UnstableApi::class)
internal class FailFastExpiredUrlLoadErrorHandlingPolicy : DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val ex = loadErrorInfo.exception
        return if (ex is HttpDataSource.InvalidResponseCodeException && (ex.responseCode == 404 || ex.responseCode == 410)) C.TIME_UNSET
        else super.getRetryDelayMsFor(loadErrorInfo)
    }
}

internal object TelemetryNumbers {
    fun fixed(value: Double, decimals: Int): String = String.format(Locale.ROOT, "%.${decimals}f", value)
}

internal object ScoredWindowCoverage {
    fun isComplete(coveredMs: Long, windowSec: Int): Boolean = windowSec > 0 && coveredMs >= windowSec * 1_000L
}

internal class OneShotPcmRetry(
    private val retirePlayer: () -> Unit,
    private val tracker: () -> EligibleIntervalMetricsTracker,
    private val restartStartup: () -> Unit,
    private val rebuild: (positionMs: Long) -> Unit,
) {
    var used = false
        private set

    fun reset() { used = false }

    fun onAudioSinkFailure(positionMs: Long, nowNs: Long, nowMonoMs: Long, counters: Pair<Long, Long>): Boolean {
        if (used) return false
        used = true; retirePlayer(); tracker().onRestart(nowNs, counters.first, counters.second); restartStartup(); rebuild(positionMs)
        return true
    }
}

internal data class TextTrackOption(val groupIndex: Int, val trackIndex: Int, val language: String?, val supported: Boolean)

internal class SubtitleToggle(
    private val currentTextTracks: () -> List<TextTrackOption>,
    private val apply: (enabled: Boolean, choice: TextTrackOption?) -> Unit,
) {
    fun set(enabled: Boolean, preferredLanguage: String?) =
        apply(enabled, if (enabled) choose(currentTextTracks(), preferredLanguage) else null)

    companion object {
        fun choose(options: List<TextTrackOption>, preferredLanguage: String?): TextTrackOption? {
            val supported = options.filter { it.supported }
            val wanted = primaryLanguage(preferredLanguage)
            return supported.firstOrNull { wanted != null && primaryLanguage(it.language) == wanted } ?: supported.firstOrNull()
        }

        internal fun primaryLanguage(code: String?): String? = LanguageCodes.normalize(code)?.substringBefore('-')
    }
}

internal object RecoveryTarget {
    fun <P : Any> applyIfSame(current: P?, recovering: P?, prepare: (P) -> Unit): Boolean =
        if (recovering == null || current !== recovering) false else { prepare(recovering); true }
}

internal class PlaybackSessionGuard {
    private var token = 0L
    @Synchronized fun begin(): Long = ++token
    @Synchronized fun end() { token++ }
    @Synchronized fun current(): Long = token
    @Synchronized fun isCurrent(sessionToken: Long): Boolean = sessionToken == token
}

internal class StartFlow<R>(
    private val guard: PlaybackSessionGuard,
    private val lookupResume: suspend () -> R?,
    private val resolveUrl: suspend (R?) -> String,
    private val build: (url: String, resume: R?) -> Unit,
) {
    suspend fun run(sessionToken: Long): Boolean {
        if (!guard.isCurrent(sessionToken)) return false
        val (resume, url) = coroutineScope {
            val resumeDeferred = async { lookupResume() }
            val urlDeferred = async { resolveUrl(null) }
            resumeDeferred.await() to urlDeferred.await()
        }
        if (!guard.isCurrent(sessionToken)) return false
        build(url, resume)
        return true
    }
}

internal class ExpiredUrlRecoveryFlow(
    private val guard: PlaybackSessionGuard,
    private val savedPosition: suspend () -> Long,
    private val resolveUrl: suspend () -> String,
    private val persist: suspend (url: String, positionMs: Long) -> Unit,
    private val apply: (url: String, positionMs: Long) -> Boolean,
) {
    suspend fun run(sessionToken: Long): Boolean {
        val position = savedPosition()
        if (!guard.isCurrent(sessionToken)) return false
        val url = resolveUrl()
        if (!guard.isCurrent(sessionToken)) return false
        persist(url, position)
        if (!guard.isCurrent(sessionToken)) return false
        return apply(url, position)
    }
}
