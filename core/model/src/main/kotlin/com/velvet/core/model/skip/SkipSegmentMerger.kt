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

    private const val NS_PER_MS = ContainerChapter.NS_PER_MS
    private const val MIN_SEGMENT_NS = MIN_SEGMENT_MS * NS_PER_MS
    private const val MAX_INFERRED_INTRO_RECAP_NS = MAX_INFERRED_INTRO_RECAP_MS * NS_PER_MS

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

    /**
     * Collects every protected scene interval from [evidence], including both declared
     * [SkipEvidence.ProtectedScene]s and gaps between credits spans of a remote source.
     */
    fun protectedIntervals(evidence: List<SkipEvidence>): List<ProtectedInterval> {
        val otherCut = evidence.any { it is SkipEvidence.OtherCut }
        val segments = evidence.filterIsInstance<SkipEvidence.Segment>()
            .filterNot { otherCut && it.source == SkipSource.INTRO_DB && it.type == SkipSegmentType.CREDITS }
        return protectedScenes(evidence, segments)
            .map { ProtectedInterval(startMs = it.startMs, endMs = it.endMs) }
            .distinct()
    }

    /**
     * Shapes a skip range `[startMs, endMs]` against all known [protectedIntervals]:
     * - (a) cuts `end` at the earliest protected start after `start`;
     * - (b) if `start` lies inside a protected interval with a known end, moves `start` to that
     *   end (dropping the range if `< MIN_SEGMENT_MS` remains);
     * - (c) if `start` lies inside a protected interval with unknown end (or a zero-extent
     *   protected marker right at `start`), drops it.
     */
    fun guardSkipRange(
        startMs: Long,
        endMs: Long,
        protectedIntervals: List<ProtectedInterval>,
    ): Pair<Long, Long>? {
        if (endMs - startMs < MIN_SEGMENT_MS) return null
        var start = startMs
        var end = endMs
        val ordered = protectedIntervals.sortedBy { it.startMs }
        for (interval in ordered) {
            if (end - start < MIN_SEGMENT_MS) return null
            val pStart = interval.startMs
            val pEnd = interval.endMs
            when {
                pStart > start && pStart < end -> end = pStart
                start >= pStart && pEnd == null -> return null
                start == pStart && pEnd == pStart -> return null
                start >= pStart && pEnd != null && start < pEnd -> start = pEnd
            }
        }
        if (end - start < MIN_SEGMENT_MS) return null
        for (interval in ordered) {
            val pStart = interval.startMs
            val pEnd = interval.endMs
            if (pStart >= start && pStart < end) {
                end = pStart
            } else if (start >= pStart && (pEnd == null || start < pEnd)) {
                return null
            }
        }
        return if (end - start >= MIN_SEGMENT_MS) start to end else null
    }

    /**
     * Final seek-time guard shared by every skip path (normal, pending refresh, and pre-skip sync).
     * Refuses to skip while [positionMs] lies inside any known protected interval, and caps
     * [segmentEndMs] at the earliest known protected start at or after [positionMs].
     */
    fun guardedSkipTargetMs(
        positionMs: Long,
        segmentEndMs: Long,
        protectedIntervals: List<ProtectedInterval>,
    ): Long? {
        if (segmentEndMs <= positionMs) return null
        var target = segmentEndMs
        for (interval in protectedIntervals) {
            val pStart = interval.startMs
            val pEnd = interval.endMs
            if (positionMs >= pStart && (pEnd == null || positionMs < pEnd)) return null
            if (pStart >= positionMs && pStart < target) {
                target = pStart
            }
        }
        return target.takeIf { it > positionMs }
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
        val startNs: Long,
        val order: Int,
        val kind: ChapterKind?,
    )

    private data class IndexedChapter(
        val chapter: ContainerChapter,
        val order: Int,
        val parentEndNs: Long?,
        val nextSiblingStartNs: Long?,
        val explicitEndNs: Long?,
        val children: List<IndexedChapter>,
    )

    /**
     * Validates that a container chapter table is structurally well-formed in nanosecond precision
     * before trusting it to generate skip spans: every atom has non-negative start and `end >= start`
     * when an end is given, every child starts at or after its parent and lies within its parent's
     * `[start, end]` when the parent has an end, and siblings at every level are in non-decreasing
     * start order.
     */
    internal fun isWellFormedChapterTree(chapters: List<ContainerChapter>): Boolean {
        fun checkLevel(nodes: List<ContainerChapter>, parentStartNs: Long?, parentEndNs: Long?): Boolean {
            var prevStartNs = Long.MIN_VALUE
            for (node in nodes) {
                if (node.startNs < 0L) return false
                if (node.startNs < prevStartNs) return false
                prevStartNs = node.startNs
                val nodeEnd = node.endNs
                if (nodeEnd != null && nodeEnd < node.startNs) return false
                if (parentStartNs != null && node.startNs < parentStartNs) return false
                if (parentEndNs != null) {
                    if (node.startNs > parentEndNs) return false
                    if (nodeEnd != null && nodeEnd > parentEndNs) return false
                }
                if (node.children.isNotEmpty()) {
                    val childParentEnd = earlierEnd(nodeEnd, parentEndNs)
                    if (!checkLevel(node.children, parentStartNs = node.startNs, parentEndNs = childParentEnd)) {
                        return false
                    }
                }
            }
            return true
        }
        return checkLevel(chapters, parentStartNs = null, parentEndNs = null)
    }

    /** Classifies container chapters by title; untitled or ordinary chapters say nothing. */
    fun chapterEvidence(chapters: List<ContainerChapter>, durationMs: Long?): List<SkipEvidence> {
        val knownDurationNs = durationMs?.takeIf { it > 0 }?.let { ms ->
            if (ms > Long.MAX_VALUE / NS_PER_MS) Long.MAX_VALUE else ms * NS_PER_MS
        }
        val evidence = mutableListOf<SkipEvidence>()

        // 1. Collect EVERY protected scene unconditionally across the entire chapter tree (any
        //    level, any parent end, any sibling overlap) so protection is never dropped or clipped
        //    by an inferred or explicit parent/sibling bound.
        fun collectProtected(nodes: List<ContainerChapter>, parentExplicitEndNs: Long?) {
            val sorted = nodes.filter { it.startNs >= 0L }.sortedBy { it.startNs }
            var nextSiblingIdx = 0
            for (node in sorted) {
                while (nextSiblingIdx < sorted.size && sorted[nextSiblingIdx].startNs <= node.startNs) {
                    nextSiblingIdx++
                }
                val nextSiblingStartNs = sorted.getOrNull(nextSiblingIdx)?.startNs
                val ownExplicitEndNs = node.endNs?.takeIf { it > node.startNs }
                if (classify(node.title) == ChapterKind.Scene) {
                    val sceneEndNs = ownExplicitEndNs
                        ?: nextSiblingStartNs
                        ?: parentExplicitEndNs?.takeIf { it > node.startNs }
                        ?: knownDurationNs
                    evidence += SkipEvidence.ProtectedScene(
                        source = SkipSource.CHAPTERS,
                        startMs = floorNsToMs(node.startNs),
                        endMs = sceneEndNs?.let(::ceilNsToMs),
                    )
                }
                if (node.children.isNotEmpty()) {
                    collectProtected(node.children, ownExplicitEndNs ?: parentExplicitEndNs)
                }
            }
        }
        collectProtected(chapters, parentExplicitEndNs = null)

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

        // 2. Index the well-formed chapter tree in nanoseconds and collect skip-constraining
        //    boundaries in pre-order so any later chapter at the same or a later nanosecond acts
        //    as a boundary (>=, not >), while ancestors never cut their own children.
        var nextOrder = 0
        val allBoundaries = mutableListOf<ChapterBoundary>()
        fun indexChapters(nodes: List<ContainerChapter>, parentEndNs: Long?): List<IndexedChapter> {
            val inRange = nodes.filter { it.startNs >= 0L && (parentEndNs == null || it.startNs < parentEndNs) }
            return inRange.mapIndexed { idx, node ->
                val order = nextOrder++
                val nextSibling = inRange.getOrNull(idx + 1)
                val explicitEndNs = node.endNs
                    ?.let { if (parentEndNs != null) minOf(it, parentEndNs) else it }
                val nextSiblingStartNs = nextSibling?.startNs
                    ?.let { if (parentEndNs != null) minOf(it, parentEndNs) else it }
                val ownLevelEndNs = explicitEndNs ?: nextSiblingStartNs ?: parentEndNs
                allBoundaries += ChapterBoundary(node.startNs, order, classify(node.title))
                val indexedChildren = if (node.children.isNotEmpty()) {
                    indexChapters(node.children, ownLevelEndNs)
                } else {
                    emptyList()
                }
                IndexedChapter(
                    chapter = node,
                    order = order,
                    parentEndNs = parentEndNs,
                    nextSiblingStartNs = nextSiblingStartNs,
                    explicitEndNs = explicitEndNs,
                    children = indexedChildren,
                )
            }
        }
        val indexedRoots = indexChapters(chapters, parentEndNs = null)
        allBoundaries.sortWith(compareBy<ChapterBoundary> { it.startNs }.thenBy { it.order })

        // 3. Emit skip spans in nanosecond precision, converting to milliseconds only at the end.
        fun walkSkipChapters(nodes: List<IndexedChapter>) {
            for (node in nodes) {
                val chapter = node.chapter
                val kind = classify(chapter.title)
                if (kind is ChapterKind.Skippable) {
                    val boundaryIdx = firstBoundaryAfter(allBoundaries, chapter.startNs, node.order)
                    val nextBoundaryStartNs = allBoundaries.getOrNull(boundaryIdx)?.startNs
                    val skipEndNs = earlierEnd(
                        earlierEnd(node.explicitEndNs, earlierEnd(node.nextSiblingStartNs, node.parentEndNs)),
                        nextBoundaryStartNs,
                    )
                    val inferredEnd = node.explicitEndNs == null
                    val endNs = when (kind.type) {
                        SkipSegmentType.INTRO, SkipSegmentType.RECAP -> {
                            if (skipEndNs == null) {
                                null
                            } else if (inferredEnd) {
                                val endsAtCreditsOrPreview = nextBoundaryStartNs != null &&
                                    skipEndNs == nextBoundaryStartNs &&
                                    hasCreditsOrPreviewAt(allBoundaries, boundaryIdx, nextBoundaryStartNs)
                                if (endsAtCreditsOrPreview || skipEndNs - chapter.startNs > MAX_INFERRED_INTRO_RECAP_NS) {
                                    null
                                } else {
                                    skipEndNs
                                }
                            } else {
                                skipEndNs
                            }
                        }
                        SkipSegmentType.CREDITS, SkipSegmentType.PREVIEW -> skipEndNs ?: knownDurationNs
                    }
                    val usableNsLength = endNs == null || endNs - chapter.startNs >= MIN_SEGMENT_NS
                    if (usableNsLength && (endNs != null || kind.type == SkipSegmentType.CREDITS || kind.type == SkipSegmentType.PREVIEW)) {
                        val startMs = ceilNsToMs(chapter.startNs)
                        val endMs = endNs?.let(::floorNsToMs)
                        if (endMs == null || endMs - startMs >= MIN_SEGMENT_MS) {
                            evidence += SkipEvidence.Segment(SkipSource.CHAPTERS, kind.type, startMs, endMs)
                        }
                    }
                }
                if (node.children.isNotEmpty()) {
                    walkSkipChapters(node.children)
                }
            }
        }
        walkSkipChapters(indexedRoots)
        return evidence.sortedBy { item ->
            when (item) {
                is SkipEvidence.Segment -> item.startMs ?: 0L
                is SkipEvidence.ProtectedScene -> item.startMs
                is SkipEvidence.OtherCut -> 0L
            }
        }
    }

    private fun floorNsToMs(ns: Long): Long = ns / NS_PER_MS

    private fun ceilNsToMs(ns: Long): Long {
        val ms = ns / NS_PER_MS
        return if (ns % NS_PER_MS > 0L && ms < Long.MAX_VALUE) ms + 1L else ms
    }

    private fun firstBoundaryAfter(
        boundaries: List<ChapterBoundary>,
        startNs: Long,
        order: Int,
    ): Int {
        var lo = 0
        var hi = boundaries.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            val b = boundaries[mid]
            if (b.startNs < startNs || (b.startNs == startNs && b.order <= order)) {
                lo = mid + 1
            } else {
                hi = mid
            }
        }
        return lo
    }

    private fun hasCreditsOrPreviewAt(
        boundaries: List<ChapterBoundary>,
        firstIdx: Int,
        startNs: Long,
    ): Boolean {
        var i = firstIdx
        while (i < boundaries.size && boundaries[i].startNs == startNs) {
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
