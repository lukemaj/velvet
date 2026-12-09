package com.velvet.core.model.skip

/**
 * Merges skip timestamps from several sources into one list the skip action can trust.
 *
 * - Per segment type, the most trusted remote source ([SkipSource] order) that still has a usable
 *   span for this media wins whole among remote sources. When both container chapters and a remote
 *   source describe the same overlapping segment, they are intersected conservatively (later start,
 *   earlier end) so neither source can pull the skip into story content. A source whose spans all
 *   fall outside the media or inside a scene does not hide the next one.
 * - Post-credits protection: every protected scene from every source is kept clear. A segment
 *   that starts before a scene ends at the scene's start ("Skip Credits" lands on the scene); a
 *   segment that starts inside a scene starts again after it, or is dropped when the scene's end is
 *   unknown. Content between two credits spans of one database source (TheIntroDB's way of marking
 *   a mid- or post-credits scene) counts as a protected scene, however short; chapters name their
 *   scenes instead.
 * - Spans are clamped to the media and dropped when shorter than [MIN_SEGMENT_MS].
 * - Chapters count only when the whole title is a known name ("End Credits", "Opening", "OP");
 *   a story chapter such as "Alternate Ending" says nothing.
 * - A duration of zero or less (Media3's `C.TIME_UNSET` before the player knows it) is unknown.
 * - When a source reports [SkipEvidence.OtherCut], IntroDB's credits are ignored: IntroDB has no
 *   cut matching, so its credits likely belong to the other cut too.
 */
object SkipSegmentMerger {
    const val MIN_SEGMENT_MS = 1_000L

    /** Maximum length for an INTRO or RECAP whose end was inferred only from the next chapter's start. */
    const val MAX_INFERRED_INTRO_RECAP_MS = 180_000L

    fun merge(evidence: List<SkipEvidence>, durationMs: Long?): List<SkipSegment> {
        val knownDurationMs = durationMs?.takeIf { it > 0 }
        val otherCut = evidence.any { it is SkipEvidence.OtherCut }
        val segments = evidence.filterIsInstance<SkipEvidence.Segment>()
            .filterNot { otherCut && it.source == SkipSource.INTRO_DB && it.type == SkipSegmentType.CREDITS }
        val scenes = protectedScenes(evidence, segments)

        val usable = segments.mapNotNull { segment ->
            resolve(segment, knownDurationMs)
                ?.let { keepClearOf(scenes, it) }
                ?.takeIf { it.endMs == null || it.endMs - it.startMs >= MIN_SEGMENT_MS }
        }
        return SkipSegmentType.entries
            .flatMap { type -> mergeType(usable.filter { it.type == type }) }
            .sortedWith(compareBy<SkipSegment> { it.startMs }.thenBy { it.type })
    }

    private fun mergeType(ofType: List<SkipSegment>): List<SkipSegment> {
        val chapters = ofType.filter { it.source == SkipSource.CHAPTERS }
        val bestRemoteSource = SkipSource.entries.firstOrNull { s ->
            s != SkipSource.CHAPTERS && ofType.any { it.source == s }
        }
        val remotes = bestRemoteSource?.let { s -> ofType.filter { it.source == s } }.orEmpty()
        val raw = when {
            chapters.isEmpty() -> remotes
            remotes.isEmpty() -> chapters
            else -> chapters.flatMap { ch ->
                val overlapping = remotes.filter { rem -> overlaps(ch, rem) }
                if (overlapping.isEmpty()) {
                    listOf(ch)
                } else {
                    overlapping.mapNotNull { rem ->
                        val start = maxOf(ch.startMs, rem.startMs)
                        val end = earlierEnd(ch.endMs, rem.endMs)
                        if (end != null && end - start < MIN_SEGMENT_MS) {
                            null
                        } else {
                            ch.copy(startMs = start, endMs = end)
                        }
                    }
                }
            }
        }
        return deduplicateContained(raw)
    }

    private fun deduplicateContained(segments: List<SkipSegment>): List<SkipSegment> {
        if (segments.size <= 1) return segments
        val ordered = segments.sortedWith(
            compareBy<SkipSegment> { it.startMs }
                .thenByDescending { it.endMs ?: Long.MAX_VALUE },
        )
        val kept = mutableListOf<SkipSegment>()
        for (seg in ordered) {
            val prev = kept.lastOrNull()
            val prevEnd = prev?.endMs ?: Long.MAX_VALUE
            val segEnd = seg.endMs ?: Long.MAX_VALUE
            if (prev != null && seg.startMs >= prev.startMs && segEnd <= prevEnd) {
                continue
            }
            kept += seg
        }
        return kept
    }

    private fun overlaps(a: SkipSegment, b: SkipSegment): Boolean {
        val aEnd = a.endMs ?: Long.MAX_VALUE
        val bEnd = b.endMs ?: Long.MAX_VALUE
        return a.startMs < bEnd && b.startMs < aEnd
    }

    private fun earlierEnd(a: Long?, b: Long?): Long? = when {
        a != null && b != null -> minOf(a, b)
        a != null -> a
        else -> b
    }

