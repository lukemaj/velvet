package com.velvet.tv.app.data

import com.velvet.core.model.AddonStream
import com.velvet.core.model.MetaItem
import com.velvet.core.model.MetaPreview
import com.velvet.core.model.PersonalListItem
import com.velvet.core.model.StreamSource
import com.velvet.core.model.StremioLibraryItem
import com.velvet.core.model.StremioWatchedBitfield
import com.velvet.core.model.VideoEpisode
import com.velvet.core.model.WatchlistItem
import com.velvet.core.model.WatchlistKey
import com.velvet.core.model.skip.SkipSegment as CoreSkipSegment
import com.velvet.core.model.skip.SkipSegmentType
import com.velvet.core.model.tracks.LanguageCodes
import com.velvet.feature.api.ContinueItem
import com.velvet.core.data.LibraryWriteResult
import com.velvet.core.data.WatchlistToggleResult
import com.velvet.feature.api.Episode
import com.velvet.feature.api.EpisodeRef
import com.velvet.feature.api.SkipSegment as UiSkipSegment
import com.velvet.feature.api.WriteOutcome
import com.velvet.feature.api.SourceOption
import com.velvet.feature.api.Title
import com.velvet.feature.api.TitleRatings
import com.velvet.feature.api.TitleWatch
import com.velvet.feature.api.TitleKind
import com.velvet.feature.api.WatchProgress
import com.velvet.feature.api.formatBytes
import com.velvet.feature.api.formatHundredPointRating
import com.velvet.feature.api.formatImdbRating
import com.velvet.feature.api.formatTraktRating
import com.velvet.feature.api.parseSizeBytes
import com.velvet.feature.api.parseSourceLanguages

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
            return of(titleId.substring(0, cut), titleId.substring(cut + 1))
        }

        /**
         * The key of a title as every screen and every read and write here knows it. Addons
         * call a series "series" or "show"; it is one title, so it gets one key.
         */
        fun of(type: String, id: String): ContentKey = ContentKey(WatchlistKey.normalizeType(type), id)
    }
}

/** Whether an addon's type names a series. Addons also write "show"; the data layer reads both as one. */
internal fun isSeriesType(type: String): Boolean = WatchlistKey.normalizeType(type) == "series"

internal fun kindOf(type: String): TitleKind = if (isSeriesType(type)) TitleKind.Series else TitleKind.Movie

/**
 * Whether a library row is this title's. The data layer finds a row by id
 * alone, and a movie and a series can share one id; the row of the other
 * kind says nothing about this title.
 */
internal fun StremioLibraryItem?.isRowOf(key: ContentKey): Boolean =
    this != null && WatchlistKey.normalizeType(type) == WatchlistKey.normalizeType(key.type)

/**
 * Stremio's public artwork host serves a backdrop and a logo for any IMDb id.
 * Catalog rows often omit both, so screens fall back to these.
 */
internal fun artFallback(kind: String, id: String): String? =
    id.takeIf { it.startsWith("tt") }?.substringBefore(':')?.let { "https://images.metahub.space/$kind/medium/$it/img" }

