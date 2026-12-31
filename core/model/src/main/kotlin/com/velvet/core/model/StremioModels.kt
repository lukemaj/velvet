package com.velvet.core.model

import kotlinx.serialization.Serializable

@Serializable
data class ManifestCatalogExtra(val name: String, val isRequired: Boolean = false, val options: List<String> = emptyList(), val optionsLimit: Int = 1)

@Serializable
data class ManifestCatalog(val type: String, val id: String, val name: String? = null, val extra: List<ManifestCatalogExtra> = emptyList()) {
    fun supportsSearch(): Boolean = extra.any { it.name == "search" }
    fun supportsExtra(extraKeys: Set<String>): Boolean {
        val required = extra.filter { it.isRequired }.map { it.name }.toSet()
        if (!extraKeys.containsAll(required)) return false
        val allowed = extra.map { it.name }.toSet()
        return extraKeys.all { it in allowed }
    }
}

@Serializable data class ManifestResource(val name: String, val types: List<String>? = null, val idPrefixes: List<String>? = null)
@Serializable data class ManifestBehaviorHints(val adult: Boolean = false, val p2p: Boolean = false, val configurable: Boolean = false, val configurationRequired: Boolean = false)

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
        if (resourceName == "catalog") return catalogs.any { it.type == type && (id == null || it.id == id) }
        val resource = resources.firstOrNull { it.name == resourceName } ?: return false
        if (type !in (resource.types ?: types)) return false
        if (id == null) return true
        val prefixes = resource.idPrefixes ?: idPrefixes ?: return true
        return prefixes.isEmpty() || prefixes.any { id.startsWith(it) }
    }
}

@Serializable data class AddonFlags(val official: Boolean = false, val protected: Boolean = false)

@Serializable
data class AddonDescriptor(
    val transportUrl: String,
    val transportName: String = "http",
    val manifest: AddonManifest,
    val flags: AddonFlags = AddonFlags(),
) {
    fun baseUrl(): String = transportUrl.trim().trimEnd('/').let { if (it.endsWith("/manifest.json", ignoreCase = true)) it.dropLast("/manifest.json".length) else it }
    override fun toString(): String = "AddonDescriptor(id=${manifest.id}, name=${manifest.name}, transportUrl=${TelemetryRedactor.redactUrl(transportUrl)})"
}

@Serializable data class TraktRating(val rating: Double, val votes: Int, val fetchedAtMs: Long? = null)

@Serializable
data class MdbListRatings(
    val trakt: Double? = null,
    val traktVotes: Int? = null,
    val rtCritics: Int? = null,
    val rtAudience: Int? = null,
    val imdb: Double? = null,
    val metacritic: Int? = null,
    val fetchedAtMs: Long? = null,
    val originalLanguage: String? = null,
    val countryLanguage: String? = null,
    val countryMetadataPresent: Boolean = false,
) {
    val isEmpty: Boolean get() = trakt == null && rtCritics == null && rtAudience == null && imdb == null && metacritic == null && originalLanguage == null && countryLanguage == null && !countryMetadataPresent
}

