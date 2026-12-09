package com.velvet.player

/**
 * Owns what the viewer sees at the start of playback (main thread only):
 * - the black cover over the video until audio playout starts ([StartupVideoGate]);
 * - the reveal, reported once with the time the first frame stayed covered;
 * - the first moment video is actually on screen after the reveal, which is where the scored
 *   window starts (a frame rendered while covered is visible at the reveal; if audio came first,
 *   the screen stays black until the first frame is rendered);
 * - a fresh startup after a player rebuild (PCM one-shot retry), which covers the video again.
 * The controller forwards events and performs the [Effects].
 */
internal class StartupCoordinator(private val effects: Effects) {
    interface Effects {
        fun setCovered(covered: Boolean)
        fun scheduleRevealTimeout(delayMs: Long)
        fun cancelRevealTimeout()
        fun revealed(revealNs: Long, reason: StartupVideoGate.Reason, coveredAfterFirstFrameMs: Double)
        fun videoVisible(visibleNs: Long)
    }

    private val gate = StartupVideoGate()
    private var firstRenderNs = -1L
    private var revealNs = -1L
    private var visibleReported = false

    val revealed: Boolean get() = gate.revealed

    /** A new startup (new request or a rebuilt player): cover the video until audio plays again. */
    fun reset() {
        gate.reset()
        firstRenderNs = -1L
        revealNs = -1L
        visibleReported = false
        effects.cancelRevealTimeout()
        effects.setCovered(true)
    }

    /**
     * A rendered frame's render time (posted from the codec callback thread), processed at [nowNs].
     * A reveal triggered by a frame (no audio track) uncovers the video now, so that is when the
     * viewer first sees it, not the frame's earlier render time.
     */
    fun onFrameRendered(renderNs: Long, nowNs: Long) {
        if (firstRenderNs < 0L) {
            firstRenderNs = renderNs
            if (!gate.revealed) effects.scheduleRevealTimeout(StartupVideoGate.REVEAL_TIMEOUT_MS)
        }
        if (gate.revealed) {
            reportVisible(VideoVisibleClock.visibleAtNs(revealNs, renderNs))
        } else {
            reveal(gate.onFrameRendered(), nowNs)
        }
    }

    fun onAudioPlayoutStarted(nowNs: Long) = reveal(gate.onAudioPositionAdvancing(), nowNs)

    fun onAudioTrackSelected(selected: Boolean, nowNs: Long) = reveal(gate.onAudioTrackSelected(selected), nowNs)

    fun onRevealTimeout(nowNs: Long) = reveal(gate.onTimeout(), nowNs)

    /** The startup runs paused (a rebuild while the viewer had paused): reveal at the first frame. */
    fun onPausedStartup(nowNs: Long) = reveal(gate.onPausedStartup(), nowNs)

    /** The viewer resumed before the reveal: wait for audio playout again. */
    fun onPlaybackResumed() = gate.onResumed()

    private fun reveal(reason: StartupVideoGate.Reason?, nowNs: Long) {
        if (reason == null) return
        revealNs = nowNs
        effects.cancelRevealTimeout()
        effects.setCovered(false)
        val coveredMs = if (firstRenderNs >= 0L) (nowNs - firstRenderNs) / 1_000_000.0 else -1.0
        effects.revealed(nowNs, reason, coveredMs)
        if (firstRenderNs >= 0L) reportVisible(VideoVisibleClock.visibleAtNs(nowNs, firstRenderNs))
    }

    private fun reportVisible(visibleNs: Long) {
        if (visibleReported) return
        visibleReported = true
        effects.videoVisible(visibleNs)
    }
}
