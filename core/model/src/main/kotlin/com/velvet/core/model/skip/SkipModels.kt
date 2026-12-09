package com.velvet.core.model.skip

enum class SkipSegmentType { INTRO, RECAP, CREDITS, PREVIEW }

/** Where a timestamp came from, in the order the merger trusts them when sources disagree. */
enum class SkipSource {
    /** Chapters in the file itself: timed against this exact release. */
    CHAPTERS,

    /** TheIntroDB (`api.theintrodb.org/v4`), which matches the release by duration. */
    THE_INTRO_DB,

    /** IntroDB (`api.introdb.app`). */
    INTRO_DB,

    /** AniSkip (`api.aniskip.com/v2`), anime by MyAnimeList id. */
    ANI_SKIP,
}

/** One source's statement about the timeline. */
sealed interface SkipEvidence {
    val source: SkipSource

    /** Skippable span; a null [startMs] means from the start, a null [endMs] to the end of the media. */
    data class Segment(
        override val source: SkipSource,
        val type: SkipSegmentType,
        val startMs: Long?,
        val endMs: Long?,
    ) : SkipEvidence

    /**
     * The source answered for another cut of this title than the file playing (TheIntroDB's
     * `group_duration_ms` too far from the file's length). Its spans are dropped by the source, and
     * IntroDB's credits, which carry no cut at all, are ignored too.
     */
    data class OtherCut(override val source: SkipSource) : SkipEvidence

    /** A scene in or after the credits that no skip may jump over; a null [endMs] means unknown. */
    data class ProtectedScene(
        override val source: SkipSource,
        val startMs: Long,
        val endMs: Long?,
    ) : SkipEvidence
}

/** A merged skip span. The skip action seeks to [endMs]; null means the end of the media. */
data class SkipSegment(
    val type: SkipSegmentType,
    val startMs: Long,
    val endMs: Long?,
    val source: SkipSource,
)

/**
 * A chapter from the container: its title, where it starts in nanoseconds, its explicit end in
 * nanoseconds when the container provides one (for example Matroska `ChapterTimeEnd`), and any
 * nested sub-chapters.
 */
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
        ): ContainerChapter = ContainerChapter(
            title = title,
            startNs = startMs * NS_PER_MS,
            endNs = endMs?.let { it * NS_PER_MS },
            children = children,
        )
    }
}

/** Cached Kitsu-to-MyAnimeList mapping; a null [malId] records a confirmed missing mapping. */
data class KitsuMalCacheEntry(
    val malId: Long?,
    val updatedAtMs: Long,
)

/** Persistent cache for Kitsu anime id to MyAnimeList anime id lookups. */
interface KitsuMalCache {
    suspend fun get(kitsuId: Long): KitsuMalCacheEntry?
    suspend fun put(kitsuId: Long, malId: Long?, updatedAtMs: Long)
}

/**
 * What to look up: a movie or series episode by IMDb id, an anime episode by MyAnimeList or Kitsu
 * id, container chapters from the playing file, or any combination. Skips need the length of this
 * release: it picks the matching cut and resolves "to the end". While the player does not know it
 * ([durationMs] of zero or less, such as Media3's `C.TIME_UNSET`), the skip repository returns no
 * skips and asks no source.
 */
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

/** A protected scene interval that no skip may cross or start inside; a null [endMs] means unknown end. */
data class ProtectedInterval(
    val startMs: Long,
    val endMs: Long? = null,
)

data class SkipSegments(
    val segments: List<SkipSegment>,
    /** Sources that failed (network, HTTP error, bad body); their absence is not "no segments". */
    val failedSources: Set<SkipSource> = emptySet(),
    /** Protected scene intervals known from all evidence in this lookup. */
    val protectedIntervals: List<ProtectedInterval> = emptyList(),
)
