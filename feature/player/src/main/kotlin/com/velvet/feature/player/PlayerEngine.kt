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
import com.velvet.core.model.ExternalSubtitle
import com.velvet.core.model.PlaybackResumeRecord
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.StreamSource
import com.velvet.core.model.tracks.AudioChoice
import com.velvet.core.model.tracks.PlayerTracks
import com.velvet.core.model.tracks.SubtitleMemory
import com.velvet.core.model.tracks.TextChoice
import com.velvet.core.model.tracks.TitleTrackMemory
import com.velvet.core.model.tracks.TrackPreferences
import com.velvet.core.model.tracks.TrackRef
import com.velvet.core.model.tracks.TrackSelectionEngine
import com.velvet.feature.api.SourceOption
import com.velvet.core.storage.PlaybackResumeDao
import com.velvet.core.storage.PlaybackResumeEntity
import com.velvet.core.storage.PlaybackResumeStore
import com.velvet.player.PlaybackRequest
import com.velvet.player.VelvetPlayerController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * What the player screen needs from playback. [positionMs] is a cheap read the
 * screen polls on its own schedule; nothing here pushes position updates, so a
 * hidden HUD costs no recomposition.
 */
interface PlayerEngine {
    val playing: Boolean
    val ended: Boolean

    /** The stream's length once it is read; until then the title's catalog runtime, which may be wrong or zero. */
    val durationMs: Long

    /** The length read from the stream itself. Zero until it is, and for a stream that has none. */
    val measuredDurationMs: Long

    /**
     * The length that was measured with the record this engine starts from,
     * this TV's or the account's. Zero when that record had none, and for an
     * engine that carries a play on. Known once [awaitStart] has returned.
     */
    val startMeasuredMs: Long

    /**
     * When the record this engine starts from was saved. The place an engine
     * chose is as old as the record it came from: choosing it does not make it
     * newer than another source's record. Zero when it started from none.
     * Known once [awaitStart] has returned.
     */
    val startRecordAtMs: Long

    /** True or false once the audio path is known; null before, or when it cannot be known. */
    val decodingToPcm: Boolean?

    /** True while the picture has not started or has stalled. */
    val buffering: Boolean

    /** True once this engine has shown a picture, so its position is where the viewer really is. */
    val hasPlayed: Boolean

    /** True when [onStop] ends this engine for good, so coming back to the app needs a new one. */
    val endsOnStop: Boolean

    /**
     * Waits until the engine knows where playback starts, and gives that
     * position. It can differ from the one asked for: this TV may hold a newer
     * record for the source.
     */
    suspend fun awaitStart(): Long

    /** Set when playback failed for good. Already redacted; safe to show. */
    val error: String?

    /** Buffered position, or null when the engine does not report one. */
    fun bufferedMs(): Long?
    fun positionMs(): Long
    fun togglePlay()
    fun seekTo(positionMs: Long)
    fun setSubtitlesEnabled(enabled: Boolean)

    /** Live audio and subtitle tracks currently offered by the player. */
    val tracks: PlayerTracks get() = PlayerTracks()
    fun selectAudioTrack(ref: TrackRef) = Unit
    fun selectSubtitleTrack(ref: TrackRef?) = Unit
    fun setSubtitleOffsetMs(offsetMs: Long) = Unit

    /** Null when there is no video to show and the screen draws a still instead. */
    val video: VideoOutput?
    fun onStop()
    fun release()
}

interface VideoOutput {
    fun attach(surface: SurfaceView, subtitles: SubtitleView)
    fun detach()
}

/**
 * A clock that runs like playback, for a source with no stream behind it:
 * the fake catalog, or an addon source that is listed but not yet resolvable.
 */