@Serializable
data class CatalogLanguageEvidence(
    val originalLanguage: String? = null,
    val countryMetadataPresent: Boolean = false,
    val countryLanguage: String? = null,
    val fetchedAtMs: Long = 0L,
    val fromCache: Boolean = false,
    val fetchSeq: Long = 0L,
    val fetchEpoch: Long = 0L,
) {
    fun isNotOlderThan(prior: CatalogLanguageEvidence): Boolean =
        when {
            fetchedAtMs != prior.fetchedAtMs -> fetchedAtMs > prior.fetchedAtMs
            fetchSeq != 0L && prior.fetchSeq != 0L && fetchEpoch == prior.fetchEpoch && fetchSeq != prior.fetchSeq ->
                fetchSeq > prior.fetchSeq
            fromCache != prior.fromCache -> !fromCache
            else -> true
        }

    companion object {
        private val seqCounter = java.util.concurrent.atomic.AtomicLong(0L)
        private val processEpoch: Long = java.util.UUID.randomUUID().mostSignificantBits.let { if (it == 0L) 1L else it }
        fun nextFetchSeq(): Long = seqCounter.incrementAndGet()
        fun currentProcessEpoch(): Long = processEpoch
    }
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
    val originalLanguage: String? = null,
    val genres: List<String> = emptyList(),
    val countryLanguage: String? = null,
    val countryMetadataPresent: Boolean = false,
    val languageSources: Map<String, CatalogLanguageEvidence> = emptyMap(),
) {
    val effectiveOriginalLanguage: String? get() = originalLanguage ?: countryLanguage

    fun withCatalogFreshness(
        fetchedAtMs: Long,
        fromCache: Boolean,
        fallbackSourceKey: String? = null,
    ): MetaPreview {
        val updatedSources = when {
            languageSources.isNotEmpty() -> languageSources.mapValues { (_, ev) ->
                ev.copy(fetchedAtMs = fetchedAtMs, fromCache = fromCache)
            }
            fallbackSourceKey != null -> mapOf(
                fallbackSourceKey to CatalogLanguageEvidence(
                    originalLanguage = originalLanguage,
                    countryMetadataPresent = countryMetadataPresent,
                    countryLanguage = countryLanguage,
                    fetchedAtMs = fetchedAtMs,
                    fromCache = fromCache,
                ),
            )
            else -> return this
        }
        return if (updatedSources == languageSources) this else copy(languageSources = updatedSources)
    }

    /**
     * Merges language, country fallback, and MDBList evidence from [incoming] without changing display fields.
     * When catalog provenance is recorded in [languageSources], a fresh entry from the same catalog source
     * replaces its own superseded entry only if it is at least as fresh (an older cached replay never overwrites
     * newer live evidence), while distinct sources combine commutatively via
     * [com.velvet.core.model.tracks.LanguageCodes.mergeCountryEvidence]. Source-less previews combine
     * commutatively.
     */
    fun mergeLanguageMetadata(incoming: MetaPreview): MetaPreview {
        val mdb = mdbListRatings ?: incoming.mdbListRatings
        if (languageSources.isEmpty() && incoming.languageSources.isEmpty()) {
            val lang = originalLanguage ?: incoming.originalLanguage
            val (countryPresent, country) = com.velvet.core.model.tracks.LanguageCodes.mergeCountryEvidence(
                countryMetadataPresent, countryLanguage, incoming.countryMetadataPresent, incoming.countryLanguage,
            )
            return if (
                lang == originalLanguage &&
                country == countryLanguage &&
                countryPresent == countryMetadataPresent &&
                mdb == mdbListRatings
            ) {
                this
            } else {
                copy(originalLanguage = lang, countryLanguage = country, countryMetadataPresent = countryPresent, mdbListRatings = mdb)
            }
        }
        val combined = LinkedHashMap<String, CatalogLanguageEvidence>(languageSources.size + incoming.languageSources.size + 1)
        if (languageSources.isNotEmpty()) {
            combined.putAll(languageSources)
        } else if (originalLanguage != null || countryMetadataPresent || countryLanguage != null) {
            combined[""] = CatalogLanguageEvidence(originalLanguage, countryMetadataPresent, countryLanguage)
        }
        if (incoming.languageSources.isNotEmpty()) {
            for ((key, incomingEv) in incoming.languageSources) {
                val priorEv = combined[key]
                if (priorEv == null || incomingEv.isNotOlderThan(priorEv)) {
                    combined[key] = incomingEv
                }
            }
        } else if (incoming.originalLanguage != null || incoming.countryMetadataPresent || incoming.countryLanguage != null) {
            val prevAnon = combined[""]
            val mergedAnonLang = prevAnon?.originalLanguage ?: incoming.originalLanguage
            val (mergedAnonPresent, mergedAnonCountry) = com.velvet.core.model.tracks.LanguageCodes.mergeCountryEvidence(
                prevAnon?.countryMetadataPresent == true,
                prevAnon?.countryLanguage,
                incoming.countryMetadataPresent,
                incoming.countryLanguage,
            )
            combined[""] = CatalogLanguageEvidence(mergedAnonLang, mergedAnonPresent, mergedAnonCountry)
        }
        val lang = combined.values.firstNotNullOfOrNull { it.originalLanguage }
        var countryPresent = false
        var country: String? = null
        for (ev in combined.values) {
            val (p, c) = com.velvet.core.model.tracks.LanguageCodes.mergeCountryEvidence(
                countryPresent, country, ev.countryMetadataPresent, ev.countryLanguage,
            )
            countryPresent = p
            country = c
        }
        return if (
            lang == originalLanguage &&
            country == countryLanguage &&
            countryPresent == countryMetadataPresent &&
            combined == languageSources &&
            mdb == mdbListRatings
        ) {
            this
        } else {
            copy(
                originalLanguage = lang,
                countryLanguage = country,
                countryMetadataPresent = countryPresent,
                languageSources = combined,
                mdbListRatings = mdb,
            )
        }
    }

    override fun toString(): String = "MetaPreview(id=${TelemetryRedactor.hashToken(id)}, type=$type, posterShape=$posterShape)"

    companion object {
        fun catalogSourceKey(addonId: String, transportUrl: String, type: String, catalogId: String): String =
            "$addonId|${TelemetryRedactor.hashToken(transportUrl.trim())}|$type|$catalogId"
    }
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
    override fun toString(): String = "VideoEpisode(id=${TelemetryRedactor.hashToken(id)}, s=$season, e=$episode)"
}

