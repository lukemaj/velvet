package com.velvet.tv.app.data

import com.velvet.core.data.LibraryWriteResult
import com.velvet.core.data.WatchlistToggleResult
import com.velvet.core.data.episodeWatchedOrder
import com.velvet.core.model.AddonStream
import com.velvet.core.model.CatalogPage
import com.velvet.core.model.CatalogRef
import com.velvet.core.model.ExternalSubtitle
import com.velvet.core.model.MdbListRatings
import com.velvet.core.model.MetaItem
import com.velvet.core.model.MetaPreview
import com.velvet.core.model.PersonalListItem
import com.velvet.core.model.StreamSource
import com.velvet.core.model.StremioLibraryItem
import com.velvet.core.model.StremioWatchedBitfield
import com.velvet.core.model.TmdbCastMember
import com.velvet.core.model.VideoEpisode
import com.velvet.core.model.WatchlistItem
import com.velvet.core.model.WatchlistKey
import com.velvet.core.model.skip.SkipQuery
import com.velvet.core.model.skip.SkipSegment as CoreSkipSegment
import com.velvet.core.model.skip.SkipSegmentType
import com.velvet.core.model.tracks.LanguageCodes
import com.velvet.core.stremio.TmdbClient
import com.velvet.feature.api.CastInfo
import com.velvet.feature.api.CastPerson
import com.velvet.feature.api.ContinueItem
import com.velvet.feature.api.Episode
import com.velvet.feature.api.EpisodeRef
import com.velvet.feature.api.LibraryCatalog
import com.velvet.feature.api.OriginalLanguage
import com.velvet.feature.api.SkipSegment as UiSkipSegment
import com.velvet.feature.api.SourceOption
import com.velvet.feature.api.Title
import com.velvet.feature.api.TitleKind
import com.velvet.feature.api.TitleRatings
import com.velvet.feature.api.TitleWatch
import com.velvet.feature.api.WatchProgress
import com.velvet.feature.api.WriteOutcome
import com.velvet.feature.api.formatBytes
import com.velvet.feature.api.formatHundredPointRating
import com.velvet.feature.api.formatImdbRating
import com.velvet.feature.api.formatTraktRating
import com.velvet.feature.api.mergeExternalSubtitles
import com.velvet.feature.api.parseSizeBytes
import com.velvet.feature.api.parseSourceLanguages
import com.velvet.feature.api.sourceFingerprint
import com.velvet.feature.api.stableStreamKey

data class ContentKey(val type: String, val id: String) {
    val titleId: String get() = "$type:$id"

    companion object {
        fun parse(titleId: String): ContentKey? {
            val cut = titleId.indexOf(':')
            if (cut <= 0 || cut == titleId.length - 1) return null
            return of(titleId.substring(0, cut), titleId.substring(cut + 1))
        }

        fun of(type: String, id: String): ContentKey = ContentKey(WatchlistKey.normalizeType(type), id)
    }
}

internal fun isSeriesType(type: String): Boolean = WatchlistKey.normalizeType(type) == "series"
internal fun kindOf(type: String): TitleKind = if (isSeriesType(type)) TitleKind.Series else TitleKind.Movie
internal fun StremioLibraryItem?.isRowOf(key: ContentKey): Boolean =
    this != null && WatchlistKey.normalizeType(type) == WatchlistKey.normalizeType(key.type)

internal fun artFallback(kind: String, id: String): String? =
    id.takeIf { it.startsWith("tt") }?.substringBefore(':')?.let { "https://images.metahub.space/$kind/medium/$it/img" }

