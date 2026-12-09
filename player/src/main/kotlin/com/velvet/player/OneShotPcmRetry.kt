package com.velvet.player

/**
 * One-shot PCM fallback after an AudioSink failure. The rebuilt player starts like a new
 * startup: the video is covered again until audio playout restarts, and the restart is excluded
 * from scoring like a track switch.
 */
internal class OneShotPcmRetry(
    private val gate: StartupVideoGate,
    private val tracker: () -> EligibleIntervalMetricsTracker,
    private val cover: () -> Unit,
    private val rebuild: (positionMs: Long) -> Unit,
) {
    var used: Boolean = false
        private set

    fun reset() {
        used = false
    }

    /** Returns false when the one retry was already used. */
    fun onAudioSinkFailure(positionMs: Long, nowNs: Long, nowMonoMs: Long, counters: Pair<Long, Long>): Boolean {
        if (used) return false
        used = true
        tracker().onSeekOrTrackSwitchStarted(
            nowNs = nowNs,
            nowMonoMs = nowMonoMs,
            countersRendered = counters.first,
            countersDropped = counters.second,
            recordSeekLatency = false,
        )
        gate.reset()
        cover()
        rebuild(positionMs)
        return true
    }
}
