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

/** A chapter from the container: its title and where it starts. */
data class ContainerChapter(val title: String?, val startMs: Long)

/**
 * What to look up: a movie or series episode by IMDb id, an anime episode by MyAnimeList id, or
 * both. Skips need the length of this release: it picks the matching cut and resolves "to the end".
 * While the player does not know it ([durationMs] of zero or less, such as Media3's
 * `C.TIME_UNSET`), the skip repository returns no skips and asks no source.
 */
data class SkipQuery(
    val imdbId: String?,
    val episode: Episode? = null,
    val anime: AnimeEpisode? = null,
    val durationMs: Long,
) {
    val isDurationKnown: Boolean get() = durationMs > 0

    data class Episode(val season: Int, val episode: Int)

    data class AnimeEpisode(val malId: Long, val episode: Int)
}

data class SkipSegments(
    val segments: List<SkipSegment>,
    /** Sources that failed (network, HTTP error, bad body); their absence is not "no segments". */
    val failedSources: Set<SkipSource> = emptySet(),
)