internal fun buildTitleRatings(
    traktRating: Double?,
    traktVotes: Int?,
    mdbRatings: MdbListRatings?,
    cinemetaImdb: String?,
    fetchedAtMs: Long? = null,
    originalLanguage: String? = null,
): TitleRatings {
    val directTrakt = formatTraktRating(traktRating, traktVotes)
    val mdbTrakt = formatTraktRating(mdbRatings?.trakt, mdbRatings?.traktVotes)
    val resolvedVotes = when {
        directTrakt != null -> traktVotes
        mdbTrakt != null -> mdbRatings?.traktVotes
        else -> null
    }
    return TitleRatings(
        trakt = directTrakt ?: mdbTrakt,
        traktVotes = resolvedVotes,
        rtCritics = formatHundredPointRating(mdbRatings?.rtCritics),
        rtAudience = formatHundredPointRating(mdbRatings?.rtAudience),
        imdb = formatImdbRating(mdbRatings?.imdb) ?: cinemetaImdb,
        metacritic = formatHundredPointRating(mdbRatings?.metacritic),
        fetchedAtMs = fetchedAtMs,
        originalLanguage = originalLanguage,
    )
}

internal fun MetaPreview.toTitle(): Title {
    val wide = background ?: artFallback("background", id)
    val mdb = mdbListRatings
    val (lang, inferred) = resolveOriginalLanguageWithSource(
        mdb?.originalLanguage,
        originalLanguage,
        countryLanguage,
        mdb?.countryLanguage,
        metaCountryPresent = countryMetadataPresent || countryLanguage != null,
        mdbListCountryPresent = mdb != null && (mdb.countryMetadataPresent || mdb.countryLanguage != null),
    )
    return Title(
        id = ContentKey.of(type, id).titleId,
        name = name,
        kind = kindOf(type),
        year = releaseInfo?.takeIf { it.isNotBlank() },
        genres = genres.take(2),
        synopsis = description.orEmpty(),
        ratings = buildTitleRatings(traktRating, traktVotes, mdbListRatings, formatImdbRating(imdbRating)),
        originalLanguage = lang,
        poster = poster ?: artFallback("poster", id),
        posterShowsName = true,
        landscape = wide,
        backdrop = wide,
        logoUrl = logo ?: artFallback("logo", id),
        originalLanguageInferred = inferred,
    )
}

internal fun MetaItem.toTitle(): Title = toPreview().toTitle().copy(runtimeMinutes = parseRuntimeMinutes(runtime))
internal fun WatchlistItem.toPreview() = MetaPreview(id = id, type = type, name = title, poster = poster, releaseInfo = year?.toString())
internal fun PersonalListItem.toPreview() = MetaPreview(id = id, type = type, name = title, poster = poster, releaseInfo = year?.toString())
internal fun StremioLibraryItem.toPreview() = MetaPreview(id = id, type = type, name = name, poster = poster, posterShape = posterShape)

fun List<Title>.uniqueTitles(): List<Title> = distinctBy { it.id }

private val I = RegexOption.IGNORE_CASE
private val RUNTIME_HOURS = Regex("(\\d+)\\s*h", I)
private val RUNTIME_MINUTES = Regex("(\\d+)\\s*m", I)

fun parseRuntimeMinutes(text: String?): Int? {
    if (text.isNullOrBlank()) return null
    val hours = RUNTIME_HOURS.find(text)?.groupValues?.get(1)?.toIntOrNull()
    val minutes = RUNTIME_MINUTES.find(text)?.groupValues?.get(1)?.toIntOrNull()
    if (hours != null || minutes != null) return ((hours ?: 0) * 60 + (minutes ?: 0)).takeIf { it > 0 }
    return text.trim().toIntOrNull()?.takeIf { it > 0 }
}

fun seasonEpisodeOf(videoId: String?): Pair<Int, Int>? {
    if (videoId == null || !videoId.startsWith("tt")) return null
    val parts = videoId.split(':')
    if (parts.size != 3) return null
    val season = parts[1].toIntOrNull() ?: return null
    val episode = parts[2].toIntOrNull() ?: return null
    return season to episode
}

