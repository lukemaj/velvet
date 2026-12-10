package com.velvet.tv.app

import android.content.Intent
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.SeriesInfo
import com.velvet.core.model.StreamSource
import com.velvet.core.model.TelemetryRedactor
import com.velvet.core.storage.PlaybackResumeStore
import com.velvet.feature.api.*
import com.velvet.feature.player.ControllerEngine
import com.velvet.feature.player.EngineFactory
import com.velvet.feature.player.PlaybackDeps
import com.velvet.feature.player.StreamController
import com.velvet.player.LoadControlConfig
import com.velvet.player.PlaybackRequest
import com.velvet.tv.app.data.TemporaryResumeRows
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow

/**
 * Developer-flagged full-app benchmark launch parsed from explicit ADB intent extras.
 * Stays inactive unless [EXTRA_BENCH] is true, requires an explicit [EXTRA_SERVER_URL] for
 * remote torrent fixtures (never reading saved user settings), and runs inside an isolated
 * [VelvetData] and in-memory resume table so no Stremio account, Trakt, Watch Next, or Room
 * data is modified.
 */
data class BenchmarkLaunch(
    val fixtureId: String,
    val source: StreamSource,
    val serverConfig: RemoteServerConfig?,
    val subtitlesEnabled: Boolean,
    val preferredSubtitleLanguage: String?,
    val preferredAudioMime: String?,
    val windowSec: Int,
    val tailSec: Int,
    val seekScheduleSec: List<Long>,
    val seekTargetsSec: List<Long>,
    val windowStartsAfterLastSeek: Boolean,
    val selfCheckInjectGapMs: Int,
    val telemetryEnabled: Boolean,
    val targetBufferMb: Int,
) {
    fun applyTo(base: PlaybackRequest): PlaybackRequest = base.copy(
        fixtureId = fixtureId,
        contentKey = fixtureId,
        source = source,
        serverConfig = serverConfig,
        subtitlesEnabled = subtitlesEnabled,
        preferredSubtitleLanguage = preferredSubtitleLanguage,
        preferredAudioMime = preferredAudioMime,
        windowSec = windowSec,
        tailSec = tailSec,
        seekScheduleSec = seekScheduleSec,
        seekTargetsSec = seekTargetsSec,
        windowStartsAfterLastSeek = windowStartsAfterLastSeek,
        selfCheckInjectGapMs = selfCheckInjectGapMs,
        resumeFromSaved = false,
        telemetryEnabled = telemetryEnabled,
        loadControlConfig = if (targetBufferMb > 0) LoadControlConfig(targetBufferBytes = targetBufferMb * 1024 * 1024) else LoadControlConfig(),
        trackPreferences = null,
        titleTrackMemory = null,
        originalLanguage = null,
    )

    fun data(): VelvetData {
        val title = Title(id = fixtureId, name = fixtureId, kind = TitleKind.Movie)
        val option = SourceOption(
            id = fixtureId,
            quality = "",
            dynamicRange = "",
            audio = "",
            sizeBytes = null,
            addonName = "Benchmark",
            stream = source,
        )
        val item = PlaybackItem(
            title = title,
            episode = null,
            durationMs = 0L,
            startPositionMs = 0L,
            sources = listOf(option),
            audioTracks = emptyList(),
            subtitleTracks = emptyList(),
            skipSegments = emptyList(),
        )
        val emptyWatch = object : WatchStateRepository {
            override val watchlist: StateFlow<Set<String>> = MutableStateFlow(emptySet())
            override val watched: StateFlow<Set<String>> = MutableStateFlow(emptySet())
            override suspend fun setOnWatchlist(titleId: String, on: Boolean) = WriteOutcome.Refused
            override suspend fun setWatched(titleId: String, watched: Boolean) = WriteOutcome.Refused
        }
        val emptyHome = object : HomeRepository {
            override val featured: Flow<List<Title>> = emptyFlow()
            override fun rows(section: Section): Flow<List<HomeRow>> = emptyFlow()
        }
        val titles = object : TitleRepository {
            override suspend fun details(titleId: String): TitleDetails? = null
            override suspend fun episodes(titleId: String, season: Int): List<Episode> = emptyList()
            override suspend fun sources(titleId: String, season: Int?, episode: Int?): List<SourceOption> = listOf(option)
            override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem = item
            override fun watch(titleId: String): Flow<TitleWatch> = emptyFlow()
        }
        val emptySearch = object : SearchRepository {
            override suspend fun trending(): SearchResults = SearchResults("", emptyList(), emptyList())
            override suspend fun search(query: String): SearchResults = SearchResults(query, emptyList(), emptyList())
        }
        return VelvetData(
            home = emptyHome,
            watchState = emptyWatch,
            titles = titles,
            search = emptySearch,
            playback = PlaybackReporter { },
        )
    }

    fun engineFactory(
        baseDeps: PlaybackDeps,
        controllers: ((PlaybackResumeStore) -> StreamController)? = null,
    ): EngineFactory {
        val isolatedDeps = PlaybackDeps(
            context = baseDeps.context,
            resumeRows = { TemporaryResumeRows() },
            serverConfig = { serverConfig },
            background = baseDeps.background,
        )
        return EngineFactory { titleKey, stream, item, from, _, scope ->
            val engineStream = stream ?: source
            if (controllers != null) {
                ControllerEngine(
                    deps = isolatedDeps,
                    titleKey = titleKey,
                    stream = engineStream,
                    fallbackDurationMs = item.durationMs,
                    subtitlesEnabled = subtitlesEnabled,
                    scope = scope,
                    start = from,
                    controllers = controllers,
                    requestOverrides = ::applyTo,
                )
            } else {
                ControllerEngine(
                    deps = isolatedDeps,
                    titleKey = titleKey,
                    stream = engineStream,
                    fallbackDurationMs = item.durationMs,
                    subtitlesEnabled = subtitlesEnabled,
                    scope = scope,
                    start = from,
                    requestOverrides = ::applyTo,
                )
            }
        }
    }

    companion object {
        const val EXTRA_BENCH = "velvet.bench"
        const val EXTRA_SERVER_URL = "server_url"
        const val EXTRA_SOURCE_TYPE = "source_type"
        const val EXTRA_STREAM_URL = "stream_url"
        const val EXTRA_INFO_HASH = "info_hash"
        const val EXTRA_FILE_IDX = "file_idx"
        const val EXTRA_SOURCES = "sources"
        const val EXTRA_SEASON = "season"
        const val EXTRA_EPISODE = "episode"
        const val EXTRA_FIXTURE_ID = "fixture_id"
        const val EXTRA_SUBTITLES_ENABLED = "subtitles_enabled"
        const val EXTRA_SUBTITLE_LANG = "subtitle_lang"
        const val EXTRA_PREFERRED_AUDIO_MIME = "preferred_audio_mime"
        const val EXTRA_WINDOW_SEC = "window_sec"
        const val EXTRA_TAIL_SEC = "tail_sec"
        const val EXTRA_SEEK_SCHEDULE_SEC = "seek_schedule_sec"
        const val EXTRA_SEEK_TARGETS_SEC = "seek_targets_sec"
        const val EXTRA_WINDOW_AFTER_LAST_SEEK = "window_after_last_seek"
        const val EXTRA_SELF_CHECK_INJECT_GAP_MS = "self_check_inject_gap_ms"
        const val EXTRA_TELEMETRY_ENABLED = "telemetry_enabled"
        const val EXTRA_TARGET_BUFFER_MB = "target_buffer_mb"

        fun parse(intent: Intent?): BenchmarkLaunch? {
            if (intent == null) return null
            if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return null
            val extras = intent.extras ?: return null
            if (!extras.getBoolean(EXTRA_BENCH, false)) return null

            val rawServer = extras.getString(EXTRA_SERVER_URL)?.trim()
            val serverConfig = if (!rawServer.isNullOrEmpty()) {
                RemoteServerConfig.parse(rawServer).getOrNull() ?: return null
            } else {
                null
            }

            val sourceType = extras.getString(EXTRA_SOURCE_TYPE)?.lowercase()
            val infoHash = extras.getString(EXTRA_INFO_HASH)?.trim()
            val streamUrl = extras.getString(EXTRA_STREAM_URL)?.trim()
            val source: StreamSource = when {
                sourceType == "remote_torrent" || (!infoHash.isNullOrEmpty() && streamUrl.isNullOrEmpty()) -> {
                    if (infoHash.isNullOrEmpty() || serverConfig == null) return null
                    val fileIdx = extras.getInt(EXTRA_FILE_IDX, -1).takeIf { it >= 0 }
                    val sources = extras.getString(EXTRA_SOURCES).orEmpty()
                        .split(",")
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                    val season = extras.getInt(EXTRA_SEASON, -1).takeIf { it >= 0 }
                    val episode = extras.getInt(EXTRA_EPISODE, -1).takeIf { it >= 0 }
                    val seriesInfo = if (season != null || episode != null) SeriesInfo(season, episode) else null
                    StreamSource.RemoteTorrent(infoHash = infoHash, fileIdx = fileIdx, sources = sources, seriesInfo = seriesInfo)
                }
                !streamUrl.isNullOrEmpty() -> runCatching { StreamSource.DirectHttp(url = streamUrl) }.getOrNull() ?: return null
                else -> return null
            }

            val fixtureId = TelemetryRedactor.sanitizeFixtureId(extras.getString(EXTRA_FIXTURE_ID) ?: "bench_run")
            return BenchmarkLaunch(
                fixtureId = fixtureId,
                source = source,
                serverConfig = serverConfig,
                subtitlesEnabled = extras.getBoolean(EXTRA_SUBTITLES_ENABLED, false),
                preferredSubtitleLanguage = extras.getString(EXTRA_SUBTITLE_LANG),
                preferredAudioMime = extras.getString(EXTRA_PREFERRED_AUDIO_MIME),
                windowSec = extras.getInt(EXTRA_WINDOW_SEC, 0).coerceAtLeast(0),
                tailSec = extras.getInt(EXTRA_TAIL_SEC, 10).coerceAtLeast(0),
                seekScheduleSec = parseLongCsv(extras.getString(EXTRA_SEEK_SCHEDULE_SEC)),
                seekTargetsSec = parseLongCsv(extras.getString(EXTRA_SEEK_TARGETS_SEC)),
                windowStartsAfterLastSeek = extras.getBoolean(EXTRA_WINDOW_AFTER_LAST_SEEK, false),
                selfCheckInjectGapMs = extras.getInt(EXTRA_SELF_CHECK_INJECT_GAP_MS, 0).coerceAtLeast(0),
                telemetryEnabled = extras.getBoolean(EXTRA_TELEMETRY_ENABLED, true),
                targetBufferMb = extras.getInt(EXTRA_TARGET_BUFFER_MB, 0).coerceAtLeast(0),
            )
        }

        private fun parseLongCsv(raw: String?): List<Long> =
            raw.orEmpty().split(",").mapNotNull { it.trim().toLongOrNull() }.filter { it >= 0L }
    }
}
