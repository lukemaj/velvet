package com.velvet.feature.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.velvet.core.model.StreamSource
import com.velvet.core.model.skip.ContainerChapter
import com.velvet.core.model.skip.ProtectedInterval
import com.velvet.core.model.skip.SkipEvidence
import com.velvet.core.model.skip.SkipQuery
import com.velvet.core.model.skip.SkipSegmentMerger
import com.velvet.core.model.subtitles.SubtitleOffsetKey
import com.velvet.core.model.subtitles.SubtitleOffsetSteps
import com.velvet.core.model.tracks.*
import com.velvet.feature.api.*
import com.velvet.ui.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

interface PlayerNavigator {
    fun close(screen: KeyTarget)
    fun message(text: String)
    fun playNext(titleId: String, season: Int, episode: Int, sourceIndex: Int)
    fun notAvailable(what: String)
}

internal const val SKIP = "skip"
internal const val OPTIONS = "opts"
internal const val TIMELINE = "time"
internal const val TIMING = "timing"
internal const val CAST = "cast"
/** Index of the Cast button in the options row; the row has it only when there is cast to show. */
internal const val CAST_OPTION = 3
const val HUD_HIDE_MS = 4_000L
const val SKIP_HIDE_MS = 6_000L
const val PROGRESS_REPORT_MS = 10_000L
const val NO_PICTURE_MS = 20_000L
const val SOURCE_TRIES = 3
const val WATCH_STEP_MS = 1_000L
const val PROGRESS_STEP_MS = 5_000L
private const val SEEK_STEP_MS = 10_000L

/** One seek step while Left or Right is held on the timeline: it grows with the hold, like other TV players. */
internal fun heldSeekStepMs(heldForMs: Long): Long = when {
    heldForMs < 1_500L -> SEEK_STEP_MS
    heldForMs < 3_000L -> 30_000L
    heldForMs < 5_000L -> 60_000L
    else -> 120_000L
}

