package com.velvet.core.model.skip

/**
 * Merges skip timestamps from container chapters and remote sources into one trusted list.
 * Protected scenes (declared or gaps between remote credits) are enforced via [guardSkipRange]
 * and seek-time [guardedSkipTargetMs].
 */
object SkipSegmentMerger {
    const val MIN_SEGMENT_MS = 1_000L
    const val MAX_INFERRED_INTRO_RECAP_MS = 180_000L

    private const val NS_PER_MS = ContainerChapter.NS_PER_MS
    private const val MIN_SEGMENT_NS = MIN_SEGMENT_MS * NS_PER_MS
    private const val MAX_INFERRED_INTRO_RECAP_NS = MAX_INFERRED_INTRO_RECAP_MS * NS_PER_MS
    private val WHITESPACE = Regex("\\s+")

    fun merge(evidence: List<SkipEvidence>, durationMs: Long?): List<SkipSegment> {
        val knownDur = durationMs?.takeIf { it > 0 }
        val segments = usableSegments(evidence)
        val protected = protectedIntervals(evidence, segments)
        val usable = segments.mapNotNull { seg ->
            val start = (seg.startMs ?: 0L).coerceAtLeast(0L)
            val end = seg.endMs?.let { if (knownDur != null) minOf(it, knownDur) else it } ?: knownDur
            if ((knownDur != null && start >= knownDur) || (end != null && end <= start)) return@mapNotNull null
            guardSkipRange(start, end, protected)?.let { (s, e) -> SkipSegment(seg.type, s, e, seg.source) }
        }
        return SkipSegmentType.entries
            .flatMap { type -> mergeType(usable.filter { it.type == type }) }
            .sortedWith(compareBy<SkipSegment> { it.startMs }.thenBy { it.type })
    }

    fun protectedIntervals(evidence: List<SkipEvidence>): List<ProtectedInterval> =
        protectedIntervals(evidence, usableSegments(evidence))

    private fun usableSegments(evidence: List<SkipEvidence>): List<SkipEvidence.Segment> {
        val otherCut = evidence.any { it is SkipEvidence.OtherCut }
        return evidence.filterIsInstance<SkipEvidence.Segment>()
            .filterNot { otherCut && it.source == SkipSource.INTRO_DB && it.type == SkipSegmentType.CREDITS }
    }

    private fun protectedIntervals(evidence: List<SkipEvidence>, segments: List<SkipEvidence.Segment>): List<ProtectedInterval> {
        val declared = evidence.filterIsInstance<SkipEvidence.ProtectedScene>().map { ProtectedInterval(it.startMs, it.endMs) }
        val gaps = segments.filter { it.type == SkipSegmentType.CREDITS && it.source != SkipSource.CHAPTERS }
            .groupBy { it.source }
            .flatMap { (_, credits) ->
                credits.sortedBy { it.startMs ?: 0L }.zipWithNext().mapNotNull { (a, b) ->
                    val s = a.endMs ?: return@mapNotNull null
                    val e = b.startMs ?: return@mapNotNull null
                    if (e > s) ProtectedInterval(s, e) else null
                }
            }
        return (declared + gaps)
            .sortedWith(compareBy<ProtectedInterval> { it.startMs }.thenBy { it.endMs ?: Long.MAX_VALUE })
            .distinct()
    }

    /** Shapes `[startMs, endMs]` (nullable [endMs] = open-ended) clear of all [protectedIntervals]. */
    fun guardSkipRange(startMs: Long, endMs: Long?, protectedIntervals: List<ProtectedInterval>): Pair<Long, Long?>? {
        if (endMs != null && endMs - startMs < MIN_SEGMENT_MS) return null
        if (protectedIntervals.isEmpty()) return startMs to endMs
        var start = startMs
        var end = endMs
        val ordered = protectedIntervals.sortedWith(compareBy<ProtectedInterval> { it.startMs }.thenBy { it.endMs ?: Long.MAX_VALUE })
        for (p in ordered) {
            if (end != null && end - start < MIN_SEGMENT_MS) return null
            if (p.startMs > start) {
                if (end == null || p.startMs < end) end = p.startMs
                break
            }
            when {
                p.endMs == null || (p.startMs == start && p.endMs == p.startMs) -> return null
                start < p.endMs -> start = p.endMs
            }
        }
        return if (end == null || end - start >= MIN_SEGMENT_MS) start to end else null
    }

