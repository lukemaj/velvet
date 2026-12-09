package com.velvet.player

/** A scored window passes only if it actually covered its configured duration. */
internal object ScoredWindowCoverage {
    /** Timer jitter allowed between the window start and its close. */
    private const val TOLERANCE_MS = 250L

    fun isComplete(coveredMs: Long, windowSec: Int): Boolean =
        windowSec > 0 && coveredMs >= windowSec * 1_000L - TOLERANCE_MS
}
