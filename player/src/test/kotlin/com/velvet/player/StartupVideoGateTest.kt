package com.velvet.player

import com.velvet.core.model.FreezeKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupVideoGateTest {
    private val ms = 1_000_000L

    @Test
    fun videoStaysCoveredUntilAudioPlayoutStarts() {
        val gate = StartupVideoGate()
        assertNull(gate.onFrameRendered())
        assertFalse(gate.revealed)

        assertEquals(StartupVideoGate.Reason.AUDIO_PLAYOUT_STARTED, gate.onAudioPositionAdvancing())
        assertTrue(gate.revealed)
        // Later audio restarts (after seeks) do not re-trigger.
        assertNull(gate.onAudioPositionAdvancing())
    }

    @Test
    fun withoutAnAudioTrackTheSecondFrameReveals() {
        val gate = StartupVideoGate()
        assertNull(gate.onFrameRendered())
        assertNull(gate.onAudioTrackSelected(false))
        assertEquals(StartupVideoGate.Reason.NO_AUDIO_TRACK, gate.onFrameRendered())
    }

    @Test
    fun timeoutRevealsOnlyAfterAFrameExists() {
        val gate = StartupVideoGate()
        assertNull(gate.onTimeout())
        gate.onFrameRendered()
        assertEquals(StartupVideoGate.Reason.TIMEOUT, gate.onTimeout())
    }

    @Test
    fun coveredStartupHoldIsNotScoredButAStillFrameAfterRevealIs() {
        val tracker = EligibleIntervalMetricsTracker()
        tracker.setAwaitingReveal(true)

        // First frame decoded and rendered behind the cover; audio playout starts 700 ms later.
        tracker.onFrameRendered(1_000 * ms, 1_000L, countersRendered = 1, countersDropped = 0)
        tracker.onVideoRevealed(1_700 * ms, countersRendered = 1, countersDropped = 0)
        // Motion starts 42 ms after the reveal: no freeze.
        tracker.onFrameRendered(1_742 * ms, 1_742L, countersRendered = 2, countersDropped = 0)
        tracker.onFrameRendered(1_784 * ms, 1_784L, countersRendered = 3, countersDropped = 0)
        tracker.onScoredWindowClosed(1_800 * ms, countersRendered = 3, countersDropped = 0)

        val snap = tracker.snapshot()
        assertEquals(0, snap.freezeCount)
        assertEquals(100L, snap.eligibleDurationMs)
        assertEquals(2L, snap.eligibleRenderedFrames)
    }

    @Test
    fun uncoveredStartupHoldIsScoredAsAFreeze() {
        // Same timeline without the cover: the viewer sees the first frame held for 742 ms.
        val tracker = EligibleIntervalMetricsTracker()
        tracker.onFrameRendered(1_000 * ms, 1_000L, countersRendered = 1, countersDropped = 0)
        tracker.onFrameRendered(1_742 * ms, 1_742L, countersRendered = 2, countersDropped = 0)
        tracker.onScoredWindowClosed(1_800 * ms, countersRendered = 2, countersDropped = 0)

        val snap = tracker.snapshot()
        assertEquals(1, snap.freezeCount)
        assertEquals(742.0, snap.freezes[0].durationMs, 0.1)
    }

    @Test
    fun stillFrameAfterRevealIsAStartEdgeFreezeAndLateHiddenCallbacksAreIgnored() {
        val tracker = EligibleIntervalMetricsTracker()
        tracker.setAwaitingReveal(true)
        tracker.onFrameRendered(1_000 * ms, 1_000L, countersRendered = 1, countersDropped = 0)
        tracker.onVideoRevealed(1_700 * ms, countersRendered = 1, countersDropped = 0)
        // Callback for a frame rendered before the reveal arrives late: it precedes the interval.
        tracker.onFrameRendered(1_690 * ms, 1_690L, countersRendered = 2, countersDropped = 0)
        // Motion only starts 200 ms after the reveal: the viewer sees a still frame.
        tracker.onFrameRendered(1_900 * ms, 1_900L, countersRendered = 3, countersDropped = 0)
        tracker.onScoredWindowClosed(1_920 * ms, countersRendered = 3, countersDropped = 0)

        val snap = tracker.snapshot()
        assertEquals(1, snap.freezeCount)
        assertEquals(FreezeKind.INTERVAL_START_EDGE, snap.freezes[0].kind)
        assertEquals(200.0, snap.freezes[0].durationMs, 0.1)
    }

    @Test
    fun aPausedStartupRevealsAtTheFirstFrame() {
        val gate = StartupVideoGate()
        gate.reset()
        org.junit.Assert.assertNull(gate.onPausedStartup())
        assertEquals(StartupVideoGate.Reason.PAUSED, gate.onFrameRendered())
        val already = StartupVideoGate()
        already.reset()
        org.junit.Assert.assertNull(already.onFrameRendered())
        assertEquals("a frame already on the surface is revealed at once", StartupVideoGate.Reason.PAUSED, already.onPausedStartup())
    }

    @Test
    fun resumingClearsThePausedStartupRule() {
        val gate = StartupVideoGate()
        gate.reset()
        gate.onPausedStartup()
        gate.onResumed()
        assertNull("audio is expected again", gate.onFrameRendered())
    }
}
