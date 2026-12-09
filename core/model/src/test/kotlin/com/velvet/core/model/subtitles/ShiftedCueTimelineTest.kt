package com.velvet.core.model.subtitles

import com.velvet.core.model.StreamSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ShiftedCueTimelineTest {

    private data class Sample(val cue: String, val startMs: Long, val durationMs: Long)

    private data class Case(
        val name: String,
        val samples: List<Sample>,
        val positionMs: Long,
        val offsetMs: Long,
        val expected: List<String>,
    )

    private val overlapping = listOf(Sample("A", 1_000, 2_000), Sample("B", 2_000, 2_000))
    private val withSign = listOf(Sample("sign", 0, 600_000), Sample("D1", 100_000, 1_000), Sample("D2", 400_000, 1_000))

    private val cases = listOf(
        Case("overlapping cues both show", overlapping, 2_500, 0, listOf("A", "B")),
        Case("end is exclusive", overlapping, 3_000, 0, listOf("B")),
        Case("positive offset: not yet shown", overlapping, 1_200, 500, emptyList()),
        Case("positive offset: shown later", overlapping, 1_600, 500, listOf("A")),
        Case("positive offset: kept on screen past its own end", overlapping, 3_500, 1_000, listOf("A", "B")),
        Case("negative offset: shown earlier", overlapping, 600, -500, listOf("A")),
        Case("negative offset: gone earlier", overlapping, 3_600, -500, emptyList()),
        Case("a ten-minute sign is found far from its start, with the dialogue", withSign, 400_500, 0, listOf("sign", "D2")),
        Case("a ten-minute sign under an offset", withSign, 100_700, 200, listOf("sign", "D1")),
        Case("after the sign", withSign, 600_000, 0, emptyList()),
        Case("before every cue", overlapping, 500, 0, emptyList()),
        Case("no cues", emptyList(), 1_000, 0, emptyList()),
    )

    private fun timeline(samples: List<Sample>) =
        ShiftedCueTimeline<String>().apply { samples.forEach { add(it.startMs * 1000, it.durationMs * 1000, listOf(it.cue)) } }

    @Test
    fun activeCuesTable() {
        val failures = cases.mapNotNull { case ->
            val actual = timeline(case.samples).activeAt(case.positionMs * 1000, case.offsetMs * 1000).flatMap { it.cues }
            if (actual == case.expected) null else "${case.name}: expected ${case.expected}, got $actual"
        }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    @Test
    fun overlappingCuesComeOutInStockMedia3Order() {
        // A 59 s sign and a 3 s line starting together: the longer first, as MergingCuesResolver does.
        val t = timeline(listOf(Sample("line", 10_000, 3_000), Sample("sign", 10_000, 59_000)))
        assertEquals(listOf("sign", "line"), t.activeAt(11_000_000, 0).flatMap { it.cues })
        // Earlier start first even when shorter; equal start and length keep the order read.
        val u = timeline(listOf(Sample("late", 2_000, 50_000), Sample("early", 1_000, 2_000), Sample("x", 1_000, 2_000)))
        assertEquals(listOf("early", "x", "late"), u.activeAt(2_500_000, 0).flatMap { it.cues })
    }

    @Test
    fun anOffsetChangeChangesTheCueOnScreenWithoutRereading() {
        val t = timeline(overlapping)
        val before = t.activeAt(3_500_000, 0)
        val after = t.activeAt(3_500_000, 1_000_000)
        assertEquals(listOf("B"), before.flatMap { it.cues })
        assertEquals(listOf("A", "B"), after.flatMap { it.cues })
        // The same entry objects come back, so an unchanged set compares equal and a changed one does not.
        assertEquals(before, t.activeAt(3_600_000, 0))
        assertNotEquals(before, after)
    }

    @Test
    fun lateSampleKeepsStartOrder() {
        val t = ShiftedCueTimeline<String>()
        t.add(2_000_000, 2_000_000, listOf("B"))
        t.add(1_000_000, 2_000_000, listOf("A"))
        assertEquals(listOf("A", "B"), t.activeAt(2_500_000, 0).flatMap { it.cues })
        assertEquals(listOf(1_000_000L, 2_000_000L), t.startsUs)
    }

    @Test
    fun aSampleDeliveredAgainIsIgnored() {
        val t = timeline(overlapping)
        assertNull(t.add(1_000_000, 2_000_000, listOf("A")))
        assertNotNull(t.add(1_000_000, 1_000_000, listOf("A")))
        assertNotNull(t.add(1_000_000, 2_000_000, listOf("A2")))
        assertEquals(listOf("A", "A2", "B"), t.activeAt(2_200_000, 0).flatMap { it.cues })
    }

    @Test
    fun theWholeTimelineIsKeptSoALargeOffsetChangeBringsOldCuesBack() {
        val t = timeline(listOf(Sample("A", 0, 1_000), Sample("B", 10_000, 1_000), Sample("C", 600_000, 1_000)))
        assertEquals(listOf("C"), t.activeAt(600_500_000, 0).flatMap { it.cues })
        assertEquals(listOf("A"), t.activeAt(600_500_000, 600_000_000).flatMap { it.cues })
        assertEquals(3, t.size)
    }

    @Test
    fun aLongRunningSignDoesNotShieldEndedCuesFromEviction() {
        val t = timeline(listOf(Sample("sign", 0, 600_000), Sample("D1", 1_000, 1_000), Sample("D2", 3_000, 1_000)))
        assertEquals(listOf("D1", "D2"), t.endedBy(5_000_000, 0).flatMap { it.cues })
        assertEquals(listOf("D1"), t.endedBy(5_000_000, 2_500_000).flatMap { it.cues })
        assertEquals(listOf("D2"), t.startingAfter(2_000_000).flatMap { it.cues })
        t.remove(t.endedBy(5_000_000, 0).first())
        assertEquals(listOf("sign"), t.activeAt(1_500_000, 0).flatMap { it.cues })
    }

    @Test
    fun theCueThatEndedLongestAgoIsEvictedFirstEvenWhenItStartedLater() {
        // A long cue started first but ended last; the short one started later but ended long ago.
        val t = timeline(listOf(Sample("long", 0, 50_000), Sample("short", 10_000, 2_000)))
        assertEquals(listOf("short", "long"), t.endedBy(60_000_000, 0).flatMap { it.cues })
    }

    @Test
    fun theLatestEndIsRecomputedOnceAfterABatchOfRemovals() {
        val t = timeline((0 until 50).map { Sample("S$it", it * 1_000L, 1_000) })
        t.endedBy(60_000_000, 0).forEach { t.remove(it) } // the one with the latest end included
        assertEquals("no scan while removing", 0, t.maxEndRecomputes)
        assertFalse(t.hasCuesAfter(0, 0))
        assertFalse(t.hasCuesAfter(0, 0))
        assertEquals("one scan, on the first query", 1, t.maxEndRecomputes)
    }

    @Test
    fun whetherAnythingIsLeftComesWithoutAScan() {
        val t = timeline(overlapping + Sample("sign", 0, 600_000))
        assertTrue(t.hasCuesAfter(599_000_000, 0))
        assertFalse(t.hasCuesAfter(600_000_000, 0))
        assertTrue(t.hasCuesAfter(600_000_000, 500_000))
        t.remove(t.activeAt(1_000, 0).single()) // the sign
        assertFalse(t.hasCuesAfter(4_000_000, 0))
        t.clear()
        assertFalse(t.hasCuesAfter(0, 0))
    }

    @Test
    fun offsetKeyHashesTheSourceAndSeparatesReleases() {
        val a = SubtitleOffsetKey.of("tt0000001", "tt0000001:1:2", StreamSource.RemoteTorrent("ABCDEF", fileIdx = 1), SubtitleOffsetKey.embeddedTrack("3"))
        val sameLowercase = SubtitleOffsetKey.of("tt0000001", "tt0000001:1:2", StreamSource.RemoteTorrent("abcdef", fileIdx = 1), SubtitleOffsetKey.embeddedTrack("3"))
        val otherFile = SubtitleOffsetKey.of("tt0000001", "tt0000001:1:2", StreamSource.RemoteTorrent("abcdef", fileIdx = 2), SubtitleOffsetKey.embeddedTrack("3"))
        val http = SubtitleOffsetKey.of("tt0000001", "tt0000001", StreamSource.DirectHttp("https://example.invalid/v.mkv"), SubtitleOffsetKey.embeddedTrack("3"))
        assertEquals(a, sameLowercase)
        assertNotEquals(a.sourceKey, otherFile.sourceKey)
        assertTrue(a.sourceKey.matches(Regex("torrent:[0-9a-f]{64}")))
        assertTrue(http.sourceKey.matches(Regex("http:[0-9a-f]{64}")))
        assertFalse(a.sourceKey.contains("abcdef"))
        val addon = SubtitleOffsetKey.addonTrack("https://subs.example.invalid/1.srt?token=x")
        assertTrue(addon.matches(Regex("addon:[0-9a-f]{64}")))
        assertNotEquals(a, a.copy(trackKey = addon))
    }

    @Test
    fun remoteStepsMatchStremio() {
        data class Step(val name: String, val actual: Long, val expected: Long)
        val steps = listOf(
            Step("press later", SubtitleOffsetSteps.press(0, +1), 100),
            Step("press earlier", SubtitleOffsetSteps.press(0, -1), -100),
            Step("press earlier past zero", SubtitleOffsetSteps.press(-1_900, -1), -2_000),
            Step("off-grid value snaps down when going later", SubtitleOffsetSteps.press(250, +1), 300),
            Step("off-grid value snaps up when going earlier", SubtitleOffsetSteps.press(250, -1), 200),
            Step("negative off-grid going later", SubtitleOffsetSteps.press(-250, +1), -200),
            Step("held under a second: 3 steps", SubtitleOffsetSteps.repeat(0, +1, 400), 300),
            Step("held 1.5 s: 4 steps", SubtitleOffsetSteps.repeat(1_000, -1, 1_500), 600),
            Step("held 3 s: 6 steps", SubtitleOffsetSteps.repeat(0, +1, 3_000), 600),
            Step("held 10 s: still 6 steps", SubtitleOffsetSteps.repeat(0, -1, 10_000), -600),
            Step("no limit", SubtitleOffsetSteps.press(600_000, +1), 600_100),
        )
        val failures = steps.filter { it.actual != it.expected }.map { "${it.name}: expected ${it.expected}, got ${it.actual}" }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }
}
