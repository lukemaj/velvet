package com.velvet.feature.player

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.view.Display
import android.view.SurfaceView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.Player
import androidx.media3.ui.SubtitleView
import com.velvet.core.model.*
import com.velvet.core.model.skip.ContainerChapter
import com.velvet.core.model.tracks.*
import com.velvet.core.storage.PlaybackResumeDao
import com.velvet.core.storage.PlaybackResumeEntity
import com.velvet.core.storage.PlaybackResumeStore
import com.velvet.feature.api.PlaybackItem
import com.velvet.feature.api.SourceOption
import com.velvet.feature.api.mergeExternalSubtitles
import com.velvet.player.PlaybackRequest
import com.velvet.player.PlayerUiState
import com.velvet.player.VelvetPlayerController
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.ConcurrentHashMap

/** Playback contract polled by [PlayerScreen] so a hidden HUD triggers no recomposition. */
interface PlayerEngine {
    val playing: Boolean
    val ended: Boolean
    val durationMs: Long
    val measuredDurationMs: Long
    val startMeasuredMs: Long
    val startRecordAtMs: Long
    val decodingToPcm: Boolean?
    val buffering: Boolean
    val hasPlayed: Boolean
    val endsOnStop: Boolean
    val error: String?
    val tracks: PlayerTracks get() = PlayerTracks()
    val chapters: List<ContainerChapter> get() = emptyList()
    val video: VideoOutput?
    suspend fun awaitStart(): Long
    fun bufferedMs(): Long?
    fun positionMs(): Long
    fun togglePlay()
    fun seekTo(positionMs: Long)
    fun setSubtitlesEnabled(enabled: Boolean)
    fun selectAudioTrack(ref: TrackRef) = Unit
    fun selectSubtitleTrack(ref: TrackRef?) = Unit
    fun updateOriginalLanguage(language: String?) = Unit
    fun setSubtitleOffsetMs(offsetMs: Long) = Unit
    fun onStop()
    fun release()
}

interface VideoOutput {
    fun attach(surface: SurfaceView, subtitles: SubtitleView)
    fun detach()
}

