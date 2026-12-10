package com.velvet.core.model.subtitles

/** Subtitle offset stepper: 100 ms per press, accelerating 3x..6x on hold, snapped to 100 ms grid. */
object SubtitleOffsetSteps {
    const val STEP_MS = 100L

    fun press(currentMs: Long, direction: Int): Long = snap(currentMs + sign(direction) * STEP_MS, direction)

    fun repeat(currentMs: Long, direction: Int, heldForMs: Long): Long {
        val multiplier = minOf(heldForMs.coerceAtLeast(0) / 1000 + 3, 6)
        return snap(currentMs + sign(direction) * STEP_MS * multiplier, direction)
    }

    private fun sign(direction: Int): Long = if (direction >= 0) 1L else -1L

    private fun snap(valueMs: Long, direction: Int): Long =
        if (direction >= 0) Math.floorDiv(valueMs, STEP_MS) * STEP_MS else -Math.floorDiv(-valueMs, STEP_MS) * STEP_MS
}
