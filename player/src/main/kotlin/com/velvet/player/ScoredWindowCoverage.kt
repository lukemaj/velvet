package com.velvet.player

/**
 * A scored window passes only if it covered its whole configured duration after the video was
 * revealed. An early end of stream (or any shortfall, even 0.2 s of 90 s) is never complete.
 */
internal object ScoredWindowCoverage {
    fun isComplete(coveredMs: Long, windowSec: Int): Boolean =
        windowSec > 0 && coveredMs >= windowSec * 1_000L
}
