package com.velvet.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BenchEvidenceTest {

    @Test
    fun endOfStreamBeforeTheConfiguredWindowIsNotAComplete() {
        assertFalse(ScoredWindowCoverage.isComplete(coveredMs = 41_000L, windowSec = 90))
        assertFalse(ScoredWindowCoverage.isComplete(coveredMs = -1L, windowSec = 90))
        assertTrue(ScoredWindowCoverage.isComplete(coveredMs = 90_002L, windowSec = 90))
        // Any shortfall fails: 89.8 s of a 90 s window is not complete.
        assertFalse(ScoredWindowCoverage.isComplete(coveredMs = 89_800L, windowSec = 90))
        assertTrue(ScoredWindowCoverage.isComplete(coveredMs = 90_000L, windowSec = 90))
    }

    @Test
    fun opensAreAttributedToEachSeekSoMoreThanOneGetPerSeekIsVisible() {
        val excluded = booleanArrayOf(false)
        val listener = RedactedTransferListener(isExcludedWindow = { excluded[0] })
        listener.recordOpen(excluded = false, position = 0L) // startup open, before any seek
        listener.onSeekOrSwitchStarted()
        listener.recordOpen(excluded = true, position = 1_000L)
        listener.onSeekOrSwitchStarted()
        listener.recordOpen(excluded = true, position = 9_000L)
        listener.recordOpen(excluded = true, position = 9_500L) // second GET for the same seek
        listener.recordOpen(excluded = false, position = 12_000L) // steady open, not a seek open

        assertEquals(listOf(1, 2), listener.opensPerSeek())
        assertEquals(3, listener.snapshot().excludedOpens)
        assertEquals(2, listener.snapshot().steadyStateOpens)
    }
}
