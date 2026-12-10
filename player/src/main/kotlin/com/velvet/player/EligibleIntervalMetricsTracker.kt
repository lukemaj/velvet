package com.velvet.player

import com.velvet.core.model.FreezeEvent
import com.velvet.core.model.FreezeKind

/**
 * Pure state machine for Milestone 1 freeze (>= 150 ms) and drop-rate accounting over eligible
 * intervals only, handling startup reveal, post-READY 2 s cooldown, and late frame-render callbacks.
 */
class EligibleIntervalMetricsTracker(
    private val freezeThresholdNs: Long = DEFAULT_FREEZE_THRESHOLD_NS,
    private val postReadyCooldownNs: Long = DEFAULT_POST_READY_COOLDOWN_NS,
) {
    private enum class Phase {
        EXCLUDED_STARTUP, EXCLUDED_PENDING_READY, EXCLUDED_WAIT_FIRST_FRAME_AFTER_READY,
        EXCLUDED_POST_READY_COOLDOWN, ELIGIBLE, EXCLUDED_PAUSED, EXCLUDED_POST_WINDOW,
    }

    private var phase = Phase.EXCLUDED_STARTUP
    private var scoringArmed = true
    private var awaitingReveal = false
    private var hiddenFrameRendered = false
    private var revealNs = -1L
    private val counterHistory = ArrayDeque<LongArray>()
    private var readyNs = -1L
    private var boundarySampleRendered = -1L
    private var boundarySampleDropped = -1L
    private var cooldownEndNs = 0L
    private var startupFirstFrameNs = -1L
    private var startupTransitionGapMs = -1.0
    private var pendingClose: PendingClose? = null
    private val callbackLagSamplesNs = LongArray(CALLBACK_LAG_WINDOW)
    private var callbackLagSampleCount = 0
    private var callbackLagCursor = 0

    private var intervalStartNs = 0L
    private var lastFrameInIntervalNs = -1L
    private var intervalStartRendered = 0L
    private var intervalStartDropped = 0L

    private var totalEligibleDurationNs = 0L
    private var eligibleRenderedFrames = 0L
    private var eligibleDroppedFrames = 0L
    private var onFrameRenderedCallbacks = 0L
    private var lastKnownRenderedCounters = 0L
    private var lastKnownDroppedCounters = 0L
    private val freezes = mutableListOf<FreezeEvent>()
    private var seekPendingStartMonoMs: Long? = null
    private val seekLatenciesMs = mutableListOf<Long>()

    @Synchronized fun isEligible(): Boolean = phase == Phase.ELIGIBLE
    @Synchronized fun isExcluded(): Boolean = phase != Phase.ELIGIBLE
    @Synchronized internal fun setScoringArmed(armed: Boolean) { scoringArmed = armed }
    @Synchronized internal fun setAwaitingReveal(awaiting: Boolean) { awaitingReveal = awaiting }
    @Synchronized internal fun startupTransitionGapMs(): Double = startupTransitionGapMs
    @Synchronized internal fun pendingCooldownEndNs(): Long? = if (phase == Phase.EXCLUDED_POST_READY_COOLDOWN) cooldownEndNs else null
    @Synchronized internal fun estimatedCallbackLagMs(): Double = estimatedCallbackLagNs() / 1_000_000.0

    @Synchronized
    internal fun onVideoRevealed(revealNs: Long, countersRendered: Long, countersDropped: Long) {
        updateLatestCounters(countersRendered, countersDropped)
        awaitingReveal = false
        this.revealNs = revealNs
        sample(revealNs, countersRendered, countersDropped)
        if (phase == Phase.EXCLUDED_STARTUP && scoringArmed && hiddenFrameRendered) {
            openEligibleInterval(revealNs, countersRendered, countersDropped)
        }
    }

    @Synchronized
    internal fun onRestart(nowNs: Long, countersRendered: Long, countersDropped: Long) {
        updateLatestCounters(countersRendered, countersDropped)
        if (phase == Phase.EXCLUDED_POST_WINDOW) return
        if (phase == Phase.ELIGIBLE) closeEligibleInterval(nowNs, countersRendered, countersDropped)
        counterHistory.clear()
        boundarySampleRendered = -1L
        boundarySampleDropped = -1L
        phase = Phase.EXCLUDED_STARTUP
        awaitingReveal = true
        hiddenFrameRendered = false
        revealNs = -1L
    }

    @Synchronized
    fun onSeekOrTrackSwitchStarted(
        nowNs: Long, nowMonoMs: Long, countersRendered: Long, countersDropped: Long, recordSeekLatency: Boolean,
    ) {
        updateLatestCounters(countersRendered, countersDropped)
        if (phase == Phase.EXCLUDED_POST_WINDOW) return
        if (phase == Phase.ELIGIBLE) closeEligibleInterval(nowNs, countersRendered, countersDropped)
        phase = Phase.EXCLUDED_PENDING_READY
        if (recordSeekLatency) seekPendingStartMonoMs = nowMonoMs
    }

    @Synchronized
    fun onPlayerReady(nowNs: Long) {
        if (phase == Phase.EXCLUDED_PENDING_READY) {
            phase = Phase.EXCLUDED_WAIT_FIRST_FRAME_AFTER_READY
            readyNs = nowNs
        }
    }

    @Synchronized
    fun onPausedOrStopped(nowNs: Long, countersRendered: Long, countersDropped: Long) {
        updateLatestCounters(countersRendered, countersDropped)
        if (phase == Phase.EXCLUDED_POST_WINDOW) return
        if (phase == Phase.ELIGIBLE) closeEligibleInterval(nowNs, countersRendered, countersDropped)
        phase = Phase.EXCLUDED_PAUSED
    }

    @Synchronized
    fun onResumed(nowNs: Long) {
        if (phase == Phase.EXCLUDED_PAUSED) {
            phase = Phase.EXCLUDED_WAIT_FIRST_FRAME_AFTER_READY
            readyNs = nowNs
        }
    }

    @Synchronized
    fun onCooldownBoundaryReached(boundaryNs: Long, countersRendered: Long, countersDropped: Long) {
        updateLatestCounters(countersRendered, countersDropped)
        if (phase != Phase.EXCLUDED_POST_READY_COOLDOWN) return
        sampleBeforeBoundary(boundaryNs, countersRendered, countersDropped)
        if (scoringArmed && boundaryNs >= cooldownEndNs) openAtCooldownBoundary(countersRendered, countersDropped)
    }

    @Synchronized
    fun onFrameRendered(renderTimeNs: Long, nowMonoMs: Long, countersRendered: Long, countersDropped: Long) =
        onFrameRenderedWithClock(renderTimeNs, renderTimeNs, nowMonoMs, countersRendered, countersDropped)

    @Synchronized
    internal fun onFrameRenderedWithClock(
        renderTimeNs: Long, callbackNowNs: Long, nowMonoMs: Long, countersRendered: Long, countersDropped: Long,
    ) {
        onFrameRenderedCallbacks++
        recordCallbackDeliveryLag(callbackNowNs - renderTimeNs)
        updateLatestCounters(countersRendered, countersDropped)
        sample(callbackNowNs, countersRendered, countersDropped)
        if (startupTransitionGapMs < 0.0) {
            if (startupFirstFrameNs < 0L) startupFirstFrameNs = renderTimeNs
            else startupTransitionGapMs = (renderTimeNs - startupFirstFrameNs).coerceAtLeast(0L) / 1_000_000.0
        }

        val pending = pendingClose
        if (pending != null) {
            if (renderTimeNs <= pending.endNs) {
                pending.recordFrame(renderTimeNs)
                return
            }
            finalizePendingClose()
        }

        when (phase) {
            Phase.EXCLUDED_STARTUP -> {
                if (awaitingReveal) {
                    hiddenFrameRendered = true
                } else if (scoringArmed) {
                    if (revealNs >= 0L && renderTimeNs < revealNs) {
                        openAt(revealNs, countersRendered, countersDropped)
                    } else {
                        openAt(renderTimeNs, countersRendered, countersDropped)
                        lastFrameInIntervalNs = renderTimeNs
                    }
                }
            }
            Phase.EXCLUDED_WAIT_FIRST_FRAME_AFTER_READY -> {
                if (renderTimeNs < readyNs) return
                seekPendingStartMonoMs?.let {
                    seekLatenciesMs.add((nowMonoMs - it).coerceAtLeast(0L))
                    seekPendingStartMonoMs = null
                }
                cooldownEndNs = renderTimeNs + postReadyCooldownNs
                phase = Phase.EXCLUDED_POST_READY_COOLDOWN
                boundarySampleRendered = countersRendered
                boundarySampleDropped = countersDropped
            }
            Phase.EXCLUDED_POST_READY_COOLDOWN -> {
                sampleBeforeBoundary(callbackNowNs, countersRendered, countersDropped)
                if (scoringArmed && renderTimeNs >= cooldownEndNs) {
                    openAtCooldownBoundary(countersRendered, countersDropped)
                    checkStartEdgeAndRecordFrame(renderTimeNs)
                }
            }
            Phase.ELIGIBLE -> checkStartEdgeAndRecordFrame(renderTimeNs)
            Phase.EXCLUDED_PENDING_READY, Phase.EXCLUDED_PAUSED, Phase.EXCLUDED_POST_WINDOW -> Unit
        }
    }

    @Synchronized
    fun onScoredWindowClosed(nowNs: Long, countersRendered: Long, countersDropped: Long) {
        updateLatestCounters(countersRendered, countersDropped)
        if (phase == Phase.EXCLUDED_POST_READY_COOLDOWN) {
            sampleBeforeBoundary(nowNs, countersRendered, countersDropped)
            if (scoringArmed && nowNs >= cooldownEndNs) openAtCooldownBoundary(countersRendered, countersDropped)
        }
        if (phase == Phase.ELIGIBLE) closeEligibleInterval(nowNs, countersRendered, countersDropped)
        phase = Phase.EXCLUDED_POST_WINDOW
    }

    @Synchronized
    fun snapshot(): Snapshot {
        val reported = freezes + listOfNotNull(pendingClose?.provisionalEndEdge())
        val total = eligibleRenderedFrames + eligibleDroppedFrames
        return Snapshot(
            eligibleDurationMs = totalEligibleDurationNs / 1_000_000L,
            onFrameRenderedCallbacks = onFrameRenderedCallbacks,
            decoderCountersTotalRendered = lastKnownRenderedCounters,
            decoderCountersTotalDropped = lastKnownDroppedCounters,
            eligibleRenderedFrames = eligibleRenderedFrames,
            eligibleDroppedFrames = eligibleDroppedFrames,
            eligibleDropRatePct = if (total <= 0L) 0.0 else (eligibleDroppedFrames.toDouble() / total) * 100.0,
            freezeCount = reported.size,
            maxFreezeMs = reported.maxOfOrNull { it.durationMs } ?: 0.0,
            freezes = reported,
            seekLatenciesMs = seekLatenciesMs.toList(),
        )
    }

    private fun openEligibleInterval(startNs: Long, rendered: Long, dropped: Long) {
        phase = Phase.ELIGIBLE
        intervalStartNs = startNs
        lastFrameInIntervalNs = -1L
        intervalStartRendered = rendered
        intervalStartDropped = dropped
    }

    private fun checkStartEdgeAndRecordFrame(renderTimeNs: Long) {
        if (renderTimeNs < intervalStartNs) return
        recordGap(lastFrameInIntervalNs, intervalStartNs, renderTimeNs)
        lastFrameInIntervalNs = renderTimeNs
    }

    private fun closeEligibleInterval(endNs: Long, rendered: Long, dropped: Long) {
        val clampedEndNs = maxOf(endNs, intervalStartNs)
        totalEligibleDurationNs += clampedEndNs - intervalStartNs
        finalizePendingClose()
        pendingClose = PendingClose(intervalStartNs, clampedEndNs, lastFrameInIntervalNs)
        eligibleRenderedFrames += (rendered - intervalStartRendered).coerceAtLeast(0L)
        eligibleDroppedFrames += (dropped - intervalStartDropped).coerceAtLeast(0L)
        lastFrameInIntervalNs = -1L
    }

    private fun recordGap(previousNs: Long, intervalStart: Long, renderTimeNs: Long) {
        val anchor = if (previousNs < 0L) intervalStart else previousNs
        val gapNs = renderTimeNs - anchor
        if (gapNs >= freezeThresholdNs) {
            val kind = if (previousNs < 0L) FreezeKind.INTERVAL_START_EDGE else FreezeKind.INTER_FRAME
            freezes.add(FreezeEvent(anchor, renderTimeNs, gapNs / 1_000_000.0, kind))
        }
    }

    private fun finalizePendingClose() {
        val pending = pendingClose ?: return
        pendingClose = null
        pending.provisionalEndEdge()?.let(freezes::add)
    }

    private fun sampleBeforeBoundary(eventNs: Long, rendered: Long, dropped: Long) {
        if (eventNs <= cooldownEndNs) {
            boundarySampleRendered = rendered
            boundarySampleDropped = dropped
        }
    }

    private fun openAtCooldownBoundary(rendered: Long, dropped: Long) {
        openEligibleInterval(
            cooldownEndNs,
            if (boundarySampleRendered >= 0L) boundarySampleRendered else rendered,
            if (boundarySampleDropped >= 0L) boundarySampleDropped else dropped,
        )
        boundarySampleRendered = -1L
        boundarySampleDropped = -1L
    }

    private inner class PendingClose(val startNs: Long, val endNs: Long, var lastFrameNs: Long) {
        fun recordFrame(renderTimeNs: Long) {
            if (renderTimeNs < startNs) return
            recordGap(lastFrameNs, startNs, renderTimeNs)
            lastFrameNs = renderTimeNs
        }

        fun provisionalEndEdge(): FreezeEvent? {
            val anchor = if (lastFrameNs >= 0L) lastFrameNs else startNs
            val endGapNs = endNs - anchor
            return if (endGapNs >= freezeThresholdNs) FreezeEvent(anchor, endNs, endGapNs / 1_000_000.0, FreezeKind.INTERVAL_END_EDGE) else null
        }
    }

    private fun recordCallbackDeliveryLag(rawLagNs: Long) {
        callbackLagSamplesNs[callbackLagCursor] = rawLagNs.coerceIn(0L, MAX_CALLBACK_DELIVERY_LAG_NS)
        callbackLagCursor = (callbackLagCursor + 1) % CALLBACK_LAG_WINDOW
        if (callbackLagSampleCount < CALLBACK_LAG_WINDOW) callbackLagSampleCount++
    }

    private fun estimatedCallbackLagNs(): Long {
        if (callbackLagSampleCount == 0) return 0L
        return callbackLagSamplesNs.copyOf(callbackLagSampleCount).apply { sort() }[callbackLagSampleCount / 2]
    }

    private fun sample(timeNs: Long, rendered: Long, dropped: Long) {
        counterHistory.addLast(longArrayOf(timeNs, rendered, dropped))
        while (counterHistory.size > COUNTER_HISTORY) counterHistory.removeFirst()
    }

    private fun openAt(startNs: Long, rendered: Long, dropped: Long) {
        val before = counterHistory.lastOrNull { it[0] <= startNs }
        openEligibleInterval(startNs, before?.get(1) ?: rendered, before?.get(2) ?: dropped)
    }

    private fun updateLatestCounters(rendered: Long, dropped: Long) {
        if (rendered > lastKnownRenderedCounters) lastKnownRenderedCounters = rendered
        if (dropped > lastKnownDroppedCounters) lastKnownDroppedCounters = dropped
    }

    data class Snapshot(
        val eligibleDurationMs: Long,
        val onFrameRenderedCallbacks: Long,
        val decoderCountersTotalRendered: Long,
        val decoderCountersTotalDropped: Long,
        val eligibleRenderedFrames: Long,
        val eligibleDroppedFrames: Long,
        val eligibleDropRatePct: Double,
        val freezeCount: Int,
        val maxFreezeMs: Double,
        val freezes: List<FreezeEvent>,
        val seekLatenciesMs: List<Long>,
    )

    companion object {
        const val DEFAULT_FREEZE_THRESHOLD_NS = 150_000_000L
        const val DEFAULT_POST_READY_COOLDOWN_NS = 2_000_000_000L
        private const val CALLBACK_LAG_WINDOW = 16
        private const val COUNTER_HISTORY = 64
        private const val MAX_CALLBACK_DELIVERY_LAG_NS = 200_000_000L
    }
}
