package com.velvet.player

/** First moment video is visible after the startup cover lifts (render time if already uncovered). */
internal object VideoVisibleClock {
    fun visibleAtNs(revealNs: Long, firstRenderNs: Long): Long = maxOf(revealNs, firstRenderNs)
}

/**
 * Decides when the first decoded video frame may become visible at startup.
 * Keeps video covered until audio playout advances (preventing a still first frame during
 * passthrough AudioTrack bring-up), or reveals on frame 2 without audio, frame 1 when paused, or timeout.
 */
internal class StartupVideoGate {
    enum class Reason { AUDIO_PLAYOUT_STARTED, NO_AUDIO_TRACK, PAUSED, TIMEOUT }

    var revealed: Boolean = false
        private set
    private var audioExpected: Boolean = true
    private var framesRendered: Int = 0
    private var paused: Boolean = false

    fun reset() {
        revealed = false
        audioExpected = true
        framesRendered = 0
        paused = false
    }

    fun onResumed() {
        paused = false
    }

    fun onPausedStartup(): Reason? {
        paused = true
        return if (framesRendered >= 1) reveal(Reason.PAUSED) else null
    }

    fun onFrameRendered(): Reason? {
        framesRendered++
        return when {
            paused -> reveal(Reason.PAUSED)
            !audioExpected && framesRendered >= 2 -> reveal(Reason.NO_AUDIO_TRACK)
            else -> null
        }
    }

    fun onAudioPositionAdvancing(): Reason? = reveal(Reason.AUDIO_PLAYOUT_STARTED)

    fun onAudioTrackSelected(selected: Boolean): Reason? {
        audioExpected = selected
        return if (!selected && framesRendered >= 2) reveal(Reason.NO_AUDIO_TRACK) else null
    }

    fun onTimeout(): Reason? = if (framesRendered > 0) reveal(Reason.TIMEOUT) else null

    private fun reveal(reason: Reason): Reason? {
        if (revealed) return null
        revealed = true
        return reason
    }

    companion object {
        const val REVEAL_TIMEOUT_MS = 3_000L
    }
}

/** Coordinates startup black cover, reveal timeout, and first-visible-video reporting (main thread). */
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

    fun reset() {
        gate.reset()
        firstRenderNs = -1L
        revealNs = -1L
        visibleReported = false
        effects.cancelRevealTimeout()
        effects.setCovered(true)
    }

    fun onFrameRendered(renderNs: Long, nowNs: Long) {
        if (firstRenderNs < 0L) {
            firstRenderNs = renderNs
            if (!gate.revealed) effects.scheduleRevealTimeout(StartupVideoGate.REVEAL_TIMEOUT_MS)
        }
        if (gate.revealed) reportVisible(VideoVisibleClock.visibleAtNs(revealNs, renderNs))
        else reveal(gate.onFrameRendered(), nowNs)
    }

    fun onAudioPlayoutStarted(nowNs: Long) = reveal(gate.onAudioPositionAdvancing(), nowNs)
    fun onAudioTrackSelected(selected: Boolean, nowNs: Long) = reveal(gate.onAudioTrackSelected(selected), nowNs)
    fun onRevealTimeout(nowNs: Long) = reveal(gate.onTimeout(), nowNs)
    fun onPausedStartup(nowNs: Long) = reveal(gate.onPausedStartup(), nowNs)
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
