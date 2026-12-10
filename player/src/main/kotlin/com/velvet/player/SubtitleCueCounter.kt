package com.velvet.player

/** Counts visible subtitle cues inside the scored window and after its first seek. */
internal class SubtitleCueCounter {
    var inWindow = 0
        private set
    var inWindowAfterSeek = 0
        private set
    var isWindowOpen = false
        private set
    private var seekSeen = false

    fun reset() { inWindow = 0; inWindowAfterSeek = 0; isWindowOpen = false; seekSeen = false }
    fun onWindowStarted() { isWindowOpen = true }
    fun onWindowClosed() { isWindowOpen = false }
    fun onSeekStarted() { if (isWindowOpen) seekSeen = true }

    fun onCues(hasVisibleCue: Boolean) {
        if (!hasVisibleCue || !isWindowOpen) return
        inWindow++
        if (seekSeen) inWindowAfterSeek++
    }
}
