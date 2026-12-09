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
            .mapNotNull { segment -> clipAtProtectedSceneStarts(scenes, segment) }
            .sortedWith(compareBy<SkipSegment> { it.startMs }.thenBy { it.type })
    }

    internal fun clipAtProtectedSceneStarts(
        scenes: List<SkipEvidence.ProtectedScene>,
        segment: SkipSegment,
    ): SkipSegment? {
        var end = segment.endMs
        for (scene in scenes) {
            if (scene.startMs >= segment.startMs && (end == null || scene.startMs < end)) {
                end = scene.startMs
            }
        }
        if (end != null && end - segment.startMs < MIN_SEGMENT_MS) return null
        return segment.copy(endMs = end)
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

    private data class ChapterBoundary(
        val startMs: Long,
        val kind: ChapterKind?,
    )

    /**
     * Validates that a container chapter table is structurally well-formed before trusting it to
     * generate skip spans: every atom has non-negative start and `end >= start` when an end is
     * given, every child starts at or after its parent and lies within its parent's `[start, end]`
     * when the parent has an end, and siblings at every level are in non-decreasing start order.
     */
    internal fun isWellFormedChapterTree(chapters: List<ContainerChapter>): Boolean {
        fun checkLevel(nodes: List<ContainerChapter>, parentStartMs: Long?, parentEndMs: Long?): Boolean {
            var prevStartMs = Long.MIN_VALUE
            for (node in nodes) {
                if (node.startMs < 0L) return false
                if (node.startMs < prevStartMs) return false
                prevStartMs = node.startMs
                val nodeEnd = node.endMs
                if (nodeEnd != null && nodeEnd < node.startMs) return false
                if (parentStartMs != null && node.startMs < parentStartMs) return false
                if (parentEndMs != null) {
                    if (node.startMs > parentEndMs) return false
                    if (nodeEnd != null && nodeEnd > parentEndMs) return false
                }
                if (node.children.isNotEmpty()) {
                    val childParentEnd = earlierEnd(nodeEnd, parentEndMs)
                    if (!checkLevel(node.children, parentStartMs = node.startMs, parentEndMs = childParentEnd)) {
                        return false
                    }
                }
            }
            return true
        }
        return checkLevel(chapters, parentStartMs = null, parentEndMs = null)
    }

    /** Classifies container chapters by title; untitled or ordinary chapters say nothing. */
    fun chapterEvidence(chapters: List<ContainerChapter>, durationMs: Long?): List<SkipEvidence> {
        val knownDuration = durationMs?.takeIf { it > 0 }
        val evidence = mutableListOf<SkipEvidence>()

        // 1. Collect EVERY protected scene unconditionally across the entire chapter tree (any
        //    level, any parent end, any sibling overlap) so protection is never dropped or clipped
        //    by an inferred or explicit parent/sibling bound.
        fun collectProtected(nodes: List<ContainerChapter>, parentExplicitEndMs: Long?) {
            val sorted = nodes.filter { it.startMs >= 0L }.sortedBy { it.startMs }
            var nextSiblingIdx = 0
            for (node in sorted) {
                while (nextSiblingIdx < sorted.size && sorted[nextSiblingIdx].startMs <= node.startMs) {
                    nextSiblingIdx++
                }
                val nextSiblingStart = sorted.getOrNull(nextSiblingIdx)?.startMs
                val ownExplicitEnd = node.endMs?.takeIf { it > node.startMs }
                if (classify(node.title) == ChapterKind.Scene) {
                    val sceneEnd = ownExplicitEnd
                        ?: nextSiblingStart
                        ?: parentExplicitEndMs?.takeIf { it > node.startMs }
                        ?: knownDuration
                    evidence += SkipEvidence.ProtectedScene(
                        source = SkipSource.CHAPTERS,
                        startMs = node.startMs,
                        endMs = sceneEnd,
                    )
                }
                if (node.children.isNotEmpty()) {
                    collectProtected(node.children, ownExplicitEnd ?: parentExplicitEndMs)
                }
            }
        }
        collectProtected(chapters, parentExplicitEndMs = null)

        // Malformed chapter tables create no chapter-derived skip spans; protected scenes already
        // collected above still guard remote skips.
        if (!isWellFormedChapterTree(chapters)) {
            return evidence.sortedBy { item ->
                when (item) {
                    is SkipEvidence.Segment -> item.startMs ?: 0L
                    is SkipEvidence.ProtectedScene -> item.startMs
                    is SkipEvidence.OtherCut -> 0L
                }
            }
        }

        // 2. Collect skip-constraining boundaries using the same range rules as the skip walk.
        val allBoundaries = mutableListOf<ChapterBoundary>()
        fun collectBoundaries(nodes: List<ContainerChapter>, parentEndMs: Long?) {
            val sorted = nodes
                .filter { it.startMs >= 0L && (parentEndMs == null || it.startMs < parentEndMs) }
                .sortedBy { it.startMs }
            var nextSiblingIdx = 0
            for (node in sorted) {
                while (nextSiblingIdx < sorted.size && sorted[nextSiblingIdx].startMs <= node.startMs) {
                    nextSiblingIdx++
                }
                val nextSibling = sorted.getOrNull(nextSiblingIdx)
                allBoundaries += ChapterBoundary(node.startMs, classify(node.title))
                if (node.children.isNotEmpty()) {
                    val explicitEnd = node.endMs
                        ?.takeIf { it > node.startMs }
                        ?.let { if (parentEndMs != null) minOf(it, parentEndMs) else it }
                    val nextSiblingStart = nextSibling?.startMs
                        ?.let { if (parentEndMs != null) minOf(it, parentEndMs) else it }
                        ?.takeIf { it > node.startMs }
                    val ownLevelEnd = explicitEnd ?: nextSiblingStart ?: parentEndMs
                    collectBoundaries(node.children, ownLevelEnd)
                }
            }
        }
        collectBoundaries(chapters, parentEndMs = null)
        allBoundaries.sortBy { it.startMs }

        // 3. Emit skip spans, constraining nested skip atoms to their parent's bounds and dropping
        //    any chapter whose own explicit span is shorter than MIN_SEGMENT_MS.
        fun walkSkipChapters(siblings: List<ContainerChapter>, parentEndMs: Long?) {
            val sorted = siblings
                .filter { it.startMs >= 0L && (parentEndMs == null || it.startMs < parentEndMs) }
                .sortedBy { it.startMs }
            var nextSiblingIdx = 0
            for (chapter in sorted) {
                while (nextSiblingIdx < sorted.size && sorted[nextSiblingIdx].startMs <= chapter.startMs) {
                    nextSiblingIdx++
                }
                val nextSibling = sorted.getOrNull(nextSiblingIdx)
                val hasShortExplicitEnd = chapter.endMs != null &&
                    chapter.endMs >= chapter.startMs &&
                    chapter.endMs - chapter.startMs < MIN_SEGMENT_MS
                val explicitEnd = chapter.endMs
                    ?.takeIf { it > chapter.startMs }
                    ?.let { if (parentEndMs != null) minOf(it, parentEndMs) else it }
                val nextSiblingStart = nextSibling?.startMs
                    ?.let { if (parentEndMs != null) minOf(it, parentEndMs) else it }
                    ?.takeIf { it > chapter.startMs }
                val ownLevelEnd = explicitEnd ?: nextSiblingStart ?: parentEndMs

                val kind = classify(chapter.title)
                if (kind is ChapterKind.Skippable && !hasShortExplicitEnd) {
                    val boundaryIdx = firstBoundaryAfter(allBoundaries, chapter.startMs)
                    val nextBoundaryStart = allBoundaries.getOrNull(boundaryIdx)?.startMs
                    val skipEnd = earlierEnd(
                        earlierEnd(explicitEnd, earlierEnd(nextSiblingStart, parentEndMs)),
                        nextBoundaryStart,
                    )
                    val inferredEnd = explicitEnd == null
                    val endMs = when (kind.type) {
                        SkipSegmentType.INTRO, SkipSegmentType.RECAP -> {
                            if (skipEnd == null) {
                                null
                            } else if (inferredEnd) {
                                val endsAtCreditsOrPreview = nextBoundaryStart != null &&
                                    skipEnd == nextBoundaryStart &&
                                    hasCreditsOrPreviewAt(allBoundaries, boundaryIdx, nextBoundaryStart)
                                if (endsAtCreditsOrPreview || skipEnd - chapter.startMs > MAX_INFERRED_INTRO_RECAP_MS) {
                                    null
                                } else {
                                    skipEnd
                                }
                            } else {
                                skipEnd
                            }
                        }
                        SkipSegmentType.CREDITS, SkipSegmentType.PREVIEW -> skipEnd ?: knownDuration
                    }
                    val usableLength = endMs == null || endMs - chapter.startMs >= MIN_SEGMENT_MS
                    if (usableLength && (endMs != null || kind.type == SkipSegmentType.CREDITS || kind.type == SkipSegmentType.PREVIEW)) {
                        evidence += SkipEvidence.Segment(SkipSource.CHAPTERS, kind.type, chapter.startMs, endMs)
                    }
                }
                if (chapter.children.isNotEmpty() && !hasShortExplicitEnd) {
                    walkSkipChapters(chapter.children, ownLevelEnd)
                }
            }
        }
        walkSkipChapters(chapters, parentEndMs = null)
        return evidence.sortedBy { item ->
            when (item) {
                is SkipEvidence.Segment -> item.startMs ?: 0L
                is SkipEvidence.ProtectedScene -> item.startMs
                is SkipEvidence.OtherCut -> 0L
            }
        }
    }

    private fun firstBoundaryAfter(boundaries: List<ChapterBoundary>, startMs: Long): Int {
        var lo = 0
        var hi = boundaries.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (boundaries[mid].startMs <= startMs) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun hasCreditsOrPreviewAt(
        boundaries: List<ChapterBoundary>,
        firstIdx: Int,
        startMs: Long,
    ): Boolean {
        var i = firstIdx
        while (i < boundaries.size && boundaries[i].startMs == startMs) {
            val kind = boundaries[i].kind
            if (kind is ChapterKind.Skippable &&
                (kind.type == SkipSegmentType.CREDITS || kind.type == SkipSegmentType.PREVIEW)
            ) {
                return true
            }
            i++
        }
        return false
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
