package com.velvet.player

import org.junit.Assert.assertEquals
import org.junit.Test

class SubtitleCueCounterTest {
    @Test
    fun onlyCuesInsideTheWindowCountAndAfterSeekOnlyAfterTheWindowsFirstSeek() {
        val counter = SubtitleCueCounter()
        counter.onCues(true) // before the window (startup): not counted
        counter.onSeekStarted() // a seek before the window does not arm the after-seek count
        counter.onWindowStarted()
        counter.onCues(true)
        counter.onCues(false) // an empty cue group is not a visible cue
        assertEquals(1, counter.inWindow)
        assertEquals(0, counter.inWindowAfterSeek)
        counter.onSeekStarted()
        counter.onCues(true)
        counter.onWindowClosed()
        counter.onCues(true) // tail: not counted
        assertEquals(2, counter.inWindow)
        assertEquals(1, counter.inWindowAfterSeek)
    }
}