    fun guardSkipRange(startMs: Long, endMs: Long, protectedIntervals: List<ProtectedInterval>): Pair<Long, Long>? =
        guardSkipRange(startMs, endMs as Long?, protectedIntervals)?.let { (s, e) -> e?.let { s to it } }

    /** Refuses to skip inside a protected interval and caps [segmentEndMs] at the earliest protected start >= [positionMs]. */
    fun guardedSkipTargetMs(positionMs: Long, segmentEndMs: Long, protectedIntervals: List<ProtectedInterval>): Long? {
        if (segmentEndMs <= positionMs) return null
        var target = segmentEndMs
        for (p in protectedIntervals) {
            if (positionMs >= p.startMs && (p.endMs == null || positionMs < p.endMs)) return null
            if (p.startMs >= positionMs && p.startMs < target) target = p.startMs
        }
        return target.takeIf { it > positionMs }
    }

    private fun mergeType(ofType: List<SkipSegment>): List<SkipSegment> {
        val chapters = ofType.filter { it.source == SkipSource.CHAPTERS }
        val bestRemote = SkipSource.entries.firstOrNull { s -> s != SkipSource.CHAPTERS && ofType.any { it.source == s } }
        val remotes = bestRemote?.let { s -> ofType.filter { it.source == s } }.orEmpty()
        val raw = when {
            chapters.isEmpty() -> remotes
            remotes.isEmpty() -> chapters
            else -> chapters.flatMap { ch ->
                val chEnd = ch.endMs ?: Long.MAX_VALUE
                val overlapping = remotes.filter { rem -> ch.startMs < (rem.endMs ?: Long.MAX_VALUE) && rem.startMs < chEnd }
                if (overlapping.isEmpty()) listOf(ch)
                else overlapping.mapNotNull { rem ->
                    val s = maxOf(ch.startMs, rem.startMs)
                    val e = earlierEnd(ch.endMs, rem.endMs)
                    if (e != null && e - s < MIN_SEGMENT_MS) null else ch.copy(startMs = s, endMs = e)
                }
            }
        }
        if (raw.size <= 1) return raw
        val kept = mutableListOf<SkipSegment>()
        for (seg in raw.sortedWith(compareBy<SkipSegment> { it.startMs }.thenByDescending { it.endMs ?: Long.MAX_VALUE })) {
            val prev = kept.lastOrNull()
            if (prev != null && seg.startMs >= prev.startMs && (seg.endMs ?: Long.MAX_VALUE) <= (prev.endMs ?: Long.MAX_VALUE)) continue
            kept += seg
        }
        return kept
    }

    private fun earlierEnd(a: Long?, b: Long?): Long? = if (a != null && b != null) minOf(a, b) else a ?: b

    private data class ChapterBoundary(val startNs: Long, val order: Int, val kind: ChapterKind?)
    private data class IndexedChapter(
        val chapter: ContainerChapter,
        val order: Int,
        val parentEndNs: Long?,
        val nextSiblingStartNs: Long?,
        val explicitEndNs: Long?,
        val children: List<IndexedChapter>,
    )

