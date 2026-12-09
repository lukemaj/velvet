package com.velvet.feature.api

import com.velvet.core.model.ExternalSubtitle
import com.velvet.core.model.StreamSource
import com.velvet.core.model.tracks.PlayerTracks

enum class TitleKind(val label: String) { Movie("Movie"), Series("Series") }

/** Public review scores shown as quiet chips on the Home hero and Details screen. */
data class TitleRatings(
    /** Formatted 1-decimal Trakt score (e.g. `"8.7"`), or null when missing or unconfigured. */
    val trakt: String? = null,
    /** Trakt community vote count when [trakt] is present; null when unavailable. */
    val traktVotes: Int? = null,
    /** Rotten Tomatoes critics Tomatometer percentage (0..100), or null when missing. */
    val rtCritics: Int? = null,
    /** Rotten Tomatoes audience Popcornmeter percentage (0..100), or null when missing. */
    val rtAudience: Int? = null,
    /** Formatted 1-decimal IMDb score (e.g. `"9.3"`), or null when missing. */
    val imdb: String? = null,
    /** Metacritic Metascore (0..100), or null when missing. */
    val metacritic: Int? = null,
    /** Earliest original fetch timestamp (epoch ms) among the returned remote ratings, when known. */
    val fetchedAtMs: Long? = null,
    /** Normalized original/spoken language (e.g. `"ja"`, `"de"`, `"no"`), when known from MDBList/meta. */
    val originalLanguage: String? = null,
) {
    /**
     * Quiet chip labels in user-preferred order:
     * Trakt, RT Tomatometer, RT Popcornmeter, IMDb, Metacritic.
     * Missing or unconfigured sources are omitted.
     */
    fun chips(): List<String> = buildList {
        trakt?.let { add("Trakt $it") }
        rtCritics?.let { add("Tomatometer $it%") }
        rtAudience?.let { add("Popcornmeter $it%") }
        imdb?.let { add("IMDb $it") }
        metacritic?.let { add("Metacritic $it") }
    }

    /** Merges non-null fields from [other] over this instance. */
    fun mergeWith(other: TitleRatings?): TitleRatings = if (other == null) {
        this
    } else {
        TitleRatings(
            trakt = other.trakt ?: trakt,
            traktVotes = other.traktVotes ?: traktVotes,
            rtCritics = other.rtCritics ?: rtCritics,
            rtAudience = other.rtAudience ?: rtAudience,
            imdb = other.imdb ?: imdb,
            metacritic = other.metacritic ?: metacritic,
            fetchedAtMs = other.fetchedAtMs ?: fetchedAtMs,
            originalLanguage = other.originalLanguage ?: originalLanguage,
        )
    }
}

/**
 * Normalizes a numeric rating out of 10 into a 1-decimal string (`"9.3"`).
 * Returns null for blank, `"N/A"`, non-positive, or out-of-range (`> 10`) values.
 */
fun formatImdbRating(raw: String?): String? {
    val value = raw?.trim()?.toDoubleOrNull() ?: return null
    return formatTenPointRating(value)
}

/** Formats a numeric 10-point IMDb rating (`8.4` -> `"8.4"`), or null when out of range. */
fun formatImdbRating(value: Double?): String? = value?.let(::formatTenPointRating)

/**
 * Formats a Trakt 10-point score (`8.74` -> `"8.7"`).
 * Returns null when missing, out of range, or backed by zero votes.
 */
fun formatTraktRating(rating: Double?, votes: Int? = null): String? {
    if (rating == null) return null
    if (votes != null && votes <= 0) return null
    return formatTenPointRating(rating)
}

/** Validates a 0..100 percentage/Metascore rating, returning null when missing or out of range. */
fun formatHundredPointRating(value: Int?): Int? = value?.takeIf { it in 0..100 }

private fun formatTenPointRating(value: Double): String? {
    if (!value.isFinite() || value <= 0.0 || value > 10.0) return null
    return String.format(java.util.Locale.US, "%.1f", value)
}

/** Wordmark style used when a title has no logo image. */
enum class LogoStyle { Serif, Condensed, Wide, Spaced, Geometric }

/**
 * A movie or series as browsing screens show it.
 *
 * [id] is opaque to screens and travels through navigation and Watch Next
 * links unchanged. The data layer chooses its format and must be able to find
 * the title from it alone, for example `<type>:<addon id>`.
 *
 * Addons often send only a name and a poster, so everything else is optional
 * and screens leave out what is missing. Artwork fields are image models for
 * the image loader: an http(s) URL, or any scheme a registered fetcher reads.
 */
data class Title(
    val id: String,
    val name: String,
    val kind: TitleKind,
    val year: String? = null,
    val genres: List<String> = emptyList(),
    val runtimeMinutes: Int? = null,
    val ageRating: String? = null,
    val synopsis: String = "",
    /** Facts shown as chips: "4K", "Dolby Vision". Empty when unknown. */
    val badges: List<String> = emptyList(),
    /** Public review ratings shown as quiet chips ("IMDb 9.3", "Trakt 8.7"). */
    val ratings: TitleRatings = TitleRatings(),
    /** Normalized ISO 639-1 original language (e.g. `"ja"`, `"de"`), or null when unknown. */
    val originalLanguage: String? = null,
    val poster: String? = null,
    /** A real poster carries the title in its artwork, so cards draw no wordmark over it. */
    val posterShowsName: Boolean = false,
    /** A 16:9 picture for wide cards. */
    val landscape: String? = null,
    val backdrop: String? = null,
    /** A transparent wordmark image. Without one the name is set in [logoStyle]. */
    val logoUrl: String? = null,
    val logoStyle: LogoStyle = LogoStyle.Serif,
) {
    /** "Movie · Sci-Fi · Adventure · 2 h 24 min": kind, genres, then [tail] when present. */
    fun metaLine(tail: String?): String =
        (listOf(kind.label) + genres + listOfNotNull(tail?.takeIf { it.isNotBlank() })).joinToString(" · ")
}