internal fun StremioLibraryItem.toProgress(videos: List<VideoEpisode>? = null): WatchProgress {
    val listed = videos?.firstOrNull { it.id == state.videoId }?.let { v -> if (v.season != null && v.episode != null) v.season!! to v.episode!! else null }
    val se = if (isSeriesType(type)) listed ?: seasonEpisodeOf(state.videoId) else null
    val leftMs = (state.durationMs - state.timeOffsetMs).coerceAtLeast(0L)
    return WatchProgress(
        season = se?.first, episode = se?.second, fraction = progressFraction,
        remainingMinutes = if (state.durationMs > 0L) ((leftMs + 59_999L) / 60_000L).toInt().coerceAtLeast(1) else null,
        lastWatchedEpochMs = state.lastWatchedEpochMs ?: mtimeEpochMs.takeIf { it > 0L },
        videoId = state.videoId?.takeIf { isSeriesType(type) },
        positionMs = state.timeOffsetMs,
        durationMs = state.durationMs.takeIf { it > 0L },
    )
}

internal fun StremioLibraryItem.toContinueItem(): ContinueItem = ContinueItem(toPreview().toTitle(), toProgress())

fun episodeOfVideo(videos: List<VideoEpisode>, videoId: String): EpisodeRef? =
    videos.firstOrNull { it.id == videoId }?.let { v -> if (v.season != null && v.episode != null) EpisodeRef(v.season!!, v.episode!!) else null }

val LibraryWriteResult.kept: Boolean get() = this == LibraryWriteResult.Saved || this is LibraryWriteResult.SavedWithoutEpisodeBitfield
val LibraryWriteResult.playIsOver: Boolean get() = this == LibraryWriteResult.PlaySessionClosed
val LibraryWriteResult.isTypeConflict: Boolean get() = this is LibraryWriteResult.NotSaved && reason == TYPE_CONFLICT_REASON
private const val TYPE_CONFLICT_REASON = "type_conflict"

/** The id a play of [videoId] is saved under, or null when it names no episode of its series. */
internal fun playVideoId(key: ContentKey, videoId: String): String? = when (WatchlistKey.normalizeType(key.type)) {
    "movie" -> key.id
    "series" -> videoId.takeIf { it != key.id }
    else -> videoId
}

/** An addon that lists no episodes takes none away. */
internal fun MetaItem.keepingEpisodesOf(older: MetaItem): MetaItem = if (videos.isEmpty()) copy(videos = older.videos) else this

fun libraryOutcome(result: LibraryWriteResult): WriteOutcome = when (result) {
    LibraryWriteResult.Saved, is LibraryWriteResult.SavedWithoutEpisodeBitfield -> WriteOutcome.Saved
    LibraryWriteResult.Offline -> WriteOutcome.NotSaved
    is LibraryWriteResult.NotSaved -> if (result.isTypeConflict) WriteOutcome.TypeConflict else WriteOutcome.Refused
    LibraryWriteResult.Throttled, LibraryWriteResult.SessionChanged, LibraryWriteResult.PlaySessionClosed -> WriteOutcome.Refused
}

fun watchlistOutcome(result: WatchlistToggleResult): WriteOutcome = when (result) {
    WatchlistToggleResult.Synced -> WriteOutcome.Saved
    WatchlistToggleResult.QueuedOffline -> WriteOutcome.WillSyncLater
    WatchlistToggleResult.Offline -> WriteOutcome.NotSaved
    is WatchlistToggleResult.NotSaved -> if (result.reason == TYPE_CONFLICT_REASON) WriteOutcome.TypeConflict else WriteOutcome.Refused
    WatchlistToggleResult.SessionChanged -> WriteOutcome.Refused
    is WatchlistToggleResult.UnmappedForTrakt, is WatchlistToggleResult.UnmatchedOnTrakt -> WriteOutcome.NotOnTrakt
    is WatchlistToggleResult.RejectedByTrakt -> WriteOutcome.RefusedByTrakt
}

fun titleWatch(item: StremioLibraryItem?, videos: List<VideoEpisode>?): TitleWatch {
    if (item == null) return TitleWatch()
    val marks = videos?.takeIf { it.isNotEmpty() && !item.state.watchedBitfield.isNullOrBlank() }
        ?.let { StremioWatchedBitfield.tryConstructAndResize(item.state.watchedBitfield, episodeWatchedOrder(it)) }
    val watchedEpisodes = if (marks == null) emptySet() else videos.orEmpty()
        .filter { it.season != null && it.episode != null && marks.getVideo(it.id) }
        .mapTo(HashSet()) { EpisodeRef(it.season!!, it.episode!!) }
    return TitleWatch(progress = item.takeIf { it.isInContinueWatching }?.toProgress(videos), watched = item.isWatched, watchedEpisodes = watchedEpisodes)
}