    internal fun isWellFormedChapterTree(chapters: List<ContainerChapter>): Boolean {
        fun check(nodes: List<ContainerChapter>, parentStartNs: Long?, parentEndNs: Long?): Boolean {
            var prev = Long.MIN_VALUE
            for (n in nodes) {
                val end = n.endNs
                if (n.startNs < 0L || n.startNs < prev || (end != null && end < n.startNs)) return false
                if (parentStartNs != null && n.startNs < parentStartNs) return false
                if (parentEndNs != null && (n.startNs > parentEndNs || (end != null && end > parentEndNs))) return false
                prev = n.startNs
                if (n.children.isNotEmpty() && !check(n.children, n.startNs, earlierEnd(end, parentEndNs))) return false
            }
            return true
        }
        return check(chapters, null, null)
    }

    private fun sortSiblingsByStartNs(chapters: List<ContainerChapter>): List<ContainerChapter> =
        chapters.sortedBy { it.startNs }.map { if (it.children.isEmpty()) it else it.copy(children = sortSiblingsByStartNs(it.children)) }

    fun chapterEvidence(chapters: List<ContainerChapter>, durationMs: Long?): List<SkipEvidence> {
        val knownDurNs = durationMs?.takeIf { it > 0 }?.let { ms -> if (ms > Long.MAX_VALUE / NS_PER_MS) Long.MAX_VALUE else ms * NS_PER_MS }
        val evidence = mutableListOf<SkipEvidence>()

        fun collectProtected(nodes: List<ContainerChapter>, parentExplicitEndNs: Long?) {
            val sorted = nodes.filter { it.startNs >= 0L }.sortedBy { it.startNs }
            var nextIdx = 0
            for (node in sorted) {
                while (nextIdx < sorted.size && sorted[nextIdx].startNs <= node.startNs) nextIdx++
                val ownEndNs = node.endNs?.takeIf { it > node.startNs }
                if (classify(node.title) == ChapterKind.Scene) {
                    val sceneEndNs = ownEndNs ?: sorted.getOrNull(nextIdx)?.startNs
                        ?: parentExplicitEndNs?.takeIf { it > node.startNs }
                        ?: knownDurNs?.takeIf { it > node.startNs }
                    evidence += SkipEvidence.ProtectedScene(SkipSource.CHAPTERS, node.startNs / NS_PER_MS, sceneEndNs?.let(::ceilNsToMs))
                }
                if (node.children.isNotEmpty()) collectProtected(node.children, ownEndNs ?: parentExplicitEndNs)
            }
        }
        collectProtected(chapters, null)

        val normalized = sortSiblingsByStartNs(chapters)
        if (!isWellFormedChapterTree(normalized)) return sortEvidence(evidence)

        var nextOrder = 0
        val boundaries = mutableListOf<ChapterBoundary>()
        fun index(nodes: List<ContainerChapter>, parentEndNs: Long?): List<IndexedChapter> {
            val inRange = nodes.filter { it.startNs >= 0L && (parentEndNs == null || it.startNs < parentEndNs) }
            return inRange.mapIndexed { idx, node ->
                val order = nextOrder++
                val explicitEndNs = node.endNs?.let { earlierEnd(it, parentEndNs) }
                val nextSiblingStartNs = inRange.getOrNull(idx + 1)?.startNs?.let { earlierEnd(it, parentEndNs) }
                boundaries += ChapterBoundary(node.startNs, order, classify(node.title))
                val kids = if (node.children.isEmpty()) emptyList() else index(node.children, explicitEndNs ?: nextSiblingStartNs ?: parentEndNs)
                IndexedChapter(node, order, parentEndNs, nextSiblingStartNs, explicitEndNs, kids)
            }
        }
        val roots = index(normalized, null)
        boundaries.sortWith(compareBy<ChapterBoundary> { it.startNs }.thenBy { it.order })

        fun walk(nodes: List<IndexedChapter>) {
            for (node in nodes) {
                val ch = node.chapter
                val kind = classify(ch.title)
                if (kind is ChapterKind.Skippable) {
                    val bIdx = firstBoundaryAfter(boundaries, ch.startNs, node.order)
                    val nextBNs = boundaries.getOrNull(bIdx)?.startNs
                    val skipEndNs = earlierEnd(earlierEnd(node.explicitEndNs, earlierEnd(node.nextSiblingStartNs, node.parentEndNs)), nextBNs)
                    val endNs = when (kind.type) {
                        SkipSegmentType.INTRO, SkipSegmentType.RECAP -> when {
                            skipEndNs == null -> null
                            node.explicitEndNs != null -> skipEndNs
                            nextBNs != null && skipEndNs == nextBNs && hasCreditsOrPreviewAt(boundaries, bIdx, nextBNs) -> null
                            skipEndNs - ch.startNs > MAX_INFERRED_INTRO_RECAP_NS -> null
                            else -> skipEndNs
                        }
                        SkipSegmentType.CREDITS, SkipSegmentType.PREVIEW -> skipEndNs ?: knownDurNs
                    }
                    if ((endNs == null || endNs - ch.startNs >= MIN_SEGMENT_NS) &&
                        (endNs != null || kind.type == SkipSegmentType.CREDITS || kind.type == SkipSegmentType.PREVIEW)
                    ) {
                        val startMs = ceilNsToMs(ch.startNs)
                        val endMs = endNs?.let { it / NS_PER_MS }
                        if (endMs == null || endMs - startMs >= MIN_SEGMENT_MS) {
                            evidence += SkipEvidence.Segment(SkipSource.CHAPTERS, kind.type, startMs, endMs)
                        }
                    }
                }
                if (node.children.isNotEmpty()) walk(node.children)
            }
        }
        walk(roots)
        return sortEvidence(evidence)
    }

