package com.velvet.core.model

import kotlinx.serialization.Serializable

@Serializable
data class ManifestCatalogExtra(
    val name: String,
    val isRequired: Boolean = false,
    val options: List<String> = emptyList(),
    val optionsLimit: Int = 1,
)

@Serializable
data class ManifestCatalog(
    val type: String,
    val id: String,
    val name: String? = null,
    val extra: List<ManifestCatalogExtra> = emptyList(),
) {
    fun supportsSearch(): Boolean = extra.any { it.name == "search" }

    fun requiresSearch(): Boolean = extra.any { it.name == "search" && it.isRequired }

    fun supportsExtra(extraKeys: Set<String>): Boolean {
        val required = extra.filter { it.isRequired }.map { it.name }.toSet()
        if (!extraKeys.containsAll(required)) return false
        val allowed = extra.map { it.name }.toSet()
        return extraKeys.all { it in allowed }
    }
}

@Serializable
data class ManifestResource(
    val name: String,
    val types: List<String>? = null,
    val idPrefixes: List<String>? = null,
)

@Serializable
data class ManifestBehaviorHints(
    val adult: Boolean = false,
    val p2p: Boolean = false,
    val configurable: Boolean = false,
    val configurationRequired: Boolean = false,
)

@Serializable
data class AddonManifest(
    val id: String,
    val version: String,
    val name: String,
    val description: String? = null,
    val logo: String? = null,
    val background: String? = null,
    val types: List<String> = emptyList(),
    val resources: List<ManifestResource> = emptyList(),
    val idPrefixes: List<String>? = null,
    val catalogs: List<ManifestCatalog> = emptyList(),
    val behaviorHints: ManifestBehaviorHints = ManifestBehaviorHints(),
) {
    fun supportsResource(resourceName: String, type: String, id: String? = null): Boolean {
        if (resourceName == "catalog") {
            return catalogs.any { it.type == type && (id == null || it.id == id) }
        }
        val resource = resources.firstOrNull { it.name == resourceName } ?: return false
        val supportedTypes = resource.types ?: types
        if (type !in supportedTypes) return false
        if (id == null) return true
        val prefixes = resource.idPrefixes ?: idPrefixes ?: return true
        if (prefixes.isEmpty()) return true
        return prefixes.any { prefix -> id.startsWith(prefix) }
    }
}

@Serializable
data class AddonFlags(
    val official: Boolean = false,
    val protected: Boolean = false,
)

@Serializable
data class AddonDescriptor(
    val transportUrl: String,
    val transportName: String = "http",
    val manifest: AddonManifest,
    val flags: AddonFlags = AddonFlags(),
) {
    fun baseUrl(): String {
        val trimmed = transportUrl.trim().trimEnd('/')
        return if (trimmed.endsWith("/manifest.json", ignoreCase = true)) {
            trimmed.dropLast("/manifest.json".length)
        } else {
            trimmed
        }
    }

    override fun toString(): String =
        "AddonDescriptor(id=${manifest.id}, name=${manifest.name}, transportUrl=${TelemetryRedactor.redactUrl(transportUrl)})"
}

@Serializable
data class TraktRating(
    val rating: Double,
    val votes: Int,
    /** Epoch ms when this rating was originally fetched from Trakt, when known. */
    val fetchedAtMs: Long? = null,
)

@Serializable
data class MdbListRatings(
    /** Trakt community score out of 10 (e.g. 8.7), used when no direct Trakt client ID is configured. */
    val trakt: Double? = null,
    /** Trakt community vote count reported by MDBList, if present. */
    val traktVotes: Int? = null,
    /** Rotten Tomatoes critics Tomatometer percentage (0..100). */
    val rtCritics: Int? = null,
    /** Rotten Tomatoes audience Popcornmeter percentage (0..100). */
    val rtAudience: Int? = null,
    /** IMDb score out of 10 (e.g. 8.4). */
    val imdb: Double? = null,
    /** Metacritic Metascore (0..100). */
    val metacritic: Int? = null,
    /** Epoch ms when these ratings were originally fetched from MDBList, when known. */
    val fetchedAtMs: Long? = null,
    /** Normalized original/spoken language (ISO 639-1, e.g. `"ja"`, `"de"`), when MDBList reports one. */
    val originalLanguage: String? = null,
) {
    val isEmpty: Boolean
        get() = trakt == null && rtCritics == null && rtAudience == null && imdb == null && metacritic == null && originalLanguage == null
}