fun seasonsOf(videos: List<VideoEpisode>): List<Int> {
    val seasons = videos.mapNotNull { it.season }.distinct().sorted()
    return seasons.filter { it > 0 } + seasons.filter { it == 0 }
}

internal fun episodesOf(videos: List<VideoEpisode>, season: Int): List<Episode> =
    videos.filter { it.season == season && it.episode != null }
        .distinctBy { it.episode }
        .sortedBy { it.episode }
        .map { Episode(season, it.episode!!, it.title?.takeIf { t -> t.isNotBlank() } ?: "Episode ${it.episode}", still = it.thumbnail) }

internal fun videoIdOf(meta: MetaItem?, key: ContentKey, season: Int?, episode: Int?): String {
    if (season == null || episode == null) return key.id
    return meta?.videos?.firstOrNull { it.season == season && it.episode == episode }?.id ?: "${key.id}:$season:$episode"
}

data class StreamLabels(val quality: String, val dynamicRange: String, val audio: String, val sizeBytes: Long?, val decodesToPcm: Boolean) {
    val size: String get() = sizeBytes?.let(::formatBytes).orEmpty()
}

private fun Regex.inText(text: String) = containsMatchIn(text)
private val UHD = Regex("\\b(2160p|4k|uhd)\\b", I)
private val P1080 = Regex("\\b1080[pi]\\b", I)
private val P720 = Regex("\\b720p\\b", I)
private val P480 = Regex("\\b480p\\b", I)
private val DOLBY_VISION = Regex("\\b(dv|dovi|dolby[ .]?vision)\\b", I)
private val HDR10_PLUS = Regex("hdr10\\+|hdr10plus", I)
private val HDR = Regex("\\bhdr(10)?\\b", I)
private val ATMOS = Regex("\\b(atmos|joc)\\b", I)
private val TRUEHD = Regex("true[ .-]?hd", I)
private val DTS_X = Regex("dts[ .:-]?x\\b", I)
private val DTS_HD = Regex("dts[ .-]?hd", I)
private val EAC3 = Regex("\\b(ddp|dd\\+|e-?ac-?3|dolby digital plus)", I)
private val AC3 = Regex("\\b(ac-?3|dd|dolby digital)(?![a-z+])", I)
private val DTS = Regex("\\bdts\\b", I)
private val AAC = Regex("\\baac\\b", I)
private val CHANNELS = Regex("(?<!\\d)([257])[ .]([01])(?!\\d)")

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
    val bytes = sizeBytes?.takeIf { it > 0 } ?: parseSizeBytes(text)
    return StreamLabels(quality, range, audio, bytes, codec == "TrueHD" || codec == "DTS-HD MA" || codec == "DTS:X")
}

internal fun mergeSubtitles(subtitles: List<ExternalSubtitle>): List<ExternalSubtitle> =
    if (subtitles.size <= 1) subtitles else mergeExternalSubtitles(subtitles, emptyList())

private fun AddonStream.taggedSubtitles(): List<ExternalSubtitle> =
    subtitles.map { if (it.addonId.isNullOrBlank()) it.copy(addonId = addonId) else it }

private class MergedStreamRow(val primary: AddonStream, val subtitles: MutableList<ExternalSubtitle>, val languages: LinkedHashSet<String>)

internal fun List<AddonStream>.toSourceOptions(): List<SourceOption> {
    val byFingerprint = LinkedHashMap<String, MergedStreamRow>(size)
    for (stream in this) {
        val fp = sourceFingerprint(stream.source)
        val subs = stream.taggedSubtitles()
        val langs = parseSourceLanguages(stream.addonName, stream.name, stream.description, stream.behaviorHints.filename)
        val existing = byFingerprint[fp]
        if (existing == null) byFingerprint[fp] = MergedStreamRow(stream, subs.toMutableList(), LinkedHashSet(langs))
        else { existing.subtitles += subs; existing.languages += langs }
    }
    return byFingerprint.values.mapIndexed { index, merged ->
        merged.primary.toSourceOption(index, mergeSubtitles(merged.subtitles), merged.languages.toSet())
    }
}

