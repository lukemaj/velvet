package com.velvet.feature.api

import com.velvet.core.model.ExternalSubtitle
import com.velvet.core.model.StreamSource
import com.velvet.core.model.tracks.PlayerTracks

enum class TitleKind(val label: String) { Movie("Movie"), Series("Series") }

data class TitleRatings(
    val trakt: String? = null,
    val traktVotes: Int? = null,
    val rtCritics: Int? = null,
    val rtAudience: Int? = null,
    val imdb: String? = null,
    val metacritic: Int? = null,
    val fetchedAtMs: Long? = null,
    val originalLanguage: String? = null,
) {
    fun chips(): List<String> = buildList {
        trakt?.let { add("Trakt $it") }
        rtCritics?.let { add("Tomatometer $it%") }
        rtAudience?.let { add("Popcornmeter $it%") }
        imdb?.let { add("IMDb $it") }
        metacritic?.let { add("Metacritic $it") }
    }

    fun mergeWith(other: TitleRatings?): TitleRatings = if (other == null) this else TitleRatings(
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

fun formatImdbRating(raw: String?): String? = raw?.trim()?.toDoubleOrNull()?.let(::formatTenPointRating)
fun formatImdbRating(value: Double?): String? = value?.let(::formatTenPointRating)
fun formatTraktRating(rating: Double?, votes: Int? = null): String? =
    if (rating == null || (votes != null && votes <= 0)) null else formatTenPointRating(rating)
fun formatHundredPointRating(value: Int?): Int? = value?.takeIf { it in 0..100 }

private fun formatTenPointRating(value: Double): String? =
    if (!value.isFinite() || value <= 0.0 || value > 10.0) null else String.format(java.util.Locale.US, "%.1f", value)

enum class LogoStyle { Serif, Condensed, Wide, Spaced, Geometric }

/** Resolved original language together with whether it came from an inferred country fallback. */
sealed interface OriginalLanguage {
    val code: String?
    val inferred: Boolean get() = this is Inferred

    data object Unknown : OriginalLanguage {
        override val code: String? get() = null
    }
    data class Explicit(override val code: String) : OriginalLanguage
    data class Inferred(override val code: String) : OriginalLanguage
}

data class Title(
    val id: String,
    val name: String,
    val kind: TitleKind,
    val year: String? = null,
    val genres: List<String> = emptyList(),
    val runtimeMinutes: Int? = null,
    val ageRating: String? = null,
    val synopsis: String = "",
    val badges: List<String> = emptyList(),
    val ratings: TitleRatings = TitleRatings(),
    val originalLanguage: String? = null,
    val poster: String? = null,
    val posterShowsName: Boolean = false,
    val landscape: String? = null,
    val backdrop: String? = null,
    val logoUrl: String? = null,
    val logoStyle: LogoStyle = LogoStyle.Serif,
    val originalLanguageInferred: Boolean = false,
) {
    fun metaLine(tail: String?): String =
        (listOf(kind.label) + genres + listOfNotNull(tail?.takeIf { it.isNotBlank() })).joinToString(" · ")
}

data class WatchProgress(
    val season: Int? = null,
    val episode: Int? = null,
    val fraction: Float,
    val remainingMinutes: Int?,
    val lastWatchedEpochMs: Long? = null,
    val videoId: String? = null,
    val positionMs: Long? = null,
    val durationMs: Long? = null,
)

data class ContinueItem(val title: Title, val progress: WatchProgress)

data class TitleWatch(
    val progress: WatchProgress? = null,
    val watched: Boolean = false,
    val watchedEpisodes: Set<EpisodeRef> = emptySet(),
)

sealed interface HomeRow {
    val id: String
    val heading: String

    data class ContinueWatching(override val id: String, override val heading: String, val items: List<ContinueItem>) : HomeRow
    data class Posters(override val id: String, override val heading: String, val items: List<Title>) : HomeRow

    /** Posters that wrap onto as many lines as they need, so the whole set is in view at a glance. */
    data class Grid(override val id: String, override val heading: String, val items: List<Title>) : HomeRow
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
    val sizeBytes: Long?,
    val addonName: String,
    val decodesToPcm: Boolean = false,
    val stream: StreamSource? = null,
    val bingeGroup: String? = stream?.bingeGroup,
    val seeders: Int? = null,
    val languages: Set<String> = emptySet(),
    val refreshKey: String? = null,
    val externalSubtitles: List<ExternalSubtitle> = emptyList(),
) {
    val sizeLabel: String get() = sizeBytes?.let(::formatBytes).orEmpty()
}

data class TitleDetails(val title: Title, val seasons: List<Int>, val progress: WatchProgress?, val related: List<Title>)
data class TrackOption(val label: String, val detail: String? = null, val tag: String? = null)
data class SkipSegment(val startMs: Long, val endMs: Long, val label: String)

/** One credited person. [photo] is null when there is no picture; nothing is drawn in its place. */
data class CastPerson(val name: String, val character: String? = null, val photo: String? = null, val guestStar: Boolean = false)

/** The cast the player's pause overlay shows. Metadata only: nothing is read from the video picture. */
sealed interface CastInfo {
    val size: Int

    /** People from TMDB with roles and photos, including an episode's guest stars. Needs the viewer's TMDB key. */
    data class Credited(val people: List<CastPerson>) : CastInfo { override val size: Int get() = people.size }

    /** Names only, from the addon's metadata, when there is no TMDB key or TMDB had nothing. */
    data class NamesOnly(val names: List<String>) : CastInfo { override val size: Int get() = names.size }
}

data class PlaybackItem(
    val title: Title,
    val episode: Episode?,
    val durationMs: Long,
    val startPositionMs: Long,
    val startPositionAtMs: Long = 0L,
    val startMeasuredMs: Long = 0L,
    val sources: List<SourceOption>,
    val audioTracks: List<TrackOption>,
    val subtitleTracks: List<TrackOption>,
    val skipSegments: List<SkipSegment>,
    val problem: String? = null,
    val videoId: String = title.id,
    val imdbId: String? = null,
    val malId: Long? = null,
    val kitsuId: Long? = null,
    val kitsuEpisode: Int? = null,
    val externalSubtitles: List<ExternalSubtitle> = emptyList(),
    val previewTracks: PlayerTracks? = null,
)

/**
 * [matchedNames] are the names the addons matched the query with, best first. Cards may show another name the
 * app already knew for a title, so keyboard completions and voice scoring read these instead of the cards.
 */
data class SearchResults(
    val query: String,
    val top: List<Title>,
    val more: List<Title>,
    val matchedNames: List<String> = (top + more).map { it.name },
) {
    val isEmpty: Boolean get() = top.isEmpty() && more.isEmpty()
}

fun formatRuntime(minutes: Int): String {
    val h = minutes / 60
    val m = minutes % 60
    return if (h == 0) "$m min" else "$h h ${m.toString().padStart(2, '0')} min"
}

fun formatRemaining(minutes: Int): String {
    val h = minutes / 60
    val m = minutes % 60
    return if (h == 0) "$m min left" else "$h h $m min left"
}

fun mergeExternalSubtitles(streamSubtitles: List<ExternalSubtitle>, addonSubtitles: List<ExternalSubtitle>): List<ExternalSubtitle> {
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
