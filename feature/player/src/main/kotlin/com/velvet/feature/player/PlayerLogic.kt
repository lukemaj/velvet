package com.velvet.feature.player

import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.StreamSource
import com.velvet.feature.api.SkipSegment
import com.velvet.feature.api.SourceOption
import com.velvet.feature.api.sourceFingerprint
import java.security.MessageDigest
import kotlin.math.abs

/** The skip segment playing at [positionMs], if any. */
fun activeSegment(positionMs: Long, segments: List<SkipSegment>): SkipSegment? =
    segments.firstOrNull { positionMs >= it.startMs && positionMs < it.endMs }

const val HIDDEN_POLL_MS = 3_000L
const val HIDDEN_POLL_NEAR_SEGMENT_MS = 500L
private const val NEAR_MS = 5_000L

/**
 * How long a hidden HUD waits before it looks at the position again: three
 * seconds, tightening to half a second within five seconds of a skip
 * segment's start or end so the skip action appears on time.
 */
fun hiddenPollDelayMs(positionMs: Long, segments: List<SkipSegment>): Long {
    val near = segments.any { abs(positionMs - it.startMs) <= NEAR_MS || abs(positionMs - it.endMs) <= NEAR_MS }
    return if (near) HIDDEN_POLL_NEAR_SEGMENT_MS else HIDDEN_POLL_MS
}

/**
 * A place playback was left, and when. [measuredMs] is the length of that
 * same video as it was measured when the place was saved; zero when none was.
 * It is never a catalog's runtime, which can be off by a quarter of an hour.
 */
data class SavedPosition(
    val positionMs: Long,
    val updatedAtMs: Long,
    val measuredMs: Long = 0L,
    /**
     * The viewer jumped here in the play that is loading. It is not a record of
     * where something was left: it is where they asked to be, and is taken as it
     * is, two seconds in included.
     */
    val byViewer: Boolean = false,
)

/**
 * Where a play that is being opened starts. Two records may exist: the one
 * this TV kept for this exact source, and the account's. The newer one wins,
 * so watching further on another device is not undone by an old local record.
 * A position in the first five seconds is not a resume point, and neither is
 * one in the last five seconds of the length measured with that record: such
 * a play starts from the beginning. A record with no measured length has no
 * known end to be near.
 *
 * This is for opening a play only. An engine that continues one, after a
 * source switch, a retry, or the app coming back, starts where the play is.
 */
fun startPosition(local: SavedPosition?, requested: SavedPosition?): Long {
    val chosen = newerRecord(local, requested) ?: return 0L
    val worthResuming = chosen.positionMs >= 5_000L && (chosen.measuredMs <= 0L || chosen.positionMs < chosen.measuredMs - 5_000L)
    return if (worthResuming) chosen.positionMs else 0L
}

/** Of this TV's record and the account's, the one saved later. */
fun newerRecord(local: SavedPosition?, requested: SavedPosition?): SavedPosition? = listOfNotNull(local, requested).maxByOrNull { it.updatedAtMs }

/** How an engine is to start: by opening a play, or by carrying one on. */
sealed interface EngineStart {
    val positionMs: Long

    /** A play opens. The engine may find a newer place this TV holds, and starts over a title that was at its end. */
    data class Opening(val saved: SavedPosition) : EngineStart {
        override val positionMs: Long get() = saved.positionMs
    }

    /** The play is already under way: the engine starts exactly at [positionMs], which is where the play is. */
    data class Continuing(override val positionMs: Long) : EngineStart
}

/**
 * The key a resume record is stored under: title, the exact source and the
 * streaming server. A record found under it was made from the same source
 * through the same server. It names no account: this TV holds one account's
 * records at a time, and all of them are wiped when the account changes.
 */
fun resumeKey(titleKey: String, source: StreamSource, server: RemoteServerConfig?): String =
    listOf(titleKey, sourceFingerprint(source), shortHash(server?.baseUrl.orEmpty())).joinToString("|")

private fun shortHash(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).take(8).joinToString("") { "%02x".format(it) }

/**
 * Where a replacement engine starts: after a source switch, or when the app
 * comes back. An engine that has shown a picture knows where the viewer is.
 * One that never started (a dead source, a stream still loading) knows
 * nothing, so the position the title was opened with still stands, with its
 * own time, and is not mistaken for a fresh one.
 */
fun carriedPosition(enginePositionMs: Long?, engineHasPlayed: Boolean, opened: SavedPosition, nowMs: Long): SavedPosition =
    if (enginePositionMs != null && engineHasPlayed) SavedPosition(enginePositionMs, nowMs) else opened

/**
 * What a resume record may keep about its source: enough to tell what kind it
 * was, never an address, request headers or tracker list that could be reused.
 */
fun withoutCredentials(source: StreamSource): StreamSource = when (source) {
    is StreamSource.DirectHttp -> StreamSource.DirectHttp(url = "https://resume.invalid/")
    is StreamSource.RemoteTorrent -> StreamSource.RemoteTorrent(infoHash = source.infoHash, fileIdx = source.fileIdx, seriesInfo = source.seriesInfo)
}

/**
 * The controller only offers "toggle". This says when to send one: only once
 * the player is ready, and only when what the viewer wants differs from what
 * the player is doing. While a stream is still loading nothing is sent, so a
 * Pause pressed then can never turn into a play.
 */
fun needsToggle(ready: Boolean, wantPlaying: Boolean, actuallyPlaying: Boolean): Boolean = ready && wantPlaying != actuallyPlaying

/** "2:14", "1:02:05". */
fun clock(ms: Long): String {
    val sec = (ms.coerceAtLeast(0L) + 500L) / 1000L
    val h = sec / 3600
    val m = (sec / 60) % 60
    val s = (sec % 60).toString().padStart(2, '0')
    return if (h > 0) "$h:${m.toString().padStart(2, '0')}:$s" else "$m:$s"
}

/** The amber badge text when the TV decodes audio itself: "PCM 7.1" and why. */
fun pcmBadge(source: SourceOption): Pair<String, String> {
    val layout = Regex("\\d\\.\\d").find(source.audio)?.value
    val codec = source.audio.substringBefore(' ')
    return (if (layout != null) "PCM $layout" else "PCM") to "$codec decoded on TV"
}

/** The status the controller sets in `Player.Listener.onRenderedFirstFrame`, and nowhere else. */
const val FIRST_FRAME_STATUS = "PLAYING"
