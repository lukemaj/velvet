package com.velvet.feature.player

import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.StreamSource
import com.velvet.feature.api.SkipSegment
import com.velvet.feature.api.SourceOption
import com.velvet.feature.api.sourceFingerprint
import java.security.MessageDigest
import kotlin.math.abs

fun activeSegment(positionMs: Long, segments: List<SkipSegment>): SkipSegment? =
    segments.firstOrNull { positionMs >= it.startMs && positionMs < it.endMs }

const val HIDDEN_POLL_MS = 3_000L
const val HIDDEN_POLL_NEAR_SEGMENT_MS = 500L
private const val NEAR_MS = 5_000L
private val AUDIO_LAYOUT = Regex("\\d\\.\\d")

/** 3 s normally, tightening to 500 ms within 5 s of any skip segment boundary. */
fun hiddenPollDelayMs(positionMs: Long, segments: List<SkipSegment>): Long =
    if (segments.any { abs(positionMs - it.startMs) <= NEAR_MS || abs(positionMs - it.endMs) <= NEAR_MS }) {
        HIDDEN_POLL_NEAR_SEGMENT_MS
    } else {
        HIDDEN_POLL_MS
    }

data class SavedPosition(
    val positionMs: Long,
    val updatedAtMs: Long,
    val measuredMs: Long = 0L,
    val byViewer: Boolean = false,
)

/** Newer of local vs account record; ignores first/last 5 s (against measured length only). */
fun startPosition(local: SavedPosition?, requested: SavedPosition?): Long {
    val chosen = newerRecord(local, requested) ?: return 0L
    val worthResuming = chosen.positionMs >= 5_000L && (chosen.measuredMs <= 0L || chosen.positionMs < chosen.measuredMs - 5_000L)
    return if (worthResuming) chosen.positionMs else 0L
}

fun newerRecord(local: SavedPosition?, requested: SavedPosition?): SavedPosition? =
    listOfNotNull(local, requested).maxByOrNull { it.updatedAtMs }

sealed interface EngineStart {
    val positionMs: Long

    data class Opening(val saved: SavedPosition) : EngineStart {
        override val positionMs: Long get() = saved.positionMs
    }

    data class Continuing(override val positionMs: Long) : EngineStart
}

fun resumeKey(titleKey: String, source: StreamSource, server: RemoteServerConfig?): String =
    listOf(titleKey, sourceFingerprint(source), shortHash(server?.baseUrl.orEmpty())).joinToString("|")

private fun shortHash(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).take(8).joinToString("") { "%02x".format(it) }

fun carriedPosition(enginePositionMs: Long?, engineHasPlayed: Boolean, opened: SavedPosition, nowMs: Long): SavedPosition =
    if (enginePositionMs != null && engineHasPlayed) SavedPosition(enginePositionMs, nowMs) else opened

fun withoutCredentials(source: StreamSource): StreamSource = when (source) {
    is StreamSource.DirectHttp -> StreamSource.DirectHttp(url = "https://resume.invalid/")
    is StreamSource.RemoteTorrent -> StreamSource.RemoteTorrent(infoHash = source.infoHash, fileIdx = source.fileIdx, seriesInfo = source.seriesInfo)
}

fun needsToggle(ready: Boolean, wantPlaying: Boolean, actuallyPlaying: Boolean): Boolean = ready && wantPlaying != actuallyPlaying

fun clock(ms: Long): String {
    val sec = (ms.coerceAtLeast(0L) + 500L) / 1000L
    val h = sec / 3600
    val m = (sec / 60) % 60
    val s = (sec % 60).toString().padStart(2, '0')
    return if (h > 0) "$h:${m.toString().padStart(2, '0')}:$s" else "$m:$s"
}

fun pcmBadge(source: SourceOption): Pair<String, String> {
    val layout = AUDIO_LAYOUT.find(source.audio)?.value
    val codec = source.audio.substringBefore(' ')
    return (if (layout != null) "PCM $layout" else "PCM") to "$codec decoded on TV"
}
