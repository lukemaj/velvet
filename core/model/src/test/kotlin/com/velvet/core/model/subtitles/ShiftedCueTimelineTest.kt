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
    fun discardKeepsWhatAnOffsetChangeCanBringBack() {
        val spread = listOf(Sample("A", 0, 1_000), Sample("B", 10_000, 1_000), Sample("C", 20_000, 1_000))
        timeline(MERGE, spread).apply {
            discardEndedBefore(25_000_000, 0, 10_000_000)
            assertEquals(listOf("C"), activeAt(20_500_000, 0).flatMap { it.cues })
            assertEquals(1, size)
        }
        timeline(MERGE, spread).apply {
            discardEndedBefore(25_000_000, 10_000_000, 10_000_000)
            assertEquals(2, size)
            assertEquals(listOf("B"), activeAt(20_500_000, 10_000_000).flatMap { it.cues })
        }
        timeline(REPLACE, listOf(Sample("A", 0, null), Sample("B", 10_000, null), Sample("C", 20_000, null))).apply {
            discardEndedBefore(25_000_000, 0, 2_000_000)
            assertEquals(1, size)
            assertEquals(listOf("C"), activeAt(25_000_000, 0).flatMap { it.cues })
        }
    }

    @Test
    fun cuesLeftAfterPosition() {
        val t = timeline(MERGE, overlapping)
        assertTrue(t.hasCuesAtOrAfter(3_900_000, 0))
        assertFalse(t.hasCuesAtOrAfter(4_000_000, 0))
        assertTrue(t.hasCuesAtOrAfter(4_000_000, 500_000))
        t.clear()
        assertFalse(t.hasCuesAtOrAfter(0, 0))
    }

    @Test
    fun offsetKeyHashesTheSourceAndSeparatesReleases() {
        val a = SubtitleOffsetKey.of("tt0000001", "tt0000001:1:2", StreamSource.RemoteTorrent("ABCDEF", fileIdx = 1))
        val sameLowercase = SubtitleOffsetKey.of("tt0000001", "tt0000001:1:2", StreamSource.RemoteTorrent("abcdef", fileIdx = 1))
        val otherFile = SubtitleOffsetKey.of("tt0000001", "tt0000001:1:2", StreamSource.RemoteTorrent("abcdef", fileIdx = 2))
        val http = SubtitleOffsetKey.of("tt0000001", "tt0000001", StreamSource.DirectHttp("https://example.invalid/v.mkv"))
        assertEquals(a, sameLowercase)
        assertNotEquals(a.sourceKey, otherFile.sourceKey)
        assertTrue(a.sourceKey.matches(Regex("torrent:[0-9a-f]{64}")))
        assertTrue(http.sourceKey.matches(Regex("http:[0-9a-f]{64}")))
        assertFalse(a.sourceKey.contains("abcdef"))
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
