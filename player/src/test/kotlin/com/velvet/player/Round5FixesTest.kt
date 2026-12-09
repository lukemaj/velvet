package com.velvet.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regression tests for review round 5 (PR #14): tracker, startup and PCM retry. */
class Round5FixesTest {
    private val ms = 1_000_000L

    private fun EligibleIntervalMetricsTracker.frame(renderMs: Long, deliveredMs: Long, rendered: Long, dropped: Long) =
        onFrameRenderedWithClock(renderMs * ms, deliveredMs * ms, deliveredMs, rendered, dropped)

    @Test
    fun dropsBetweenTheFirstVisibleFrameAndItsCallbackDeliveryCount() {
        val t = EligibleIntervalMetricsTracker()
        t.setAwaitingReveal(true)
        // Audio starts first: the cover goes at 1_000 ms with no frame on the surface yet.
        t.onVideoRevealed(1_000 * ms, countersRendered = 0, countersDropped = 0)
        // First visible frame rendered at 1_100 ms; two frames are dropped before its callback
        // arrives 112 ms later, so the callback already carries dropped=2.
        t.frame(1_100L, 1_212L, rendered = 1, dropped = 2)
        t.frame(1_142L, 1_254L, rendered = 2, dropped = 2)
        t.frame(1_184L, 1_296L, rendered = 3, dropped = 4) // two more eligible drops
        t.onScoredWindowClosed(1_300 * ms, countersRendered = 3, countersDropped = 4)

        assertEquals("all four eligible drops count, not just the two after delivery", 4L, t.snapshot().eligibleDroppedFrames)
    }

    private class Effects : StartupCoordinator.Effects {
        var visibleNs: Long = -1L
        var revealNs: Long = -1L
        override fun setCovered(covered: Boolean) = Unit
        override fun scheduleRevealTimeout(delayMs: Long) = Unit
        override fun cancelRevealTimeout() = Unit
        override fun revealed(revealNs: Long, reason: StartupVideoGate.Reason, coveredAfterFirstFrameMs: Double) {
            this.revealNs = revealNs
        }
        override fun videoVisible(visibleNs: Long) {
            this.visibleNs = visibleNs
        }
    }

    @Test
    fun withoutAudioTheVideoIsVisibleWhenTheCoverGoesNotAtTheEarlierRenderTime() {
        val effects = Effects()
        val startup = StartupCoordinator(effects)
        startup.reset()
        startup.onAudioTrackSelected(selected = false, nowNs = 900 * ms)
        startup.onFrameRendered(renderNs = 1_000 * ms, nowNs = 1_110 * ms)
        // The second frame reveals, but its callback is processed 118 ms after it rendered.
        startup.onFrameRendered(renderNs = 1_042 * ms, nowNs = 1_160 * ms)
        assertEquals(1_160 * ms, effects.revealNs)
        assertEquals(1_160 * ms, effects.visibleNs)
    }

    @Test
    fun aPcmRetryPutsTheTrackerBackToWaitingForTheReveal() {
        val t = EligibleIntervalMetricsTracker()
        t.setAwaitingReveal(true)
        t.frame(1_000L, 1_112L, 1, 0)
        t.onVideoRevealed(1_200 * ms, 1, 0)
        t.frame(1_242L, 1_354L, 2, 0)
        assertTrue(t.isEligible())
        val retry = OneShotPcmRetry({}, { t }, {}, {})
        assertTrue(retry.onAudioSinkFailure(42_000L, 2_000 * ms, 2_000L, 2L to 0L))

        // The rebuilt player renders covered frames for 3 s (audio not started yet): still excluded,
        // even past a would-be post-READY cooldown.
        t.onPlayerReady(2_500 * ms)
        var r = 2L
        for (at in 2_600L..5_600L step 42L) t.frame(at, at + 112L, ++r, 0)
        assertFalse(t.isEligible())

        // The reveal of the rebuilt startup opens scoring.
        t.onVideoRevealed(5_700 * ms, r, 0)
        assertTrue(t.isEligible())
    }
}

/** Regression tests for review round 6 (PR #14). */
class Round6FixesTest {
    @Test
    fun aPcmRetryRetiresTheOldPlayerBeforeAnyRestart() {
        val events = mutableListOf<String>()
        val tracker = EligibleIntervalMetricsTracker()
        val retry = OneShotPcmRetry(
            retirePlayer = { events += "retire" },
            tracker = { events += "tracker"; tracker },
            restartStartup = { events += "restart" },
            rebuild = { events += "rebuild" },
        )
        assertTrue(retry.onAudioSinkFailure(1_000L, 1_000_000L, 1L, 0L to 0L))
        assertEquals(listOf("retire", "tracker", "restart", "rebuild"), events)
    }
}
