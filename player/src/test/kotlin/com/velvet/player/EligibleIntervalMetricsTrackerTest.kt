package com.velvet.player

import com.velvet.core.model.FreezeKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EligibleIntervalMetricsTrackerTest {
    private val ms = 1_000_000L

    @Test
    fun eligibilityStartsAtFirstRenderedFrameSoTheStartupHoldIsAFreeze() {
        val tracker = EligibleIntervalMetricsTracker()

        // Spec: only startup before the first rendered frame is excluded.
        tracker.onFrameRendered(1_000 * ms, 1_000L, countersRendered = 1, countersDropped = 0)
        tracker.onPlayerReady(1_100 * ms)
        // First frame is held 230 ms before motion starts -> INTER_FRAME freeze.
        tracker.onFrameRendered(1_230 * ms, 1_230L, countersRendered = 2, countersDropped = 0)
        tracker.onFrameRendered(1_272 * ms, 1_272L, countersRendered = 3, countersDropped = 0)
        // 200 ms stall -> INTER_FRAME freeze.
        tracker.onFrameRendered(1_472 * ms, 1_472L, countersRendered = 4, countersDropped = 1)
        // Window closes 180 ms after the last frame -> INTERVAL_END_EDGE freeze.
        tracker.onScoredWindowClosed(1_652 * ms, countersRendered = 4, countersDropped = 1)

        val snap = tracker.snapshot()
        assertEquals(230.0, tracker.startupTransitionGapMs(), 0.1)
        assertEquals(3, snap.freezeCount)
        assertEquals(FreezeKind.INTER_FRAME, snap.freezes[0].kind)
        assertEquals(230.0, snap.freezes[0].durationMs, 0.1)
        assertEquals(FreezeKind.INTER_FRAME, snap.freezes[1].kind)
        assertEquals(200.0, snap.freezes[1].durationMs, 0.1)
        assertEquals(FreezeKind.INTERVAL_END_EDGE, snap.freezes[2].kind)
        assertEquals(180.0, snap.freezes[2].durationMs, 0.1)
        assertEquals(3L, snap.eligibleRenderedFrames)
        assertEquals(1L, snap.eligibleDroppedFrames)
        assertEquals(25.0, snap.eligibleDropRatePct, 0.01)
        assertEquals(652L, snap.eligibleDurationMs)
    }

    @Test
    fun eventAnchoredSeekExclusionIgnoresDropsDuringSeekAndEnforces2sPostReadyCooldown() {
        val tracker = EligibleIntervalMetricsTracker()

        tracker.onFrameRendered(1_000 * ms, 1_000L, countersRendered = 1, countersDropped = 0)
        tracker.onPlayerReady(1_010 * ms)
        tracker.onFrameRendered(1_040 * ms, 1_040L, countersRendered = 11, countersDropped = 0)

        // Seek starts 20 ms after the last frame (no end-edge freeze).
        tracker.onSeekOrTrackSwitchStarted(
            nowNs = 1_060 * ms,
            nowMonoMs = 1_060L,
            countersRendered = 11,
            countersDropped = 0,
            recordSeekLatency = true,
        )
        assertTrue(tracker.isExcluded())

        // Stale frame and drops during a slow seek must NOT count.
        tracker.onFrameRendered(5_000 * ms, 5_000L, countersRendered = 12, countersDropped = 25)
        tracker.onPlayerReady(6_000 * ms)
        // First frame after STATE_READY -> seek latency 5040 ms, cooldown until 8_100 ms.
        tracker.onFrameRendered(6_100 * ms, 6_100L, countersRendered = 13, countersDropped = 25)
        assertEquals(8_100 * ms, tracker.pendingCooldownEndNs())
        // A 1400 ms gap inside the cooldown is excluded.
        tracker.onFrameRendered(7_500 * ms, 7_500L, countersRendered = 40, countersDropped = 30)
        assertTrue(tracker.isExcluded())

        tracker.onCooldownBoundaryReached(8_100 * ms, countersRendered = 55, countersDropped = 30)
        assertTrue(tracker.isEligible())

        // First frame of the new interval arrives 210 ms after the boundary -> INTERVAL_START_EDGE.
        tracker.onFrameRendered(8_310 * ms, 8_310L, countersRendered = 56, countersDropped = 30)
        tracker.onFrameRendered(8_350 * ms, 8_350L, countersRendered = 57, countersDropped = 30)
        tracker.onScoredWindowClosed(8_370 * ms, countersRendered = 57, countersDropped = 30)

        val snap = tracker.snapshot()
        assertEquals(listOf(5_040L), snap.seekLatenciesMs)
        assertEquals(1, snap.freezeCount)
        assertEquals(FreezeKind.INTERVAL_START_EDGE, snap.freezes[0].kind)
        assertEquals(210.0, snap.freezes[0].durationMs, 0.1)
        // (11 - 1) + (57 - 55) rendered, 0 dropped.
        assertEquals(12L, snap.eligibleRenderedFrames)
        assertEquals(0L, snap.eligibleDroppedFrames)
    }

    @Test
    fun postWindowClosureIgnoresLateFreezesAndDrops() {
        val tracker = EligibleIntervalMetricsTracker()
        tracker.onFrameRendered(1_000 * ms, 1_000L, countersRendered = 1, countersDropped = 0)
        tracker.onFrameRendered(1_040 * ms, 1_040L, countersRendered = 2, countersDropped = 0)
        tracker.onScoredWindowClosed(1_060 * ms, countersRendered = 2, countersDropped = 0)

        // Post-window screencap/meminfo stall 600 ms later must not contaminate the scored window.
        tracker.onFrameRendered(1_660 * ms, 1_660L, countersRendered = 3, countersDropped = 10)
        val snap = tracker.snapshot()
        assertEquals(0, snap.freezeCount)
        assertEquals(0L, snap.eligibleDroppedFrames)
    }

    @Test
    fun lateCallbacksForFramesRenderedBeforeTheBoundaryCountForTheClosedInterval() {
        val tracker = EligibleIntervalMetricsTracker()
        val lagNs = 120 * ms
        fun frame(renderMs: Long, rendered: Long) =
            tracker.onFrameRenderedWithClock(renderMs * ms, renderMs * ms + lagNs, renderMs, rendered, 0)

        frame(1_000L, 1)
        frame(1_042L, 2)
        frame(1_084L, 3)
        // Seek is issued at 1_210 ms. Frames rendered at 1_126 and 1_168 ms are delivered after it.
        tracker.onSeekOrTrackSwitchStarted(1_210 * ms, 1_210L, 5, 0, recordSeekLatency = true)
        frame(1_126L, 4)
        frame(1_168L, 5)
        // The true end-edge gap is 1_210 - 1_168 = 42 ms: no freeze (immediate scoring would see 126 ms
        // after the last delivered callback, and a 150 ms threshold sits within callback lag).

        tracker.onPlayerReady(3_000 * ms)
        frame(3_100L, 6)
        tracker.onCooldownBoundaryReached(5_100 * ms, 50, 0)
        frame(5_142L, 51)
        // A real 200 ms terminal gap: nothing renders between 5_142 ms and the close at 5_342 ms.
        tracker.onScoredWindowClosed(5_342 * ms, 51, 0)
        // Tail frame rendered after the boundary finalizes the closed interval.
        frame(5_380L, 52)

        val snap = tracker.snapshot()
        assertEquals(1, snap.freezeCount)
        assertEquals(FreezeKind.INTERVAL_END_EDGE, snap.freezes[0].kind)
        // Full 200 ms, not reduced by the 120 ms callback lag.
        assertEquals(200.0, snap.freezes[0].durationMs, 0.5)
    }

    @Test
    fun disarmedScoringIgnoresStartupUntilArmedAfterTheLastSeek() {
        val tracker = EligibleIntervalMetricsTracker()
        tracker.setScoringArmed(false)

        tracker.onFrameRendered(1_000 * ms, 1_000L, countersRendered = 1, countersDropped = 0)
        tracker.onFrameRendered(1_900 * ms, 1_900L, countersRendered = 2, countersDropped = 5)
        assertFalse(tracker.isEligible())

        tracker.setScoringArmed(true)
        tracker.onSeekOrTrackSwitchStarted(2_000 * ms, 2_000L, 2, 5, recordSeekLatency = true)
        tracker.onPlayerReady(3_000 * ms)
        tracker.onFrameRendered(3_100 * ms, 3_100L, countersRendered = 3, countersDropped = 5)
        tracker.onCooldownBoundaryReached(5_100 * ms, countersRendered = 40, countersDropped = 5)
        assertTrue(tracker.isEligible())
        tracker.onFrameRendered(5_120 * ms, 5_120L, countersRendered = 41, countersDropped = 5)
        tracker.onScoredWindowClosed(5_140 * ms, countersRendered = 41, countersDropped = 5)

        val snap = tracker.snapshot()
        assertEquals(0, snap.freezeCount)
        assertEquals(1L, snap.eligibleRenderedFrames)
        assertEquals(0L, snap.eligibleDroppedFrames)
        assertEquals(listOf(1_100L), snap.seekLatenciesMs)
    }

    @Test
    fun onRestartClearsCounterHistorySoNewPlayerCountersAreNotSeededFromOldPlayer() {
        val tracker = EligibleIntervalMetricsTracker()
        tracker.setAwaitingReveal(true)
        // Old player runs and builds high counter totals before a PCM retry restart.
        tracker.onVideoRevealed(1_000 * ms, countersRendered = 0, countersDropped = 0)
        tracker.onFrameRenderedWithClock(1_000 * ms, 1_010 * ms, 1_010L, countersRendered = 1, countersDropped = 0)
        tracker.onFrameRenderedWithClock(1_500 * ms, 1_510 * ms, 1_510L, countersRendered = 500, countersDropped = 10)

        // PCM retry rebuilds the player: its DecoderCounters start fresh from 0.
        tracker.onRestart(2_000 * ms, countersRendered = 500, countersDropped = 10)
        tracker.setAwaitingReveal(false)
        // First visible frame callback arrives slightly after renderTimeNs (2_080 ms > 2_050 ms),
        // so openAt(2_050 ms) searches counterHistory for the latest sample <= 2_050 ms. Without
        // clearing counterHistory on restart, the old player's (2_000 ms, 500, 10) sample seeds
        // intervalStartRendered=500 and intervalStartDropped=10 and hides the new player's drops.
        tracker.onFrameRenderedWithClock(2_050 * ms, 2_080 * ms, 2_080L, countersRendered = 1, countersDropped = 0)
        tracker.onScoredWindowClosed(3_000 * ms, countersRendered = 20, countersDropped = 3)

        val snap = tracker.snapshot()
        assertEquals("new player's 19 rendered frames counted after 500 from old player", 519L, snap.eligibleRenderedFrames)
        assertEquals("new player's 3 drops counted after 10 from old player", 13L, snap.eligibleDroppedFrames)
    }
}
