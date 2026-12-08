package com.velvet.tv.app.data

import com.velvet.core.model.AddonStream
import com.velvet.core.model.MetaItem
import com.velvet.core.model.MetaPreview
import com.velvet.core.model.PersonalListItem
import com.velvet.core.model.StremioLibraryItem
import com.velvet.core.model.VideoEpisode
import com.velvet.core.model.WatchlistItem
import com.velvet.feature.api.ContinueItem
import com.velvet.feature.api.Episode
import com.velvet.feature.api.SourceOption
import com.velvet.feature.api.Title
import com.velvet.feature.api.TitleKind
import com.velvet.feature.api.WatchProgress

/**
 * Pure translations from the Stremio-shaped data layer (`:core:data`) to what
 * the screens read (`:feature:api`). No I/O here, so every rule is unit tested.
 */

/** A screen title id: `<type>:<addon id>`. The type never contains a colon; the id may. */
data class ContentKey(val type: String, val id: String) {
    val titleId: String get() = "$type:$id"

    companion object {
        fun parse(titleId: String): ContentKey? {
            val cut = titleId.indexOf(':')
            if (cut <= 0 || cut == titleId.length - 1) return null
            return ContentKey(titleId.substring(0, cut), titleId.substring(cut + 1))
        }
    }
}

internal fun kindOf(type: String): TitleKind = if (type == "series") TitleKind.Series else TitleKind.Movie

/**
 * Stremio's public artwork host serves a backdrop and a logo for any IMDb id.
 * Catalog rows often omit both, so screens fall back to these.
 */
internal fun artFallback(kind: String, id: String): String? =
    id.takeIf { it.startsWith("tt") }?.substringBefore(':')?.let { "https://images.metahub.space/$kind/medium/$it/img" }

internal fun MetaPreview.toTitle(): Title {
    val wide = background ?: artFallback("background", id)
    return Title(
        id = ContentKey(type, id).titleId,
        name = name,
        kind = kindOf(type),
        year = releaseInfo?.takeIf { it.isNotBlank() },
        genres = genres.take(2),
        synopsis = description.orEmpty(),
        poster = poster ?: artFallback("poster", id),
        posterShowsName = true,
        landscape = wide,
        backdrop = wide,
        logoUrl = logo ?: artFallback("logo", id),
    )
}

internal fun MetaItem.toTitle(): Title = toPreview().toTitle().copy(runtimeMinutes = parseRuntimeMinutes(runtime))

internal fun WatchlistItem.toPreview() = MetaPreview(id = id, type = type, name = title, poster = poster, releaseInfo = year?.toString())
internal fun PersonalListItem.toPreview() = MetaPreview(id = id, type = type, name = title, poster = poster, releaseInfo = year?.toString())
internal fun StremioLibraryItem.toPreview() = MetaPreview(id = id, type = type, name = name, poster = poster, posterShape = posterShape)

/**
 * A row never shows one title twice. Catalogs and merged lists do repeat
 * entries, and a row's cards are keyed by title id, so a repeat would crash it.
 */
fun List<Title>.uniqueTitles(): List<Title> = distinctBy { it.id }

/** "52 min", "2h 4min", "1 h 58 min", "124" all become minutes. Null when there is no number. */
fun parseRuntimeMinutes(text: String?): Int? {
    if (text.isNullOrBlank()) return null
    val hours = Regex("(\\d+)\\s*h", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)?.toIntOrNull()
    val minutes = Regex("(\\d+)\\s*m", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)?.toIntOrNull()
    if (hours != null || minutes != null) return ((hours ?: 0) * 60 + (minutes ?: 0)).takeIf { it > 0 }
    return text.trim().toIntOrNull()?.takeIf { it > 0 }
}

/** Season and episode from a Stremio video id such as `tt123:2:4`. Null for a movie id. */
fun seasonEpisodeOf(videoId: String?): Pair<Int, Int>? {
    val parts = videoId?.split(':') ?: return null
    if (parts.size < 3) return null
    val season = parts[parts.size - 2].toIntOrNull() ?: return null
    val episode = parts[parts.size - 1].toIntOrNull() ?: return null
    return season to episode
}

internal fun StremioLibraryItem.toProgress(): WatchProgress {
    val se = if (type == "series") seasonEpisodeOf(state.videoId) else null
    val leftMs = (state.durationMs - state.timeOffsetMs).coerceAtLeast(0L)
    return WatchProgress(
        season = se?.first, episode = se?.second, fraction = progressFraction,
        remainingMinutes = ((leftMs + 59_999L) / 60_000L).toInt().coerceAtLeast(1),
        lastWatchedEpochMs = state.lastWatchedEpochMs ?: mtimeEpochMs.takeIf { it > 0L },
    )
}

internal fun StremioLibraryItem.toContinueItem(): ContinueItem = ContinueItem(toPreview().toTitle(), toProgress())

/** Seasons in viewing order: 1, 2, 3 and then specials (season 0) last. */
fun seasonsOf(videos: List<VideoEpisode>): List<Int> {
    val seasons = videos.mapNotNull { it.season }.distinct().sorted()
    return seasons.filter { it > 0 } + seasons.filter { it == 0 }
}