internal fun MetaPreview.toTitle(): Title {
    val wide = background ?: artFallback("background", id)
    // Direct Trakt API score wins when configured/present; otherwise fall back to MDBList "trakt".
    val directTrakt = formatTraktRating(traktRating, traktVotes)
    val mdbTrakt = formatTraktRating(mdbListRatings?.trakt, mdbListRatings?.traktVotes)
    val traktFormatted = directTrakt ?: mdbTrakt
    val resolvedTraktVotes = when {
        directTrakt != null -> traktVotes
        mdbTrakt != null -> mdbListRatings?.traktVotes
        else -> null
    }
    val imdbFormatted = formatImdbRating(mdbListRatings?.imdb) ?: formatImdbRating(imdbRating)
    return Title(
        id = ContentKey.of(type, id).titleId,
        name = name,
        kind = kindOf(type),
        year = releaseInfo?.takeIf { it.isNotBlank() },
        genres = genres.take(2),
        synopsis = description.orEmpty(),
        ratings = TitleRatings(
            trakt = traktFormatted,
            traktVotes = resolvedTraktVotes,
            rtCritics = formatHundredPointRating(mdbListRatings?.rtCritics),
            rtAudience = formatHundredPointRating(mdbListRatings?.rtAudience),
            imdb = imdbFormatted,
            metacritic = formatHundredPointRating(mdbListRatings?.metacritic),
        ),
        originalLanguage = resolveOriginalLanguage(
            mdbListLanguage = mdbListRatings?.originalLanguage,
            metaLanguage = originalLanguage,
            country = country,
        ),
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

/**
 * Season and episode from an IMDb-style video id, `tt123:2:4`. Null for a
 * movie id, and null for any other id scheme: `kitsu:55:12` is title 55,
 * episode 12, not season 55, so only the title's own episode list can say.
 */
fun seasonEpisodeOf(videoId: String?): Pair<Int, Int>? {
    if (videoId == null || !videoId.startsWith("tt")) return null
    val parts = videoId.split(':')
    if (parts.size != 3) return null
    val season = parts[parts.size - 2].toIntOrNull() ?: return null
    val episode = parts[parts.size - 1].toIntOrNull() ?: return null
    return season to episode
}

/** [videos], the title's episode list when it is known, names the episode in progress exactly. */
internal fun StremioLibraryItem.toProgress(videos: List<VideoEpisode>? = null): WatchProgress {
    val listed = videos?.firstOrNull { it.id == state.videoId }?.let { v -> if (v.season != null && v.episode != null) v.season!! to v.episode!! else null }
    val se = if (isSeriesType(type)) listed ?: seasonEpisodeOf(state.videoId) else null
    val leftMs = (state.durationMs - state.timeOffsetMs).coerceAtLeast(0L)
    return WatchProgress(
        season = se?.first, episode = se?.second, fraction = progressFraction,
        // A row can hold a resume point and no length. What is left is then not known.
        remainingMinutes = if (state.durationMs > 0L) ((leftMs + 59_999L) / 60_000L).toInt().coerceAtLeast(1) else null,
        lastWatchedEpochMs = state.lastWatchedEpochMs ?: mtimeEpochMs.takeIf { it > 0L },
        videoId = state.videoId?.takeIf { isSeriesType(type) },
        positionMs = state.timeOffsetMs,
    )
}

internal fun StremioLibraryItem.toContinueItem(): ContinueItem = ContinueItem(toPreview().toTitle(), toProgress())

/** The season and episode a video id stands for in this title's episode list. Null when it is not listed. */
fun episodeOfVideo(videos: List<VideoEpisode>, videoId: String): EpisodeRef? =
    videos.firstOrNull { it.id == videoId }?.let { v -> if (v.season != null && v.episode != null) EpisodeRef(v.season!!, v.episode!!) else null }

/**
 * Whether a library write was kept. Progress saved without the per-episode
 * watched marks (the title's episode order could not be had) is kept all the
 * same: position and watched state are on the account.
 */
val LibraryWriteResult.kept: Boolean get() = this == LibraryWriteResult.Saved || this is LibraryWriteResult.SavedWithoutEpisodeBitfield

/**
 * The data layer has closed the play this write was for: it was finished, or
 * another play of the same title took its place. Nothing is wrong and nothing
 * is to be tried again; the play simply gets no more writes.
 */
val LibraryWriteResult.playIsOver: Boolean get() = this is LibraryWriteResult.NotSaved && reason == "play_session_closed"

/**
 * The account already holds a title of another type under this id (a movie
 * and a series that share one), so the data layer will not write this one
 * over it.
 */
val LibraryWriteResult.isTypeConflict: Boolean get() = this is LibraryWriteResult.NotSaved && reason == TYPE_CONFLICT_REASON
private const val TYPE_CONFLICT_REASON = "type_conflict"

/**
 * The id the data layer knows a play's video by, or null when the play names no video it would
 * take. A movie's is always its own id. A series' (addons also call it a "show") is the
 * episode's, which is never the series' own id. Other kinds have no rule: the episode's id when
 * one is named, otherwise their own.
 */
internal fun playVideoId(meta: MetaItem?, key: ContentKey, season: Int?, episode: Int?): String? {
    val episodeNamed = season != null && episode != null
    return when (WatchlistKey.normalizeType(key.type)) {
        "movie" -> key.id
        "series" -> if (episodeNamed) videoIdOf(meta, key, season, episode).takeIf { it != key.id } else null
        else -> if (episodeNamed) videoIdOf(meta, key, season, episode) else key.id
    }
}

/** How the data layer answered a change to the library, as the screens put it. */
fun libraryOutcome(result: LibraryWriteResult): WriteOutcome = when (result) {
    LibraryWriteResult.Saved, is LibraryWriteResult.SavedWithoutEpisodeBitfield -> WriteOutcome.Saved
    LibraryWriteResult.Offline -> WriteOutcome.NotSaved
    // Refused for a reason other than the network: another account took over, or the write was held back.
    is LibraryWriteResult.NotSaved -> if (result.isTypeConflict) WriteOutcome.TypeConflict else WriteOutcome.Refused
    LibraryWriteResult.Throttled, LibraryWriteResult.SessionChanged -> WriteOutcome.Refused
}

/** How the data layer answered a watchlist change, as the screens put it. */
fun watchlistOutcome(result: WatchlistToggleResult): WriteOutcome = when (result) {
    WatchlistToggleResult.Synced -> WriteOutcome.Saved
    WatchlistToggleResult.QueuedOffline -> WriteOutcome.WillSyncLater
    WatchlistToggleResult.Offline -> WriteOutcome.NotSaved
    is WatchlistToggleResult.NotSaved -> if (result.reason == TYPE_CONFLICT_REASON) WriteOutcome.TypeConflict else WriteOutcome.Refused
    WatchlistToggleResult.SessionChanged -> WriteOutcome.Refused
    is WatchlistToggleResult.UnmappedForTrakt, is WatchlistToggleResult.UnmatchedOnTrakt -> WriteOutcome.NotOnTrakt
    // Trakt said no for good, and the data layer took the change back off the list.
    is WatchlistToggleResult.RejectedByTrakt -> WriteOutcome.RefusedByTrakt
}

/**
 * The order a series' episodes have in the account's watched marks: by
 * season, then episode, then release date. The marks are one bit per episode
 * in this order, so reading them in any other order names the wrong episodes.
 */
internal fun watchedOrder(videos: List<VideoEpisode>): List<String> =
    videos.sortedWith(compareBy<VideoEpisode>({ it.season ?: Int.MIN_VALUE }, { it.episode ?: Int.MIN_VALUE }, { it.releasedIso ?: "" })).map { it.id }

/**
 * What the account holds about a title, from its library row. [videos] is the
 * title's episode list when it is known. An episode counts as watched only
 * when its own mark is set; a row with no marks marks none, however far the
 * resume point is.
 */
fun titleWatch(item: StremioLibraryItem?, videos: List<VideoEpisode>?): TitleWatch {
    if (item == null) return TitleWatch()
    val marks = videos?.takeIf { it.isNotEmpty() && !item.state.watchedBitfield.isNullOrBlank() }
        ?.let { StremioWatchedBitfield.tryConstructAndResize(item.state.watchedBitfield, watchedOrder(it)) }
    val watchedEpisodes = if (marks == null) emptySet() else videos.orEmpty()
        .filter { it.season != null && it.episode != null && marks.getVideo(it.id) }
        .mapTo(HashSet()) { EpisodeRef(it.season!!, it.episode!!) }
    return TitleWatch(
        progress = item.takeIf { it.isInContinueWatching }?.toProgress(videos),
        watched = item.isWatched,
        watchedEpisodes = watchedEpisodes,
    )
}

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
data class StreamLabels(val quality: String, val dynamicRange: String, val audio: String, val sizeBytes: Long?, val decodesToPcm: Boolean) {
    /** The size as the source list shows it. Empty when unknown. */
    val size: String get() = sizeBytes?.let(::formatBytes).orEmpty()
}

private val I = RegexOption.IGNORE_CASE
private fun Regex.inText(text: String) = containsMatchIn(text)

// Built once: a title can come with a hundred sources, each read with all of these.
private val UHD = Regex("\\b(2160p|4k|uhd)\\b", I)
private val P1080 = Regex("\\b1080[pi]\\b", I)
private val P720 = Regex("\\b720p\\b", I)
private val P480 = Regex("\\b480p\\b", I)
private val DOLBY_VISION = Regex("\\b(dv|dovi|dolby[ .]?vision)\\b", I)
private val HDR10_PLUS = Regex("hdr10\\+|hdr10plus", I)
private val HDR = Regex("\\bhdr(10)?\\b", I)
// "JOC" is how a release names Atmos carried in Dolby Digital Plus.
private val ATMOS = Regex("\\b(atmos|joc)\\b", I)
private val TRUEHD = Regex("true[ .-]?hd", I)
private val DTS_X = Regex("dts[ .:-]?x\\b", I)
private val DTS_HD = Regex("dts[ .-]?hd", I)
private val EAC3 = Regex("\\b(ddp|dd\\+|e-?ac-?3|dolby digital plus)", I)
private val AC3 = Regex("\\b(ac-?3|dd|dolby digital)(?![a-z+])", I)
private val DTS = Regex("\\bdts\\b", I)
private val AAC = Regex("\\baac\\b", I)
private val CHANNELS = Regex("(?<!\\d)([257])[ .]([01])(?!\\d)")

/**
 * Addons describe a stream in free text ("4K DV | TrueHD 7.1 Atmos | 61.2 GB").
 * This reads the facts the source list shows. Anything not stated stays blank
 * rather than guessed.
 */
fun streamLabels(text: String, sizeBytes: Long? = null): StreamLabels {
    val quality = when {
        UHD.inText(text) -> "4K"
        P1080.inText(text) -> "1080p"
        P720.inText(text) -> "720p"
        P480.inText(text) -> "480p"
        else -> ""
    }
    val range = when {
        DOLBY_VISION.inText(text) -> "Dolby Vision"
        HDR10_PLUS.inText(text) -> "HDR10+"
        HDR.inText(text) -> "HDR10"
        else -> ""
    }
    val atmos = ATMOS.inText(text)
    val codec = when {
        TRUEHD.inText(text) -> "TrueHD"
        DTS_X.inText(text) -> "DTS:X"
        DTS_HD.inText(text) -> "DTS-HD MA"
        EAC3.inText(text) -> "E-AC-3"
        AC3.inText(text) -> "AC-3"
        DTS.inText(text) -> "DTS"
        AAC.inText(text) -> "AAC"
        else -> ""
    }
    val channels = CHANNELS.find(text)?.let { "${it.groupValues[1]}.${it.groupValues[2]}" }.orEmpty()
    val audio = listOf(codec, channels.takeIf { codec.isNotEmpty() }.orEmpty(), if (atmos) "Atmos" else "").filter { it.isNotEmpty() }.joinToString(" ")
    // One size, in bytes: the addon's exact count, else what the text states with its unit as
    // written. The list shows that same count, so it and the ranking never disagree.
    val bytes = sizeBytes?.takeIf { it > 0 } ?: parseSizeBytes(text)
    // The reference TV passes Dolby Digital Plus through and decodes these itself.
    val pcm = codec == "TrueHD" || codec == "DTS-HD MA" || codec == "DTS:X"
    return StreamLabels(quality, range, audio, bytes, pcm)
}

internal fun AddonStream.toSourceOption(index: Int): SourceOption {
    val text = listOfNotNull(name, description, behaviorHints.filename).joinToString(" ")
    val labels = streamLabels(text, behaviorHints.videoSize)
    val sourceLangs = parseSourceLanguages(listOfNotNull(addonName, name, description, behaviorHints.filename).joinToString(" "))
    // Nothing recognisable: show the addon's own first line so sources stay tellable apart.
    val fallback = (name ?: description).orEmpty().lineSequence().firstOrNull().orEmpty().trim().take(28)
    return SourceOption(
        id = "s$index",
        quality = labels.quality.ifEmpty { if (labels.dynamicRange.isEmpty()) fallback.ifEmpty { "Source ${index + 1}" } else "" },
        dynamicRange = labels.dynamicRange,
        audio = labels.audio,
        sizeBytes = labels.sizeBytes,
        addonName = addonName,
        decodesToPcm = labels.decodesToPcm,
        stream = source,
        bingeGroup = behaviorHints.bingeGroup ?: source.bingeGroup,
        seeders = if (source is StreamSource.RemoteTorrent) seedersIn(text) else null,
        subtitles = subtitles.map { if (it.addonId.isNullOrBlank()) it.copy(addonId = addonId) else it },
        languages = sourceLangs.languages,
        multiAudio = sourceLangs.multiAudio,
    )
}

/**
 * Resolves a title's normalized ISO 639-1 original language:
 * 1. MDBList `spoken_language`/`language` (authoritative TMDB/IMDb code),
 * 2. Stremio meta addon `originalLanguage`/`language` (code or English language name),
 * 3. Unambiguous primary country from Cinemeta `country` (multi-language countries stay null).
 */
internal fun resolveOriginalLanguage(
    mdbListLanguage: String?,
    metaLanguage: String?,
    country: String?,
): String? {
    LanguageCodes.normalize(mdbListLanguage)?.let { return it }
    parseLanguageNameOrCode(metaLanguage)?.let { return it }
    return primaryCountryToLanguage(country)
}

private fun parseLanguageNameOrCode(raw: String?): String? {
    val first = raw?.split(',', '/', ';')?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    ENGLISH_LANGUAGE_NAME_TO_CODE[first.lowercase()]?.let { return it }
    return LanguageCodes.normalize(first)
}

private fun primaryCountryToLanguage(country: String?): String? {
    val first = country?.split(',', '/', ';')?.firstOrNull()?.trim()?.lowercase() ?: return null
    return UNAMBIGUOUS_COUNTRY_TO_LANGUAGE[first]
}

private val ENGLISH_LANGUAGE_NAME_TO_CODE: Map<String, String> = mapOf(
    "japanese" to "ja", "german" to "de", "english" to "en", "french" to "fr",
    "italian" to "it", "spanish" to "es", "portuguese" to "pt", "polish" to "pl",
    "russian" to "ru", "korean" to "ko", "chinese" to "zh", "mandarin" to "zh",
    "cantonese" to "yue", "ukrainian" to "uk", "turkish" to "tr", "dutch" to "nl",
    "swedish" to "sv", "norwegian" to "nb", "danish" to "da", "finnish" to "fi",
    "czech" to "cs", "hungarian" to "hu", "greek" to "el", "romanian" to "ro",
    "hebrew" to "he", "arabic" to "ar", "hindi" to "hi", "thai" to "th",
    "vietnamese" to "vi", "indonesian" to "id", "croatian" to "hr", "slovak" to "sk",
    "bulgarian" to "bg", "serbian" to "sr",
)

// Only countries with one clear primary film/TV language; multi-language countries (Belgium,
// Switzerland, Canada, India, Singapore, etc.) intentionally stay null (unknown).
private val UNAMBIGUOUS_COUNTRY_TO_LANGUAGE: Map<String, String> = mapOf(
    "japan" to "ja", "jp" to "ja",
    "germany" to "de", "west germany" to "de", "east germany" to "de", "austria" to "de", "de" to "de",
    "united states" to "en", "usa" to "en", "us" to "en", "united kingdom" to "en", "uk" to "en",
    "gb" to "en", "australia" to "en", "new zealand" to "en", "ireland" to "en",
    "france" to "fr", "fr" to "fr",
    "italy" to "it", "it" to "it",
    "spain" to "es", "mexico" to "es", "argentina" to "es", "colombia" to "es", "chile" to "es", "peru" to "es",
    "brazil" to "pt", "portugal" to "pt",
    "poland" to "pl", "pl" to "pl",
    "russia" to "ru", "soviet union" to "ru", "ru" to "ru",
    "south korea" to "ko", "korea" to "ko", "kr" to "ko",
    "china" to "zh", "taiwan" to "zh",
    "ukraine" to "uk",
    "turkey" to "tr",
    "netherlands" to "nl",
    "sweden" to "sv",
    "norway" to "nb",
    "denmark" to "da",
    "finland" to "fi",
    "czech republic" to "cs", "czechia" to "cs", "czechoslovakia" to "cs",
    "hungary" to "hu",
    "greece" to "el",
    "romania" to "ro",
    "israel" to "he",
    "thailand" to "th",
    "vietnam" to "vi",
    "indonesia" to "id",
    "croatia" to "hr",
    "slovakia" to "sk",
    "bulgaria" to "bg",
    "serbia" to "sr",
)

private val SEEDERS = Regex("(?:\\uD83D\\uDC64|\\bseed(?:er)?s?\\b:?)\\s*(\\d+)", I)

/** The seeder count a torrent addon writes into a stream's text: after a person sign, or the word itself. Null when absent. */
fun seedersIn(text: String): Int? = SEEDERS.find(text)?.groupValues?.get(1)?.toIntOrNull()

private val IMDB_ID_PREFIX = Regex("^(tt[0-9]{7,})(?::|$)")
private val MAL_ID_PREFIX = Regex("^mal:([0-9]+)(?::|$)", RegexOption.IGNORE_CASE)

/** Extracts an IMDb id (`tt...`) from a Stremio content or video id. Null when absent. */
fun imdbIdOf(id: String?): String? = id?.trim()?.let { IMDB_ID_PREFIX.find(it)?.groupValues?.get(1) }

/** Extracts a MyAnimeList numeric id (`mal:<id>`) from a Stremio content or video id. Null when absent. */
fun malIdOf(id: String?): Long? = id?.trim()?.let { MAL_ID_PREFIX.find(it)?.groupValues?.get(1)?.toLongOrNull() }

/** Translates a merged core skip segment into what the player button and timeline draw. */
fun CoreSkipSegment.toUiSkipSegment(durationMs: Long): UiSkipSegment? {
    val end = endMs ?: durationMs
    if (end <= startMs) return null
    val label = when (type) {
        SkipSegmentType.INTRO -> "Skip intro"
        SkipSegmentType.RECAP -> "Skip recap"
        SkipSegmentType.CREDITS -> "Skip credits"
        SkipSegmentType.PREVIEW -> "Skip preview"
    }
    return UiSkipSegment(startMs = startMs, endMs = end, label = label)
}