@Serializable data class MetaBehaviorHints(val defaultVideoId: String? = null, val hasScheduledVideos: Boolean = false)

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
    val originalLanguage: String? = null,
    val genres: List<String> = emptyList(),
    val cast: List<String> = emptyList(),
    val directors: List<String> = emptyList(),
    val writers: List<String> = emptyList(),
    val videos: List<VideoEpisode> = emptyList(),
    val behaviorHints: MetaBehaviorHints = MetaBehaviorHints(),
    val countryLanguage: String? = null,
    val countryMetadataPresent: Boolean = false,
    val languageLookupPending: Boolean = false,
) {
    val effectiveOriginalLanguage: String? get() = originalLanguage ?: countryLanguage

    /**
     * Merges language, country fallback, and MDBList evidence from [incoming] without changing display fields.
     * Country evidence combines commutatively via [com.velvet.core.model.tracks.LanguageCodes.mergeCountryEvidence].
     */
    fun mergeLanguageMetadata(incoming: MetaItem): MetaItem {
        val lang = originalLanguage ?: incoming.originalLanguage
        val (countryPresent, country) = com.velvet.core.model.tracks.LanguageCodes.mergeCountryEvidence(
            countryMetadataPresent, countryLanguage, incoming.countryMetadataPresent, incoming.countryLanguage,
        )
        val mdb = mdbListRatings ?: incoming.mdbListRatings
        return if (
            lang == originalLanguage &&
            country == countryLanguage &&
            countryPresent == countryMetadataPresent &&
            mdb == mdbListRatings
        ) {
            this
        } else {
            copy(originalLanguage = lang, countryLanguage = country, countryMetadataPresent = countryPresent, mdbListRatings = mdb)
        }
    }

    fun toPreview(): MetaPreview = MetaPreview(
        id, type, name, poster, posterShape, background, logo, description, releaseInfo,
        imdbRating, traktRating, traktVotes, mdbListRatings, originalLanguage, genres, countryLanguage,
        countryMetadataPresent,
    )
    override fun toString(): String = "MetaItem(id=${TelemetryRedactor.hashToken(id)}, type=$type, videoCount=${videos.size})"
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
        "StreamBehaviorHints(notWebReady=$notWebReady, bingeGroupPresent=${bingeGroup != null}, proxyHeaderCount=${proxyHeadersRequest.size}, videoSize=$videoSize)"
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
    override fun toString(): String = "AddonStream(addonId=$addonId, source=$source, subtitleCount=${subtitles.size}, behaviorHints=$behaviorHints)"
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
    /** The extras the addon needs in every request for this catalog. */
    val requiredExtras: Set<String> = emptySet(),
) {
    override fun toString(): String = "CatalogRef(addonId=$addonId, type=$type, catalogId=$catalogId, transportUrl=${TelemetryRedactor.redactUrl(transportUrl)})"
}

@Serializable
data class CatalogPage(
    val ref: CatalogRef,
    val items: List<MetaPreview>,
    val hasMore: Boolean = false,
    val fromCache: Boolean = false,
    val fetchedAtEpochMs: Long = 0L,
    /** The addon failed to answer; [items] are what it last answered, past their time to live. */
    val stale: Boolean = false,
)