internal fun episodesOf(videos: List<VideoEpisode>, season: Int): List<Episode> =
    videos.filter { it.season == season && it.episode != null }
        .sortedBy { it.episode }
        .map { Episode(season = season, number = it.episode!!, name = it.title?.takeIf { t -> t.isNotBlank() } ?: "Episode ${it.episode}", still = it.thumbnail) }

/** The id addons expect when asked for an episode's streams. */
internal fun videoIdOf(meta: MetaItem?, key: ContentKey, season: Int?, episode: Int?): String {
    if (season == null || episode == null) return key.id
    return meta?.videos?.firstOrNull { it.season == season && it.episode == episode }?.id ?: "${key.id}:$season:$episode"
}

/** What a stream's free-text name and description say about it. */
data class StreamLabels(val quality: String, val dynamicRange: String, val audio: String, val size: String, val decodesToPcm: Boolean)

private fun Regex.inText(text: String) = containsMatchIn(text)
private val I = RegexOption.IGNORE_CASE

/**
 * Addons describe a stream in free text ("4K DV | TrueHD 7.1 Atmos | 61.2 GB").
 * This reads the facts the source list shows. Anything not stated stays blank
 * rather than guessed.
 */
fun streamLabels(text: String, sizeBytes: Long? = null): StreamLabels {
    val quality = when {
        Regex("\\b(2160p|4k|uhd)\\b", I).inText(text) -> "4K"
        Regex("\\b1080[pi]\\b", I).inText(text) -> "1080p"
        Regex("\\b720p\\b", I).inText(text) -> "720p"
        Regex("\\b480p\\b", I).inText(text) -> "480p"
        else -> ""
    }
    val range = when {
        Regex("\\b(dv|dovi|dolby[ .]?vision)\\b", I).inText(text) -> "Dolby Vision"
        Regex("hdr10\\+|hdr10plus", I).inText(text) -> "HDR10+"
        Regex("\\bhdr(10)?\\b", I).inText(text) -> "HDR10"
        else -> ""
    }
    val atmos = Regex("\\batmos\\b", I).inText(text)
    val codec = when {
        Regex("true[ .-]?hd", I).inText(text) -> "TrueHD"
        Regex("dts[ .:-]?x\\b", I).inText(text) -> "DTS:X"
        Regex("dts[ .-]?hd", I).inText(text) -> "DTS-HD MA"
        Regex("\\b(ddp|dd\\+|e-?ac-?3|dolby digital plus)", I).inText(text) -> "E-AC-3"
        Regex("\\b(ac-?3|dd|dolby digital)(?![a-z+])", I).inText(text) -> "AC-3"
        Regex("\\bdts\\b", I).inText(text) -> "DTS"
        Regex("\\baac\\b", I).inText(text) -> "AAC"
        else -> ""
    }
    val channels = Regex("(?<!\\d)([257])[ .]([01])(?!\\d)").find(text)?.let { "${it.groupValues[1]}.${it.groupValues[2]}" }.orEmpty()
    val audio = listOf(codec, channels.takeIf { codec.isNotEmpty() }.orEmpty(), if (atmos) "Atmos" else "").filter { it.isNotEmpty() }.joinToString(" ")
    val size = when {
        sizeBytes != null && sizeBytes > 0 -> formatBytes(sizeBytes)
        else -> Regex("(\\d+(?:[.,]\\d+)?)\\s?(GB|GiB|MB|MiB)", I).find(text)
            ?.let { "${it.groupValues[1].replace(',', '.')} ${it.groupValues[2].uppercase().replace("IB", "B")}" }.orEmpty()
    }
    // The reference TV passes Dolby Digital Plus through and decodes these itself.
    val pcm = codec == "TrueHD" || codec == "DTS-HD MA" || codec == "DTS:X"
    return StreamLabels(quality, range, audio, size, pcm)
}

fun formatBytes(bytes: Long): String {
    val gb = bytes / 1_073_741_824.0
    return if (gb >= 1.0) "%.1f GB".format(java.util.Locale.US, gb) else "%d MB".format(java.util.Locale.US, bytes / 1_048_576)
}

internal fun AddonStream.toSourceOption(index: Int): SourceOption {
    val text = listOfNotNull(name, description, behaviorHints.filename).joinToString(" ")
    val labels = streamLabels(text, behaviorHints.videoSize)
    // Nothing recognisable: show the addon's own first line so sources stay tellable apart.
    val fallback = (name ?: description).orEmpty().lineSequence().firstOrNull().orEmpty().trim().take(28)
    return SourceOption(
        id = "s$index",
        quality = labels.quality.ifEmpty { if (labels.dynamicRange.isEmpty()) fallback.ifEmpty { "Source ${index + 1}" } else "" },
        dynamicRange = labels.dynamicRange,
        audio = labels.audio,
        sizeLabel = labels.size,
        addonName = addonName,
        decodesToPcm = labels.decodesToPcm,
        stream = source,
        bingeGroup = behaviorHints.bingeGroup ?: source.bingeGroup,
    )
}