internal fun AddonStream.toSourceOption(
    index: Int,
    mergedSubtitles: List<ExternalSubtitle> = mergeSubtitles(taggedSubtitles()),
    mergedLanguages: Set<String> = parseSourceLanguages(addonName, name, description, behaviorHints.filename),
): SourceOption {
    val text = listOfNotNull(name, description, behaviorHints.filename).joinToString(" ")
    val labels = streamLabels(text, behaviorHints.videoSize)
    val fallback = (name ?: description).orEmpty().lineSequence().firstOrNull().orEmpty().trim().take(28)
    val torrent = source as? StreamSource.RemoteTorrent
    val group = behaviorHints.bingeGroup ?: source.bingeGroup
    return SourceOption(
        id = "s$index",
        quality = labels.quality.ifEmpty { if (labels.dynamicRange.isEmpty()) fallback.ifEmpty { "Source ${index + 1}" } else "" },
        dynamicRange = labels.dynamicRange,
        audio = labels.audio,
        sizeBytes = labels.sizeBytes,
        addonName = addonName,
        decodesToPcm = labels.decodesToPcm,
        stream = source,
        bingeGroup = group,
        seeders = if (torrent != null) seedersIn(text) else null,
        languages = mergedLanguages,
        refreshKey = stableStreamKey(addonId, addonName, name, description, behaviorHints.filename, behaviorHints.videoHash, group, labels.sizeBytes, torrent?.infoHash, torrent?.fileIdx),
        externalSubtitles = mergedSubtitles,
    )
}

internal fun resolveOriginalLanguage(
    mdbListLanguage: String?,
    metaLanguage: String?,
    metaCountryLanguage: String? = null,
    mdbListCountryLanguage: String? = null,
    metaCountryPresent: Boolean = metaCountryLanguage != null,
    mdbListCountryPresent: Boolean = mdbListCountryLanguage != null,
): String? = resolveOriginalLanguageWithSource(
    mdbListLanguage, metaLanguage, metaCountryLanguage, mdbListCountryLanguage, metaCountryPresent, mdbListCountryPresent,
).first

internal fun resolveOriginalLanguageWithSource(
    mdbListLanguage: String?,
    metaLanguage: String?,
    metaCountryLanguage: String? = null,
    mdbListCountryLanguage: String? = null,
    metaCountryPresent: Boolean = metaCountryLanguage != null,
    mdbListCountryPresent: Boolean = mdbListCountryLanguage != null,
): Pair<String?, Boolean> {
    val explicit = LanguageCodes.normalizeMetadata(mdbListLanguage) ?: LanguageCodes.normalizeMetadata(metaLanguage)
    if (explicit != null) return explicit to false
    val (_, inferred) = LanguageCodes.mergeCountryEvidence(
        metaCountryPresent, metaCountryLanguage, mdbListCountryPresent, mdbListCountryLanguage,
    )
    return inferred to (inferred != null)
}

internal fun resolveLanguageFrom(
    meta: MetaItem?,
    preview: MetaPreview?,
    mdbOverride: MdbListRatings? = null,
): OriginalLanguage {
    val mdb = mdbOverride ?: meta?.mdbListRatings ?: preview?.mdbListRatings
    val explicitMeta = meta?.originalLanguage ?: preview?.originalLanguage
    val (countryPresent, country) = LanguageCodes.mergeCountryEvidence(
        meta?.countryMetadataPresent == true,
        meta?.countryLanguage,
        preview?.countryMetadataPresent == true,
        preview?.countryLanguage,
    )
    val mdbCountryPresent = mdb != null && (mdb.countryMetadataPresent || mdb.countryLanguage != null)
    val (lang, inferred) = resolveOriginalLanguageWithSource(
        mdb?.originalLanguage,
        explicitMeta,
        country,
        mdb?.countryLanguage,
        metaCountryPresent = countryPresent,
        mdbListCountryPresent = mdbCountryPresent,
    )
    return when {
        lang == null -> OriginalLanguage.Unknown
        inferred -> OriginalLanguage.Inferred(lang)
        else -> OriginalLanguage.Explicit(lang)
    }
}

