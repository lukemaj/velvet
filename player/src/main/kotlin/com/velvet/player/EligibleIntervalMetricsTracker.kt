package com.velvet.player

import com.velvet.core.model.FreezeEvent
import com.velvet.core.model.FreezeKind

/**
 * Pure state machine implementing Milestone 1 freeze and drop accounting:
 * - Freezes (>= 150 ms) measured on MediaCodec.OnFrameRenderedListener timestamps
 *   over eligible intervals only, including interval-start and interval-end edges.
 * - Event-anchored exclusions: startup before the first rendered frame the viewer can see
 *   (frames kept covered by [StartupVideoGate] are not yet visible), post-window tail,
 *   and every seek or audio/subtitle track switch until first frame rendered after
 *   STATE_READY plus 2 s.
 * - Drop rate computed from DecoderCounters snapshots at eligible interval boundaries.
 * - Render callbacks arrive after the frame's render time. An interval therefore closes at
 *   its real boundary, and callbacks that arrive later but carry a render time at or before
 *   that boundary are still credited to the closed interval before its end-edge gap is scored.
 */
class EligibleIntervalMetricsTracker(
    private val freezeThresholdNs: Long = DEFAULT_FREEZE_THRESHOLD_NS,
    private val postReadyCooldownNs: Long = DEFAULT_POST_READY_COOLDOWN_NS,
) {
    private enum class Phase {
        EXCLUDED_STARTUP,
        EXCLUDED_PENDING_READY,
        EXCLUDED_WAIT_FIRST_FRAME_AFTER_READY,
        EXCLUDED_POST_READY_COOLDOWN,
        ELIGIBLE,
        EXCLUDED_PAUSED,
        EXCLUDED_POST_WINDOW,
    }

    private var phase: Phase = Phase.EXCLUDED_STARTUP
    private var scoringArmed: Boolean = true
    private var awaitingReveal: Boolean = false
    private var hiddenFrameRendered: Boolean = false
    private var revealNs: Long = -1L
    /** Recent DecoderCounters samples (time, rendered, dropped) so an interval can open with the counters of its moment. */
    private val counterHistory = ArrayDeque<LongArray>()
    private var readyNs: Long = -1L
    // Latest DecoderCounters sample taken at or before the cooldown boundary; an interval
    // opened at the boundary starts from it so drops after the boundary are never skipped.
    private var boundarySampleRendered: Long = -1L
    private var boundarySampleDropped: Long = -1L
    private var cooldownEndNs: Long = 0L
    private var startupFirstFrameNs: Long = -1L
    private var startupTransitionGapMs: Double = -1.0
    private var pendingClose: PendingClose? = null
    private val callbackLagSamplesNs = LongArray(CALLBACK_LAG_WINDOW)
    private var callbackLagSampleCount: Int = 0
    private var callbackLagCursor: Int = 0

    private var intervalStartNs: Long = 0L
    private var lastFrameInIntervalNs: Long = -1L
    private var intervalStartRendered: Long = 0L
    private var intervalStartDropped: Long = 0L

    private var totalEligibleDurationNs: Long = 0L
    private var eligibleRenderedFrames: Long = 0L
    private var eligibleDroppedFrames: Long = 0L
    private var onFrameRenderedCallbacks: Long = 0L
    private var lastKnownRenderedCounters: Long = 0L
    private var lastKnownDroppedCounters: Long = 0L

    private val freezes = mutableListOf<FreezeEvent>()

    private var seekPendingStartMonoMs: Long? = null
    private val seekLatenciesMs = mutableListOf<Long>()

    @Synchronized
    fun isEligible(): Boolean = phase == Phase.ELIGIBLE

    @Synchronized
    fun isExcluded(): Boolean = phase != Phase.ELIGIBLE

    @Synchronized
    internal fun setScoringArmed(armed: Boolean) {
        scoringArmed = armed
    }

    /** Startup video is covered until [onVideoRevealed]; covered frames are not yet visible. */
    @Synchronized
    internal fun setAwaitingReveal(awaiting: Boolean) {
        awaitingReveal = awaiting
    }

    /**
     * The startup cover was removed at [revealNs]. A frame already on the surface becomes visible
     * now, so the first eligible interval starts here and the gap to the next frame is scored.
     */
    @Synchronized
    internal fun onVideoRevealed(revealNs: Long, countersRendered: Long, countersDropped: Long) {
        updateLatestCounters(countersRendered, countersDropped)
        awaitingReveal = false
        this.revealNs = revealNs
        sample(revealNs, countersRendered, countersDropped)
        // A pause during startup moves the phase to EXCLUDED_PAUSED, so a paused player never opens here.
        if (phase == Phase.EXCLUDED_STARTUP && scoringArmed && hiddenFrameRendered) {
            openEligibleInterval(revealNs, countersRendered, countersDropped)
        }
    }

    /**
     * The player was rebuilt (PCM one-shot retry): the new startup is covered again, so the
     * tracker returns to waiting for the reveal, like at the start of a session.
     */
    @Synchronized
    internal fun onRestart(nowNs: Long, countersRendered: Long, countersDropped: Long) {
        updateLatestCounters(countersRendered, countersDropped)
        if (phase == Phase.EXCLUDED_POST_WINDOW) return
        if (phase == Phase.ELIGIBLE) closeEligibleInterval(nowNs, countersRendered, countersDropped)
        // Rebuilt player counters start from 0; drop the retired player's samples so openAt()
        // cannot seed a new interval with the old player's higher counts.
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
        nowNs: Long,
        nowMonoMs: Long,
        countersRendered: Long,
        countersDropped: Long,
        recordSeekLatency: Boolean,
    ) {
        updateLatestCounters(countersRendered, countersDropped)
        if (phase == Phase.EXCLUDED_POST_WINDOW) return
        if (phase == Phase.ELIGIBLE) {
            closeEligibleInterval(nowNs, countersRendered, countersDropped)
        }
        phase = Phase.EXCLUDED_PENDING_READY
        if (recordSeekLatency) {
            seekPendingStartMonoMs = nowMonoMs
        }
    }

    @Synchronized
    fun onPlayerReady(nowNs: Long) {
        when (phase) {
            Phase.EXCLUDED_PENDING_READY -> {
                phase = Phase.EXCLUDED_WAIT_FIRST_FRAME_AFTER_READY
                readyNs = nowNs
            }
            else -> Unit
        }
    }

    @Synchronized
    fun onPausedOrStopped(
        nowNs: Long,
        countersRendered: Long,
        countersDropped: Long,
    ) {
        updateLatestCounters(countersRendered, countersDropped)
        if (phase == Phase.EXCLUDED_POST_WINDOW) return
        if (phase == Phase.ELIGIBLE) {
            closeEligibleInterval(nowNs, countersRendered, countersDropped)
        }
        phase = Phase.EXCLUDED_PAUSED
    }

    @Synchronized
    fun onResumed(nowNs: Long) {
        if (phase == Phase.EXCLUDED_PAUSED) {
            phase = Phase.EXCLUDED_WAIT_FIRST_FRAME_AFTER_READY
            readyNs = nowNs
        }
    }

    /**
     * Called when the 2 s post-ready cooldown wall-clock boundary elapses, so we snapshot
     * DecoderCounters right at the eligible interval start boundary and detect start-edge
     * freezes even if the next frame is delayed >= 150 ms.
     */
    @Synchronized
    fun onCooldownBoundaryReached(
        boundaryNs: Long,
        countersRendered: Long,
        countersDropped: Long,
    ) {
        updateLatestCounters(countersRendered, countersDropped)
        if (phase != Phase.EXCLUDED_POST_READY_COOLDOWN) return
        sampleBeforeBoundary(boundaryNs, countersRendered, countersDropped)
        if (scoringArmed && boundaryNs >= cooldownEndNs) {
            openAtCooldownBoundary(countersRendered, countersDropped)
        }
    }

    @Synchronized
    fun onFrameRendered(
        renderTimeNs: Long,
        nowMonoMs: Long,
        countersRendered: Long,
        countersDropped: Long,
    ) {
        onFrameRenderedWithClock(
            renderTimeNs = renderTimeNs,
            callbackNowNs = renderTimeNs,
            nowMonoMs = nowMonoMs,
            countersRendered = countersRendered,
            countersDropped = countersDropped,
        )
    }

    @Synchronized
    internal fun onFrameRenderedWithClock(
        renderTimeNs: Long,
        callbackNowNs: Long,
        nowMonoMs: Long,
        countersRendered: Long,
        countersDropped: Long,
    ) {
        onFrameRenderedCallbacks++
        recordCallbackDeliveryLag(callbackNowNs - renderTimeNs)
        updateLatestCounters(countersRendered, countersDropped)
        sample(callbackNowNs, countersRendered, countersDropped)
        recordStartupTransition(renderTimeNs)

        val pending = pendingClose
        if (pending != null) {
            if (renderTimeNs <= pending.endNs) {
                // Late callback for a frame rendered before the interval closed.
                pending.recordFrame(renderTimeNs)
                return
            }
            finalizePendingClose()
        }

        when (phase) {
            Phase.EXCLUDED_STARTUP -> {
                // Spec: only startup before the first rendered (visible) frame is excluded.
                if (awaitingReveal) {
                    hiddenFrameRendered = true
                } else if (scoringArmed) {
                    if (revealNs >= 0L && renderTimeNs < revealNs) {
                        // Rendered while covered, delivered after the reveal: it became visible
                        // at the reveal, so scoring (and drop counting) starts there.
                        openAt(revealNs, countersRendered, countersDropped)
                    } else {
                        // First visible frame: drops count from its render moment, not from this
                        // (later) callback delivery.
                        openAt(renderTimeNs, countersRendered, countersDropped)
                        lastFrameInIntervalNs = renderTimeNs
                    }
                }
            }

            Phase.EXCLUDED_PENDING_READY -> {
                // Ignore stale pre-STATE_READY frames during seek/switch.
            }

            Phase.EXCLUDED_WAIT_FIRST_FRAME_AFTER_READY -> {
                // A late callback for a frame rendered before STATE_READY does not start the cooldown.
                if (renderTimeNs < readyNs) return
                // First frame rendered after STATE_READY: record seek latency and start 2 s cooldown.
                seekPendingStartMonoMs?.let { startMs ->
                    seekLatenciesMs.add((nowMonoMs - startMs).coerceAtLeast(0L))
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

            Phase.ELIGIBLE -> {
                checkStartEdgeAndRecordFrame(renderTimeNs)
            }

            Phase.EXCLUDED_PAUSED,
            Phase.EXCLUDED_POST_WINDOW,
            -> Unit
        }
    }

    @Synchronized
    fun onScoredWindowClosed(
        nowNs: Long,
        countersRendered: Long,
        countersDropped: Long,
    ) {
        updateLatestCounters(countersRendered, countersDropped)
        if (phase == Phase.EXCLUDED_POST_READY_COOLDOWN) {
            sampleBeforeBoundary(nowNs, countersRendered, countersDropped)
            if (scoringArmed && nowNs >= cooldownEndNs) openAtCooldownBoundary(countersRendered, countersDropped)
        }
        if (phase == Phase.ELIGIBLE) {
            closeEligibleInterval(nowNs, countersRendered, countersDropped)
        }
        phase = Phase.EXCLUDED_POST_WINDOW
    }

    @Synchronized
    fun snapshot(): Snapshot {
        // Report a still-pending end edge as it stands now without finalizing it, so callbacks
        // that arrive later for frames rendered before the boundary can still correct it.
        val reported = freezes + listOfNotNull(pendingClose?.provisionalEndEdge())
        val total = eligibleRenderedFrames + eligibleDroppedFrames
        val dropRatePct = if (total <= 0L) 0.0 else (eligibleDroppedFrames.toDouble() / total.toDouble()) * 100.0
        val maxFreeze = reported.maxOfOrNull { it.durationMs } ?: 0.0
        return Snapshot(
            eligibleDurationMs = totalEligibleDurationNs / 1_000_000L,
            onFrameRenderedCallbacks = onFrameRenderedCallbacks,
            decoderCountersTotalRendered = lastKnownRenderedCounters,
            decoderCountersTotalDropped = lastKnownDroppedCounters,
            eligibleRenderedFrames = eligibleRenderedFrames,
            eligibleDroppedFrames = eligibleDroppedFrames,
            eligibleDropRatePct = dropRatePct,
            freezeCount = reported.size,
            maxFreezeMs = maxFreeze,
            freezes = reported,
            seekLatenciesMs = seekLatenciesMs.toList(),
        )
    }

    private fun openEligibleInterval(
        startNs: Long,
        countersRendered: Long,
        countersDropped: Long,
    ) {
        phase = Phase.ELIGIBLE
        intervalStartNs = startNs
        lastFrameInIntervalNs = -1L
        intervalStartRendered = countersRendered
        intervalStartDropped = countersDropped
    }

    private fun checkStartEdgeAndRecordFrame(renderTimeNs: Long) {
        // A late callback for a frame rendered before this interval opened belongs to no interval.
        if (renderTimeNs < intervalStartNs) return
        recordGap(lastFrameInIntervalNs, intervalStartNs, renderTimeNs)
        lastFrameInIntervalNs = renderTimeNs
    }

    private fun closeEligibleInterval(
        endNs: Long,
        countersRendered: Long,
        countersDropped: Long,
    ) {
        val clampedEndNs = maxOf(endNs, intervalStartNs)
        totalEligibleDurationNs += (clampedEndNs - intervalStartNs)
        // The end-edge gap is scored once every callback rendered at or before the boundary has arrived.
        finalizePendingClose()
        pendingClose = PendingClose(
            startNs = intervalStartNs,
            endNs = clampedEndNs,
            lastFrameNs = lastFrameInIntervalNs,
        )

        val deltaRendered = (countersRendered - intervalStartRendered).coerceAtLeast(0L)
        val deltaDropped = (countersDropped - intervalStartDropped).coerceAtLeast(0L)
        eligibleRenderedFrames += deltaRendered
        eligibleDroppedFrames += deltaDropped
        lastFrameInIntervalNs = -1L
    }

    /** Gap that a callback-delivered frame at [renderTimeNs] closes inside a pending or open interval. */
    private fun recordGap(previousNs: Long, intervalStart: Long, renderTimeNs: Long) {
        if (previousNs < 0L) {
            val startGapNs = renderTimeNs - intervalStart
            if (startGapNs >= freezeThresholdNs) {
                freezes.add(FreezeEvent(intervalStart, renderTimeNs, startGapNs / 1_000_000.0, FreezeKind.INTERVAL_START_EDGE))
            }
        } else {
            val gapNs = renderTimeNs - previousNs
            if (gapNs >= freezeThresholdNs) {
                freezes.add(FreezeEvent(previousNs, renderTimeNs, gapNs / 1_000_000.0, FreezeKind.INTER_FRAME))
            }
        }
    }

    private fun finalizePendingClose() {
        val pending = pendingClose ?: return
        pendingClose = null
        pending.provisionalEndEdge()?.let { freezes.add(it) }
    }

    private fun sampleBeforeBoundary(eventNs: Long, countersRendered: Long, countersDropped: Long) {
        if (eventNs <= cooldownEndNs) {
            boundarySampleRendered = countersRendered
            boundarySampleDropped = countersDropped
        }
    }

    private fun openAtCooldownBoundary(countersRendered: Long, countersDropped: Long) {
        val rendered = if (boundarySampleRendered >= 0L) boundarySampleRendered else countersRendered
        val dropped = if (boundarySampleDropped >= 0L) boundarySampleDropped else countersDropped
        openEligibleInterval(cooldownEndNs, rendered, dropped)
        boundarySampleRendered = -1L
        boundarySampleDropped = -1L
    }

    private fun recordStartupTransition(renderTimeNs: Long) {
        if (startupTransitionGapMs >= 0.0) return
        if (startupFirstFrameNs < 0L) {
            startupFirstFrameNs = renderTimeNs
        } else {
            startupTransitionGapMs = (renderTimeNs - startupFirstFrameNs).coerceAtLeast(0L) / 1_000_000.0
        }
    }

    /** Record-only diagnostic: gap between the first and second rendered frames of the session (-1 if unknown). */
    @Synchronized
    internal fun startupTransitionGapMs(): Double = startupTransitionGapMs

    /** End of the running post-READY cooldown, or null when the tracker is not in that cooldown. */
    @Synchronized
    internal fun pendingCooldownEndNs(): Long? =
        if (phase == Phase.EXCLUDED_POST_READY_COOLDOWN) cooldownEndNs else null

    @Synchronized
    internal fun estimatedCallbackLagMs(): Double = estimatedCallbackLagNs() / 1_000_000.0

    private inner class PendingClose(
        val startNs: Long,
        val endNs: Long,
        var lastFrameNs: Long,
    ) {
        fun recordFrame(renderTimeNs: Long) {
            if (renderTimeNs < startNs) return
            recordGap(lastFrameNs, startNs, renderTimeNs)
            lastFrameNs = renderTimeNs
        }

        fun provisionalEndEdge(): FreezeEvent? {
            val anchorNs = if (lastFrameNs >= 0L) lastFrameNs else startNs
            val endGapNs = endNs - anchorNs
            return if (endGapNs >= freezeThresholdNs) {
                FreezeEvent(anchorNs, endNs, endGapNs / 1_000_000.0, FreezeKind.INTERVAL_END_EDGE)
            } else {
                null
            }
        }
    }

    private fun recordCallbackDeliveryLag(rawLagNs: Long) {
        val clamped = rawLagNs.coerceIn(0L, MAX_CALLBACK_DELIVERY_LAG_NS)
        callbackLagSamplesNs[callbackLagCursor] = clamped
        callbackLagCursor = (callbackLagCursor + 1) % CALLBACK_LAG_WINDOW
        if (callbackLagSampleCount < CALLBACK_LAG_WINDOW) {
            callbackLagSampleCount++
        }
    }

    private fun estimatedCallbackLagNs(): Long {
        if (callbackLagSampleCount == 0) return 0L
        val copy = callbackLagSamplesNs.copyOf(callbackLagSampleCount)
        copy.sort()
        return copy[copy.size / 2]
    }

    private fun sample(timeNs: Long, rendered: Long, dropped: Long) {
        counterHistory.addLast(longArrayOf(timeNs, rendered, dropped))
        while (counterHistory.size > COUNTER_HISTORY) counterHistory.removeFirst()
    }

    /** Opens at [startNs] with the latest counter sample taken at or before it (else the given counters). */
    private fun openAt(startNs: Long, countersRendered: Long, countersDropped: Long) {
        val before = counterHistory.lastOrNull { it[0] <= startNs }
        openEligibleInterval(startNs, before?.get(1) ?: countersRendered, before?.get(2) ?: countersDropped)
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
