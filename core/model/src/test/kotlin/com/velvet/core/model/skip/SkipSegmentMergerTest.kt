package com.velvet.core.model.skip

import com.velvet.core.model.skip.SkipSegmentType.CREDITS
import com.velvet.core.model.skip.SkipSegmentType.INTRO
import com.velvet.core.model.skip.SkipSegmentType.PREVIEW
import com.velvet.core.model.skip.SkipSegmentType.RECAP
import com.velvet.core.model.skip.SkipSource.ANI_SKIP
import com.velvet.core.model.skip.SkipSource.CHAPTERS
import com.velvet.core.model.skip.SkipSource.INTRO_DB
import com.velvet.core.model.skip.SkipSource.THE_INTRO_DB
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class SkipSegmentMergerTest {

    private fun seg(source: SkipSource, type: SkipSegmentType, start: Long?, end: Long?) =
        SkipEvidence.Segment(source, type, start, end)

    private fun scene(source: SkipSource, start: Long, end: Long?) = SkipEvidence.ProtectedScene(source, start, end)

    private fun out(type: SkipSegmentType, start: Long, end: Long?, source: SkipSource) = SkipSegment(type, start, end, source)

    private data class Case(
        val name: String,
        val evidence: List<SkipEvidence>,
        val durationMs: Long?,
        val expected: List<SkipSegment>,
    )

    private val cases = listOf(
        Case(
            "Skip Credits stops at a declared post-credits scene start",
            listOf(seg(INTRO_DB, CREDITS, 100_000, null), scene(INTRO_DB, 150_000, 170_000)),
            200_000,
            listOf(out(CREDITS, 100_000, 150_000, INTRO_DB)),
        ),
        Case(
            "a scene from another source protects the winning source's credits",
            listOf(seg(THE_INTRO_DB, CREDITS, 100_000, 200_000), seg(INTRO_DB, CREDITS, 90_000, 200_000), scene(INTRO_DB, 160_000, null)),
            200_000,
            listOf(out(CREDITS, 100_000, 160_000, THE_INTRO_DB)),
        ),
        Case(
            "content between two credits spans of one source is a scene; both spans stay",
            listOf(seg(THE_INTRO_DB, CREDITS, 7_039_000, 7_512_000), seg(THE_INTRO_DB, CREDITS, 7_546_000, 7_561_000)),
            7_600_000,
            listOf(out(CREDITS, 7_039_000, 7_512_000, THE_INTRO_DB), out(CREDITS, 7_546_000, 7_561_000, THE_INTRO_DB)),
        ),
        Case(
            "a gap scene found in one source clips a span that crosses it",
            listOf(
                seg(THE_INTRO_DB, CREDITS, 100_000, 120_000),
                seg(THE_INTRO_DB, CREDITS, 130_000, 140_000),
                seg(INTRO_DB, INTRO, 110_000, 135_000),
            ),
            null,
            listOf(
                out(CREDITS, 100_000, 120_000, THE_INTRO_DB),
                out(INTRO, 110_000, 120_000, INTRO_DB),
                out(CREDITS, 130_000, 140_000, THE_INTRO_DB),
            ),
        ),
        Case(
            "a span starting inside a scene restarts after it",
            listOf(seg(INTRO_DB, CREDITS, 150_000, 190_000), scene(INTRO_DB, 140_000, 160_000)),
            200_000,
            listOf(out(CREDITS, 160_000, 190_000, INTRO_DB)),
        ),
        Case(
            "a span starting inside a scene of unknown length is dropped",
            listOf(seg(INTRO_DB, CREDITS, 150_000, 190_000), scene(CHAPTERS, 140_000, null)),
            200_000,
            emptyList(),
        ),
        Case(
            "to-the-end credits with an unknown duration still stop at the scene",
            listOf(seg(THE_INTRO_DB, CREDITS, 100_000, null), scene(INTRO_DB, 150_000, 170_000)),
            null,
            listOf(out(CREDITS, 100_000, 150_000, THE_INTRO_DB)),
        ),
        Case(
            "per type the most trusted remote source wins whole; overlapping chapters intersect conservatively",
            listOf(
                seg(INTRO_DB, INTRO, 10_000, 70_000),
                seg(THE_INTRO_DB, INTRO, 12_000, 60_000),
                seg(CHAPTERS, INTRO, 11_000, 61_000),
                seg(ANI_SKIP, RECAP, 0, 9_000),
                seg(INTRO_DB, CREDITS, 1_300_000, 1_400_000),
                seg(ANI_SKIP, CREDITS, 1_290_000, 1_400_000),
            ),
            1_400_000,
            listOf(
                out(RECAP, 0, 9_000, ANI_SKIP),
                out(INTRO, 12_000, 60_000, CHAPTERS),
                out(CREDITS, 1_300_000, 1_400_000, INTRO_DB),
            ),
        ),
        Case(
            "null start means the beginning, null end the duration",
            listOf(seg(THE_INTRO_DB, INTRO, null, 23_346), seg(THE_INTRO_DB, CREDITS, 1_332_115, null)),
            1_400_000,
            listOf(out(INTRO, 0, 23_346, THE_INTRO_DB), out(CREDITS, 1_332_115, 1_400_000, THE_INTRO_DB)),
        ),
        Case(
            "null end with unknown duration stays open",
            listOf(seg(THE_INTRO_DB, CREDITS, 1_332_115, null)),
            null,
            listOf(out(CREDITS, 1_332_115, null, THE_INTRO_DB)),
        ),
        Case(
            "clamped to the media, and empty, inverted, too short or out-of-media spans are dropped",
            listOf(
                seg(INTRO_DB, INTRO, 5_000, 5_500),
                seg(INTRO_DB, RECAP, 9_000, 8_000),
                seg(INTRO_DB, CREDITS, 90_000, 150_000),
                seg(THE_INTRO_DB, PREVIEW, 120_000, 130_000),
            ),
            100_000,
            listOf(out(CREDITS, 90_000, 100_000, INTRO_DB)),
        ),
        Case(
            "a source whose spans are all unusable does not hide the next source",
            listOf(seg(THE_INTRO_DB, CREDITS, 110_000, 120_000), seg(INTRO_DB, CREDITS, 90_000, 100_000)),
            100_000,
            listOf(out(CREDITS, 90_000, 100_000, INTRO_DB)),
        ),
        Case(
            "a span swallowed by a scene does not hide the next source",
            listOf(seg(CHAPTERS, CREDITS, 150_000, 160_000), scene(INTRO_DB, 140_000, null), seg(INTRO_DB, CREDITS, 100_000, 150_000)),
            200_000,
            listOf(out(CREDITS, 100_000, 140_000, INTRO_DB)),
        ),
        Case(
            "a duration of zero or less is unknown",
            listOf(seg(THE_INTRO_DB, CREDITS, 1_332_115, null)),
            Long.MIN_VALUE + 1,
            listOf(out(CREDITS, 1_332_115, null, THE_INTRO_DB)),
        ),
        Case(
            "a scene gap shorter than a second still blocks a skip across it",
            listOf(seg(THE_INTRO_DB, CREDITS, 100_000, 120_000), seg(THE_INTRO_DB, CREDITS, 120_500, 140_000), seg(INTRO_DB, RECAP, 110_000, 130_000)),
            200_000,
            listOf(out(CREDITS, 100_000, 120_000, THE_INTRO_DB), out(RECAP, 110_000, 120_000, INTRO_DB), out(CREDITS, 120_500, 140_000, THE_INTRO_DB)),
        ),
        Case(
            "scenes are applied in time order whatever order the sources gave them",
            listOf(seg(INTRO_DB, CREDITS, 150_000, 300_000), scene(THE_INTRO_DB, 155_000, 170_000), scene(INTRO_DB, 150_000, 160_000)),
            300_000,
            listOf(out(CREDITS, 170_000, 300_000, INTRO_DB)),
        ),
        Case(
            "another cut reported: IntroDB credits are ignored, its intro and scenes kept",
            listOf(
                SkipEvidence.OtherCut(THE_INTRO_DB),
                seg(INTRO_DB, INTRO, 10_000, 70_000),
                seg(INTRO_DB, CREDITS, 7_000_000, 7_500_000),
                scene(INTRO_DB, 7_400_000, null),
                seg(ANI_SKIP, CREDITS, 7_100_000, 7_500_000),
            ),
            7_560_000,
            listOf(out(INTRO, 10_000, 70_000, INTRO_DB), out(CREDITS, 7_100_000, 7_400_000, ANI_SKIP)),
        ),
        Case("no evidence", emptyList(), 100_000, emptyList()),
    )

    @Test
    fun mergeTable() {
        val failures = cases.mapNotNull { case ->
            val actual = SkipSegmentMerger.merge(case.evidence, case.durationMs)
            if (actual == case.expected) null else "${case.name}:\n  expected ${case.expected}\n  got      $actual"
        }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    @Test
    fun chapterTitlesAreClassified() {
        val chapters = listOf(
            ContainerChapter.fromMs("Previously on", 0),
            ContainerChapter.fromMs("Opening Credits", 30_000),
            ContainerChapter.fromMs("Chapter 3", 90_000),
            ContainerChapter.fromMs("Prologue", 95_000),
            ContainerChapter.fromMs(null, 100_000),
            ContainerChapter.fromMs("End Credits", 1_200_000),
            ContainerChapter.fromMs("Post-Credits Scene", 1_300_000),
            ContainerChapter.fromMs("ED", 1_330_000),
            ContainerChapter.fromMs("Preview", 1_390_000),
        )
        val expected = listOf(
            seg(CHAPTERS, RECAP, 0, 30_000),
            seg(CHAPTERS, INTRO, 30_000, 90_000),
            seg(CHAPTERS, CREDITS, 1_200_000, 1_300_000),
            scene(CHAPTERS, 1_300_000, 1_330_000),
            seg(CHAPTERS, CREDITS, 1_330_000, 1_390_000),
            seg(CHAPTERS, PREVIEW, 1_390_000, 1_400_000),
        )
        assertEquals(expected, SkipSegmentMerger.chapterEvidence(chapters, 1_400_000))
        // Open-ended INTRO/RECAP (no explicit end and no next chapter) is dropped; CREDITS stays open.
        assertEquals(
            emptyList<SkipEvidence>(),
            SkipSegmentMerger.chapterEvidence(listOf(ContainerChapter.fromMs("OP", 0)), null),
        )
        assertEquals(
            listOf(seg(CHAPTERS, CREDITS, 1_300_000, null)),
            SkipSegmentMerger.chapterEvidence(listOf(ContainerChapter.fromMs("ED", 1_300_000)), null),
        )
    }

    @Test
    fun storyChaptersThatMerelyContainASkipWordSayNothing() {
        val chapters = listOf(
            ContainerChapter.fromMs("Chapter 1", 0),
            ContainerChapter.fromMs("Alternate Ending", 80_000),
            ContainerChapter.fromMs("A Happy Ending", 85_000),
            ContainerChapter.fromMs("Next Time, Gadget", 88_000),
            ContainerChapter.fromMs("Previously Unseen Footage", 90_000),
            ContainerChapter.fromMs("The Opening Night", 93_000),
            ContainerChapter.fromMs("End Credits.", 98_000),
        )
        assertEquals(
            listOf(seg(CHAPTERS, CREDITS, 98_000, 100_000)),
            SkipSegmentMerger.chapterEvidence(chapters, 100_000),
        )
    }

    @Test
    fun creditsChaptersAroundTheFilmDoNotMakeItAProtectedScene() {
        // Two "Credits" chapters with the film between them: chapters name their scenes, so the
        // gap rule (for database sources) does not turn the film into a scene.
        val chapters = listOf(ContainerChapter.fromMs("Credits", 0), ContainerChapter.fromMs("Story", 60_000), ContainerChapter.fromMs("Credits", 5_000_000))
        val evidence = SkipSegmentMerger.chapterEvidence(chapters, 5_400_000) + seg(INTRO_DB, RECAP, 70_000, 100_000)
        assertEquals(
            listOf(out(CREDITS, 0, 60_000, CHAPTERS), out(RECAP, 70_000, 100_000, INTRO_DB), out(CREDITS, 5_000_000, 5_400_000, CHAPTERS)),
            SkipSegmentMerger.merge(evidence, 5_400_000),
        )
    }

    @Test
    fun chaptersFeedTheMergerAndTheirSceneProtectsCredits() {
        val chapters = listOf(
            ContainerChapter.fromMs("Episode", 0),
            ContainerChapter.fromMs("Credits", 1_200_000),
            ContainerChapter.fromMs("Mid-credits scene", 1_250_000),
            ContainerChapter.fromMs("Credits", 1_280_000),
        )
        val evidence = SkipSegmentMerger.chapterEvidence(chapters, 1_300_000) +
            seg(INTRO_DB, CREDITS, 1_190_000, 1_300_000)
        assertEquals(
            listOf(out(CREDITS, 1_200_000, 1_250_000, CHAPTERS), out(CREDITS, 1_280_000, 1_300_000, CHAPTERS)),
            SkipSegmentMerger.merge(evidence, 1_300_000),
        )
    }

    @Test
    fun chapterExplicitEndBoundsSparseAndOverlappingChaptersWithoutSkippingContent() {
        // Sparse MKV chapter list: only Opening (0..90s) is marked, with explicit ChapterTimeEnd,
        // and no following chapter for the rest of the 24-minute episode. It must stop at 90s,
        // never jump to the end of the episode.
        val sparse = listOf(ContainerChapter.fromMs("Opening", startMs = 0, endMs = 90_000))
        assertEquals(
            listOf(out(INTRO, 0, 90_000, CHAPTERS)),
            SkipSegmentMerger.merge(SkipSegmentMerger.chapterEvidence(sparse, 1_440_000), 1_440_000),
        )

        // Malformed ChapterTimeEnd extending past the next chapter's start is clamped to nextStart
        // so it never skips into the episode.
        val overlapping = listOf(
            ContainerChapter.fromMs("Opening", startMs = 0, endMs = 300_000),
            ContainerChapter.fromMs("Episode", startMs = 90_000, endMs = 1_300_000),
        )
        assertEquals(
            listOf(out(INTRO, 0, 90_000, CHAPTERS)),
            SkipSegmentMerger.merge(SkipSegmentMerger.chapterEvidence(overlapping, 1_440_000), 1_440_000),
        )

        // Malformed chapter tables (negative start time or inverted explicit end) produce no chapter skips.
        val malformed = listOf(
            ContainerChapter.fromMs("Recap", startMs = -5_000, endMs = 10_000),
            ContainerChapter.fromMs("Opening", startMs = 30_000, endMs = 10_000),
            ContainerChapter.fromMs("Episode", startMs = 90_000),
        )
        assertEquals(
            emptyList<SkipSegment>(),
            SkipSegmentMerger.merge(SkipSegmentMerger.chapterEvidence(malformed, 1_440_000), 1_440_000),
        )
    }

    @Test
    fun openEndedIntroOrRecapChapterIsDroppedAndNeverOutranksBoundedAniSkip() {
        // 24-min MP4 with a single "Opening" chapter at 0 (no ChapterTimeEnd, no following chapter)
        // must drop the unbounded INTRO instead of producing 0..1440000 ms, so AniSkip's bounded
        // 0..90s intro wins. Same for an unbounded "Recap" chapter.
        val singleOpening = listOf(ContainerChapter.fromMs("Opening", startMs = 0))
        val singleRecap = listOf(ContainerChapter.fromMs("Recap", startMs = 0))
        assertEquals(emptyList<SkipEvidence>(), SkipSegmentMerger.chapterEvidence(singleOpening, 1_440_000))
        assertEquals(emptyList<SkipEvidence>(), SkipSegmentMerger.chapterEvidence(singleRecap, 1_440_000))

        val evidence = SkipSegmentMerger.chapterEvidence(singleOpening, 1_440_000) +
            seg(ANI_SKIP, INTRO, 5_000, 95_000)
        assertEquals(
            listOf(out(INTRO, 5_000, 95_000, ANI_SKIP)),
            SkipSegmentMerger.merge(evidence, 1_440_000),
        )

        // Meanwhile an open-ended final CREDITS, PREVIEW, or ProtectedScene still extends to duration.
        assertEquals(
            listOf(out(CREDITS, 1_350_000, 1_440_000, CHAPTERS)),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(listOf(ContainerChapter.fromMs("End Credits", 1_350_000)), 1_440_000),
                1_440_000,
            ),
        )
        assertEquals(
            listOf(out(PREVIEW, 1_400_000, 1_440_000, CHAPTERS)),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(listOf(ContainerChapter.fromMs("Preview", 1_400_000)), 1_440_000),
                1_440_000,
            ),
        )
    }

    @Test
    fun overlappingChapterAndRemoteUseConservativeIntersectionAndNeverSkipIntoContent() {
        // Overlapping INTRO: chapters Opening 0..90s + Episode 90s vs remote INTRO 10..100s ->
        // conservative intersection starts at max(0, 10s) and ends at min(90s, 100s) = 90s, never 100s.
        val introChapters = listOf(
            ContainerChapter.fromMs("Opening", startMs = 0),
            ContainerChapter.fromMs("Episode", startMs = 90_000),
        )
        assertEquals(
            listOf(out(INTRO, 10_000, 90_000, CHAPTERS)),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(introChapters, 1_440_000) + seg(ANI_SKIP, INTRO, 10_000, 100_000),
                1_440_000,
            ),
        )

        // Overlapping CREDITS: End Credits 21:00..22:30 -> Preview 22:30 vs remote 21:10..22:40 ->
        // ends at 22:30 (never skips 10 s into Preview), starts at 21:10.
        val creditsChapters = listOf(
            ContainerChapter.fromMs("Episode", startMs = 0),
            ContainerChapter.fromMs("End Credits", startMs = 1_260_000),
            ContainerChapter.fromMs("Preview", startMs = 1_350_000),
        )
        assertEquals(
            listOf(
                out(CREDITS, 1_270_000, 1_350_000, CHAPTERS),
                out(PREVIEW, 1_350_000, 1_440_000, CHAPTERS),
            ),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(creditsChapters, 1_440_000) + seg(THE_INTRO_DB, CREDITS, 1_270_000, 1_360_000),
                1_440_000,
            ),
        )

        // When chapter end is later than remote end (e.g. chapter Opening 0..120s vs AniSkip 0..90s),
        // conservative intersection still picks the earlier end (90s).
        val wideIntroChapters = listOf(
            ContainerChapter.fromMs("Opening", startMs = 0),
            ContainerChapter.fromMs("Episode", startMs = 120_000),
        )
        assertEquals(
            listOf(out(INTRO, 0, 90_000, CHAPTERS)),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(wideIntroChapters, 1_440_000) + seg(ANI_SKIP, INTRO, 0, 90_000),
                1_440_000,
            ),
        )

        // Sub-second overlap (< MIN_SEGMENT_MS) between chapter and remote is dropped cleanly.
        assertEquals(
            emptyList<SkipSegment>(),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(introChapters, 1_440_000) + seg(ANI_SKIP, INTRO, 89_500, 180_000),
                1_440_000,
            ),
        )

        // Disjoint same-type chapter and remote never union into two skips; one segment stays.
        assertEquals(
            listOf(out(INTRO, 0, 90_000, CHAPTERS)),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(introChapters, 1_440_000) + seg(ANI_SKIP, INTRO, 120_000, 210_000),
                1_440_000,
            ),
        )
    }

    @Test
    fun inferredIntroOrRecapIsDroppedBeforeCreditsOrPreviewAndCappedAtThreeMinutes() {
        // Opening at 0:00 followed directly by End Credits at 21:00 with no remote source ->
        // Opening must be dropped instead of skipping 21 minutes into the episode.
        val openingThenCredits = listOf(
            ContainerChapter.fromMs("Opening", startMs = 0),
            ContainerChapter.fromMs("End Credits", startMs = 1_260_000),
        )
        assertEquals(
            listOf(out(CREDITS, 1_260_000, 1_440_000, CHAPTERS)),
            SkipSegmentMerger.merge(SkipSegmentMerger.chapterEvidence(openingThenCredits, 1_440_000), 1_440_000),
        )

        // Even under 3 minutes, an inferred INTRO/RECAP whose next chapter is CREDITS or PREVIEW is dropped.
        val shortOpeningThenCredits = listOf(
            ContainerChapter.fromMs("Opening", startMs = 0),
            ContainerChapter.fromMs("Credits", startMs = 90_000),
        )
        assertEquals(
            listOf(out(CREDITS, 90_000, 120_000, CHAPTERS)),
            SkipSegmentMerger.merge(SkipSegmentMerger.chapterEvidence(shortOpeningThenCredits, 120_000), 120_000),
        )
        val shortRecapThenPreview = listOf(
            ContainerChapter.fromMs("Recap", startMs = 0),
            ContainerChapter.fromMs("Preview", startMs = 60_000),
        )
        assertEquals(
            listOf(out(PREVIEW, 60_000, 120_000, CHAPTERS)),
            SkipSegmentMerger.merge(SkipSegmentMerger.chapterEvidence(shortRecapThenPreview, 120_000), 120_000),
        )

        // Any inferred INTRO/RECAP longer than 3 minutes (180_000 ms) is dropped; <= 3 minutes stays.
        val tooLongInferredIntro = listOf(
            ContainerChapter.fromMs("Opening", startMs = 0),
            ContainerChapter.fromMs("Episode", startMs = 180_001),
        )
        assertEquals(
            emptyList<SkipSegment>(),
            SkipSegmentMerger.merge(SkipSegmentMerger.chapterEvidence(tooLongInferredIntro, 1_440_000), 1_440_000),
        )
        val exactlyThreeMinInferredIntro = listOf(
            ContainerChapter.fromMs("Opening", startMs = 0),
            ContainerChapter.fromMs("Episode", startMs = 180_000),
        )
        assertEquals(
            listOf(out(INTRO, 0, 180_000, CHAPTERS)),
            SkipSegmentMerger.merge(SkipSegmentMerger.chapterEvidence(exactlyThreeMinInferredIntro, 1_440_000), 1_440_000),
        )

        // With AniSkip present, dropping Opening->End Credits lets AniSkip supply the bounded intro.
        assertEquals(
            listOf(out(INTRO, 0, 90_000, ANI_SKIP), out(CREDITS, 1_260_000, 1_440_000, CHAPTERS)),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(openingThenCredits, 1_440_000) + seg(ANI_SKIP, INTRO, 0, 90_000),
                1_440_000,
            ),
        )
    }

    @Test
    fun deduplicatesIdenticalAndContainedSameTypeSegments() {
        // Parent End Credits and nested Ending with identical bounds collapse into one segment.
        val identicalChapters = listOf(
            ContainerChapter.fromMs("End Credits", startMs = 1_200_000, endMs = 1_290_000),
            ContainerChapter.fromMs("Ending", startMs = 1_200_000, endMs = 1_290_000),
        )
        assertEquals(
            listOf(out(CREDITS, 1_200_000, 1_290_000, CHAPTERS)),
            SkipSegmentMerger.merge(SkipSegmentMerger.chapterEvidence(identicalChapters, 1_440_000), 1_440_000),
        )

        // Contained same-type span collapses into the enclosing span (works for remote and chapters alike).
        assertEquals(
            listOf(out(CREDITS, 1_200_000, 1_290_000, THE_INTRO_DB)),
            SkipSegmentMerger.merge(
                listOf(
                    seg(THE_INTRO_DB, CREDITS, 1_200_000, 1_290_000),
                    seg(THE_INTRO_DB, CREDITS, 1_210_000, 1_260_000),
                ),
                1_440_000,
            ),
        )

        // Adjacent non-contained spans stay distinct.
        assertEquals(
            listOf(
                out(CREDITS, 1_200_000, 1_230_000, CHAPTERS),
                out(CREDITS, 1_230_000, 1_290_000, CHAPTERS),
            ),
            SkipSegmentMerger.merge(
                listOf(
                    seg(CHAPTERS, CREDITS, 1_200_000, 1_230_000),
                    seg(CHAPTERS, CREDITS, 1_230_000, 1_290_000),
                ),
                1_440_000,
            ),
        )
    }

    @Test
    fun outOfRangeChildUnderOpenEndedParentDoesNotShortenLaterSkip() {
        // Parent "Act 1" (0..null) followed by sibling "Act 2" (60s..null) and "End Credits" (1200s..1440s).
        // A malformed child of "Act 1" starting at 1230s is outside Act 1's sibling bound (60s), so
        // boundary collection must discard it just like walkLevel instead of shortening End Credits.
        val chapters = listOf(
            ContainerChapter.fromMs(
                "Act 1",
                startMs = 0L,
                endMs = null,
                children = listOf(ContainerChapter.fromMs("Out of range", startMs = 1_230_000L)),
            ),
            ContainerChapter.fromMs("Act 2", startMs = 60_000L),
            ContainerChapter.fromMs("End Credits", startMs = 1_200_000L, endMs = 1_440_000L),
        )
        assertEquals(
            listOf(out(CREDITS, 1_200_000, 1_440_000, CHAPTERS)),
            SkipSegmentMerger.merge(SkipSegmentMerger.chapterEvidence(chapters, 1_440_000), 1_440_000),
        )
    }

    @Test
    fun finalGuardClipsAnySkipSpanAtProtectedSceneStartAndDropsSubSecondRemainders() {
        // Regardless of skip type or source, any span reaching a ProtectedScene's start is cut
        // there, and any clipped remainder shorter than MIN_SEGMENT_MS is dropped.
        val evidence = listOf(
            seg(ANI_SKIP, INTRO, 0, 90_000),
            seg(THE_INTRO_DB, CREDITS, 1_259_500, 1_440_000), // only 500ms before scene at 1_260_000 -> dropped
            SkipEvidence.ProtectedScene(CHAPTERS, startMs = 60_000, endMs = 70_000),
            SkipEvidence.ProtectedScene(CHAPTERS, startMs = 1_260_000, endMs = null),
        )
        assertEquals(
            listOf(out(INTRO, 0, 60_000, ANI_SKIP)),
            SkipSegmentMerger.merge(evidence, 1_440_000),
        )

        // Zero-extent protected scene (endMs == startMs) is NOT handled by keepClearOf when a skip
        // starts at the same timestamp; ONLY the final global guard drops it.
        val zeroExtentEvidence = listOf(
            seg(THE_INTRO_DB, CREDITS, 60_000, 90_000),
            SkipEvidence.ProtectedScene(CHAPTERS, startMs = 60_000, endMs = 60_000),
        )
        assertEquals(
            emptyList<SkipSegment>(),
            SkipSegmentMerger.merge(zeroExtentEvidence, 1_440_000),
        )

        // Direct unit tests of the unified protected-interval guard across open-ended, zero-extent, and short remainders.
        val intervals = listOf(
            ProtectedInterval(startMs = 60_000, endMs = 60_000),
            ProtectedInterval(startMs = 1_260_000, endMs = null),
        )
        assertEquals(0L to 60_000L, SkipSegmentMerger.guardSkipRange(0L, 90_000L, intervals))
        assertEquals(0L to 60_000L, SkipSegmentMerger.guardSkipRange(0L, 80_000L, intervals))
        assertEquals(1_200_000L to 1_260_000L, SkipSegmentMerger.guardSkipRange(1_200_000L, null, intervals))
        assertEquals(1_200_000L to 1_260_000L, SkipSegmentMerger.guardSkipRange(1_200_000L, 1_320_000L, intervals))
        assertEquals(null, SkipSegmentMerger.guardSkipRange(60_000L, 90_000L, intervals))
        assertEquals(null, SkipSegmentMerger.guardSkipRange(1_259_500L, 1_440_000L, intervals))
        assertEquals(null, SkipSegmentMerger.guardSkipRange(1_320_000L, 1_440_000L, intervals))
        assertEquals(
            1_320_000L to 1_440_000L,
            SkipSegmentMerger.guardSkipRange(1_320_000L, 1_440_000L, listOf(ProtectedInterval(1_260_000, 1_300_000))),
        )
    }

    @Test
    fun chapterTreeValidatorRejectsMalformedTablesAndAcceptsWellFormedOnes() {
        val wellFormed = listOf(
            ContainerChapter.fromMs("Opening", 0, 90_000),
            ContainerChapter.fromMs(
                "Closing",
                1_260_000,
                1_440_000,
                children = listOf(
                    ContainerChapter.fromMs("End Credits", 1_260_000, 1_320_000),
                    ContainerChapter.fromMs("Post-Credits Scene", 1_320_000, 1_380_000),
                ),
            ),
        )
        assertEquals(true, SkipSegmentMerger.isWellFormedChapterTree(wellFormed))
        assertEquals(
            listOf(out(INTRO, 0, 90_000, CHAPTERS), out(CREDITS, 1_260_000, 1_320_000, CHAPTERS)),
            SkipSegmentMerger.merge(SkipSegmentMerger.chapterEvidence(wellFormed, 1_440_000), 1_440_000),
        )

        // 1. Inverted end < start.
        val invertedEnd = listOf(
            ContainerChapter.fromMs("End Credits", 1_260_000, 1_259_999),
            ContainerChapter.fromMs("Post-Credits Scene", 1_320_000, 1_380_000),
        )
        assertEquals(false, SkipSegmentMerger.isWellFormedChapterTree(invertedEnd))
        assertEquals(
            listOf(scene(CHAPTERS, 1_320_000, 1_380_000)),
            SkipSegmentMerger.chapterEvidence(invertedEnd, 1_440_000),
        )

        // 2. Child starting before parent.
        val childBeforeParent = listOf(
            ContainerChapter.fromMs(
                "Closing",
                1_260_000,
                1_440_000,
                children = listOf(
                    ContainerChapter.fromMs("End Credits", 1_230_000, 1_245_000),
                    ContainerChapter.fromMs("Post-Credits Scene", 1_320_000, 1_380_000),
                ),
            ),
        )
        assertEquals(false, SkipSegmentMerger.isWellFormedChapterTree(childBeforeParent))
        assertEquals(
            listOf(scene(CHAPTERS, 1_320_000, 1_380_000)),
            SkipSegmentMerger.chapterEvidence(childBeforeParent, 1_440_000),
        )

        // 3. Child exceeding parent's explicit end.
        val childPastParentEnd = listOf(
            ContainerChapter.fromMs(
                "Closing",
                1_260_000,
                1_320_000,
                children = listOf(ContainerChapter.fromMs("End Credits", 1_260_000, 1_380_000)),
            ),
        )
        assertEquals(false, SkipSegmentMerger.isWellFormedChapterTree(childPastParentEnd))
        assertEquals(emptyList<SkipEvidence>(), SkipSegmentMerger.chapterEvidence(childPastParentEnd, 1_440_000))

        // 4. Out-of-order siblings (top-level and nested): raw tree fails strict order check,
        //    while chapterEvidence sorts siblings before validating (#32).
        val unorderedTopLevel = listOf(
            ContainerChapter.fromMs("End Credits", 1_260_000, 1_440_000),
            ContainerChapter.fromMs("Opening", 0, 90_000),
        )
        assertEquals(false, SkipSegmentMerger.isWellFormedChapterTree(unorderedTopLevel))
        assertEquals(
            listOf(seg(CHAPTERS, INTRO, 0, 90_000), seg(CHAPTERS, CREDITS, 1_260_000, 1_440_000)),
            SkipSegmentMerger.chapterEvidence(unorderedTopLevel, 1_440_000),
        )

        val unorderedChildren = listOf(
            ContainerChapter.fromMs(
                "Closing",
                1_200_000,
                1_440_000,
                children = listOf(
                    ContainerChapter.fromMs("End Credits", 1_260_000, 1_320_000),
                    ContainerChapter.fromMs("Part 1", 1_230_000, 1_260_000),
                ),
            ),
        )
        assertEquals(false, SkipSegmentMerger.isWellFormedChapterTree(unorderedChildren))
        assertEquals(
            listOf(seg(CHAPTERS, CREDITS, 1_260_000, 1_320_000)),
            SkipSegmentMerger.chapterEvidence(unorderedChildren, 1_440_000),
        )
    }

    @Test
    fun subMillisecondBoundariesAndSameTimestampSiblingsAreHandledInNanoseconds() {
        // Same-millisecond 0.5 ms boundary: End Credits at 21:00.0003 followed by Episode at 21:00.0008.
        val sameMsBoundary = listOf(
            ContainerChapter("End Credits", startNs = 1_260_000_300_000L),
            ContainerChapter("Episode", startNs = 1_260_000_800_000L),
        )
        assertEquals(true, SkipSegmentMerger.isWellFormedChapterTree(sameMsBoundary))
        assertEquals(
            emptyList<SkipSegment>(),
            SkipSegmentMerger.merge(SkipSegmentMerger.chapterEvidence(sameMsBoundary, 1_440_000), 1_440_000),
        )

        // Identical nanosecond timestamp (>= boundary, not >): End Credits at 21:00 followed by Episode at 21:00.
        val exactSameNsBoundary = listOf(
            ContainerChapter("End Credits", startNs = 1_260_000_000_000L),
            ContainerChapter("Episode", startNs = 1_260_000_000_000L),
        )
        assertEquals(true, SkipSegmentMerger.isWellFormedChapterTree(exactSameNsBoundary))
        assertEquals(
            emptyList<SkipSegment>(),
            SkipSegmentMerger.merge(SkipSegmentMerger.chapterEvidence(exactSameNsBoundary, 1_440_000), 1_440_000),
        )

        // Sub-millisecond out-of-order siblings and inverted end are rejected in nanosecond precision.
        val subMsOutOfOrder = listOf(
            ContainerChapter("Episode", startNs = 1_260_000_800_000L),
            ContainerChapter("End Credits", startNs = 1_260_000_300_000L),
        )
        assertEquals(false, SkipSegmentMerger.isWellFormedChapterTree(subMsOutOfOrder))

        val subMsInvertedEnd = listOf(
            ContainerChapter("End Credits", startNs = 1_260_000_800_000L, endNs = 1_260_000_300_000L),
        )
        assertEquals(false, SkipSegmentMerger.isWellFormedChapterTree(subMsInvertedEnd))

        // Parent and child sharing an exact sub-ms end stay well-formed and emit the valid credits span.
        val sharedSubMsEnd = listOf(
            ContainerChapter(
                title = "Closing",
                startNs = 1_260_000_100_000L,
                endNs = 1_440_000_500_000L,
                children = listOf(
                    ContainerChapter("End Credits", startNs = 1_260_000_900_000L, endNs = 1_440_000_500_000L),
                ),
            ),
        )
        assertEquals(true, SkipSegmentMerger.isWellFormedChapterTree(sharedSubMsEnd))
        assertEquals(
            listOf(out(CREDITS, 1_260_001, 1_440_000, CHAPTERS)),
            SkipSegmentMerger.merge(SkipSegmentMerger.chapterEvidence(sharedSubMsEnd, 1_440_000), 1_440_000),
        )
    }

    @Test
    fun guardedSkipTargetMsCapsSeekAtEarliestProtectedStartAtOrAfterPosition() {
        // (a) guardSkipRange cuts end at earliest protected start after start.
        assertEquals(
            1_260_000L to 1_380_000L,
            SkipSegmentMerger.guardSkipRange(
                startMs = 1_260_000L,
                endMs = 1_440_000L,
                protectedIntervals = listOf(ProtectedInterval(1_380_000L, 1_410_000L)),
            ),
        )
        // (b) guardSkipRange shifts start past a protected interval with known end, or drops if < 1 s remains.
        assertEquals(
            1_410_000L to 1_440_000L,
            SkipSegmentMerger.guardSkipRange(
                startMs = 1_385_000L,
                endMs = 1_440_000L,
                protectedIntervals = listOf(ProtectedInterval(1_380_000L, 1_410_000L)),
            ),
        )
        assertEquals(
            null,
            SkipSegmentMerger.guardSkipRange(
                startMs = 1_385_000L,
                endMs = 1_410_500L,
                protectedIntervals = listOf(ProtectedInterval(1_380_000L, 1_410_000L)),
            ),
        )
        // (c) guardSkipRange drops a segment starting inside a protected interval with unknown end.
        assertEquals(
            null,
            SkipSegmentMerger.guardSkipRange(
                startMs = 1_385_000L,
                endMs = 1_440_000L,
                protectedIntervals = listOf(ProtectedInterval(1_380_000L, null)),
            ),
        )
        // Seek guard: caps at earliest protected start strictly after position.
        assertEquals(
            1_380_000L,
            SkipSegmentMerger.guardedSkipTargetMs(
                positionMs = 1_270_000L,
                segmentEndMs = 1_440_000L,
                protectedIntervals = listOf(
                    ProtectedInterval(1_410_000L, 1_420_000L),
                    ProtectedInterval(1_380_000L, 1_400_000L),
                ),
            ),
        )
        // Seek guard: refuses to skip while position lies inside a known protected interval.
        assertEquals(
            null,
            SkipSegmentMerger.guardedSkipTargetMs(
                positionMs = 1_390_000L,
                segmentEndMs = 1_440_000L,
                protectedIntervals = listOf(ProtectedInterval(1_380_000L, 1_410_000L)),
            ),
        )
        // Seek guard: refuses to skip when inside a protected interval with unknown end.
        assertEquals(
            null,
            SkipSegmentMerger.guardedSkipTargetMs(
                positionMs = 1_390_000L,
                segmentEndMs = 1_440_000L,
                protectedIntervals = listOf(ProtectedInterval(1_380_000L, null)),
            ),
        )
        // Seek guard: once position is past a protected interval's known end, skipping is allowed.
        assertEquals(
            1_440_000L,
            SkipSegmentMerger.guardedSkipTargetMs(
                positionMs = 1_415_000L,
                segmentEndMs = 1_440_000L,
                protectedIntervals = listOf(ProtectedInterval(1_380_000L, 1_410_000L)),
            ),
        )
        // Seek guard: protected start equal to current position blocks the skip completely.
        assertEquals(
            null,
            SkipSegmentMerger.guardedSkipTargetMs(
                positionMs = 1_380_000L,
                segmentEndMs = 1_440_000L,
                protectedIntervals = listOf(ProtectedInterval(1_380_000L, 1_410_000L)),
            ),
        )
        // Seek guard: protected start after segment end leaves segment end unchanged.
        assertEquals(
            1_320_000L,
            SkipSegmentMerger.guardedSkipTargetMs(
                positionMs = 1_270_000L,
                segmentEndMs = 1_320_000L,
                protectedIntervals = listOf(ProtectedInterval(1_380_000L, 1_410_000L)),
            ),
        )
        // protectedIntervals includes both declared protected scenes and gaps between remote credits.
        val intervals = SkipSegmentMerger.protectedIntervals(
            listOf(
                seg(THE_INTRO_DB, CREDITS, 1_200_000, 1_250_000),
                seg(THE_INTRO_DB, CREDITS, 1_280_000, 1_350_000),
                scene(CHAPTERS, 1_380_000, 1_410_000),
            ),
        )
        assertEquals(
            listOf(
                ProtectedInterval(1_250_000L, 1_280_000L),
                ProtectedInterval(1_380_000L, 1_410_000L),
            ),
            intervals,
        )
    }

    @Test
    fun outOfOrderSiblingChaptersAreSortedBeforeValidationWithoutLosingSkips() {
        val unorderedTopLevel = listOf(
            ContainerChapter.fromMs("End Credits", 1_260_000, 1_440_000),
            ContainerChapter.fromMs("Episode", 90_000, 1_260_000),
            ContainerChapter.fromMs("Opening", 0, 90_000),
        )
        assertEquals(
            listOf(out(INTRO, 0, 90_000, CHAPTERS), out(CREDITS, 1_260_000, 1_440_000, CHAPTERS)),
            SkipSegmentMerger.merge(SkipSegmentMerger.chapterEvidence(unorderedTopLevel, 1_440_000), 1_440_000),
        )

        val unorderedOpenEnded = listOf(
            ContainerChapter.fromMs("Episode", 90_000),
            ContainerChapter.fromMs("Opening", 0),
        )
        assertEquals(
            listOf(out(INTRO, 0, 90_000, CHAPTERS)),
            SkipSegmentMerger.merge(SkipSegmentMerger.chapterEvidence(unorderedOpenEnded, 1_440_000), 1_440_000),
        )

        val unorderedChildren = listOf(
            ContainerChapter.fromMs(
                "Closing",
                1_200_000,
                1_440_000,
                children = listOf(
                    ContainerChapter.fromMs("End Credits", 1_260_000, 1_320_000),
                    ContainerChapter.fromMs("Part 1", 1_230_000, 1_260_000),
                ),
            ),
        )
        assertEquals(
            listOf(out(CREDITS, 1_260_000, 1_320_000, CHAPTERS)),
            SkipSegmentMerger.merge(SkipSegmentMerger.chapterEvidence(unorderedChildren, 1_440_000), 1_440_000),
        )

        // Malformed out-of-order chapters (e.g. inverted end or child before parent) still fail validation.
        val unorderedMalformed = listOf(
            ContainerChapter.fromMs("End Credits", 1_260_000, 1_250_000),
            ContainerChapter.fromMs("Opening", 0, 90_000),
        )
        assertEquals(
            emptyList<SkipEvidence>(),
            SkipSegmentMerger.chapterEvidence(unorderedMalformed, 1_440_000),
        )
    }

    @Test
    fun inferredEndEarlierThanOutOfDurationChapterStartIsDiscarded() {
        val beyondDuration = listOf(
            ContainerChapter.fromMs("Post-Credits Scene", startMs = 1_500_000),
        )
        assertEquals(
            listOf(scene(CHAPTERS, 1_500_000, null)),
            SkipSegmentMerger.chapterEvidence(beyondDuration, durationMs = 1_440_000),
        )

        val atExactDuration = listOf(
            ContainerChapter.fromMs("Post-Credits Scene", startMs = 1_440_000),
        )
        assertEquals(
            listOf(scene(CHAPTERS, 1_440_000, null)),
            SkipSegmentMerger.chapterEvidence(atExactDuration, durationMs = 1_440_000),
        )

        val withinDuration = listOf(
            ContainerChapter.fromMs("Post-Credits Scene", startMs = 1_410_000),
        )
        assertEquals(
            listOf(scene(CHAPTERS, 1_410_000, 1_440_000)),
            SkipSegmentMerger.chapterEvidence(withinDuration, durationMs = 1_440_000),
        )
    }
}