/** Clock-backed engine for demo/preview sources with no backing stream. */
class PreviewEngine(
    override val durationMs: Long,
    startPositionMs: Long,
    initialTracks: PlayerTracks = PlayerTracks(),
    private val trackPreferences: TrackPreferences = TrackPreferences(),
    titleTrackMemory: TitleTrackMemory? = null,
    originalLanguage: String? = null,
    override val chapters: List<ContainerChapter> = emptyList(),
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) : PlayerEngine {
    override val measuredDurationMs: Long get() = durationMs
    override val startMeasuredMs = 0L
    override val startRecordAtMs = 0L
    override var playing by mutableStateOf(true); private set
    override var ended by mutableStateOf(false); private set
    override val decodingToPcm: Boolean? = null
    override val buffering = false
    override val hasPlayed = true
    override val endsOnStop = false
    override val error: String? = null
    override val video: VideoOutput? = null
    override var tracks by mutableStateOf(selectInitial(initialTracks, trackPreferences, titleTrackMemory, originalLanguage)); private set
    private var rememberedSubtitle: SubtitleMemory? = titleTrackMemory?.subtitle
    private var viewerSelectedAudio: Boolean = titleTrackMemory?.audio != null
    private var currentOriginalLanguage: String? = LanguageCodes.normalizeMetadata(originalLanguage)
    var currentSubtitleOffsetMs by mutableLongStateOf(0L); private set

    private val startedAtMs = startPositionMs
    private var anchorPositionMs = startPositionMs
    private var anchorClockMs = clock()

    override suspend fun awaitStart(): Long = startedAtMs

    override fun positionMs(): Long {
        val pos = if (playing) anchorPositionMs + (clock() - anchorClockMs) else anchorPositionMs
        if (pos >= durationMs && !ended) {
            ended = true; playing = false; anchorPositionMs = durationMs
        }
        return pos.coerceIn(0L, durationMs)
    }

    override fun bufferedMs(): Long = (positionMs() + durationMs * 127 / 1000).coerceAtMost(durationMs)

    override fun togglePlay() {
        anchorPositionMs = positionMs(); anchorClockMs = clock()
        if (!ended) playing = !playing
    }

    override fun seekTo(positionMs: Long) {
        anchorPositionMs = positionMs.coerceIn(0L, durationMs); anchorClockMs = clock()
        if (anchorPositionMs < durationMs) ended = false
    }

    override fun setSubtitlesEnabled(enabled: Boolean) = Unit

    override fun selectAudioTrack(ref: TrackRef) {
        val picked = tracks.audio.firstOrNull { it.ref == ref } ?: return
        viewerSelectedAudio = true
        val textChoice = TrackSelectionEngine.select(
            listOf(picked.candidate), tracks.text.map { it.candidate }, trackPreferences,
            rememberedSubtitle?.let { TitleTrackMemory(subtitle = it) },
        ).text
        tracks = tracks.copy(
            audio = tracks.audio.map { it.copy(selected = it.ref == ref) },
            text = tracks.text.map { it.copy(selected = (textChoice as? TextChoice.Track)?.ref == it.ref) },
        )
    }

    override fun updateOriginalLanguage(language: String?) {
        val normalized = if (language == null) null else (LanguageCodes.normalizeMetadata(language) ?: return)
        if (normalized == currentOriginalLanguage) return
        currentOriginalLanguage = normalized
        if (viewerSelectedAudio || tracks.audio.isEmpty()) return
        val sel = TrackSelectionEngine.select(
            tracks.audio.map { it.candidate }, tracks.text.map { it.candidate }, trackPreferences,
            rememberedSubtitle?.let { TitleTrackMemory(subtitle = it) }, normalized,
        )
        val nextAudioRef = (sel.audio as? AudioChoice.Track)?.ref ?: return
        val currentAudioRef = tracks.audio.firstOrNull { it.selected }?.ref
        if (nextAudioRef == currentAudioRef) return
        tracks = PlayerTracks(
            audio = tracks.audio.map { t -> t.copy(selected = t.ref == nextAudioRef) },
            text = tracks.text.map { t -> t.copy(selected = (sel.text as? TextChoice.Track)?.ref == t.ref) },
        )
    }

    override fun selectSubtitleTrack(ref: TrackRef?) {
        val picked = ref?.let { r -> tracks.text.firstOrNull { it.ref == r }?.candidate }
        rememberedSubtitle = TrackSelectionEngine.rememberSubtitle(tracks.text.map { it.candidate }, picked)
        tracks = tracks.copy(text = tracks.text.map { it.copy(selected = it.ref == ref) })
    }

    override fun setSubtitleOffsetMs(offsetMs: Long) { currentSubtitleOffsetMs = offsetMs }
    override fun onStop() { if (playing) togglePlay() }
    override fun release() = Unit

    private companion object {
        fun selectInitial(initial: PlayerTracks, prefs: TrackPreferences, memory: TitleTrackMemory?, origLang: String?): PlayerTracks {
            if (initial.audio.isEmpty() && initial.text.isEmpty()) return initial
            val sel = TrackSelectionEngine.select(initial.audio.map { it.candidate }, initial.text.map { it.candidate }, prefs, memory, origLang)
            return PlayerTracks(
                audio = initial.audio.map { t -> t.copy(selected = (sel.audio as? AudioChoice.Track)?.let { t.ref == it.ref } ?: t.selected) },
                text = initial.text.map { t -> t.copy(selected = (sel.text as? TextChoice.Track)?.ref == t.ref) },
            )
        }
    }
}

private fun displayModeCount(context: Context): Int =
    (context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).getDisplay(Display.DEFAULT_DISPLAY)?.supportedModes?.size ?: 1

class PlaybackDeps(
    val context: Context,
    val resumeRows: () -> PlaybackResumeDao,
    val serverConfig: () -> RemoteServerConfig?,
    val torrentProgress: suspend (StreamSource.RemoteTorrent) -> TorrentProgress? = { null },
    val background: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
)

interface StreamController {
    val uiState: StateFlow<PlayerUiState>
    val hasPlayer: Boolean
    fun start(request: PlaybackRequest)
    fun togglePlayPause()
    fun seekTo(positionMs: Long)
    fun setSubtitlesEnabled(enabled: Boolean)
    fun selectAudioTrack(ref: TrackRef) = Unit
    fun selectSubtitleTrack(ref: TrackRef?) = Unit
    fun updateOriginalLanguage(language: String?) = Unit
    fun setSubtitleOffsetMs(offsetMs: Long) = Unit
    fun attachViews(surface: SurfaceView, subtitles: SubtitleView)
    fun detachViews()
    fun release()
}

fun reportsPlayer(state: PlayerUiState): Boolean = state.status == "PREPARING" || state.playbackState != Player.STATE_IDLE

