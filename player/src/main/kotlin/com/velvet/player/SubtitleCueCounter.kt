package com.velvet.player

/**
 * Counts visible subtitle cues for the subtitle gate: only cues shown inside the scored window
 * count, and those after the window's first seek are counted separately, so subtitles that
 * vanish after a seek leave that count at zero.
 */
internal class SubtitleCueCounter {
    var inWindow: Int = 0
        private set
    var inWindowAfterSeek: Int = 0
        private set
    private var windowOpen = false
    val isWindowOpen: Boolean get() = windowOpen
    private var seekSeen = false

    fun reset() {
        inWindow = 0
        inWindowAfterSeek = 0
        windowOpen = false
        seekSeen = false
    }

    fun onWindowStarted() {
        windowOpen = true
    }

    fun onWindowClosed() {
        windowOpen = false
    }

    /** A seek inside the scored window (seeks before it do not count). */
    fun onSeekStarted() {
        if (windowOpen) seekSeen = true
    }

    fun onCues(hasVisibleCue: Boolean) {
        if (!hasVisibleCue || !windowOpen) return
        inWindow++
        if (seekSeen) inWindowAfterSeek++
    }
}
