package com.velvet.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regression tests for review round 3 (PR #14). */
class Round3FixesTest {
    private val ms = 1_000_000L

    @Test
    fun dropsAfterTheRevealCountWhenTheCoveredFrameCallbackArrivesLate() {
        val t = EligibleIntervalMetricsTracker()
        t.setAwaitingReveal(true)
        // Reveal at 1_700 ms with counters (0, 0); the covered first frame's callback is still in flight.
        t.onVideoRevealed(1_700 * ms, countersRendered = 0, countersDropped = 0)
        // Two frames are dropped after the reveal; the late callback carries counters (2, 2).
        t.onFrameRenderedWithClock(1_550 * ms, 1_760 * ms, 1_760L, 2, 2)
        t.onFrameRenderedWithClock(1_742 * ms, 1_854 * ms, 1_854L, 3, 2)
        t.onScoredWindowClosed(1_800 * ms, countersRendered = 4, countersDropped = 2)
        t.onFrameRenderedWithClock(1_826 * ms, 1_938 * ms, 1_938L, 4, 2)

        val snap = t.snapshot()
        assertEquals(2L, snap.eligibleDroppedFrames)
        assertEquals(4L, snap.eligibleRenderedFrames)
    }

    @Test
    fun videoIsVisibleAtTheRevealOnlyIfAFrameWasAlreadyRendered() {
        // Frame rendered while covered: visible when the cover comes off.
        assertEquals(1_700 * ms, VideoVisibleClock.visibleAtNs(revealNs = 1_700 * ms, firstRenderNs = 1_550 * ms))
        // Audio playout (and the reveal) came first: the screen is black until the first frame.
        assertEquals(1_950 * ms, VideoVisibleClock.visibleAtNs(revealNs = 1_700 * ms, firstRenderNs = 1_950 * ms))
    }

    @Test
    fun pcmRetryCoversVideoAgainAndExcludesTheRestartOnce() {
        val gate = StartupVideoGate()
        gate.onFrameRendered()
        gate.onAudioPositionAdvancing()
        assertTrue(gate.revealed)
        val tracker = EligibleIntervalMetricsTracker()
        tracker.onFrameRendered(1_000 * ms, 1_000L, 1, 0)
        assertTrue(tracker.isEligible())
        var covers = 0
        val rebuilds = mutableListOf<Long>()
        val retry = OneShotPcmRetry(gate, { tracker }, { covers++ }, { rebuilds += it })

        assertTrue(retry.onAudioSinkFailure(42_000L, 2_000 * ms, 2_000L, 1L to 0L))
        assertFalse("video must be covered until audio restarts", gate.revealed)
        assertTrue("restart is excluded like a track switch", tracker.isExcluded())
        assertEquals(1, covers)
        assertEquals(listOf(42_000L), rebuilds)
        assertEquals(StartupVideoGate.Reason.AUDIO_PLAYOUT_STARTED, gate.onAudioPositionAdvancing())

        assertFalse("only one retry", retry.onAudioSinkFailure(50_000L, 3_000 * ms, 3_000L, 2L to 0L))
        assertEquals(listOf(42_000L), rebuilds)
    }
}