@Serializable
data class MetaPreview(
    val id: String,
    val type: String,
    val name: String,
    val poster: String? = null,
    val posterShape: String = "poster",
    val background: String? = null,
    val logo: String? = null,
    val description: String? = null,
    val releaseInfo: String? = null,
    val imdbRating: String? = null,
    val traktRating: Double? = null,
    val traktVotes: Int? = null,
    val mdbListRatings: MdbListRatings? = null,
    val country: String? = null,
    val originalLanguage: String? = null,
    val genres: List<String> = emptyList(),
) {
    override fun toString(): String =
        "MetaPreview(id=${TelemetryRedactor.hashToken(id)}, type=$type, posterShape=$posterShape)"
}

@Serializable
data class VideoEpisode(
    val id: String,
    val title: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val releasedIso: String? = null,
    val thumbnail: String? = null,
    val overview: String? = null,
) {
    override fun toString(): String =
        "VideoEpisode(id=${TelemetryRedactor.hashToken(id)}, s=$season, e=$episode)"
}

@Serializable
data class MetaBehaviorHints(
    val defaultVideoId: String? = null,
    val hasScheduledVideos: Boolean = false,
)

@Serializable
data class MetaItem(
    val id: String,
    val type: String,
    val name: String,
    val poster: String? = null,
    val posterShape: String = "poster",
    val background: String? = null,
    val logo: String? = null,
    val description: String? = null,
    val releaseInfo: String? = null,
    val runtime: String? = null,
    val releasedIso: String? = null,
    val imdbRating: String? = null,
    val traktRating: Double? = null,
    val traktVotes: Int? = null,
    val traktRatingFetchedAtMs: Long? = null,
    val mdbListRatings: MdbListRatings? = null,
    val mdbListFetchedAtMs: Long? = null,
    val country: String? = null,
    val originalLanguage: String? = null,
    val genres: List<String> = emptyList(),
    val cast: List<String> = emptyList(),
    val directors: List<String> = emptyList(),
    val writers: List<String> = emptyList(),
    val videos: List<VideoEpisode> = emptyList(),
    val behaviorHints: MetaBehaviorHints = MetaBehaviorHints(),
) {
    fun toPreview(): MetaPreview = MetaPreview(
        id = id,
        type = type,
        name = name,
        poster = poster,
        posterShape = posterShape,
        background = background,
        logo = logo,
        description = description,
        releaseInfo = releaseInfo,
        imdbRating = imdbRating,
        traktRating = traktRating,
        traktVotes = traktVotes,
        mdbListRatings = mdbListRatings,
        country = country,
        originalLanguage = originalLanguage,
        genres = genres,
    )

    override fun toString(): String =
        "MetaItem(id=${TelemetryRedactor.hashToken(id)}, type=$type, videoCount=${videos.size})"
}

@Serializable
data class StreamBehaviorHints(
    val notWebReady: Boolean = false,
    val bingeGroup: String? = null,
    val proxyHeadersRequest: Map<String, String> = emptyMap(),
    val filename: String? = null,
    val videoHash: String? = null,
    val videoSize: Long? = null,
    val countryWhitelist: List<String> = emptyList(),
) {
    override fun toString(): String =
        "StreamBehaviorHints(notWebReady=$notWebReady, bingeGroupPresent=${bingeGroup != null}, " +
            "proxyHeaderCount=${proxyHeadersRequest.size}, videoSize=$videoSize)"
}

@Serializable
data class AddonStream(
    val addonId: String,
    val addonName: String,
    val name: String? = null,
    val description: String? = null,
    val source: StreamSource,
    val subtitles: List<ExternalSubtitle> = emptyList(),
    val behaviorHints: StreamBehaviorHints = StreamBehaviorHints(),
) {
    override fun toString(): String =
        "AddonStream(addonId=$addonId, source=$source, subtitleCount=${subtitles.size}, behaviorHints=$behaviorHints)"
}

@Serializable
data class CatalogRef(
    val addonId: String,
    val addonName: String,
    val transportUrl: String,
    val type: String,
    val catalogId: String,
    val name: String,
    val supportsSearch: Boolean = false,
    val genres: List<String> = emptyList(),
) {
    override fun toString(): String =
        "CatalogRef(addonId=$addonId, type=$type, catalogId=$catalogId, transportUrl=${TelemetryRedactor.redactUrl(transportUrl)})"
}

@Serializable
data class CatalogPage(
    val ref: CatalogRef,
    val items: List<MetaPreview>,
    val hasMore: Boolean = false,
    val fromCache: Boolean = false,
    val fetchedAtEpochMs: Long = 0L,
)