class PreviewEngine(
    override val durationMs: Long,
    startPositionMs: Long,
    initialTracks: PlayerTracks = PlayerTracks(),
    private val trackPreferences: TrackPreferences = TrackPreferences(),
    titleTrackMemory: TitleTrackMemory? = null,
    private val originalLanguage: String? = null,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) : PlayerEngine {
    override val measuredDurationMs: Long get() = durationMs
    override val startMeasuredMs: Long = 0L
    override val startRecordAtMs: Long = 0L
    override var playing by mutableStateOf(true)
        private set
    override var ended by mutableStateOf(false)
        private set
    override val decodingToPcm: Boolean? = null
    override val buffering: Boolean = false
    override val hasPlayed: Boolean = true
    override val endsOnStop: Boolean = false
    override val error: String? = null
    override val video: VideoOutput? = null
    override var tracks by mutableStateOf(applyInitialSelection(initialTracks, trackPreferences, titleTrackMemory, originalLanguage))
        private set
    private var rememberedSubtitle: SubtitleMemory? = titleTrackMemory?.subtitle
    var currentSubtitleOffsetMs by mutableLongStateOf(0L)
        private set

    private val startedAtMs = startPositionMs
    private var anchorPositionMs = startPositionMs
    private var anchorClockMs = clock()

    override suspend fun awaitStart(): Long = startedAtMs

    override fun positionMs(): Long {
        val pos = if (playing) anchorPositionMs + (clock() - anchorClockMs) else anchorPositionMs
        if (pos >= durationMs && !ended) {
            ended = true
            playing = false
            anchorPositionMs = durationMs
        }
        return pos.coerceIn(0L, durationMs)
    }

    override fun bufferedMs(): Long = (positionMs() + durationMs * 127 / 1000).coerceAtMost(durationMs)

    override fun togglePlay() {
        anchorPositionMs = positionMs()
        anchorClockMs = clock()
        if (!ended) playing = !playing
    }

    override fun seekTo(positionMs: Long) {
        anchorPositionMs = positionMs.coerceIn(0L, durationMs)
        anchorClockMs = clock()
        if (anchorPositionMs < durationMs) ended = false
    }

    override fun setSubtitlesEnabled(enabled: Boolean) = Unit

    override fun selectAudioTrack(ref: TrackRef) {
        val picked = tracks.audio.firstOrNull { it.ref == ref } ?: return
        val choice = TrackSelectionEngine.select(
            audio = listOf(picked.candidate),
            text = tracks.text.map { it.candidate },
            preferences = trackPreferences,
            memory = rememberedSubtitle?.let { TitleTrackMemory(subtitle = it) },
        ).text
        val updatedText = tracks.text.map { track ->
            track.copy(selected = (choice as? TextChoice.Track)?.ref == track.ref)
        }
        tracks = tracks.copy(
            audio = tracks.audio.map { it.copy(selected = it.ref == ref) },
            text = updatedText,
        )
    }

    override fun selectSubtitleTrack(ref: TrackRef?) {
        val picked = ref?.let { r -> tracks.text.firstOrNull { it.ref == r }?.candidate }
        rememberedSubtitle = TrackSelectionEngine.rememberSubtitle(tracks.text.map { it.candidate }, picked)
        tracks = tracks.copy(text = tracks.text.map { it.copy(selected = it.ref == ref) })
    }

    override fun setSubtitleOffsetMs(offsetMs: Long) {
        currentSubtitleOffsetMs = offsetMs
    }

    override fun onStop() {
        if (playing) togglePlay()
    }
    override fun release() = Unit

    companion object {
        private fun applyInitialSelection(
            initial: PlayerTracks,
            preferences: TrackPreferences,
            memory: TitleTrackMemory?,
            originalLanguage: String?,
        ): PlayerTracks {
            if (initial.audio.isEmpty() && initial.text.isEmpty()) return initial
            val selection = TrackSelectionEngine.select(
                audio = initial.audio.map { it.candidate },
                text = initial.text.map { it.candidate },
                preferences = preferences,
                memory = memory,
                originalLanguage = originalLanguage,
            )
            return PlayerTracks(
                audio = initial.audio.map { track ->
                    val selected = when (val choice = selection.audio) {
                        is AudioChoice.Track -> track.ref == choice.ref
                        AudioChoice.PlayerDefault -> track.selected
                    }
                    track.copy(selected = selected)
                },
                text = initial.text.map { track ->
                    val selected = when (val choice = selection.text) {
                        TextChoice.Off -> false
                        is TextChoice.Track -> track.ref == choice.ref
                    }
                    track.copy(selected = selected)
                },
            )
        }
    }
}

/** How many modes the TV panel offers; one means frame-rate switching stays off. */
private fun displayModeCount(context: Context): Int {
    val displays = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    return displays.getDisplay(Display.DEFAULT_DISPLAY)?.supportedModes?.size ?: 1
}