private fun velvetController(deps: PlaybackDeps, store: PlaybackResumeStore): StreamController {
    val c = VelvetPlayerController(deps.context, store, supportedDisplayModesCount = displayModeCount(deps.context))
    val built = StatusLatch(c.uiState, ::reportsPlayer)
    return object : StreamController {
        override val uiState = c.uiState
        override val hasPlayer: Boolean get() = built.seen
        override fun start(request: PlaybackRequest) = c.start(request)
        override fun togglePlayPause() = c.togglePlayPause()
        override fun seekTo(positionMs: Long) = c.seekTo(positionMs)
        override fun setSubtitlesEnabled(enabled: Boolean) = c.setSubtitlesEnabled(enabled)
        override fun selectAudioTrack(ref: TrackRef) = c.selectAudioTrack(ref)
        override fun selectSubtitleTrack(ref: TrackRef?) = c.selectSubtitleTrack(ref)
        override fun updateOriginalLanguage(language: String?) = c.updateOriginalLanguage(language)
        override fun setSubtitleOffsetMs(offsetMs: Long) = c.setSubtitleOffsetMs(offsetMs)
        override fun attachViews(surface: SurfaceView, subtitles: SubtitleView) = c.attachViews(surface, subtitles)
        override fun detachViews() = c.detachViews()
        override fun release() { built.close(); c.release() }
    }
}

class FirstFrameLatch(states: StateFlow<PlayerUiState>) {
    private val latch = StatusLatch(states) { it.videoVisible }
    val shown: Boolean get() = latch.seen
    fun close() = latch.close()
}

class StatusLatch(states: StateFlow<PlayerUiState>, wanted: (PlayerUiState) -> Boolean) {
    @Volatile
    var seen: Boolean = false; private set
    private val job = CoroutineScope(Dispatchers.Unconfined).launch { states.collect { if (wanted(it)) seen = true } }
    fun close() = job.cancel()
}

data class TorrentProgress(val peers: Int, val downloadedBytes: Long)