private val SEEDERS = Regex("(?:\\uD83D\\uDC64|\\bseed(?:er)?s?\\b:?)\\s*(\\d+)", I)
fun seedersIn(text: String): Int? = SEEDERS.find(text)?.groupValues?.get(1)?.toIntOrNull()

private val IMDB_ID_PREFIX = Regex("^(tt[0-9]{7,})(?::|$)")
private val MAL_ID_PREFIX = Regex("^mal:([0-9]+)(?::|$)", I)
private val KITSU_EPISODE = Regex("^kitsu:([0-9]+):([0-9]+)$", I)
private val KITSU_SERIES = Regex("^kitsu:([0-9]+)$", I)

fun imdbIdOf(id: String?): String? = id?.trim()?.let { IMDB_ID_PREFIX.find(it)?.groupValues?.get(1) }
fun malIdOf(id: String?): Long? = id?.trim()?.let { MAL_ID_PREFIX.find(it)?.groupValues?.get(1)?.toLongOrNull() }

fun kitsuEpisodeOf(videoId: String?, contentId: String? = null, fallbackEpisode: Int? = null): SkipQuery.KitsuEpisode? {
    val rawVideoId = videoId?.trim()?.takeIf { it.isNotEmpty() }
    if (rawVideoId != null) return parseKitsuId(rawVideoId, fallbackEpisode)
    if (fallbackEpisode != null) return null
    val rawContentId = contentId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return parseKitsuId(rawContentId, fallbackEpisode = null)
}

private fun parseKitsuId(raw: String, fallbackEpisode: Int?): SkipQuery.KitsuEpisode? {
    KITSU_EPISODE.matchEntire(raw)?.let { m ->
        val id = m.groupValues[1].toLongOrNull()?.takeIf { it >= 1L } ?: return null
        val ep = m.groupValues[2].toIntOrNull()?.takeIf { it >= 0 } ?: return null
        return SkipQuery.KitsuEpisode(id, ep)
    }
    KITSU_SERIES.matchEntire(raw)?.let { m ->
        val id = m.groupValues[1].toLongOrNull()?.takeIf { it >= 1L } ?: return null
        val ep = fallbackEpisode?.takeIf { it >= 0 } ?: 1
        return SkipQuery.KitsuEpisode(id, ep)
    }
    return null
}

fun CoreSkipSegment.toUiSkipSegment(durationMs: Long): UiSkipSegment? {
    val end = endMs ?: durationMs
    if (end <= startMs) return null
    val label = when (type) {
        SkipSegmentType.INTRO -> "Skip intro"
        SkipSegmentType.RECAP -> "Skip recap"
        SkipSegmentType.CREDITS -> "Skip credits"
        SkipSegmentType.PREVIEW -> "Skip preview"
    }
    return UiSkipSegment(startMs, end, label)
}

/**
 * The player's cast: TMDB people when the viewer's key found any, otherwise the addon meta's names,
 * otherwise null so the player hides its Cast action.
 */
fun castInfo(tmdb: List<TmdbCastMember>?, metaNames: List<String>): CastInfo? {
    val people = tmdb.orEmpty().filter { it.name.isNotBlank() }.map { m ->
        CastPerson(m.name.trim(), m.character?.trim()?.takeIf { it.isNotEmpty() }, m.profilePath?.let(TmdbClient::profileUrl), m.guest)
    }
    if (people.isNotEmpty()) return CastInfo.Credited(people)
    val names = metaNames.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    return if (names.isNotEmpty()) CastInfo.NamesOnly(names) else null
}

