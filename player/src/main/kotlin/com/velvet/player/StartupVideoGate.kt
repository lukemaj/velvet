package com.velvet.player

/**
 * Decides when the first decoded video frame may become visible at startup.
 *
 * Media3 renders the first frame as soon as playback starts, then paces later frames off the
 * audio clock. With audio passthrough the AudioTrack needs time before its position advances,
 * so without this gate the viewer sees a still first frame for that whole time. The gate keeps
 * the video covered until audio playout has started, so the first visible picture is already
 * moving. Without an audio track it reveals on the second rendered frame; a timeout keeps a
 * stalled audio start from hiding video indefinitely.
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

    /** The viewer resumed: audio is expected again, so the paused-startup rule no longer applies. */
    fun onResumed() {
        paused = false
    }

    /** Startup while paused: no audio will play, so the first rendered frame is what the viewer should see. */
    fun onPausedStartup(): Reason? {
        paused = true
        return if (framesRendered >= 1) reveal(Reason.PAUSED) else null
    }

    /** Returns the reveal reason when this frame should end the hidden startup. */
    fun onFrameRendered(): Reason? {
        framesRendered++
        if (paused) return reveal(Reason.PAUSED)
        return if (!audioExpected && framesRendered >= 2) reveal(Reason.NO_AUDIO_TRACK) else null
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