/** Real playback engine backed by [VelvetPlayerController]. */
class ControllerEngine(
    private val deps: PlaybackDeps,
    titleKey: String,
    private val stream: StreamSource,
    private val fallbackDurationMs: Long,
    subtitlesEnabled: Boolean,
    scope: CoroutineScope,
    private val start: EngineStart = EngineStart.Opening(SavedPosition(0L, 0L)),
    controllers: (PlaybackResumeStore) -> StreamController = { velvetController(deps, it) },
    private val externalSubtitles: List<ExternalSubtitle> = emptyList(),
    private val trackPreferences: TrackPreferences = TrackPreferences(),
    private val titleTrackMemory: TitleTrackMemory? = null,
    originalLanguage: String? = null,
    private val requestOverrides: (PlaybackRequest) -> PlaybackRequest = { it },
) : PlayerEngine, VideoOutput {
    private var currentOriginalLanguage: String? = LanguageCodes.normalizeMetadata(originalLanguage)
    private val store = PlaybackResumeStore(dao = RememberingResumeDao(deps.resumeRows()))
    private val controller = controllers(store)
    private val picture = FirstFrameLatch(controller.uiState)
    private val contentKey = resumeKey(titleKey, stream, deps.serverConfig())

    override var playing by mutableStateOf(true); private set
    override var ended by mutableStateOf(false); private set
    override var decodingToPcm by mutableStateOf<Boolean?>(null); private set
    override var buffering by mutableStateOf(true); private set
    override var error by mutableStateOf<String?>(null); private set
    override var tracks by mutableStateOf(PlayerTracks()); private set
    override var chapters by mutableStateOf<List<ContainerChapter>>(emptyList()); private set
    private var reportedDurationMs by mutableLongStateOf(0L)
    override val durationMs: Long get() = reportedDurationMs.takeIf { it > 0L } ?: fallbackDurationMs
    override val measuredDurationMs: Long get() = reportedDurationMs
    override var startMeasuredMs = 0L; private set
    override var startRecordAtMs = 0L; private set
    override val video: VideoOutput get() = this
    override val hasPlayed: Boolean get() = picture.shown
    override val endsOnStop = true

    private var pendingSeekMs: Long? = null
    private var viewerSought = false
    private var anchorPositionMs = start.positionMs
    private var anchorClockMs = SystemClock.elapsedRealtime()
    private var ready = false
    private var actuallyPlaying = true
    private var stopped = false
    private val chosenStart = CompletableDeferred<Long>()
    override suspend fun awaitStart(): Long = chosenStart.await()

    private val job: Job
    private val startTimeout: Job

    private fun resumeRecord(posMs: Long, durMs: Long?, updatedAtMs: Long) =
        PlaybackResumeRecord(contentKey, withoutCredentials(stream), posMs, durMs?.takeIf { it > 0L }, updatedAtMs, lastResolvedUrl = null)

    init {
        job = scope.launch {
            val startAt = when (start) {
                is EngineStart.Continuing -> start.positionMs
                is EngineStart.Opening -> {
                    val local = try { store.get(contentKey) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                    val mine = local?.let { SavedPosition(it.positionMs, it.updatedAtMs, measuredMs = it.durationMs ?: 0L) }
                    val chosen = newerRecord(mine, start.saved)
                    startMeasuredMs = chosen?.measuredMs ?: 0L
                    startRecordAtMs = chosen?.updatedAtMs ?: 0L
                    startPosition(mine, start.saved)
                }
            }
            val jumpedTo = pendingSeekMs
            if (jumpedTo == null) anchorPositionMs = startAt
            val stamp = if (jumpedTo == null && start is EngineStart.Opening) startRecordAtMs else System.currentTimeMillis()
            try { store.save(resumeRecord(jumpedTo ?: startAt, startMeasuredMs.takeIf { it > 0L }, stamp)) } catch (e: CancellationException) { throw e } catch (_: Exception) {}
            ensureActive()
            if (stopped) return@launch
            chosenStart.complete(startAt)
            controller.start(
                requestOverrides(
                    PlaybackRequest(
                        fixtureId = "app", contentKey = contentKey, source = stream, serverConfig = deps.serverConfig(),
                        subtitlesEnabled = subtitlesEnabled, telemetryEnabled = false, externalSubtitles = externalSubtitles,
                        trackPreferences = trackPreferences, titleTrackMemory = titleTrackMemory, originalLanguage = currentOriginalLanguage,
                    ),
                ),
            )
            controller.uiState.collect { ui ->
                if (ui.durationMs > 0L) reportedDurationMs = ui.durationMs
                if (ui.tracks != tracks) tracks = ui.tracks
                if (ui.chapters != chapters) chapters = ui.chapters
                val nowReady = ui.playbackState == Player.STATE_READY
                val pending = pendingSeekMs
                if (pending != null) {
                    if (controller.hasPlayer) {
                        val target = if (reportedDurationMs > 0L) pending.coerceAtMost(reportedDurationMs) else pending
                        pendingSeekMs = null; anchorPositionMs = target; controller.seekTo(target)
                    }
                } else if (ui.positionMs > 0L || ready) {
                    anchorPositionMs = ui.positionMs
                }
                anchorClockMs = SystemClock.elapsedRealtime()
                ready = nowReady
                if (ui.status == "ERROR" || ui.lastError != null) error = ui.lastError ?: "Playback failed"
                buffering = !ready && ui.status != "ENDED" && error == null
                if (ui.status == "ENDED") { ended = true; playing = false; actuallyPlaying = false }
                if (ui.audioState.mode != AudioPlaybackMode.UNKNOWN) decodingToPcm = ui.audioState.showPcmBadge
                applyIntent()
            }
        }
        val timeoutMs = if (stream is StreamSource.RemoteTorrent) TORRENT_START_TIMEOUT_MS else START_TIMEOUT_MS
        startTimeout = scope.launch {
            delay(timeoutMs)
            if (!hasPlayed && error == null) {
                error = "The stream did not start within ${timeoutMs / 1000} seconds."
                playing = false; stop()
            }
        }
    }

    private fun applyIntent() {
        if (!ended && needsToggle(ready, wantPlaying = playing, actuallyPlaying = actuallyPlaying)) {
            controller.togglePlayPause(); actuallyPlaying = playing
        }
    }

    override fun positionMs(): Long {
        val pos = if (ready && actuallyPlaying) anchorPositionMs + (SystemClock.elapsedRealtime() - anchorClockMs) else anchorPositionMs
        return pos.coerceIn(0L, reportedDurationMs.takeIf { it > 0L } ?: Long.MAX_VALUE)
    }

    override fun bufferedMs(): Long? = null

    override fun togglePlay() {
        anchorPositionMs = positionMs(); anchorClockMs = SystemClock.elapsedRealtime()
        playing = !playing; applyIntent()
    }

    override fun seekTo(positionMs: Long) {
        viewerSought = true
        anchorPositionMs = positionMs.coerceAtLeast(0L).let { if (reportedDurationMs > 0L) it.coerceAtMost(reportedDurationMs) else it }
        anchorClockMs = SystemClock.elapsedRealtime(); ended = false
        if (controller.hasPlayer) { pendingSeekMs = null; controller.seekTo(anchorPositionMs) } else pendingSeekMs = anchorPositionMs
    }

    override fun setSubtitlesEnabled(enabled: Boolean) = controller.setSubtitlesEnabled(enabled)
    override fun selectAudioTrack(ref: TrackRef) = controller.selectAudioTrack(ref)
    override fun selectSubtitleTrack(ref: TrackRef?) = controller.selectSubtitleTrack(ref)
    override fun updateOriginalLanguage(language: String?) {
        val normalized = if (language == null) null else (LanguageCodes.normalizeMetadata(language) ?: return)
        if (normalized == currentOriginalLanguage) return
        currentOriginalLanguage = normalized
        controller.updateOriginalLanguage(normalized)
    }
    override fun setSubtitleOffsetMs(offsetMs: Long) = controller.setSubtitleOffsetMs(offsetMs)
    override fun attach(surface: SurfaceView, subtitles: SubtitleView) = controller.attachViews(surface, subtitles)
    override fun detach() = controller.detachViews()
    override fun onStop() { playing = false; stop() }
    override fun release() = stop()

    private fun stop() {
        if (stopped) return
        stopped = true
        job.cancel(); chosenStart.cancel(); startTimeout.cancel(); picture.close()
        if (hasPlayed || viewerSought) {
            val pos = positionMs()
            val knownDur = reportedDurationMs.takeIf { it > 0L } ?: startMeasuredMs.takeIf { it > 0L }
            val stamp = System.currentTimeMillis()
            deps.background.launch {
                runCatching {
                    val dur = knownDur ?: store.get(contentKey)?.durationMs?.takeIf { it > 0L }
                    store.save(resumeRecord(pos, dur, stamp))
                }
            }
        }
        controller.release()
    }

    private companion object {
        const val START_TIMEOUT_MS = 45_000L
        const val TORRENT_START_TIMEOUT_MS = 75_000L
    }
}

class RememberingResumeDao(private val rows: PlaybackResumeDao) : PlaybackResumeDao {
    private val written = ConcurrentHashMap<String, PlaybackResumeEntity>()
    override suspend fun upsert(entity: PlaybackResumeEntity) { written[entity.contentKey] = entity.copy(lastResolvedUrl = null); rows.upsert(entity) }
    override suspend fun getByContentKey(contentKey: String): PlaybackResumeEntity? = written[contentKey] ?: rows.getByContentKey(contentKey)
    override suspend fun getMostRecent(): PlaybackResumeEntity? = rows.getMostRecent()
    override suspend fun deleteByContentKey(contentKey: String) { written.remove(contentKey); rows.deleteByContentKey(contentKey) }
}

fun interface EngineFactory {
    fun create(titleKey: String, stream: StreamSource?, item: PlaybackItem, from: EngineStart, subtitlesEnabled: Boolean, scope: CoroutineScope): PlayerEngine
}

fun engineFactory(
    deps: PlaybackDeps?,
    trackPreferences: () -> TrackPreferences = { TrackPreferences() },
    titleTrackMemory: () -> TitleTrackMemory? = { null },
    selectedSource: () -> SourceOption? = { null },
    controllers: ((PlaybackResumeStore) -> StreamController)? = null,
): EngineFactory = EngineFactory { titleKey, stream, item, from, subtitlesEnabled, scope ->
    if (stream != null && deps != null) {
        val streamSubs = selectedSource()?.takeIf { it.stream == stream }?.externalSubtitles
            ?: item.sources.firstOrNull { it.stream == stream }?.externalSubtitles.orEmpty()
        ControllerEngine(
            deps, titleKey, stream, item.durationMs, subtitlesEnabled, scope, from,
            controllers ?: { velvetController(deps, it) },
            mergeExternalSubtitles(streamSubs, item.externalSubtitles),
            trackPreferences(), titleTrackMemory(), item.title.originalLanguage,
        )
    } else {
        PreviewEngine(item.durationMs, from.positionMs, item.previewTracks ?: PlayerTracks(), trackPreferences(), titleTrackMemory(), item.title.originalLanguage)
    }
}
