package com.velvet.feature.api

import com.velvet.core.model.StreamSource

enum class TitleKind(val label: String) { Movie("Movie"), Series("Series") }

/** Wordmark style used when a title has no logo image. */
enum class LogoStyle { Serif, Condensed, Wide, Spaced, Geometric }

/**
 * A movie or series as browsing screens show it. Artwork fields are image
 * models for the image loader: an http(s) URL from an addon, or any other
 * scheme a registered fetcher understands.
 */
data class Title(
    val id: String,
    val name: String,
    val kind: TitleKind,
    val year: String,
    val genres: List<String>,
    val runtimeMinutes: Int,
    val ageRating: String,
    val synopsis: String,
    val badges: List<String>,
    val poster: String,
    val landscape: String,
    val backdrop: String,
    val logoStyle: LogoStyle = LogoStyle.Serif,
)

data class WatchProgress(
    val season: Int? = null,
    val episode: Int? = null,
    val fraction: Float,
    val remainingMinutes: Int,
)

data class ContinueItem(val title: Title, val progress: WatchProgress)

/** One Home row. The variant decides the card shape. */
sealed interface HomeRow {
    val id: String
    val heading: String

    data class ContinueWatching(
        override val id: String,
        override val heading: String,
        val items: List<ContinueItem>,
    ) : HomeRow

    data class Posters(
        override val id: String,
        override val heading: String,
        val items: List<Title>,
    ) : HomeRow
}

data class Episode(
    val season: Int,
    val number: Int,
    val name: String,
    val runtimeMinutes: Int,
    val still: String,
)

data class SourceOption(
    val id: String,
    val quality: String,
    val dynamicRange: String,
    val audio: String,
    val sizeLabel: String,
    val addonName: String,
    /** The TV cannot pass this audio through and decodes it to PCM. */
    val decodesToPcm: Boolean = false,
    /** Null while no playable stream is known for the option. */
    val stream: StreamSource? = null,
    /** Sources that share a group continue one another during next-episode autoplay. */
    val bingeGroup: String? = stream?.bingeGroup,
)

data class TitleDetails(
    val title: Title,
    val seasons: List<Int>,
    val progress: WatchProgress?,
    val related: List<Title>,
)

data class TrackOption(val label: String, val detail: String? = null, val tag: String? = null)

data class SkipSegment(val startMs: Long, val endMs: Long, val label: String)

/** Everything the player screen needs for one movie or episode. */
data class PlaybackItem(
    val title: Title,
    val episode: Episode?,
    val durationMs: Long,
    val startPositionMs: Long,
    val sources: List<SourceOption>,
    val audioTracks: List<TrackOption>,
    val subtitleTracks: List<TrackOption>,
    val skipSegments: List<SkipSegment>,
)

data class SearchResults(
    val query: String,
    val top: List<Title>,
    val more: List<Title>,
) {
    val isEmpty: Boolean get() = top.isEmpty() && more.isEmpty()
}

/** Formats minutes the way cards and details show them: "52 min", "2 h 11 min". */
fun formatRuntime(minutes: Int): String {
    val h = minutes / 60
    val m = minutes % 60
    return when {
        h == 0 -> "$m min"
        else -> "$h h ${m.toString().padStart(2, '0')} min"
    }
}

fun formatRemaining(minutes: Int): String {
    val h = minutes / 60
    val m = minutes % 60
    return if (h == 0) "$m min left" else "$h h $m min left"
}
