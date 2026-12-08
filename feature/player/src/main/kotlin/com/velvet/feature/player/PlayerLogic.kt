package com.velvet.feature.player

import com.velvet.feature.api.SkipSegment
import com.velvet.feature.api.SourceOption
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
 * Where to jump once a real stream is ready. The controller resumes from its
 * own store on this TV. When that store had nothing, playback starts at the
 * beginning, and the position the account knows (from another device) wins.
 * Null means stay where playback is.
 */
fun resumeTarget(localPositionMs: Long, accountPositionMs: Long, durationMs: Long): Long? {
    val startedFromTheBeginning = localPositionMs < 5_000L
    val worthResuming = accountPositionMs >= 5_000L && (durationMs <= 0L || accountPositionMs < durationMs - 5_000L)
    return if (startedFromTheBeginning && worthResuming) accountPositionMs else null
}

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
