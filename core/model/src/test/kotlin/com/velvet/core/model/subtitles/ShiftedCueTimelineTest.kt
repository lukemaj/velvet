package com.velvet.core.model.subtitles

import com.velvet.core.model.StreamSource
import com.velvet.core.model.subtitles.ShiftedCueTimeline.Mode.MERGE
import com.velvet.core.model.subtitles.ShiftedCueTimeline.Mode.REPLACE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ShiftedCueTimelineTest {

    private data class Sample(val cue: String, val startMs: Long, val durationMs: Long?)

    private data class Case(
        val name: String,
        val mode: ShiftedCueTimeline.Mode,
        val samples: List<Sample>,
        val positionMs: Long,
        val offsetMs: Long,
        val expected: List<String>,
    )

    private val overlapping = listOf(Sample("A", 1_000, 2_000), Sample("B", 2_000, 2_000))
    private val openEnded = listOf(Sample("A", 1_000, null), Sample("B", 5_000, 1_000))
    private val replacing = listOf(Sample("A", 1_000, null), Sample("B", 3_000, null))

    private val cases = listOf(
        Case("merge: overlapping cues both show", MERGE, overlapping, 2_500, 0, listOf("A", "B")),
        Case("merge: end is exclusive", MERGE, overlapping, 3_000, 0, listOf("B")),
        Case("positive offset: not yet shown", MERGE, overlapping, 1_200, 500, emptyList()),
        Case("positive offset: shown later", MERGE, overlapping, 1_600, 500, listOf("A")),
        Case("positive offset: kept on screen past its own end", MERGE, overlapping, 3_500, 1_000, listOf("A", "B")),
        Case("negative offset: shown earlier", MERGE, overlapping, 600, -500, listOf("A")),
        Case("negative offset: gone earlier", MERGE, overlapping, 3_600, -500, emptyList()),
        Case("merge: open-ended lasts until the next start", MERGE, openEnded, 4_900, 0, listOf("A")),
        Case("merge: open-ended ends at the next start", MERGE, openEnded, 5_000, 0, listOf("B")),
        Case("merge: open-ended shifted with the offset", MERGE, openEnded, 5_200, 250, listOf("A")),
        Case("merge vs replace, same samples: merge shows both overlapping cues", MERGE, overlapping, 2_500, 0, listOf("A", "B")),
        Case("merge vs replace, same samples: replace shows only the latest", REPLACE, overlapping, 2_500, 0, listOf("B")),
        Case("merge vs replace: replace ends the earlier cue when the next starts", REPLACE, overlapping, 2_000, 0, listOf("B")),
        Case("replace: latest started entry shows", REPLACE, replacing, 2_000, 0, listOf("A")),
        Case("replace: next entry replaces it", REPLACE, replacing, 3_200, 0, listOf("B")),
        Case("replace: shifted earlier", REPLACE, replacing, 2_000, -1_000, listOf("B")),
        Case("replace: shifted later", REPLACE, replacing, 3_200, 250, listOf("A")),
        Case("replace: an entry with an end clears at its end", REPLACE, listOf(Sample("A", 1_000, 1_000), Sample("B", 3_000, null)), 2_500, 0, emptyList()),
        Case("before every cue", REPLACE, replacing, 500, 0, emptyList()),
        Case("no cues", MERGE, emptyList(), 1_000, 0, emptyList()),
    )

    private fun timeline(mode: ShiftedCueTimeline.Mode, samples: List<Sample>) =
        ShiftedCueTimeline<String>(mode).apply {
            samples.forEach { add(it.startMs * 1000, it.durationMs?.let { d -> d * 1000 }, listOf(it.cue)) }
        }

    @Test
    fun activeCuesTable() {
        val failures = cases.mapNotNull { case ->
            val actual = timeline(case.mode, case.samples)
                .activeAt(case.positionMs * 1000, case.offsetMs * 1000)
                .flatMap { it.cues }
            if (actual == case.expected) null else "${case.name}: expected ${case.expected}, got $actual"
        }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    @Test
    fun anOffsetChangeChangesTheCueOnScreenWithoutRereading() {
        val t = timeline(MERGE, overlapping)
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
        val t = ShiftedCueTimeline<String>(MERGE)
        t.add(2_000_000, 2_000_000, listOf("B"))
        t.add(1_000_000, 2_000_000, listOf("A"))
        assertEquals(listOf("A", "B"), t.activeAt(2_500_000, 0).flatMap { it.cues })
    }

    @Test
    fun aSampleDeliveredAgainIsIgnored() {
        val t = timeline(MERGE, overlapping)
        assertFalse(t.add(1_000_000, 2_000_000, listOf("A")))
        assertTrue(t.add(1_000_000, 1_000_000, listOf("A")))
        assertTrue(t.add(1_000_000, 2_000_000, listOf("A2")))
        assertEquals(listOf("A", "A2", "B"), t.activeAt(2_200_000, 0).flatMap { it.cues })
    }

    @Test
    fun theWholeTimelineIsKeptSoALargeOffsetChangeBringsOldCuesBack() {
        val spread = listOf(Sample("A", 0, 1_000), Sample("B", 10_000, 1_000), Sample("C", 600_000, 1_000))
        val t = timeline(MERGE, spread)
        assertEquals(listOf("C"), t.activeAt(600_500_000, 0).flatMap { it.cues })
        // Ten minutes later on screen, read long ago: still there.
        assertEquals(listOf("A"), t.activeAt(600_500_000, 600_000_000).flatMap { it.cues })
        assertEquals(3, t.size)
    }

    @Test
    fun removingAnyExpiredEntryKeepsTheOthersEndsAndALongSignDoesNotShieldThem() {
        val replace = timeline(REPLACE, listOf(Sample("A", 0, null), Sample("B", 10_000, null), Sample("C", 20_000, null)))
        assertEquals(listOf("A", "B"), replace.endedBy(25_000_000, 0).flatMap { it.cues })
        replace.remove(replace.endedBy(25_000_000, 0).last()) // B only
        // A keeps ending at 10 s; without that it would run on until C.
        assertEquals(emptyList<String>(), replace.activeAt(15_000_000, 0).flatMap { it.cues })
        assertEquals(listOf("C"), replace.activeAt(21_000_000, 0).flatMap { it.cues })

        val merge = timeline(MERGE, listOf(Sample("sign", 0, 600_000), Sample("D1", 1_000, 1_000), Sample("D2", 3_000, 1_000)))
        assertEquals(listOf("D1", "D2"), merge.endedBy(5_000_000, 0).flatMap { it.cues })
        assertEquals(listOf("D1"), merge.endedBy(5_000_000, 2_500_000).flatMap { it.cues })
        assertEquals(listOf("D2"), merge.startingAfter(2_000_000).flatMap { it.cues })
    }

    @Test
    fun theCueThatEndedLongestAgoIsEvictedFirstEvenWhenItStartedLater() {
        // A long cue started first but ended last; the short one started later but ended long ago.
        val t = timeline(MERGE, listOf(Sample("long", 0, 50_000), Sample("short", 10_000, 2_000)))
        assertEquals(listOf("short", "long"), t.endedBy(60_000_000, 0).flatMap { it.cues })
    }

    @Test
    fun anEndRecordedWhenItsSuccessorWasRemovedSurvivesARedelivery() {
        val t = ShiftedCueTimeline<String>(REPLACE)
        t.add(5_000_000, null, listOf("A"))
        t.add(6_000_000, null, listOf("B"))
        t.remove(t.activeAt(6_500_000, 0).single()) // evict B
        t.startNewRun()
        assertFalse("A delivered again is not added twice", t.add(5_000_000, null, listOf("A")))
        assertEquals("A still ends at 6 s", emptyList<String>(), t.activeAt(7_000_000, 0).flatMap { it.cues })
        assertEquals(listOf("A"), t.activeAt(5_500_000, 0).flatMap { it.cues })
    }

    @Test
    fun anImplicitEndComesOnlyFromTheSampleReadNextInTheSameRun() {
        val t = ShiftedCueTimeline<String>(REPLACE)
        t.add(20_000_000, null, listOf("C"))
        t.add(21_000_000, null, listOf(""))
        t.startNewRun()
        t.add(5_000_000, null, listOf("A")) // its end (5.7 s) not read in this run
        assertEquals(listOf("A"), t.activeAt(12_000_000, 0).flatMap { it.cues }) // open, as far as known
        // A and the last clear of the earlier run are the entries with no known end.
        assertEquals(listOf("A", ""), t.removeOpenEntries().flatMap { it.cues })
        t.startNewRun()
        assertEquals(emptyList<String>(), t.activeAt(12_000_000, 0).flatMap { it.cues })
    }

    @Test
    fun aSeekRemovesOnlyEntriesWhoseEndIsUnknown() {
        val t = timeline(REPLACE, listOf(Sample("A", 1_000, null), Sample("B", 3_000, 1_000), Sample("C", 5_000, null)))
        assertEquals(listOf("C"), t.removeOpenEntries().flatMap { it.cues })
        assertEquals(listOf("A"), t.activeAt(2_000_000, 0).flatMap { it.cues })
        assertEquals(emptyList<String>(), t.activeAt(6_000_000, 0).flatMap { it.cues })
    }

    private data class Change(val name: String, val mode: ShiftedCueTimeline.Mode, val samples: List<Sample>, val positionMs: Long, val offsetMs: Long, val expectedMs: Long?)

    @Test
    fun nextChangeTable() {
        val cases = listOf(
            Change("merge: next start", MERGE, overlapping, 500, 0, 1_000),
            Change("merge: end of the showing cue", MERGE, overlapping, 3_500, 0, 4_000),
            Change("merge: shifted by the offset", MERGE, overlapping, 3_500, 1_000, 4_000),
            Change("merge: nothing after the last end", MERGE, overlapping, 4_000, 0, null),
            Change("replace: next entry starts", REPLACE, replacing, 2_000, 0, 3_000),
            Change("replace: open-ended last entry never changes", REPLACE, replacing, 3_500, 0, null),
            Change("replace: an entry with an end", REPLACE, listOf(Sample("A", 1_000, 1_000), Sample("B", 3_000, null)), 1_500, 0, 2_000),
            Change("replace: negative offset", REPLACE, replacing, 1_500, -1_000, 2_000),
            Change("empty", MERGE, emptyList(), 0, 0, null),
        )
        val failures = cases.mapNotNull { c ->
            val actual = timeline(c.mode, c.samples).nextChangeAfter(c.positionMs * 1000, c.offsetMs * 1000)
            val expected = c.expectedMs?.let { it * 1000 }
            if (actual == expected) null else "${c.name}: expected $expected, got $actual"
        }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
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