data class WatchProgress(
    val season: Int? = null,
    val episode: Int? = null,
    val fraction: Float,
    /** Null when the title's length is not known: then there is a place to resume and no progress to draw. */
    val remainingMinutes: Int?,
    /** When this title was last played, when the data layer knows. */
    val lastWatchedEpochMs: Long? = null,
    /** The data layer's own id of the episode in progress, for ids that do not spell out season and episode. */
    val videoId: String? = null,
    /** Where playback resumes, when the data layer says. */
    val positionMs: Long? = null,
    /** The title's saved length in milliseconds, when the data layer knows. */
    val durationMs: Long? = null,
)

data class ContinueItem(val title: Title, val progress: WatchProgress)

/**
 * What the account holds about one title, as of now: where Play resumes, the
 * watched flag, and which episodes are marked watched. Every one of them is
 * what was saved; none is worked out from another.
 */
data class TitleWatch(
    /** Null when there is nothing to resume. For a series it names the episode to resume. */
    val progress: WatchProgress? = null,
    val watched: Boolean = false,
    val watchedEpisodes: Set<EpisodeRef> = emptySet(),
)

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
    val runtimeMinutes: Int? = null,
    val still: String? = null,
)

data class SourceOption(
    val id: String,
    val quality: String,
    val dynamicRange: String,
    val audio: String,
    /** The file's size in bytes: the one fact the list shows and the ranking counts with. Null when nothing states it. */
    val sizeBytes: Long?,
    val addonName: String,
    /** The TV cannot pass this audio through and decodes it to PCM. */
    val decodesToPcm: Boolean = false,
    /** Null while no playable stream is known for the option. */
    val stream: StreamSource? = null,
    /** Sources that share a group continue one another during next-episode autoplay. */
    val bingeGroup: String? = stream?.bingeGroup,
    /** How many peers the addon says hold this torrent in full. Null when it does not say, and for a direct source. */
    val seeders: Int? = null,
    /** Audio languages stated in the source's addon name, title, or description (normalized ISO 639-1). */
    val languages: Set<String> = emptySet(),
    /** Stable non-URL identity hash so refreshing an expired direct URL finds the same source after reordering. */
    val refreshKey: String? = null,
    /** External subtitle tracks advertised by addons for this stream. */
    val externalSubtitles: List<ExternalSubtitle> = emptyList(),
) {
    /** The size as the source list shows it. Empty when unknown. */
    val sizeLabel: String get() = sizeBytes?.let(::formatBytes).orEmpty()
}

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
    /** When [startPositionMs] was recorded. Zero when unknown, which makes any local position newer. */
    val startPositionAtMs: Long = 0L,
    /**
     * The length of this same video as it was measured when [startPositionMs]
     * was saved. Zero when none was. Not the catalog's runtime, which
     * [durationMs] falls back on.
     */
    val startMeasuredMs: Long = 0L,
    val sources: List<SourceOption>,
    val audioTracks: List<TrackOption>,
    val subtitleTracks: List<TrackOption>,
    val skipSegments: List<SkipSegment>,
    /** Why nothing here can play yet, in words for the viewer. Null when playback can start. */
    val problem: String? = null,
    /** Video id used for subtitle offsets and skip queries (movie id or episode id). */
    val videoId: String = title.id,
    /** IMDb id for skip-segment lookups (e.g. `tt1234567`). Null when the title has none. */
    val imdbId: String? = null,
    /** MyAnimeList id for AniSkip lookups. Null when unknown. */
    val malId: Long? = null,
    /** Kitsu anime id for AniSkip lookups via Kitsu-to-MAL mapping. Null when absent. */
    val kitsuId: Long? = null,
    /** Kitsu episode number from a `kitsu:<id>:<episode>` video id. Null when absent. */
    val kitsuEpisode: Int? = null,
    /** External addon subtitles loaded beside the stream. */
    val externalSubtitles: List<ExternalSubtitle> = emptyList(),
    /** Synthetic live tracks for preview/demo playback when there is no real stream behind it. */
    val previewTracks: PlayerTracks? = null,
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

/**
 * Merges a stream's own bundled subtitles with subtitle-addon lookup results, keeping the stream's
 * own subtitles first and always deduplicating identical URLs (keeping the first entry's addon identity).
 */
fun mergeExternalSubtitles(
    streamSubtitles: List<ExternalSubtitle>,
    addonSubtitles: List<ExternalSubtitle>,
): List<ExternalSubtitle> {
    val total = streamSubtitles.size + addonSubtitles.size
    if (total == 0) return emptyList()
    val seen = HashSet<String>(total)
    val merged = ArrayList<ExternalSubtitle>(total)
    fun add(sub: ExternalSubtitle) {
        val url = sub.url.trim()
        val key = if (url.isNotEmpty()) "url|$url" else "id|${sub.addonId.orEmpty()}|${sub.id}|${sub.lang}"
        if (seen.add(key)) merged += sub
    }
    for (sub in streamSubtitles) add(sub)
    for (sub in addonSubtitles) add(sub)
    return merged
}
