package com.velvet.core.model.skip

enum class SkipSegmentType { INTRO, RECAP, CREDITS, PREVIEW }

/** Timestamp trust order when sources disagree. */
enum class SkipSource { CHAPTERS, THE_INTRO_DB, INTRO_DB, ANI_SKIP }

/** One source's statement about the timeline. */
sealed interface SkipEvidence {
    val source: SkipSource

    /** Skippable span; null [startMs] = start, null [endMs] = end of media. */
    data class Segment(
        override val source: SkipSource,
        val type: SkipSegmentType,
        val startMs: Long?,
        val endMs: Long?,
    ) : SkipEvidence

    /** Source answered for another cut; drops IntroDB credits too. */
    data class OtherCut(override val source: SkipSource) : SkipEvidence

    /** Scene in/after credits no skip may cross; null [endMs] = unknown end. */
    data class ProtectedScene(
        override val source: SkipSource,
        val startMs: Long,
        val endMs: Long?,
    ) : SkipEvidence
}

/** Merged skip span; null [endMs] means end of media. */
data class SkipSegment(
    val type: SkipSegmentType,
    val startMs: Long,
    val endMs: Long?,
    val source: SkipSource,
)

/** Container chapter in nanoseconds with optional explicit end and nested sub-chapters. */
data class ContainerChapter(
    val title: String?,
    val startNs: Long,
    val endNs: Long? = null,
    val children: List<ContainerChapter> = emptyList(),
) {
    val startMs: Long get() = startNs / NS_PER_MS
    val endMs: Long? get() = endNs?.let { it / NS_PER_MS }

    companion object {
        const val NS_PER_MS = 1_000_000L

        fun fromMs(
            title: String?,
            startMs: Long,
            endMs: Long? = null,
            children: List<ContainerChapter> = emptyList(),
        ): ContainerChapter = ContainerChapter(title, startMs * NS_PER_MS, endMs?.let { it * NS_PER_MS }, children)
    }
}

/** Cached Kitsu-to-MAL mapping; null [malId] records a confirmed absence. */
data class KitsuMalCacheEntry(val malId: Long?, val updatedAtMs: Long)

interface KitsuMalCache {
    suspend fun get(kitsuId: Long): KitsuMalCacheEntry?
    suspend fun put(kitsuId: Long, malId: Long?, updatedAtMs: Long)
}

/** Skip lookup inputs; requires [durationMs] > 0. */
data class SkipQuery(
    val imdbId: String?,
    val episode: Episode? = null,
    val anime: AnimeEpisode? = null,
    val durationMs: Long,
    val kitsu: KitsuEpisode? = null,
    val chapters: List<ContainerChapter> = emptyList(),
) {
    val isDurationKnown: Boolean get() = durationMs > 0

    data class Episode(val season: Int, val episode: Int)
    data class AnimeEpisode(val malId: Long, val episode: Int)
    data class KitsuEpisode(val kitsuId: Long, val episode: Int)
}

/** Protected scene interval no skip may cross or start inside; null [endMs] = unknown end. */
data class ProtectedInterval(val startMs: Long, val endMs: Long? = null)

data class SkipSegments(
    val segments: List<SkipSegment>,
    val failedSources: Set<SkipSource> = emptySet(),
    val protectedIntervals: List<ProtectedInterval> = emptyList(),
)
