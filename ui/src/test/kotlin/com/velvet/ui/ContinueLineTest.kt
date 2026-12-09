package com.velvet.ui

import com.velvet.feature.api.WatchProgress
import org.junit.Assert.assertEquals
import org.junit.Test

/** What a Continue Watching card says under the title's name. */
class ContinueLineTest {
    @Test
    fun whatIsLeftIsSaidOnlyWhenTheLengthIsKnown() {
        assertEquals("S2 · E4 · 31 min left", continueLine(WatchProgress(2, 4, 0.4f, 31)))
        assertEquals("48 min left", continueLine(WatchProgress(fraction = 0.6f, remainingMinutes = 48)))
        // No length: the episode alone, or nothing at all for a film.
        assertEquals("S2 · E4", continueLine(WatchProgress(2, 4, 0f, null)))
        assertEquals("", continueLine(WatchProgress(fraction = 0f, remainingMinutes = null)))
    }
}