/** What the app provides so real streams can play. */
class PlaybackDeps(
    val context: Context,
    /**
     * The resume table for the engine about to start, as the app keeps it. Asked
     * for at each start: the app decides which table this engine may use, and
     * may drop what the engine writes once its account has left. Each engine
     * reads and writes through its own [RememberingResumeDao].
     */
    val resumeRows: () -> PlaybackResumeDao,
    val serverConfig: () -> RemoteServerConfig?,
    /** Asks the streaming server how a torrent is coming along. Null when it cannot say. */
    val torrentProgress: suspend (StreamSource.RemoteTorrent) -> TorrentProgress? = { null },
    /** Outlives a screen: the last position is written here after a player has closed. */
    val background: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
)

/**
 * What [ControllerEngine] asks of the player underneath it. Milestone 1's
 * [VelvetPlayerController] is the one the app uses; a test stands in its own
 * and says what state the player is in.
 */
interface StreamController {
    val uiState: kotlinx.coroutines.flow.StateFlow<com.velvet.player.PlayerUiState>

    /**
     * True once a player has been built for the stream. Before that, while the
     * stream's address is still being resolved, there is nothing to seek: a
     * seek is dropped.
     */
    val hasPlayer: Boolean
    fun start(request: PlaybackRequest)
    fun togglePlayPause()
    fun seekTo(positionMs: Long)
    fun setSubtitlesEnabled(enabled: Boolean)
    fun selectAudioTrack(ref: TrackRef) = Unit
    fun selectSubtitleTrack(ref: TrackRef?) = Unit
    fun setSubtitleOffsetMs(offsetMs: Long) = Unit
    fun attachViews(surface: SurfaceView, subtitles: SubtitleView)
    fun detachViews()
    fun release()
}

/**
 * Whether a state of Milestone 1's controller says it has a player. It says
 * "PREPARING" the moment it has built one, and a player that has been prepared
 * is in a state other than idle. While it resolves the stream's address it
 * says "RESOLVING" and has none.
 */
fun reportsPlayer(state: com.velvet.player.PlayerUiState): Boolean = state.status == "PREPARING" || state.playbackState != Player.STATE_IDLE

private fun velvetController(deps: PlaybackDeps, store: PlaybackResumeStore): StreamController {
    val controller = VelvetPlayerController(context = deps.context, resumeStore = store, supportedDisplayModesCount = displayModeCount(deps.context))
    // The controller builds its player and at once says it is preparing it. That status,
    // or a player state other than idle, is its only word that a player exists; neither is
    // given while it is still resolving the stream's address. Kept from the moment it is
    // said, as the first frame is: the status does not last.
    val built = StatusLatch(controller.uiState, ::reportsPlayer)
    return object : StreamController {
        override val uiState = controller.uiState
        override val hasPlayer: Boolean get() = built.seen
        override fun start(request: PlaybackRequest) = controller.start(request)
        override fun togglePlayPause() = controller.togglePlayPause()
        override fun seekTo(positionMs: Long) = controller.seekTo(positionMs)
        override fun setSubtitlesEnabled(enabled: Boolean) = controller.setSubtitlesEnabled(enabled)
        override fun selectAudioTrack(ref: TrackRef) = controller.selectAudioTrack(ref)
        override fun selectSubtitleTrack(ref: TrackRef?) = controller.selectSubtitleTrack(ref)
        override fun setSubtitleOffsetMs(offsetMs: Long) = controller.setSubtitleOffsetMs(offsetMs)
        override fun attachViews(surface: SurfaceView, subtitles: SubtitleView) = controller.attachViews(surface, subtitles)
        override fun detachViews() = controller.detachViews()
        override fun release() {
            built.close()
            controller.release()
        }
    }
}

/**
 * Whether a player has shown a visible picture (a rendered frame after the
 * black startup cover has lifted), kept from the moment it does.
 *
 * Read without being dispatched, inside the assignment that sets
 * `PlayerUiState.videoVisible`, so a picture shown right before a rebuild or
 * pause is not missed. Once set it is never cleared; a new stream gets a new
 * player and a new latch.
 */
