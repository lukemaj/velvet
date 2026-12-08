package com.velvet.feature.player

import com.velvet.feature.api.SkipSegment
import com.velvet.feature.api.SourceOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlayerLogicTest {
    private val intro = listOf(SkipSegment(50_000L, 181_000L, "Skip Intro"))

    @Test
    fun hiddenHudPollsEveryThreeSecondsAwayFromSegments() {
        assertEquals(3_000L, hiddenPollDelayMs(0L, intro))
        assertEquals(3_000L, hiddenPollDelayMs(100_000L, intro))
        assertEquals(3_000L, hiddenPollDelayMs(600_000L, intro))
        assertEquals(3_000L, hiddenPollDelayMs(10_000L, emptyList()))
    }

    @Test
    fun hiddenHudPollsEveryHalfSecondNearASegmentEdge() {
        assertEquals(500L, hiddenPollDelayMs(45_000L, intro))
        assertEquals(500L, hiddenPollDelayMs(52_000L, intro))
        assertEquals(500L, hiddenPollDelayMs(178_000L, intro))
        assertEquals(500L, hiddenPollDelayMs(186_000L, intro))
        assertEquals(3_000L, hiddenPollDelayMs(44_999L, intro))
    }

    @Test
    fun aSegmentIsActiveFromItsStartUntilItsEnd() {
        assertNull(activeSegment(49_999L, intro))
        assertEquals("Skip Intro", activeSegment(50_000L, intro)?.label)
        assertEquals("Skip Intro", activeSegment(180_999L, intro)?.label)
        assertNull(activeSegment(181_000L, intro))
    }

    @Test
    fun clockShowsHoursOnlyWhenThereAreAny() {
        assertEquals("2:14", clock(134_000L))
        assertEquals("49:46", clock(2_986_000L))
        assertEquals("1:02:05", clock(3_725_000L))
        assertEquals("0:00", clock(-5L))
    }

    @Test
    fun pcmBadgeNamesTheLayoutAndTheCodec() {
        val trueHd = SourceOption("s", "4K", "Dolby Vision", "TrueHD 7.1 Atmos", "61.2 GB", "Relay", decodesToPcm = true)
        assertEquals("PCM 7.1" to "TrueHD decoded on TV", pcmBadge(trueHd))
    }
}
