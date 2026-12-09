package com.velvet.player

import com.velvet.core.model.FreezeKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regression tests for review round 2 (PR #14) scoring findings. */
class Round2ScoringTest {
    private val ms = 1_000_000L

    private fun EligibleIntervalMetricsTracker.frame(renderMs: Long, deliveredMs: Long, rendered: Long, dropped: Long) =
        onFrameRenderedWithClock(renderMs * ms, deliveredMs * ms, deliveredMs, rendered, dropped)

    @Test
    fun lateCallbackForAFrameRenderedBeforeReadyDoesNotStartTheSeekCooldown() {
        val t = EligibleIntervalMetricsTracker()
        t.frame(1_000L, 1_112L, 1, 0)
        t.onSeekOrTrackSwitchStarted(1_200 * ms, 1_200L, 1, 0, recordSeekLatency = true)
        t.onPlayerReady(6_000 * ms)
        // Rendered at 5_860 ms (before READY), delivered 140 ms later.
        t.frame(5_860L, 6_000L, 2, 0)
        assertEquals(null, t.pendingCooldownEndNs())
        // The first frame rendered after READY starts the cooldown.
        t.frame(6_100L, 6_212L, 3, 0)
        assertEquals(8_100 * ms, t.pendingCooldownEndNs())
    }

    @Test
    fun dropsAfterTheBoundaryCountWhenTheBoundaryTimerFiresEarly() {
        val t = EligibleIntervalMetricsTracker()
        t.frame(1_000L, 1_112L, 1, 0)
        t.onSeekOrTrackSwitchStarted(1_200 * ms, 1_200L, 1, 0, recordSeekLatency = true)
        t.onPlayerReady(6_000 * ms)
        t.frame(6_100L, 6_212L, 10, 30)
        // Boundary timer fires 0.5 ms early: it must not open, but its counters are the boundary sample.
        t.onCooldownBoundaryReached(8_100 * ms - 500_000L, countersRendered = 55, countersDropped = 30)
        assertFalse(t.isEligible())
        // Two frames are dropped right after the boundary; the next callback carries counters (60, 32).
        t.frame(8_142L, 8_254L, 60, 32)
        assertTrue(t.isEligible())
        t.frame(8_184L, 8_296L, 61, 32)
        t.onScoredWindowClosed(8_200 * ms, countersRendered = 61, countersDropped = 32)
        t.frame(8_226L, 8_338L, 62, 32)

        val snap = t.snapshot()
        assertEquals(2L, snap.eligibleDroppedFrames)
        assertEquals(6L, snap.eligibleRenderedFrames)
    }

    @Test
    fun snapshotReportsAPendingEndEdgeWithoutFinalizingIt() {
        val t = EligibleIntervalMetricsTracker()
        // Smooth 42 ms cadence, callbacks delivered 120 ms late.
        var render = 1_000L
        repeat(10) { i ->
            t.frame(render, render + 120L, 1L + i, 0)
            render += 42L
        }
        val lastDelivered = render - 42L // 1_378 ms
        // Window closes at 1_540 ms: 162 ms after the last delivered frame (>= 150 ms after lag),
        // but frames rendered at 1_420, 1_462, 1_504 ms are still in flight.
        t.onScoredWindowClosed((lastDelivered + 162L) * ms, countersRendered = 13, countersDropped = 0)
        val provisional = t.snapshot()
        assertEquals(1, provisional.freezeCount)
        assertEquals(FreezeKind.INTERVAL_END_EDGE, provisional.freezes[0].kind)

        t.frame(1_420L, 1_540L, 11, 0)
        t.frame(1_462L, 1_582L, 12, 0)
        t.frame(1_504L, 1_624L, 13, 0)
        t.frame(1_546L, 1_666L, 14, 0) // first frame after the boundary finalizes it
        val final = t.snapshot()
        assertEquals(0, final.freezeCount)
    }

    @Test
    fun revealBeforeTheFirstCallbackStartsScoringAtTheReveal() {
        val t = EligibleIntervalMetricsTracker()
        t.setAwaitingReveal(true)
        // Audio playout starts and the cover is removed at 1_700 ms; the first frame (rendered
        // 1_550 ms) is only delivered at 1_750 ms.
        t.onVideoRevealed(1_700 * ms, countersRendered = 0, countersDropped = 0)
        t.frame(1_550L, 1_750L, 1, 0)
        // Motion starts 42 ms after the reveal: no freeze (not 192 ms from the render time).
        t.frame(1_742L, 1_854L, 2, 0)
        t.frame(1_784L, 1_896L, 3, 0)
        t.onScoredWindowClosed(1_800 * ms, countersRendered = 3, countersDropped = 0)
        t.frame(1_826L, 1_938L, 4, 0)

        assertEquals(0, t.snapshot().freezeCount)
    }

    @Test
    fun revealWhilePausedDoesNotOpenScoring() {
        val t = EligibleIntervalMetricsTracker()
        t.setAwaitingReveal(true)
        t.frame(1_000L, 1_112L, 1, 0)
        t.onPausedOrStopped(1_200 * ms, 1, 0)
        t.onVideoRevealed(4_000 * ms, countersRendered = 1, countersDropped = 0)
        assertFalse(t.isEligible())

        // Resume behaves like a seek: first frame after resume + 2 s cooldown.
        t.onResumed(10_000 * ms)
        t.frame(10_050L, 10_162L, 2, 0)
        assertEquals(12_050 * ms, t.pendingCooldownEndNs())
        assertEquals(0, t.snapshot().freezeCount)
    }

    @Test
    fun aRestartTreatedAsATrackSwitchExcludesItsStartupHold() {
        // PCM one-shot retry rebuilds the player mid-run; its new startup hold must not be
        // scored while the rebuilt player waits for audio.
        val t = EligibleIntervalMetricsTracker()
        t.frame(1_000L, 1_112L, 1, 0)
        t.frame(1_042L, 1_154L, 2, 0)
        t.onSeekOrTrackSwitchStarted(1_060 * ms, 1_060L, 2, 0, recordSeekLatency = false)
        t.onPlayerReady(2_000 * ms)
        t.frame(2_100L, 2_212L, 1, 0) // first frame of the rebuilt player
        t.frame(2_800L, 2_912L, 2, 0) // 700 ms hold inside the cooldown
        t.onScoredWindowClosed(2_900 * ms, 2, 0)
        assertEquals(0, t.snapshot().freezeCount)
    }
}