/** Player state holder: active engine, HUD visibility, D-pad focus, skip guard, and track/offset sync. */
class PlayerState(
    private val titleId: String,
    season: Int?,
    episode: Int?,
    private val initialSourceIndex: Int?,
    private val data: VelvetData,
    private val nav: PlayerNavigator,
    private val scope: CoroutineScope,
    private val deps: PlaybackDeps?,
    private val resumeSeries: Boolean = false,
    private val engines: EngineFactory? = null,
    private val serverMissing: () -> Boolean = { deps != null && deps.serverConfig() == null },
    sourceChosenByViewer: Boolean = false,
    val continuesBinge: Boolean = false,
    private val torrentProgress: suspend (StreamSource.RemoteTorrent) -> TorrentProgress? = deps?.torrentProgress ?: { null },
    private val initialSource: SourceOption? = null,
    private val initialSources: List<SourceOption> = emptyList(),
    initiallyStarted: Boolean = true,
) : KeyTarget {
    private var season: Int? = season
    private var episode: Int? = episode

    var item by mutableStateOf<PlaybackItem?>(null); private set
    var engine by mutableStateOf<PlayerEngine?>(null); private set
    var sourceIndex by mutableIntStateOf(initialSourceIndex ?: 0); private set
    var subtitleOffsetMs by mutableLongStateOf(0L); private set
    var timingOpen by mutableStateOf(false); private set
    var hudVisible by mutableStateOf(true); private set
    var shownPositionMs by mutableLongStateOf(0L); private set
    var skipSegments by mutableStateOf<List<SkipSegment>>(emptyList()); private set
    var segment by mutableStateOf<SkipSegment?>(null); private set
    var skipPromptVisible by mutableStateOf(false); private set
    var skipPromptFocused by mutableStateOf(false); private set
    var problem by mutableStateOf<String?>(null); private set
    /** Cast metadata for this title or episode; null hides the Cast action. Never read from the picture. */
    var cast by mutableStateOf<CastInfo?>(null); private set
    var castOpen by mutableStateOf(false); private set

    val source: SourceOption? get() = item?.sources?.getOrNull(sourceIndex)
    val menu: MenuHost = MenuHost { focus }
    val canChooseSource: Boolean get() = (item?.sources?.size ?: 0) > 0
    val chooseSourceLabel: String get() = if ((item?.sources?.size ?: 0) > 1) "Choose another source" else "Try this source again"

    private var currentTrackMemory: TitleTrackMemory? = null
    private val persistScope: CoroutineScope get() = deps?.background ?: scope
    private val trackMemory = data.trackMemory.scoped()
    private val subtitleOffsets = data.subtitleOffsets.scoped()
    private val activeEngines: EngineFactory = engines ?: engineFactory(
        deps, { data.trackPreferences.preferences.value }, { currentTrackMemory }, { source },
    )

    val focus: ZoneFocus = ZoneFocus(
        listOf(
            menu.zone,
            Zone(TIMING, count = { if (timingOpen) 2 else 0 }, columns = 1, onAct = { i -> if (i == 1) applySubtitleOffset(0L) }),
            Zone(CAST, count = { if (castOpen) cast?.size ?: 0 else 0 }),
            Zone(SKIP, count = { if (segment != null && !menu.isOpen && !timingOpen && !castOpen) 1 else 0 }, neighbors = { if (it == RemoteKey.Down) listOf(OPTIONS) else emptyList() }, onAct = { skipSegment() }),
            Zone(OPTIONS, count = { if (cast != null) CAST_OPTION + 1 else CAST_OPTION }, neighbors = { when (it) { RemoteKey.Up -> listOf(SKIP); RemoteKey.Down -> listOf(TIMELINE); else -> emptyList() } }, onAct = { openOption(it) }),
            Zone(
                TIMELINE, count = { 1 }, neighbors = { if (it == RemoteKey.Up) listOf(OPTIONS) else emptyList() },
                onEdge = { key -> when (key) { RemoteKey.Left -> { seekBy(-heldSeekStepMs(keyHeldForMs)); true }; RemoteKey.Right -> { seekBy(heldSeekStepMs(keyHeldForMs)); true }; else -> false } },
                onAct = { togglePlay() },
            ),
        ),
        start = TIMELINE,
    )

    /** How long the key being handled has been held; 0 for a fresh press. */
    private var keyHeldForMs = 0L
    private var hideJob: Job? = null
    private var skipHideJob: Job? = null
    private var skipLoadJob: Job? = null
    private var offsetLoadJob: Job? = null
    private var announceJob: Job? = null
    private var loadJob: Job? = null
    private var pictureJob: Job? = null
    private var refreshJob: Job? = null
    private var castJob: Job? = null
    private var originalLanguageJob: Job? = null

    private var lastPromptedSegment: SkipSegment? = null
    private var loadedSkipEngine: PlayerEngine? = null
    private var loadedSkipDurationMs = 0L
    private var loadedSkipChapters: List<ContainerChapter> = emptyList()
    private var loadedProtectedIntervals: List<ProtectedInterval> = emptyList()

    private var cachedChapters: List<ContainerChapter> = emptyList()
    private var cachedChaptersDur: Long? = Long.MIN_VALUE
    private var cachedChapterSegments: List<SkipEvidence.Segment> = emptyList()
    private var cachedChapterProtected: List<ProtectedInterval> = emptyList()
    internal var chapterEvidenceParseCount = 0; private set

    private var lastSyncedOffsetKey: SubtitleOffsetKey? = null
    private var lastSyncedOffsetEngine: PlayerEngine? = null
    private var pendingSubtitlePick: Pair<PlayerEngine, TrackRef?>? = null
    private var offsetEditedForKey = false
    private val latestOffsetByKey = ConcurrentHashMap<SubtitleOffsetKey, Long>()
    private val offsetWriteMutex = Mutex()

    private var advancing = false
    private var lastProgressReportMs = 0L
    private var sessionOpen = false
    private var shownInThisPlay = false
    private var everShown = false
    private var measuredMs = 0L
    private var started = initiallyStarted
    private var released = false
    private var startWhenVisible: SavedPosition? = null
    private var handedIn = SavedPosition(0L, 0L)
    private var opensPlay = false
    private var viewerPaused = false
    private val triedByItself = mutableListOf<Int>()
    private var viewerChose = sourceChosenByViewer
    private var bingeGroup: String? = null
    private var autoRefreshedDirect = false
    private val failedDirectUrls = mutableSetOf<String>()
    private var pendingRefresh: PendingRefresh? = null
    private var stoppedAt: SavedPosition? = null
    private var endedWhileLeaving = false

    val keepsToViewersSource: Boolean get() = viewerChose
    val failure: String? get() = problem ?: engine?.error?.let { "This source could not be played.\n$it" }
    val positionMs: Long get() = engine?.takeIf { it.hasPlayed }?.positionMs() ?: handedIn.positionMs
    val durationMs: Long get() = engine?.takeIf { it.hasPlayed }?.measuredDurationMs?.takeIf { it > 0L } ?: measuredMs.takeIf { it > 0L } ?: item?.durationMs?.takeIf { it > 0L } ?: 0L
    private val measuredBoundMs: Long get() = engine?.takeIf { it.hasPlayed }?.measuredDurationMs?.takeIf { it > 0L } ?: measuredMs.takeIf { it > 0L } ?: handedIn.measuredMs.takeIf { it > 0L } ?: 0L

    private data class PendingRefresh(val wanted: SourceOption, val failedUrl: String?, val fromAutoFallback: Boolean, val from: SavedPosition, val paused: Boolean)

    private fun notePicture() {
        val e = engine ?: return
        if (e.hasPlayed) {
            everShown = true
            if (sessionOpen) shownInThisPlay = true
            if (e.measuredDurationMs > 0L) measuredMs = e.measuredDurationMs
        }
    }

    private fun report(moment: PlaybackMoment, seeked: Boolean = false) {
        engine ?: return
        if (moment != PlaybackMoment.Started && !sessionOpen) return
        if (moment == PlaybackMoment.Started) { sessionOpen = true; shownInThisPlay = false }
        notePicture()
        if (moment == PlaybackMoment.Stopped || moment == PlaybackMoment.Finished) sessionOpen = false
        lastProgressReportMs = positionMs
        data.playback.report(PlaybackReport(titleId, season, episode, moment, lastProgressReportMs, durationMs, seeked, played = shownInThisPlay, videoId = item?.videoId))
    }

    private fun carried(): SavedPosition = carriedPosition(engine?.positionMs(), engine?.hasPlayed == true, handedIn, System.currentTimeMillis())

    private fun jumped(e: PlayerEngine, toMs: Long) {
        if (!e.hasPlayed) handedIn = SavedPosition(toMs, System.currentTimeMillis(), measuredMs = handedIn.measuredMs, byViewer = true)
    }

    private fun announce(startedEngine: PlayerEngine) {
        announceJob?.cancel()
        announceJob = scope.launch {
            val chosen = startedEngine.awaitStart()
            if (engine !== startedEngine) return@launch
            if (opensPlay && !handedIn.byViewer) handedIn = SavedPosition(chosen, startedEngine.startRecordAtMs, measuredMs = startedEngine.startMeasuredMs)
            if (sessionOpen) report(PlaybackMoment.Progress, seeked = true) else report(PlaybackMoment.Started)
        }
    }

    private fun reportProgressIfDue(pos: Long) {
        val firstPicture = sessionOpen && !shownInThisPlay && engine?.hasPlayed == true
        if (firstPicture || abs(pos - lastProgressReportMs) >= PROGRESS_REPORT_MS) report(PlaybackMoment.Progress)
    }

    init {
        loadJob = scope.launch {
            if (resumeSeries && this@PlayerState.season == null) {
                val details = data.titles.details(titleId)
                if (released || !isActive) return@launch
                val first = details?.seasons?.firstOrNull()
                val start = details?.progress?.let { p -> if (p.season != null && p.episode != null) EpisodeRef(p.season!!, p.episode!!) else null }
                    ?: first?.let { firstEpisodeOf(it, data.titles.episodes(titleId, it).map { e -> e.number }) }
                if (released || !isActive) return@launch
                this@PlayerState.season = start?.season; this@PlayerState.episode = start?.episode
            }
            val loaded = data.titles.playback(titleId, this@PlayerState.season, this@PlayerState.episode)
            if (released || !isActive) return@launch
            if (loaded == null) { nav.message("This title is no longer available"); return@launch nav.close(this@PlayerState) }
            item = withLatestOriginalLanguage(loaded)
            loadCast()
            setGuardedSkipSegments(loaded.skipSegments)
            currentTrackMemory = runCatching { trackMemory.get(titleId) }.getOrNull()
            if (released || !isActive) return@launch
            val resolved = withLatestOriginalLanguage(loaded).also { item = it }
            val runtimeMs = catalogRuntimeMs(resolved.title, resolved.episode)
            sourceIndex = when {
                initialSource != null -> matchRefreshedSourceIndex(initialSource, resolved.sources, runtimeMs, previous = initialSources, originalLanguage = resolved.title.originalLanguage)
                initialSourceIndex != null -> initialSourceIndex
                else -> chooseSource(resolved.sources, data.sourcePicks.pickFor(titleId), runtimeMs, originalLanguage = resolved.title.originalLanguage)
            }.coerceIn(0, maxOf(0, resolved.sources.size - 1))
            problem = resolved.problem
            if (problem != null) return@launch
            if (continuesBinge) bingeGroup = resolved.sources.getOrNull(sourceIndex)?.bingeGroup
            val from = SavedPosition(resolved.startPositionMs, resolved.startPositionAtMs, measuredMs = resolved.startMeasuredMs)
            handedIn = from
            watchOriginalLanguage()
            if (!started) { startWhenVisible = from; return@launch }
            begin(resolved, from)
        }
    }

    private fun activateEngine(loaded: PlaybackItem, from: SavedPosition, watch: Boolean, paused: Boolean = false, hideAfter: Boolean = false, focusRest: Boolean = false) {
        startEngine(loaded, from)
        if (problem != null) return
        if (paused && engine?.playing == true) engine?.togglePlay()
        engine?.let(::announce)
        if (watch) watchForPicture()
        refresh()
        if (focusRest) focus.focus(restZone())
        if (hideAfter) armHide()
    }

    private fun begin(loaded: PlaybackItem, from: SavedPosition) = activateEngine(loaded, from, watch = true, hideAfter = true, focusRest = true)

    private fun watchForPicture() {
        pictureJob?.cancel()
        val watched = engine ?: return
        if (viewerChose) return
        val torrent = source?.stream as? StreamSource.RemoteTorrent
        pictureJob = scope.launch {
            var waitedMs = 0L; var before: TorrentProgress? = null; var goingNowhere = false
            while (true) {
                delay(WATCH_STEP_MS); waitedMs += WATCH_STEP_MS
                if (engine !== watched || viewerChose || !started) return@launch
                if (watched.error != null) { if (!menu.isOpen) break else continue }
                if (watched.hasPlayed || torrent == null) continue
                if (waitedMs == NO_PICTURE_MS - PROGRESS_STEP_MS) before = torrentProgress(torrent)
                if (waitedMs >= NO_PICTURE_MS && (waitedMs - NO_PICTURE_MS) % PROGRESS_STEP_MS == 0L) {
                    val now = torrentProgress(torrent)
                    if (engine !== watched || viewerChose || !started) return@launch
                    if (watched.hasPlayed) { goingNowhere = false; continue }
                    goingNowhere = !(now != null && before != null && now.peers > 0 && now.downloadedBytes > before.downloadedBytes)
                    before = now
                }
                if (goingNowhere && !menu.isOpen) break
            }
            tryNextSource()
        }
    }

    private fun untried(loaded: PlaybackItem, withinGroup: Boolean): List<Int> =
        rankedSourceIndices(loaded.sources, catalogRuntimeMs(loaded.title, loaded.episode), currentOriginalLanguage(loaded.title))
            .filter { it !in triedByItself && (!withinGroup || bingeGroup == null || loaded.sources[it].bingeGroup == bingeGroup) }

    private fun recordFailedDirectUrl(url: String?) {
        if (url != null) { failedDirectUrls += url; data.titles.invalidateSources(titleId, season, episode) }
    }

    private fun tryNextSource(mayTryAnother: Boolean = true) {
        val loaded = item ?: return
        val failedUrl = (loaded.sources.getOrNull(sourceIndex)?.stream as? StreamSource.DirectHttp)?.url
        recordFailedDirectUrl(failedUrl)
        if (sourceIndex !in triedByItself) triedByItself += sourceIndex
        val next = untried(loaded, withinGroup = true).firstOrNull()
        if (!mayTryAnother || next == null || triedByItself.size >= SOURCE_TRIES) {
            if (mayTryAnother && next == null && failedUrl != null && !autoRefreshedDirect) {
                autoRefreshedDirect = true
                refreshFailedDirectSource(loaded, loaded.sources[sourceIndex], failedUrl, true, carried(), viewerPaused)
                return
            }
            return giveUpOnSources(loaded)
        }
        nav.message("Trying another source")
        sourceIndex = next
        activateEngine(loaded, carried(), watch = true, paused = viewerPaused, hideAfter = true)
    }

    private fun currentOriginalLanguage(fallback: Title): String? =
        when (val cached = data.titles.cachedOriginalLanguageState(titleId)) {
            null -> fallback.originalLanguage
            else -> cached.code
        }

    private fun withLatestOriginalLanguage(loaded: PlaybackItem): PlaybackItem {
        val cached = data.titles.cachedOriginalLanguageState(titleId)
        val (latestLang, latestInferred) = when (cached) {
            null -> {
                val prev = item?.title
                if (prev != null && (prev.originalLanguage != null || prev.originalLanguageInferred)) {
                    prev.originalLanguage to prev.originalLanguageInferred
                } else {
                    loaded.title.originalLanguage to loaded.title.originalLanguageInferred
                }
            }
            else -> cached.code to cached.inferred
        }
        return if (latestLang != loaded.title.originalLanguage || latestInferred != loaded.title.originalLanguageInferred) {
            loaded.copy(title = loaded.title.copy(originalLanguage = latestLang, originalLanguageInferred = latestInferred))
        } else loaded
    }

    private fun watchOriginalLanguage() {
        originalLanguageJob?.cancel()
        originalLanguageJob = scope.launch {
            if (item?.title != null) {
                launch {
                    val fetched = try { data.titles.ratings(titleId) } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }
                    if (released || !isActive) return@launch
                    val live = data.titles.cachedOriginalLanguageState(titleId)
                    val fetchedLang = fetched?.originalLanguage
                    when {
                        live != null -> applyOriginalLanguageState(live)
                        fetchedLang != null -> applyOriginalLanguageState(OriginalLanguage.Explicit(fetchedLang))
                    }
                }
            }
            data.titles.observeOriginalLanguage(titleId).collect { state ->
                if (released || !isActive) return@collect
                applyOriginalLanguageState(state)
            }
        }
    }

    private fun applyOriginalLanguageState(state: OriginalLanguage) {
        val cur = item ?: return
        val normalized = when (state) {
            OriginalLanguage.Unknown -> null
            is OriginalLanguage.Explicit -> LanguageCodes.normalizeMetadata(state.code) ?: return
            is OriginalLanguage.Inferred -> LanguageCodes.normalizeMetadata(state.code) ?: return
        }
        val nextInferred = state is OriginalLanguage.Inferred
        val curNormalized = LanguageCodes.normalizeMetadata(cur.title.originalLanguage)
        if (curNormalized != normalized || cur.title.originalLanguageInferred != nextInferred) {
            item = cur.copy(title = cur.title.copy(originalLanguage = normalized, originalLanguageInferred = nextInferred))
        }
        if (curNormalized == normalized) return
        if (currentTrackMemory?.audio != null) return
        engine?.updateOriginalLanguage(normalized)
        syncSubtitleOffsetIfNeeded()
    }

    private fun giveUpOnSources(loaded: PlaybackItem) {
        notePicture()
        handedIn = carried()
        if (sessionOpen) report(PlaybackMoment.Stopped)
        announceJob?.cancel(); engine?.release(); engine = null
        val played = everShown
        problem = when {
            triedByItself.size > 1 -> if (played) "Playback stopped after trying ${triedByItself.size} sources. Choose another one." else "None of the ${triedByItself.size} sources tried would start. Choose another one."
            played -> "Playback stopped. Choose another source."
            else -> "This source would not start."
        }
        hudVisible = true; hideJob?.cancel()
        if (loaded.sources.isNotEmpty()) openSourceList(untried(loaded, withinGroup = false).firstOrNull() ?: sourceIndex)
    }

    private fun refreshFailedDirectSource(loaded: PlaybackItem, wanted: SourceOption, failedUrl: String?, fromAutoFallback: Boolean, from: SavedPosition, paused: Boolean) {
        pendingRefresh = PendingRefresh(wanted, failedUrl, fromAutoFallback, from, paused)
        refreshJob?.cancel()
        if (!started) return
        refreshJob = scope.launch {
            val fresh = data.titles.refreshSources(titleId, season, episode)
            if (released || !started || !isActive) return@launch
            pendingRefresh = null
            val updated = withLatestOriginalLanguage(if (fresh.isNotEmpty()) loaded.copy(sources = fresh) else loaded).also { item = it }
            val runtimeMs = catalogRuntimeMs(updated.title, updated.episode)
            val origLang = updated.title.originalLanguage
            if (fresh.isEmpty()) {
                if (failedUrl != null) data.titles.invalidateSources(titleId, season, episode)
                if (fromAutoFallback) return@launch giveUpOnSources(updated)
                val idx = matchRefreshedSourceIndex(wanted, updated.sources, runtimeMs, previous = loaded.sources, originalLanguage = origLang)
                return@launch if (idx >= 0) startPickedSource(updated, idx, from, paused = false) else giveUpOnSources(updated)
            }
            val chosen = matchRefreshedSourceIndex(wanted, fresh, runtimeMs, previous = loaded.sources, originalLanguage = origLang)
            val freshUrl = (fresh.getOrNull(chosen)?.stream as? StreamSource.DirectHttp)?.url
            val stillFailed = freshUrl != null && (freshUrl == failedUrl || freshUrl in failedDirectUrls)
            if (stillFailed) data.titles.invalidateSources(titleId, season, episode)
            if (fromAutoFallback && stillFailed) { sourceIndex = chosen; return@launch giveUpOnSources(updated) }
            if (fromAutoFallback) {
                triedByItself.clear(); sourceIndex = chosen
                activateEngine(updated, from, watch = true, paused = paused, hideAfter = true)
            } else {
                startPickedSource(updated, chosen, from, paused = false)
            }
        }
    }

    private fun startPickedSource(loaded: PlaybackItem, i: Int, from: SavedPosition, paused: Boolean) {
        viewerPaused = paused; sourceIndex = i
        loaded.sources.getOrNull(i)?.let { data.sourcePicks.remember(titleId, it.pick) }
        activateEngine(loaded, from, watch = false, hideAfter = true)
    }

    private fun startEngine(loaded: PlaybackItem, from: SavedPosition) {
        if (released || !started || !scope.isActive) return
        val current = withLatestOriginalLanguage(loaded)
        if (item !== current) item = current
        notePicture(); handedIn = from
        val stream = current.sources.getOrNull(sourceIndex)?.stream
        if (stream is StreamSource.RemoteTorrent && serverMissing()) {
            if (sessionOpen) report(PlaybackMoment.Stopped)
            engine?.release(); engine = null
            problem = "This source needs your streaming server. Set its address in Settings, then play again."
            return
        }
        engine?.release(); problem = null; closePanelsAndRestoreFocus()
        hudVisible = true; hideJob?.cancel()
        subtitleOffsetMs = 0L; lastSyncedOffsetKey = null; lastSyncedOffsetEngine = null; pendingSubtitlePick = null; offsetEditedForKey = false
        offsetLoadJob?.cancel(); skipLoadJob?.cancel()
        loadedSkipEngine = null; loadedSkipDurationMs = 0L; loadedSkipChapters = emptyList(); loadedProtectedIntervals = emptyList()
        cachedChapters = emptyList(); cachedChaptersDur = Long.MIN_VALUE; cachedChapterSegments = emptyList(); cachedChapterProtected = emptyList()
        lastPromptedSegment = null; dismissSkipPrompt()
        val key = listOfNotNull(titleId, season, episode).joinToString(":")
        opensPlay = !everShown && !from.byViewer
        val start = if (opensPlay) EngineStart.Opening(from) else EngineStart.Continuing(from.positionMs)
        engine = activeEngines.create(key, stream, current, start, false, scope)
        // Guard initial segments AFTER replacing engine so the new engine's chapters apply (#32).
        setGuardedSkipSegments(current.skipSegments)
        syncPlaybackMetadata()
    }

    private fun restZone(): String = if (segment != null) SKIP else TIMELINE

    private fun closePanelsAndRestoreFocus() {
        if (menu.isOpen) menu.close()
        if (timingOpen) closeTiming(restoreFocus = false)
        if (castOpen) closeCast(restoreFocus = false)
        ensureVisibleFocus()
    }

    private fun ensureVisibleFocus() {
        if (menu.isOpen || timingOpen || castOpen) return
        if (focus.zoneId !in VISIBLE_HUD_ZONES || (focus.zoneId == SKIP && segment == null)) focus.focus(restZone())
    }

    fun syncPlaybackMetadata() { maybeLoadSkipSegments(); syncSubtitleOffsetIfNeeded() }

    private fun ensureChapterEvidenceCached() {
        val chapters = engine?.chapters.orEmpty()
        val dur = engine?.measuredDurationMs?.takeIf { it > 0L } ?: durationMs.takeIf { it > 0L }
        if (chapters === cachedChapters && dur == cachedChaptersDur) return
        if (chapters == cachedChapters && dur == cachedChaptersDur) { cachedChapters = chapters; return }
        cachedChapters = chapters; cachedChaptersDur = dur
        if (chapters.isEmpty()) { cachedChapterSegments = emptyList(); cachedChapterProtected = emptyList(); return }
        chapterEvidenceParseCount++
        val ev = SkipSegmentMerger.chapterEvidence(chapters, dur)
        cachedChapterSegments = ev.filterIsInstance<SkipEvidence.Segment>()
        cachedChapterProtected = SkipSegmentMerger.protectedIntervals(ev)
    }

    private fun allKnownProtectedIntervals(): List<ProtectedInterval> {
        ensureChapterEvidenceCached()
        return if (cachedChapterProtected.isEmpty()) loadedProtectedIntervals else (loadedProtectedIntervals + cachedChapterProtected).distinct()
    }

    private fun setGuardedSkipSegments(raw: List<SkipSegment>) {
        val protected = allKnownProtectedIntervals()
        skipSegments = if (raw.isEmpty() || protected.isEmpty()) raw else raw.mapNotNull { seg ->
            val (s, e) = SkipSegmentMerger.guardSkipRange(seg.startMs, seg.endMs, protected) ?: return@mapNotNull null
            if (s == seg.startMs && e == seg.endMs) seg else seg.copy(startMs = s, endMs = e)
        }
    }

    /** Tightens already-loaded segments against incoming chapters while refresh is pending; drops stale ranges contradicted by same-type chapters. */
    private fun tightenPendingSegments(existing: List<SkipSegment>, knownDur: Long?) {
        val protected = allKnownProtectedIntervals()
        val usableChapters = cachedChapterSegments.mapNotNull { ch ->
            val s = (ch.startMs ?: 0L).coerceAtLeast(0L)
            val e = ch.endMs?.let { if (knownDur != null) minOf(it, knownDur) else it } ?: knownDur
            if ((knownDur != null && s >= knownDur) || (e != null && e <= s)) return@mapNotNull null
            SkipSegmentMerger.guardSkipRange(s, e, protected)?.let { (gs, ge) -> Triple(ch.type, gs, ge) }
        }
        skipSegments = existing.flatMap { seg ->
            val clampedEnd = knownDur?.let { minOf(seg.endMs, it) } ?: seg.endMs
            val sameType = usableChapters.filter { (type, _, _) -> seg.label.equals("Skip ${type.name}", ignoreCase = true) }
            val ranges = if (sameType.isEmpty()) {
                listOf(seg.startMs to clampedEnd)
            } else {
                sameType.mapNotNull { (_, cs, ce) ->
                    val end = ce?.let { minOf(clampedEnd, it) } ?: clampedEnd
                    if (cs < end && end > seg.startMs) maxOf(seg.startMs, cs) to end else null
                }
            }
            ranges.mapNotNull { (s, e) -> SkipSegmentMerger.guardSkipRange(s, e, protected)?.let { (gs, ge) -> seg.copy(startMs = gs, endMs = ge) } }
        }.distinct().sortedBy { it.startMs }
    }

    private fun maybeLoadSkipSegments() {
        val e = engine ?: return; val loaded = item ?: return
        val dur = e.measuredDurationMs; val chapters = e.chapters
        if (dur <= 0L) {
            if (skipSegments.isNotEmpty() && chapters != loadedSkipChapters) {
                loadedSkipChapters = chapters; tightenPendingSegments(skipSegments, null); updateActiveSegment(positionMs)
            }
            return
        }
        if (e === loadedSkipEngine && dur == loadedSkipDurationMs && chapters == loadedSkipChapters) return
        loadedSkipEngine = e; loadedSkipDurationMs = dur; loadedSkipChapters = chapters
        val ep = if (season != null && episode != null) SkipQuery.Episode(season!!, episode!!) else null
        val anime = loaded.malId?.let { SkipQuery.AnimeEpisode(it, episode ?: 1) }
        val kitsu = if (anime == null) loaded.kitsuId?.let { SkipQuery.KitsuEpisode(it, loaded.kitsuEpisode ?: episode ?: 1) } else null
        if (loaded.imdbId == null && anime == null && kitsu == null && chapters.isEmpty()) return
        skipLoadJob?.cancel()
        if (skipSegments.isNotEmpty()) { tightenPendingSegments(skipSegments, dur); updateActiveSegment(positionMs) }
        val query = SkipQuery(loaded.imdbId, ep, anime, dur, kitsu, chapters)
        skipLoadJob = scope.launch {
            val fetched = runCatching { data.skipSegments.loadWithProtected(query) }.getOrNull()
            if (engine !== e) return@launch
            if (fetched == null) { setGuardedSkipSegments(skipSegments); updateActiveSegment(positionMs); return@launch }
            if (fetched.protectedIntervals.isNotEmpty()) loadedProtectedIntervals = (loadedProtectedIntervals + fetched.protectedIntervals).distinct()
            setGuardedSkipSegments(if (fetched.segments.isNotEmpty() || loaded.skipSegments.isEmpty()) fetched.segments else skipSegments)
            updateActiveSegment(positionMs)
        }
    }

    private fun offsetKeyFor(track: LiveTextTrack): SubtitleOffsetKey? {
        val loaded = item ?: return null
        val stream = source?.stream ?: StreamSource.DirectHttp("https://preview.invalid/${source?.id ?: "default"}")
        return SubtitleOffsetKey.of(loaded.title.id, loaded.videoId, stream, track.offsetTrackKey)
    }

    private fun setOffset(e: PlayerEngine, ms: Long) { subtitleOffsetMs = ms; e.setSubtitleOffsetMs(ms) }

    private fun syncSubtitleOffsetIfNeeded(force: Boolean = false) {
        val e = engine ?: return
        val live = e.tracks.selectedTextTrack
        val pending = pendingSubtitlePick
        if (!force && pending != null && pending.first === e) {
            if (live?.ref != pending.second) return
            pendingSubtitlePick = null
        }
        syncSubtitleOffsetFor(e, live, force)
    }

    private fun syncSubtitleOffsetFor(e: PlayerEngine, active: LiveTextTrack?, force: Boolean) {
        if (active == null || !active.offsetAdjustable) {
            if (force || lastSyncedOffsetKey != null || lastSyncedOffsetEngine !== e || subtitleOffsetMs != 0L) {
                offsetLoadJob?.cancel(); lastSyncedOffsetKey = null; lastSyncedOffsetEngine = e; offsetEditedForKey = false; setOffset(e, 0L)
            }
            if (timingOpen) closeTiming()
            return
        }
        val key = offsetKeyFor(active) ?: return
        if (!force && key == lastSyncedOffsetKey && e === lastSyncedOffsetEngine) return
        lastSyncedOffsetKey = key; lastSyncedOffsetEngine = e; offsetEditedForKey = false; offsetLoadJob?.cancel()
        latestOffsetByKey[key]?.let { setOffset(e, it); return }
        setOffset(e, 0L)
        offsetLoadJob = scope.launch {
            val saved = offsetWriteMutex.withLock { latestOffsetByKey[key] ?: runCatching { subtitleOffsets.get(key) }.getOrDefault(0L) }
            if (engine === e && lastSyncedOffsetKey == key && !offsetEditedForKey) setOffset(e, latestOffsetByKey[key] ?: saved)
        }
    }

    private fun updateActiveSegment(pos: Long) {
        val now = activeSegment(pos, skipSegments)
        if (now != segment) {
            segment = now
            if (now == null) {
                lastPromptedSegment = null; dismissSkipPrompt()
                if (focus.zoneId == SKIP) focus.focus(TIMELINE)
            }
        }
        if (now != null && !hudVisible && now != lastPromptedSegment) {
            val keepFocus = skipPromptVisible && skipPromptFocused && lastPromptedSegment?.label == now.label
            lastPromptedSegment = now; skipPromptVisible = true; skipPromptFocused = keepFocus
            skipHideJob?.cancel()
            skipHideJob = scope.launch { delay(SKIP_HIDE_MS); if (!skipPromptFocused) skipPromptVisible = false }
        }
    }

    private fun dismissSkipPrompt() { skipHideJob?.cancel(); skipHideJob = null; skipPromptVisible = false; skipPromptFocused = false }

    fun refresh() {
        val e = engine ?: return
        syncPlaybackMetadata()
        val pos = positionMs; shownPositionMs = pos; updateActiveSegment(pos)
        if (e.ended) onEnded() else if (e.playing) reportProgressIfDue(pos)
    }

    fun hiddenPoll(): Long {
        val e = engine ?: return HIDDEN_POLL_MS
        syncPlaybackMetadata()
        val pos = positionMs; val segments = skipSegments
        if (e.ended) { onEnded(); return HIDDEN_POLL_MS }
        reportProgressIfDue(pos); updateActiveSegment(pos)
        return hiddenPollDelayMs(pos, segments)
    }

    private fun onEnded() {
        if (advancing) return
        if (engine?.hasPlayed != true) { pictureJob?.cancel(); return tryNextSource(mayTryAnother = !viewerChose) }
        report(PlaybackMoment.Finished); afterTheEnd()
    }

    private fun afterTheEnd() {
        advancing = true
        val loaded = item; val played = source; val s = season; val ep = episode
        if (loaded == null || played == null || s == null || ep == null) return nav.close(this)
        scope.launch {
            val current = EpisodeRef(s, ep)
            val seasonEps = data.titles.episodes(titleId, s)
            val nextInCurrent = nextInSeason(current, seasonEps.map { it.number })
            val (next, nextEp) = if (nextInCurrent != null) {
                nextInCurrent to seasonEps.firstOrNull { it.number == nextInCurrent.episode }
            } else {
                val ns = seasonAfter(current, data.titles.details(titleId)?.seasons.orEmpty())
                val nEps = if (ns != null) data.titles.episodes(titleId, ns) else emptyList()
                val first = if (ns != null) firstEpisodeOf(ns, nEps.map { it.number }) else null
                first to nEps.firstOrNull { it.number == first?.episode }
            }
            val candidates = if (next != null) data.titles.sources(titleId, next.season, next.episode) else emptyList()
            val pick = next?.let { autoplaySource(played, candidates, catalogRuntimeMs(loaded.title, nextEp), currentOriginalLanguage(loaded.title)) }
            if (next != null && pick != null && started) nav.playNext(titleId, next.season, next.episode, candidates.indexOf(pick)) else nav.close(this@PlayerState)
        }
    }

    private fun armHide() {
        hideJob?.cancel()
        hideJob = scope.launch {
            while (true) {
                delay(HUD_HIDE_MS)
                if (engine?.playing == true && engine?.buffering != true && engine?.hasPlayed == true && !menu.isOpen && !timingOpen && !castOpen && focus.zoneId != SKIP) break
            }
            hudVisible = false
        }
    }

    private fun wake(zone: String? = null) { dismissSkipPrompt(); hudVisible = true; refresh(); focus.focus(zone ?: restZone()); armHide() }

    private fun togglePlay() {
        val e = engine ?: return
        e.togglePlay(); viewerPaused = !e.playing
        report(if (e.playing) PlaybackMoment.Resumed else PlaybackMoment.Paused); refresh(); armHide()
    }

    private fun seekBy(deltaMs: Long) {
        val e = engine ?: return
        val length = measuredBoundMs
        val target = (positionMs + deltaMs).coerceAtLeast(0L).let { if (length > 0L) it.coerceAtMost(length) else it }
        e.seekTo(target); jumped(e, target); report(PlaybackMoment.Progress, seeked = true); refresh()
    }

    private fun skipSegment() {
        syncPlaybackMetadata(); setGuardedSkipSegments(skipSegments)
        val pos = positionMs; val active = activeSegment(pos, skipSegments)
        val targetMs = active?.let { SkipSegmentMerger.guardedSkipTargetMs(pos, it.endMs, allKnownProtectedIntervals()) }
        if (active == null || targetMs == null) {
            dismissSkipPrompt(); segment = active
            if (active == null) lastPromptedSegment = null
            if (focus.zoneId == SKIP) focus.focus(TIMELINE)
            return
        }
        dismissSkipPrompt(); segment = active
        engine?.seekTo(targetMs); engine?.let { jumped(it, targetMs) }
        report(PlaybackMoment.Progress, seeked = true); refresh(); focus.focus(TIMELINE)
        if (hudVisible) armHide()
    }

    private fun openOption(i: Int) = when (i) {
        0 -> openAudioMenu(); 1 -> openSubtitlesMenu(); 2 -> item?.let { openSourceList(initialSourceListFocus(it)) }; CAST_OPTION -> openCast(); else -> Unit
    }

    private fun loadCast() {
        castJob?.cancel()
        val s = season; val ep = episode
        castJob = scope.launch {
            val found = try { data.titles.cast(titleId, s, ep) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            if (released || !isActive) return@launch
            cast = found?.takeIf { it.size > 0 }
        }
    }

    /** Opens the pause cast overlay: playback pauses and the remote moves along the cast. */
    private fun openCast() {
        if (cast == null) return
        if (menu.isOpen) menu.close()
        if (timingOpen) closeTiming(restoreFocus = false)
        if (engine?.playing == true) togglePlay()
        dismissSkipPrompt(); hudVisible = true; hideJob?.cancel()
        castOpen = true; focus.trap = setOf(CAST); focus.focus(CAST, 0)
    }

    private fun closeCast(restoreFocus: Boolean = true) {
        if (!castOpen) return
        castOpen = false; focus.trap = null; focus.forget(CAST)
        if (restoreFocus) { focus.focus(OPTIONS, CAST_OPTION); armHide() }
    }

    private fun openAudioMenu() {
        val audioTracks = engine?.tracks?.audio.orEmpty()
        if (audioTracks.isEmpty()) return nav.notAvailable("Choosing an audio track")
        menu.open(MenuModel("Audio", audioTracks.map(::audioTrackMenuItem), selected = audioTracks.indexOfFirst { it.selected }.coerceAtLeast(0)) { pickAudioTrack(audioTracks, it) })
    }

    private fun pickAudioTrack(audioTracks: List<LiveAudioTrack>, index: Int) {
        val picked = audioTracks.getOrNull(index) ?: return
        pendingSubtitlePick = null; engine?.selectAudioTrack(picked.ref)
        val memory = TrackSelectionEngine.rememberAudio(audioTracks.map { it.candidate }, picked.candidate)
        currentTrackMemory = (currentTrackMemory ?: TitleTrackMemory()).copy(audio = memory)
        persistScope.launch { runCatching { trackMemory.rememberAudio(titleId, memory) } }
        syncSubtitleOffsetIfNeeded(force = true)
    }

    private fun openSubtitlesMenu() {
        val textTracks = engine?.tracks?.text.orEmpty()
        val active = textTracks.firstOrNull { it.selected }
        val timing = if (active != null && active.offsetAdjustable) MenuItem("Timing", formatSubtitleOffset(subtitleOffsetMs), enabled = true)
        else MenuItem("Timing", timingDisabledReason(active), enabled = false)
        val selected = if (active == null) 1 else textTracks.indexOf(active) + 2
        menu.open(
            MenuModel("Subtitles", listOf(timing, MenuItem("Off")) + textTracks.map(::subtitleTrackMenuItem), selected = selected, focused = selected) { idx ->
                when (idx) { 0 -> openTiming(); 1 -> pickSubtitleTrack(textTracks, null); else -> pickSubtitleTrack(textTracks, textTracks.getOrNull(idx - 2)) }
            },
        )
    }

    private fun pickSubtitleTrack(textTracks: List<LiveTextTrack>, picked: LiveTextTrack?) {
        val e = engine; e?.selectSubtitleTrack(picked?.ref)
        val memory = TrackSelectionEngine.rememberSubtitle(textTracks.map { it.candidate }, picked?.candidate)
        currentTrackMemory = (currentTrackMemory ?: TitleTrackMemory()).copy(subtitle = memory)
        persistScope.launch { runCatching { trackMemory.rememberSubtitle(titleId, memory) } }
        if (e != null) { pendingSubtitlePick = e to picked?.ref; syncSubtitleOffsetFor(e, picked, force = true) }
    }

    private fun openTiming() {
        if (engine?.tracks?.selectedTextTrack?.offsetAdjustable != true) return
        timingOpen = true; focus.trap = setOf(TIMING); focus.focus(TIMING, 0)
    }

    private fun closeTiming(restoreFocus: Boolean = true) {
        if (!timingOpen) return
        timingOpen = false; focus.trap = null; focus.forget(TIMING)
        if (restoreFocus) { focus.focus(OPTIONS, 1); armHide() }
    }

    private fun applySubtitleOffset(newMs: Long) {
        offsetEditedForKey = true; offsetLoadJob?.cancel(); subtitleOffsetMs = newMs; engine?.setSubtitleOffsetMs(newMs)
        val key = engine?.tracks?.selectedTextTrack?.takeIf { it.offsetAdjustable }?.let(::offsetKeyFor) ?: return
        latestOffsetByKey[key] = newMs
        persistScope.launch { offsetWriteMutex.withLock { latestOffsetByKey[key]?.let { runCatching { subtitleOffsets.set(key, it) } } } }
    }

    private fun initialSourceListFocus(loaded: PlaybackItem): Int {
        if (failure == null || loaded.sources.size <= 1) return sourceIndex
        if (source?.stream is StreamSource.DirectHttp) return sourceIndex
        return untried(loaded, withinGroup = false).firstOrNull { it != sourceIndex } ?: sourceIndex
    }

    private fun openSourceList(highlighted: Int) {
        val loaded = item ?: return
        menu.open(
            MenuModel(
                "Source",
                loaded.sources.map { s -> MenuItem(joined(s.quality, s.dynamicRange), joined(s.audio, s.sizeLabel, s.addonName), if (s.decodesToPcm) pcmBadge(s).first else null) },
                selected = sourceIndex, focused = highlighted,
            ) { pickSource(it) },
        )
    }

    private fun pickSource(i: Int) {
        val loaded = item ?: return
        if (engine?.error != null && sourceIndex !in triedByItself) triedByItself += sourceIndex
        viewerChose = true; pictureJob?.cancel(); refreshJob?.cancel(); pendingRefresh = null
        if (i == sourceIndex && engine != null && failure == null) return
        val picked = loaded.sources.getOrNull(i)
        val direct = picked?.stream as? StreamSource.DirectHttp
        if (picked != null && direct != null && (direct.url in failedDirectUrls || (i == sourceIndex && engine?.error != null))) {
            recordFailedDirectUrl(direct.url)
            return refreshFailedDirectSource(loaded, picked, direct.url, false, carried(), paused = false)
        }
        startPickedSource(loaded, i, carried(), paused = false)
    }

    override fun onRemoteKey(key: RemoteKey): Boolean = onRemoteKey(key, repeatCount = 0, heldForMs = 0L)

    override fun onRemoteKey(key: RemoteKey, repeatCount: Int, heldForMs: Long): Boolean {
        keyHeldForMs = if (repeatCount > 0) heldForMs else 0L
        if (failure != null || item == null) {
            if (key == RemoteKey.Back) return if (menu.isOpen) { menu.close(); true } else false
            if (menu.isOpen) return focus.handle(key)
            if (key == RemoteKey.Enter && canChooseSource) item?.let { openSourceList(initialSourceListFocus(it)) }
            return true
        }
        val playing = engine?.playing == true
        val transport = when (key) { RemoteKey.PlayPause -> true; RemoteKey.Play -> !playing; RemoteKey.Pause -> playing; else -> null }
        if (castOpen && (transport != null || key == RemoteKey.FastForward || key == RemoteKey.Rewind)) closeCast()
        if (transport != null) { if (transport) togglePlay(); if (!hudVisible) wake(); return true }
        if (key == RemoteKey.FastForward || key == RemoteKey.Rewind) {
            if (!hudVisible) wake(); seekBy(if (key == RemoteKey.FastForward) SEEK_STEP_MS else -SEEK_STEP_MS); armHide(); return true
        }
        if (!hudVisible) {
            if (skipPromptVisible) {
                if (!skipPromptFocused) {
                    if (key == RemoteKey.Back) { dismissSkipPrompt(); return true }
                    skipPromptFocused = true; skipHideJob?.cancel(); return true
                }
                return when (key) { RemoteKey.Enter -> { skipSegment(); true }; RemoteKey.Back -> { dismissSkipPrompt(); true }; RemoteKey.Down -> { wake(OPTIONS); true }; else -> true }
            }
            if (key == RemoteKey.Back) return false
            wake(); return true
        }
        if (castOpen) {
            if (key == RemoteKey.Back) closeCast() else focus.handle(key)
            return true
        }
        if (timingOpen) {
            if (key == RemoteKey.Back) { closeTiming(); return true }
            if (focus.zoneId == TIMING && focus.index == 0 && (key == RemoteKey.Left || key == RemoteKey.Right)) {
                val dir = if (key == RemoteKey.Right) +1 else -1
                applySubtitleOffset(if (repeatCount > 0) SubtitleOffsetSteps.repeat(subtitleOffsetMs, dir, heldForMs) else SubtitleOffsetSteps.press(subtitleOffsetMs, dir))
                return true
            }
            return focus.handle(key)
        }
        armHide()
        if (key == RemoteKey.Back) return if (menu.isOpen) { menu.close(); true } else false
        return focus.handle(key)
    }

    fun onStop() {
        started = false; closePanelsAndRestoreFocus(); pictureJob?.cancel()
        val wasRefreshing = refreshJob?.isActive == true
        refreshJob?.cancel(); refreshJob = null
        if (!wasRefreshing) pendingRefresh = null
        val e = engine ?: return
        if (e.error != null) recordFailedDirectUrl((source?.stream as? StreamSource.DirectHttp)?.url)
        stoppedAt = carried()
        val length = e.measuredDurationMs
        endedWhileLeaving = e.hasPlayed && (e.ended || (length > 0L && e.positionMs() >= length))
        announceJob?.cancel()
        if (sessionOpen) report(PlaybackMoment.Stopped)
        e.onStop(); hudVisible = true; hideJob?.cancel()
    }

    private fun rerankAutomaticSourceIfUnplayed(loaded: PlaybackItem): PlaybackItem {
        val refreshed = withLatestOriginalLanguage(loaded).also { item = it }
        val played = everShown || engine?.hasPlayed == true
        if (!played && initialSource == null && initialSourceIndex == null && !viewerChose && triedByItself.isEmpty()) {
            sourceIndex = chooseSource(refreshed.sources, data.sourcePicks.pickFor(titleId), catalogRuntimeMs(refreshed.title, refreshed.episode), refreshed.title.originalLanguage)
                .coerceIn(0, maxOf(0, refreshed.sources.size - 1))
            if (continuesBinge) bingeGroup = refreshed.sources.getOrNull(sourceIndex)?.bingeGroup
        }
        return refreshed
    }

    fun onStart() {
        started = true
        val loaded = item ?: return
        startWhenVisible?.let { from -> startWhenVisible = null; return begin(rerankAutomaticSourceIfUnplayed(loaded), from) }
        pendingRefresh?.let { p ->
            pendingRefresh = null; stoppedAt = null
            return refreshFailedDirectSource(loaded, p.wanted, p.failedUrl, p.fromAutoFallback, p.from, paused = false)
        }
        val from = stoppedAt ?: return
        stoppedAt = null
        if (endedWhileLeaving) { endedWhileLeaving = false; if (!advancing) afterTheEnd(); return }
        if (engine?.endsOnStop == true) {
            startEngine(rerankAutomaticSourceIfUnplayed(loaded), from)
            viewerPaused = false
            if (problem == null) engine?.let(::announce)
            watchForPicture()
        }
        refresh(); ensureVisibleFocus(); armHide()
    }

    fun release() {
        released = true
        loadJob?.cancel(); loadJob = null
        hideJob?.cancel(); skipHideJob?.cancel(); skipLoadJob?.cancel(); offsetLoadJob?.cancel(); castJob?.cancel(); originalLanguageJob?.cancel()
        announceJob?.cancel(); pictureJob?.cancel(); refreshJob?.cancel(); pendingRefresh = null
        if (engine?.error != null) recordFailedDirectUrl((source?.stream as? StreamSource.DirectHttp)?.url)
        if (sessionOpen) report(PlaybackMoment.Stopped)
        engine?.release(); engine = null
    }

    private companion object {
        val VISIBLE_HUD_ZONES = setOf(TIMELINE, OPTIONS, SKIP)
    }
}

private fun joined(vararg parts: String): String = parts.filter { it.isNotBlank() }.joinToString(" · ")