private fun CatalogRef.fromAddon(word: String) = addonId.contains(word, ignoreCase = true) || addonName.contains(word, ignoreCase = true)
private fun CatalogRef.isTrakt(kind: String) = fromAddon("trakt") && catalogId.contains(kind, ignoreCase = true)

/**
 * The heading of an addon catalog's row in the Movies and Series sections, or null for no row.
 * A Jellyfin addon's catalog is the viewer's own library, so it reads "Library". Trakt's watchlist and
 * collection catalogs are hidden: the watchlist feeds the server's downloads, so its titles are already
 * in Library, and the collection repeats it too.
 */
fun sectionCatalogHeading(ref: CatalogRef): String? = when {
    ref.isTrakt("watchlist") || ref.isTrakt("collection") -> null
    ref.fromAddon("jellyfin") || ref.name.startsWith("Jellyfin ", ignoreCase = true) -> "Library"
    else -> ref.name
}

internal fun typeLabel(type: String): String = when (WatchlistKey.normalizeType(type)) {
    "movie" -> "Movies"; "series" -> "Series"; else -> type.replaceFirstChar { it.uppercase() }
}

/** A catalog's row heading where movies and series are shown together. */
internal fun catalogHeading(ref: CatalogRef): String = "${ref.name} · ${typeLabel(ref.type)}"

/** Names a catalog of an installed addon. Holds a hash of the addon's address, so it can be stored. */
internal val CatalogRef.key: String get() = MetaPreview.catalogSourceKey(addonId, transportUrl, type, catalogId)

/** The page's titles, stamped with when they were fetched and from which catalog. */
internal fun CatalogPage.stampedItems(): List<MetaPreview> = items.map { it.withCatalogFreshness(fetchedAtEpochMs, fromCache, ref.key) }

/** Catalogs that answer only for videos the asker names, so they get no row on Home, Movies or Series. */
internal val FEED_CATALOGS = setOf("last-videos", "calendar-videos")

/** The catalogs Settings lists for Library: every movie and series catalog, in installed-addon order. */
internal fun libraryCatalogRefs(refs: List<CatalogRef>): List<CatalogRef> =
    refs.filter { WatchlistKey.normalizeType(it.type) in setOf("movie", "series") }.distinctBy { it.key }

/**
 * The extras to ask with, one request series each, to browse the whole catalog. A catalog that needs a genre is
 * browsed genre by genre. Empty when it needs something only a viewer or a player can give, such as a search.
 */
internal fun CatalogRef.browseExtras(): List<Map<String, String>> = when (requiredExtras - "skip") {
    emptySet<String>() -> listOf(emptyMap())
    setOf("genre") -> genres.map { mapOf("genre" to it) }
    else -> emptyList()
}

internal fun CatalogRef.toLibraryCatalog(chosen: Set<String>): LibraryCatalog {
    val available = browseExtras().isNotEmpty()
    return LibraryCatalog(key, catalogHeading(this), addonName, chosen = available && key in chosen, available = available)
}

/** The most titles one chosen catalog shows in Library, and the most all of them hold together, to bound memory on a 2 GB TV. */
internal const val LIBRARY_CATALOG_TITLES = 1_000
internal const val LIBRARY_TITLES = 3_000

internal fun titlesPerLibraryCatalog(chosenCatalogs: Int): Int = (LIBRARY_TITLES / chosenCatalogs.coerceAtLeast(1)).coerceIn(1, LIBRARY_CATALOG_TITLES)

/** Home's addon catalogs, in order: Trakt Recommendations for movies, then for series, then the first [limit] others. */
data class HomeCatalogs(val pinned: List<CatalogRef>, val rest: List<CatalogRef>)

fun pickHomeCatalogs(refs: List<CatalogRef>, limit: Int): HomeCatalogs {
    val shown = refs.filterNot { it.isTrakt("collection") }
    val pinned = listOf("movie", "series").mapNotNull { type ->
        shown.firstOrNull { it.isTrakt("recommendations") && WatchlistKey.normalizeType(it.type) == type }
    }
    return HomeCatalogs(pinned, (shown - pinned.toSet()).take(limit))
}