    private fun sortEvidence(evidence: List<SkipEvidence>): List<SkipEvidence> = evidence.sortedBy {
        when (it) { is SkipEvidence.Segment -> it.startMs ?: 0L; is SkipEvidence.ProtectedScene -> it.startMs; is SkipEvidence.OtherCut -> 0L }
    }

    private fun ceilNsToMs(ns: Long): Long = (ns / NS_PER_MS).let { ms -> if (ns % NS_PER_MS > 0L && ms < Long.MAX_VALUE) ms + 1L else ms }

    private fun firstBoundaryAfter(boundaries: List<ChapterBoundary>, startNs: Long, order: Int): Int {
        var lo = 0; var hi = boundaries.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            val b = boundaries[mid]
            if (b.startNs < startNs || (b.startNs == startNs && b.order <= order)) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun hasCreditsOrPreviewAt(boundaries: List<ChapterBoundary>, firstIdx: Int, startNs: Long): Boolean {
        var i = firstIdx
        while (i < boundaries.size && boundaries[i].startNs == startNs) {
            val k = boundaries[i++].kind
            if (k is ChapterKind.Skippable && (k.type == SkipSegmentType.CREDITS || k.type == SkipSegmentType.PREVIEW)) return true
        }
        return false
    }

    private sealed interface ChapterKind {
        data object Scene : ChapterKind
        data class Skippable(val type: SkipSegmentType) : ChapterKind
    }

    private fun classify(title: String?): ChapterKind? = when (title?.lowercase()?.trim()?.trimEnd('.', ':', '!')?.replace(WHITESPACE, " ").orEmpty()) {
        "post-credits", "post-credits scene", "post credits", "post credits scene",
        "mid-credits", "mid-credits scene", "mid credits", "mid credits scene",
        "after credits", "after-credits scene", "after credits scene", "stinger" -> ChapterKind.Scene
        "intro", "opening", "op", "opening credits", "opening titles", "title sequence", "main titles", "main title" -> ChapterKind.Skippable(SkipSegmentType.INTRO)
        "recap", "previously", "previously on" -> ChapterKind.Skippable(SkipSegmentType.RECAP)
        "preview", "next episode", "next episode preview" -> ChapterKind.Skippable(SkipSegmentType.PREVIEW)
        "credits", "end credits", "ending credits", "closing credits", "end titles", "ending", "ed", "outro" -> ChapterKind.Skippable(SkipSegmentType.CREDITS)
        else -> null
    }
}
