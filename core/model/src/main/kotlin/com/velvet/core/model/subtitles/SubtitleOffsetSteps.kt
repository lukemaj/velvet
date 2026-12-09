package com.velvet.core.model.subtitles

/**
 * How the remote changes the subtitle offset, matching Stremio's player (behaviour of stremio-web
 * `src/routes/Player/subtitleDelay.ts` and the delay `Stepper` @24404416; no code reused): one press
 * moves 100 ms; a held key, once it repeats, moves 3 steps per repeat, one more for each full second
 * held, at most 6. The result snaps to a multiple of 100 ms in the direction of travel, so a value
 * that is off the grid lands on it. Positive offsets show subtitles later. There is no limit, as in
 * Stremio.
 */
object SubtitleOffsetSteps {
    const val STEP_MS = 100L

    /** One press of left or right: [direction] is +1 (later) or -1 (earlier). */
    fun press(currentMs: Long, direction: Int): Long = snap(currentMs + sign(direction) * STEP_MS, direction)

    /** A key repeat while held for [heldForMs] since it went down. */
    fun repeat(currentMs: Long, direction: Int, heldForMs: Long): Long {
        val multiplier = minOf(heldForMs.coerceAtLeast(0) / 1000 + 3, 6)
        return snap(currentMs + sign(direction) * STEP_MS * multiplier, direction)
    }

    private fun sign(direction: Int): Long = if (direction >= 0) 1L else -1L

    private fun snap(valueMs: Long, direction: Int): Long =
        if (direction >= 0) Math.floorDiv(valueMs, STEP_MS) * STEP_MS else -Math.floorDiv(-valueMs, STEP_MS) * STEP_MS
}