class FirstFrameLatch(states: kotlinx.coroutines.flow.StateFlow<com.velvet.player.PlayerUiState>) {
    private val latch = StatusLatch(states) { it.videoVisible }
    val shown: Boolean get() = latch.seen

    fun close() = latch.close()
}

/**
 * Whether a player's state has ever been as [wanted], kept from the moment it
 * is. Read without being dispatched, inside the assignment that sets the
 * state, so a state that lasts only an instant is not missed.
 */
class StatusLatch(states: kotlinx.coroutines.flow.StateFlow<com.velvet.player.PlayerUiState>, wanted: (com.velvet.player.PlayerUiState) -> Boolean) {
    @Volatile
    var seen: Boolean = false
        private set
    private val job = CoroutineScope(Dispatchers.Unconfined).launch {
        states.collect { if (wanted(it)) seen = true }
    }

    fun close() = job.cancel()
}

/** What the app knows of a torrent on the streaming server while it loads. */
data class TorrentProgress(val peers: Int, val downloadedBytes: Long)

/** Real playback: Milestone 1's [VelvetPlayerController], SurfaceView under the UI. */
class ControllerEngine(
    private val deps: PlaybackDeps,
    titleKey: String,
    private val stream: StreamSource,
    private val fallbackDurationMs: Long,
    subtitlesEnabled: Boolean,
    scope: CoroutineScope,
    /** Whether this engine opens a play, at the account's position or a newer one this TV holds, or carries one on. */
    private val start: EngineStart = EngineStart.Opening(SavedPosition(0L, 0L)),
    /** Builds the player underneath. The app's is Milestone 1's controller. */
    controllers: (PlaybackResumeStore) -> StreamController = { velvetController(deps, it) },
    /** External subtitle tracks advertised by addons for this stream. */
    private val externalSubtitles: List<ExternalSubtitle> = emptyList(),
    private val trackPreferences: TrackPreferences = TrackPreferences(),
    private val titleTrackMemory: TitleTrackMemory? = null,
    private val originalLanguage: String? = null,
) : PlayerEngine, VideoOutput {
    // What this engine writes it can read back without waiting. The controller reads its
    // start position first thing in start(); answered from memory, that read never
    // suspends, so there is no moment in which a release could slip in between the read
    // and the player being built. (The controller swallows the cancellation of that read
    // and would build the player after its own release.)
    private val store = PlaybackResumeStore(dao = RememberingResumeDao(deps.resumeRows()))
    private val controller = controllers(store)
    private val picture = FirstFrameLatch(controller.uiState)
    private val contentKey = resumeKey(titleKey, stream, deps.serverConfig())

    /** What the viewer wants. The player is brought in line once it is ready. */
    override var playing by mutableStateOf(true)
        private set
    override var ended by mutableStateOf(false)
        private set
    override var decodingToPcm by mutableStateOf<Boolean?>(null)
        private set
    override var buffering by mutableStateOf(true)
        private set
    override var error by mutableStateOf<String?>(null)
        private set
    override var tracks by mutableStateOf(PlayerTracks())
        private set
    private var reportedDurationMs by mutableLongStateOf(0L)
    override val durationMs: Long get() = reportedDurationMs.takeIf { it > 0L } ?: fallbackDurationMs
    override val measuredDurationMs: Long get() = reportedDurationMs
    override var startMeasuredMs: Long = 0L
        private set
    override var startRecordAtMs: Long = 0L
        private set

    // A jump asked for before the player can take it. It is where the viewer wants to be, so
    // it is the position this engine gives until the player is ready and is sent there.
    private var pendingSeekMs: Long? = null
    override val video: VideoOutput get() = this

    // The controller reports position every few seconds; between reports the
    // engine advances it by the clock.
    private var anchorPositionMs = start.positionMs
    private var anchorClockMs = SystemClock.elapsedRealtime()
    private var ready = false
    private var actuallyPlaying = true
    override val hasPlayed: Boolean get() = picture.shown
    override val endsOnStop: Boolean = true
    private var stopped = false
    private val chosenStart = CompletableDeferred<Long>()

    override suspend fun awaitStart(): Long = chosenStart.await()
    private val job: Job
    private val startTimeout: Job

    init {
        job = scope.launch {
            // Decide where to start and leave that as this source's record. The controller
            // resumes from it. The app's store keeps no address or header, so the controller
            // resolves the source afresh every time.
            // A failed read or write only costs the saved position. A cancelled one ends the start.
            val startAt = when (start) {
                // The play is under way and knows where it is. This TV's record for the source
                // is not asked: it could only be older than the play itself.
                is EngineStart.Continuing -> start.positionMs
                is EngineStart.Opening -> {
                    val local = try {
                        store.get(contentKey)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        null
                    }
                    val mine = local?.let { SavedPosition(it.positionMs, it.updatedAtMs, measuredMs = it.durationMs) }
                    val chosen = newerRecord(mine, start.saved)
                    startMeasuredMs = chosen?.measuredMs ?: 0L
                    startRecordAtMs = chosen?.updatedAtMs ?: 0L
                    startPosition(mine, start.saved)
                }
            }
            // A jump the viewer made while the record was being read is where they want to
            // be; a read that finishes late does not take them back. What is written down
            // for the source is the jump too: it was made first and is written second, and
            // it is the viewer's intent that counts, not which of the two was written last.
            val jumpedTo = pendingSeekMs
            if (jumpedTo == null) anchorPositionMs = startAt
            try {
                store.save(
                    PlaybackResumeRecord(
                        contentKey = contentKey, source = withoutCredentials(stream), positionMs = jumpedTo ?: startAt,
                        // Keep the measured length from the chosen record so a failed reopen never wipes it;
                        // a fresh title with none keeps 0 until the stream reports its own length.
                        durationMs = startMeasuredMs,
                        // A place taken from a record is as old as that record: writing it down
                        // here does not make it newer than what another source has on record.
                        // A jump the viewer made, and the place a play under way stands at, are of now.
                        updatedAtMs = if (jumpedTo == null && start is EngineStart.Opening) startRecordAtMs else System.currentTimeMillis(),
                        lastResolvedUrl = null,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The engine starts at the chosen position all the same.
            }
            // Released while the record was read or written: no player is built.
            ensureActive()
            if (stopped) return@launch
            chosenStart.complete(startAt)
            controller.start(
                PlaybackRequest(
                    fixtureId = "app",
                    contentKey = contentKey,
                    source = stream,
                    serverConfig = deps.serverConfig(),
                    subtitlesEnabled = subtitlesEnabled,
                    telemetryEnabled = false,
                    externalSubtitles = externalSubtitles,
                    trackPreferences = trackPreferences,
                    titleTrackMemory = titleTrackMemory,
                    originalLanguage = originalLanguage,
                ),
            )
            controller.uiState.collect { ui ->
                if (ui.durationMs > 0L) reportedDurationMs = ui.durationMs
                if (ui.tracks != tracks) tracks = ui.tracks
                val nowReady = ui.playbackState == Player.STATE_READY
                val pending = pendingSeekMs
                if (pending != null) {
                    // A jump asked for before there was a player. The player's own position is
                    // where it started, not where the viewer asked to be. As soon as there is
                    // a player it is sent there, held within the stream's length if that is known.
                    if (controller.hasPlayer) {
                        val target = if (reportedDurationMs > 0L) pending.coerceAtMost(reportedDurationMs) else pending
                        pendingSeekMs = null
                        anchorPositionMs = target
                        controller.seekTo(target)
                    }
                } else if (ui.positionMs > 0L || ready) {
                    anchorPositionMs = ui.positionMs
                }
                anchorClockMs = SystemClock.elapsedRealtime()
                ready = nowReady
                // A failure stays in the state as its message; the status that announced it is
                // replaced at once by the player going idle. So the message is what is read.
                if (ui.status == "ERROR" || ui.lastError != null) error = ui.lastError ?: "Playback failed"
                buffering = !ready && ui.status != "ENDED" && error == null
                if (ui.status == "ENDED") {
                    ended = true
                    playing = false
                    actuallyPlaying = false
                }
                if (ui.audioState.mode != com.velvet.core.model.AudioPlaybackMode.UNKNOWN) decodingToPcm = ui.audioState.showPcmBadge
                applyIntent()
            }
        }
        // A source with nothing behind it (a dead torrent) would load forever. Say so instead.
        // Remote torrents need the full 60s /create allowance plus startup headroom before timing out.
        val timeoutMs = if (stream is StreamSource.RemoteTorrent) TORRENT_START_TIMEOUT_MS else START_TIMEOUT_MS
        startTimeout = scope.launch {
            delay(timeoutMs)
            if (!hasPlayed && error == null) {
                error = "The stream did not start within ${timeoutMs / 1000} seconds."
                playing = false
                stop()
            }
        }
    }

    /** Sends the one toggle the controller offers, only when the player is ready and out of line with the viewer. */
    private fun applyIntent() {
        if (!ended && needsToggle(ready, wantPlaying = playing, actuallyPlaying = actuallyPlaying)) {
            controller.togglePlayPause()
            actuallyPlaying = playing
        }
    }

    override fun positionMs(): Long {
        val advancing = ready && actuallyPlaying
        val pos = if (advancing) anchorPositionMs + (SystemClock.elapsedRealtime() - anchorClockMs) else anchorPositionMs
        // Held within the stream's own length. The catalog's runtime is no bound: the stream
        // may be longer than the catalog says.
        return pos.coerceIn(0L, reportedDurationMs.takeIf { it > 0L } ?: Long.MAX_VALUE)
    }

    override fun bufferedMs(): Long? = null

    override fun togglePlay() {
        anchorPositionMs = positionMs()
        anchorClockMs = SystemClock.elapsedRealtime()
        playing = !playing
        applyIntent()
    }

    override fun seekTo(positionMs: Long) {
        anchorPositionMs = positionMs.coerceAtLeast(0L).let { if (reportedDurationMs > 0L) it.coerceAtMost(reportedDurationMs) else it }
        anchorClockMs = SystemClock.elapsedRealtime()
        ended = false
        // A player that exists takes the seek itself, while it buffers too. Before there is
        // one, while the stream's address is still being resolved, the seek would be dropped,
        // so it waits for the player.
        if (controller.hasPlayer) {
            pendingSeekMs = null
            controller.seekTo(anchorPositionMs)
        } else {
            pendingSeekMs = anchorPositionMs
        }
    }

    override fun setSubtitlesEnabled(enabled: Boolean) = controller.setSubtitlesEnabled(enabled)
    override fun selectAudioTrack(ref: TrackRef) = controller.selectAudioTrack(ref)
    override fun selectSubtitleTrack(ref: TrackRef?) = controller.selectSubtitleTrack(ref)
    override fun setSubtitleOffsetMs(offsetMs: Long) = controller.setSubtitleOffsetMs(offsetMs)
    override fun attach(surface: SurfaceView, subtitles: SubtitleView) = controller.attachViews(surface, subtitles)
    override fun detach() = controller.detachViews()
    override fun onStop() {
        playing = false
        stop()
    }

    override fun release() = stop()

    /**
     * Ends this engine for good: the read of the saved position, the wait for
     * the stream, and inside the controller the resolving of the source, which
     * only its release cancels. Coming back to the app builds a fresh engine.
     */
    private fun stop() {
        if (stopped) return
        stopped = true
        job.cancel()
        chosenStart.cancel()
        startTimeout.cancel()
        picture.close()
        // The controller's own last write is cancelled along with it, so the place the
        // viewer stopped at is written here.
        if (hasPlayed) {
            val record = PlaybackResumeRecord(
                contentKey = contentKey, source = withoutCredentials(stream), positionMs = positionMs(),
                // The stream's own length, not the catalog's runtime: it says where this video ends.
                durationMs = reportedDurationMs, updatedAtMs = System.currentTimeMillis(), lastResolvedUrl = null,
            )
            deps.background.launch { runCatching { store.save(record) } }
        }
        controller.release()
    }

    private companion object {
        const val START_TIMEOUT_MS = 45_000L
        const val TORRENT_START_TIMEOUT_MS = 75_000L
    }
}

/**
 * A resume table that remembers what was written through it. A read of a key
 * it has written is answered from memory at once, without suspending; any
 * other read goes to the table. No resolved address is kept, in memory either.
 */
class RememberingResumeDao(private val rows: PlaybackResumeDao) : PlaybackResumeDao {
    private val written = java.util.concurrent.ConcurrentHashMap<String, PlaybackResumeEntity>()

    override suspend fun upsert(entity: PlaybackResumeEntity) {
        written[entity.contentKey] = entity.copy(lastResolvedUrl = null)
        rows.upsert(entity)
    }

    override suspend fun getByContentKey(contentKey: String): PlaybackResumeEntity? = written[contentKey] ?: rows.getByContentKey(contentKey)
    override suspend fun getMostRecent(): PlaybackResumeEntity? = rows.getMostRecent()

    override suspend fun deleteByContentKey(contentKey: String) {
        written.remove(contentKey)
        rows.deleteByContentKey(contentKey)
    }
}

/** Builds the engine for one source. The app's builds real playback; a test hands in its own. */
fun interface EngineFactory {
    fun create(
        titleKey: String,
        stream: StreamSource?,
        item: com.velvet.feature.api.PlaybackItem,
        from: EngineStart,
        subtitlesEnabled: Boolean,
        scope: CoroutineScope,
    ): PlayerEngine
    fun create(
        titleKey: String,
        source: com.velvet.feature.api.SourceOption?,
        item: com.velvet.feature.api.PlaybackItem,
        from: EngineStart,
        subtitlesEnabled: Boolean,
        scope: CoroutineScope,
    ): PlayerEngine = create(titleKey, source?.stream, item, from, subtitlesEnabled, scope)
}

/** Real playback for a source with a stream, when the app provided what it needs; otherwise the preview clock. */
fun engineFactory(
    deps: PlaybackDeps?,
    trackPreferences: () -> TrackPreferences = { TrackPreferences() },
    titleTrackMemory: () -> TitleTrackMemory? = { null },
    selectedSource: () -> SourceOption? = { null },
    controllers: ((PlaybackResumeStore) -> StreamController)? = null,
): EngineFactory = object : EngineFactory {
    override fun create(
        titleKey: String,
        stream: StreamSource?,
        item: com.velvet.feature.api.PlaybackItem,
        from: EngineStart,
        subtitlesEnabled: Boolean,
        scope: CoroutineScope,
    ): PlayerEngine {
        val streamSubtitles = selectedSource()?.takeIf { it.stream == stream }?.externalSubtitles
            ?: item.sources.firstOrNull { it.stream == stream }?.externalSubtitles.orEmpty()
        return build(titleKey, stream, streamSubtitles, item, from, subtitlesEnabled, scope)
    }

    override fun create(
        titleKey: String,
        source: com.velvet.feature.api.SourceOption?,
        item: com.velvet.feature.api.PlaybackItem,
        from: EngineStart,
        subtitlesEnabled: Boolean,
        scope: CoroutineScope,
    ): PlayerEngine {
        val stream = source?.stream
        val streamSubtitles = source?.externalSubtitles
            ?: selectedSource()?.takeIf { it.stream == stream }?.externalSubtitles
            ?: item.sources.firstOrNull { it.stream == stream }?.externalSubtitles.orEmpty()
        return build(titleKey, stream, streamSubtitles, item, from, subtitlesEnabled, scope)
    }

    private fun build(
        titleKey: String,
        stream: StreamSource?,
        streamSubtitles: List<ExternalSubtitle>,
        item: com.velvet.feature.api.PlaybackItem,
        from: EngineStart,
        subtitlesEnabled: Boolean,
        scope: CoroutineScope,
    ): PlayerEngine =
        if (stream != null && deps != null) {
            ControllerEngine(
                deps = deps,
                titleKey = titleKey,
                stream = stream,
                fallbackDurationMs = item.durationMs,
                subtitlesEnabled = subtitlesEnabled,
                scope = scope,
                start = from,
                controllers = controllers ?: { velvetController(deps, it) },
                externalSubtitles = com.velvet.feature.api.mergeExternalSubtitles(streamSubtitles, item.externalSubtitles),
                trackPreferences = trackPreferences(),
                titleTrackMemory = titleTrackMemory(),
                originalLanguage = item.title.originalLanguage,
            )
        } else {
            PreviewEngine(
                durationMs = item.durationMs,
                startPositionMs = from.positionMs,
                initialTracks = item.previewTracks ?: PlayerTracks(),
                trackPreferences = trackPreferences(),
                titleTrackMemory = titleTrackMemory(),
                originalLanguage = item.title.originalLanguage,
            )
        }
}
