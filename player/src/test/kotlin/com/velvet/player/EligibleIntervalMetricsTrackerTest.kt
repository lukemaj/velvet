package com.velvet.player

import com.velvet.core.model.FreezeKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EligibleIntervalMetricsTrackerTest {
    private val ms = 1_000_000L

    @Test
    fun detectsInterFrameStartEdgeAndEndEdgeFreezesOverEligibleIntervals() {
        val tracker = EligibleIntervalMetricsTracker()

        // Pre-STATE_READY poster frame during startup buffering is excluded.
        tracker.onFrameRendered(200 * ms, 200L, countersRendered = 1, countersDropped = 0)
        tracker.onPlayerReady(980 * ms)

        // First frame after STATE_READY starts 2s settle cooldown (1000ms -> 3000ms), recording startup Frame 0->1 gap.
        tracker.onFrameRendered(1_000 * ms, 1_000L, countersRendered = 2, countersDropped = 0)
        tracker.onFrameRendered(1_230 * ms, 1_230L, countersRendered = 3, countersDropped = 0)
        tracker.onCooldownBoundaryReached(3_000 * ms, countersRendered = 50, countersDropped = 0)

        // Normal 41.7ms frame step inside eligible interval -> no freeze.
        tracker.onFrameRendered(3_042 * ms, 3_042L, countersRendered = 51, countersDropped = 0)
        // 200ms inter-frame stall -> INTER_FRAME freeze.
        tracker.onFrameRendered(3_242 * ms, 3_242L, countersRendered = 52, countersDropped = 1)
        // Close window 180ms after last frame -> INTERVAL_END_EDGE freeze.
        tracker.onScoredWindowClosed(3_422 * ms, countersRendered = 52, countersDropped = 1)

        val snap = tracker.snapshot()
        assertEquals(230.0, snap.startupTransitionGapMs, 0.1)
        assertEquals(2, snap.freezeCount)
        assertEquals(FreezeKind.INTER_FRAME, snap.freezes[0].kind)
        assertEquals(200.0, snap.freezes[0].durationMs, 0.1)
        assertEquals(FreezeKind.INTERVAL_END_EDGE, snap.freezes[1].kind)
        assertEquals(180.0, snap.freezes[1].durationMs, 0.1)
        assertEquals(2L, snap.eligibleRenderedFrames)
        assertEquals(1L, snap.eligibleDroppedFrames)
        assertEquals(33.333, snap.eligibleDropRatePct, 0.01)
    }

    @Test
    fun eventAnchoredSeekExclusionIgnoresDropsDuringSeekAndEnforces2sPostReadyCooldown() {
        val tracker = EligibleIntervalMetricsTracker()

        tracker.onPlayerReady(980 * ms)
        tracker.onFrameRendered(1_000 * ms, 1_000L, countersRendered = 1, countersDropped = 0)
        tracker.onCooldownBoundaryReached(3_000 * ms, countersRendered = 1, countersDropped = 0)
        // Steady eligible segment: 10 frames rendered over 40ms step, 0 dropped.
        tracker.onFrameRendered(3_040 * ms, 3_040L, countersRendered = 11, countersDropped = 0)

        // Seek starts right after last frame (no end-edge freeze).
        tracker.onSeekOrTrackSwitchStarted(
            nowNs = 3_060 * ms,
            nowMonoMs = 3_060L,
            countersRendered = 11,
            countersDropped = 0,
            recordSeekLatency = true,
        )
        assertTrue(tracker.isExcluded())

        // Stale frame and drops during slow seek (3 seconds later) must NOT count.
        tracker.onFrameRendered(5_000 * ms, 5_000L, countersRendered = 12, countersDropped = 25)
        tracker.onPlayerReady(6_000 * ms)
        // First frame after STATE_READY at 6_100 ms -> records seek latency = 3040ms, starts 2s cooldown to 8_100ms.
        tracker.onFrameRendered(6_100 * ms, 6_100L, countersRendered = 13, countersDropped = 25)
        assertTrue(tracker.isExcluded())

        // Frame during cooldown (7_500ms, 1400ms gap) is excluded.
        tracker.onFrameRendered(7_500 * ms, 7_500L, countersRendered = 40, countersDropped = 30)
        assertTrue(tracker.isExcluded())

        // Cooldown ends at 8_100ms.
        tracker.onCooldownBoundaryReached(8_100 * ms, countersRendered = 55, countersDropped = 30)
        assertTrue(tracker.isEligible())

        // First frame in new eligible interval arrives 210ms late -> INTERVAL_START_EDGE freeze!
        tracker.onFrameRendered(8_310 * ms, 8_310L, countersRendered = 56, countersDropped = 30)
        tracker.onFrameRendered(8_350 * ms, 8_350L, countersRendered = 57, countersDropped = 30)
        tracker.onScoredWindowClosed(8_370 * ms, countersRendered = 57, countersDropped = 30)

        val snap = tracker.snapshot()
        assertEquals(listOf(3_040L), snap.seekLatenciesMs)
        assertEquals(1, snap.freezeCount)
        assertEquals(FreezeKind.INTERVAL_START_EDGE, snap.freezes[0].kind)
        assertEquals(210.0, snap.freezes[0].durationMs, 0.1)
        // Eligible deltas: first interval (11-1=10 rendered, 0 dropped) + second interval (57-55=2 rendered, 0 dropped) = 12 rendered, 0 dropped.
        assertEquals(12L, snap.eligibleRenderedFrames)
        assertEquals(0L, snap.eligibleDroppedFrames)
        assertEquals(0.0, snap.eligibleDropRatePct, 0.001)
    }

    @Test
    fun postWindowClosureIgnoresLateFreezesAndDrops() {
        val tracker = EligibleIntervalMetricsTracker()
        tracker.onPlayerReady(980 * ms)
        tracker.onFrameRendered(1_000 * ms, 1_000L, countersRendered = 1, countersDropped = 0)
        tracker.onCooldownBoundaryReached(3_000 * ms, countersRendered = 1, countersDropped = 0)
        tracker.onFrameRendered(3_040 * ms, 3_040L, countersRendered = 2, countersDropped = 0)
        tracker.onScoredWindowClosed(3_060 * ms, countersRendered = 2, countersDropped = 0)

        // Post-window screencap/meminfo stall 600ms later must not contaminate scored window.
        tracker.onFrameRendered(3_660 * ms, 3_660L, countersRendered = 3, countersDropped = 10)
        val snap = tracker.snapshot()
        assertEquals(0, snap.freezeCount)
        assertEquals(0L, snap.eligibleDroppedFrames)
    }

    @Test
    fun callbackDeliveryLagCompensationPreventsFalseEndEdgeWhileCatchingRealStall() {
        val tracker = EligibleIntervalMetricsTracker()
        val lagNs = 120 * ms
        tracker.onPlayerReady(980 * ms)
        tracker.onFrameRenderedWithClock(1_000 * ms, 1_000 * ms + lagNs, 1_000L, 1, 0)
        tracker.onCooldownBoundaryReached(3_000 * ms, 50, 0)

        // Smooth 42ms cadence with 120ms async callback delivery lag.
        var t = 3_042L
        repeat(6) { i ->
            tracker.onFrameRenderedWithClock(t * ms, t * ms + lagNs, t, 51L + i, 0)
            t += 42L
        }
        val lastRenderMs = t - 42L
        // Seek arrives 35ms after last render + 120ms callback lag = 155ms raw wall delta,
        // but only 35ms in render-clock domain -> MUST NOT falsely trigger INTERVAL_END_EDGE.
        tracker.onSeekOrTrackSwitchStarted(
            nowNs = (lastRenderMs + 155L) * ms,
            nowMonoMs = lastRenderMs + 155L,
            countersRendered = 56,
            countersDropped = 0,
            recordSeekLatency = true,
        )
        assertEquals(0, tracker.snapshot().freezeCount)

        // Resume and close after a REAL 180ms stall (180ms + 120ms lag = 300ms raw wall delta).
        tracker.onPlayerReady(6_000 * ms)
        tracker.onFrameRenderedWithClock(6_100 * ms, 6_100 * ms + lagNs, 6_100L, 57, 0)
        tracker.onCooldownBoundaryReached(8_100 * ms, 100, 0)
        tracker.onFrameRenderedWithClock(8_142 * ms, 8_142 * ms + lagNs, 8_142L, 101, 0)
        tracker.onScoredWindowClosed((8_142L + 180L + 120L) * ms, 101, 0)

        val snap = tracker.snapshot()
        assertEquals(1, snap.freezeCount)
        assertEquals(FreezeKind.INTERVAL_END_EDGE, snap.freezes[0].kind)
        assertEquals(180.0, snap.freezes[0].durationMs, 0.5)
    }
}