    /** Classifies container chapters by title; untitled or ordinary chapters say nothing. */
    fun chapterEvidence(chapters: List<ContainerChapter>, durationMs: Long?): List<SkipEvidence> {
        val sorted = chapters.filter { it.startMs >= 0L }.sortedBy { it.startMs }
        val knownDuration = durationMs?.takeIf { it > 0 }
        var nextIdx = 0
        return sorted.mapIndexedNotNull { _, chapter ->
            while (nextIdx < sorted.size && sorted[nextIdx].startMs <= chapter.startMs) {
                nextIdx++
            }
            val nextChapter = sorted.getOrNull(nextIdx)
            val nextStart = nextChapter?.startMs
            val explicitEnd = chapter.endMs?.takeIf { it > chapter.startMs }
            val boundedEnd = when {
                explicitEnd != null && nextStart != null -> minOf(explicitEnd, nextStart)
                explicitEnd != null -> explicitEnd
                nextStart != null -> nextStart
                else -> null
            }
            val inferredFromNext = explicitEnd == null && nextStart != null
            when (val kind = classify(chapter.title)) {
                null -> null
                ChapterKind.Scene -> SkipEvidence.ProtectedScene(SkipSource.CHAPTERS, chapter.startMs, boundedEnd ?: knownDuration)
                is ChapterKind.Skippable -> {
                    val endMs = when (kind.type) {
                        SkipSegmentType.INTRO, SkipSegmentType.RECAP -> {
                            val end = boundedEnd ?: return@mapIndexedNotNull null
                            if (inferredFromNext) {
                                val nextKind = classify(nextChapter?.title)
                                if (nextKind is ChapterKind.Skippable &&
                                    (nextKind.type == SkipSegmentType.CREDITS || nextKind.type == SkipSegmentType.PREVIEW)
                                ) {
                                    return@mapIndexedNotNull null
                                }
                                if (end - chapter.startMs > MAX_INFERRED_INTRO_RECAP_MS) {
                                    return@mapIndexedNotNull null
                                }
                            }
                            end
                        }
                        SkipSegmentType.CREDITS, SkipSegmentType.PREVIEW -> boundedEnd ?: knownDuration
                    }
                    SkipEvidence.Segment(SkipSource.CHAPTERS, kind.type, chapter.startMs, endMs)
                }
            }
        }
    }

    private fun protectedScenes(
        evidence: List<SkipEvidence>,
        segments: List<SkipEvidence.Segment>,
    ): List<SkipEvidence.ProtectedScene> {
        val declared = evidence.filterIsInstance<SkipEvidence.ProtectedScene>()
        val betweenCredits = segments
            .filter { it.type == SkipSegmentType.CREDITS && it.source != SkipSource.CHAPTERS }
            .groupBy { it.source }
            .flatMap { (source, credits) ->
                credits.sortedBy { it.startMs ?: 0L }.zipWithNext().mapNotNull { (before, after) ->
                    val gapStart = before.endMs ?: return@mapNotNull null
                    val gapEnd = after.startMs ?: return@mapNotNull null
                    // Any gap protects, however short: the minimum length applies to skips only.
                    if (gapEnd > gapStart) SkipEvidence.ProtectedScene(source, gapStart, gapEnd) else null
                }
            }
        return (declared + betweenCredits).sortedBy { it.startMs }
    }

    private fun resolve(segment: SkipEvidence.Segment, durationMs: Long?): SkipSegment? {
        val start = (segment.startMs ?: 0L).coerceAtLeast(0L)
        val end = segment.endMs?.let { if (durationMs != null) minOf(it, durationMs) else it } ?: durationMs
        if (durationMs != null && start >= durationMs) return null
        if (end != null && end <= start) return null
        return SkipSegment(segment.type, start, end, segment.source)
    }

    private fun keepClearOf(scenes: List<SkipEvidence.ProtectedScene>, segment: SkipSegment): SkipSegment? {
        var start = segment.startMs
        var end = segment.endMs
        for (scene in scenes) {
            if (end != null && end <= start) return null
            val sceneEnd = scene.endMs
            when {
                start < scene.startMs && (end == null || end > scene.startMs) -> end = scene.startMs
                start >= scene.startMs && (sceneEnd == null || start < sceneEnd) -> start = sceneEnd ?: return null
            }
        }
        if (end != null && end <= start) return null
        return segment.copy(startMs = start, endMs = end)
    }

    private sealed interface ChapterKind {
        data object Scene : ChapterKind

        data class Skippable(val type: SkipSegmentType) : ChapterKind
    }

    private val chapterNames: Map<String, ChapterKind> = buildMap {
        listOf(
            "post-credits", "post-credits scene", "post credits", "post credits scene", "mid-credits",
            "mid-credits scene", "mid credits", "mid credits scene", "after credits", "after-credits scene",
            "after credits scene", "stinger",
        ).forEach { put(it, ChapterKind.Scene) }
        listOf("intro", "opening", "op", "opening credits", "opening titles", "title sequence", "main titles", "main title")
            .forEach { put(it, ChapterKind.Skippable(SkipSegmentType.INTRO)) }
        listOf("recap", "previously", "previously on").forEach { put(it, ChapterKind.Skippable(SkipSegmentType.RECAP)) }
        listOf("preview", "next episode", "next episode preview").forEach { put(it, ChapterKind.Skippable(SkipSegmentType.PREVIEW)) }
        listOf("credits", "end credits", "ending credits", "closing credits", "end titles", "ending", "ed", "outro")
            .forEach { put(it, ChapterKind.Skippable(SkipSegmentType.CREDITS)) }
    }

    private fun classify(title: String?): ChapterKind? {
        val name = title?.lowercase()?.trim()?.trimEnd('.', ':', '!')?.replace(Regex("\\s+"), " ").orEmpty()
        return chapterNames[name]
    }
}
