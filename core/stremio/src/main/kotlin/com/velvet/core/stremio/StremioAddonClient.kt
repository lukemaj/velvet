package com.velvet.core.stremio

import com.velvet.core.model.AddonDescriptor
import com.velvet.core.model.AddonManifest
import com.velvet.core.model.AddonStream
import com.velvet.core.model.ExternalSubtitle
import com.velvet.core.model.ManifestBehaviorHints
import com.velvet.core.model.ManifestCatalog
import com.velvet.core.model.ManifestCatalogExtra
import com.velvet.core.model.ManifestResource
import com.velvet.core.model.MetaBehaviorHints
import com.velvet.core.model.MetaItem
import com.velvet.core.model.MetaPreview
import com.velvet.core.model.SeriesInfo
import com.velvet.core.model.StreamBehaviorHints
import com.velvet.core.model.StreamSource
import com.velvet.core.model.SubtitleFormat
import com.velvet.core.model.SubtitleParseResult
import com.velvet.core.model.SubtitleParser
import com.velvet.core.model.TelemetryRedactor
import com.velvet.core.model.VideoEpisode
import java.io.IOException
import java.io.InterruptedIOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

data class AddonFailure(
    val addonId: String,
    val timedOut: Boolean,
    val errorCode: String,
)

data class AddonFanOutResult<T>(
    val items: List<T>,
    val failures: List<AddonFailure> = emptyList(),
)

class StremioAddonException(
    val errorCode: String,
    val httpStatus: Int? = null,
    val timedOut: Boolean = false,
    cause: Throwable? = null,
) : IOException(errorCode, cause)

/**
 * Pure Kotlin Stremio Addon Protocol client supporting parallel manifest, catalog, meta,
 * stream, and subtitles requests with per-addon timeouts and full `behaviorHints` parsing
 * (`proxyHeaders.request`, `notWebReady`, `bingeGroup`).
 */
class StremioAddonClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val defaultTimeoutMs: Long = DEFAULT_ADDON_TIMEOUT_MS,
) {
    suspend fun fetchManifest(
        transportUrl: String,
        timeoutMs: Long = defaultTimeoutMs,
    ): AddonManifest {
        val url = normalizeManifestUrl(transportUrl)
        val body = executeGet(url, timeoutMs)
        val root = parseJsonObject(body)
        return parseManifest(root)
    }

    suspend fun fetchCatalog(
        addon: AddonDescriptor,
        type: String,
        catalogId: String,
        extra: Map<String, String> = emptyMap(),
        timeoutMs: Long = defaultTimeoutMs,
    ): List<MetaPreview> {
        val url = buildResourceUrl(addon.baseUrl(), "catalog", type, catalogId, extra)
        val body = executeGet(url, timeoutMs)
        val root = parseJsonObject(body)
        val metas = root["metas"] as? JsonArray ?: return emptyList()
        return metas.mapNotNull { el -> (el as? JsonObject)?.let(::parseMetaPreview) }
    }

    suspend fun fetchMeta(
        addon: AddonDescriptor,
        type: String,
        id: String,
        timeoutMs: Long = defaultTimeoutMs,
    ): MetaItem? {
        val url = buildResourceUrl(addon.baseUrl(), "meta", type, id, emptyMap())
        val body = executeGet(url, timeoutMs)
        val root = parseJsonObject(body)
        val metaObj = root["meta"] as? JsonObject ?: return null
        return parseMetaItem(metaObj)
    }

    suspend fun fetchStreams(
        addon: AddonDescriptor,
        type: String,
        id: String,
        timeoutMs: Long = defaultTimeoutMs,
    ): List<AddonStream> {
        val url = buildResourceUrl(addon.baseUrl(), "stream", type, id, emptyMap())
        val body = executeGet(url, timeoutMs)
        val root = parseJsonObject(body)
        val streams = root["streams"] as? JsonArray ?: return emptyList()
        val seriesInfo = parseSeriesInfoFromVideoId(id)
        return streams.mapNotNull { el ->
            (el as? JsonObject)?.let { parseAddonStream(it, addon, seriesInfo) }
        }
    }

    suspend fun fetchSubtitles(
        addon: AddonDescriptor,
        type: String,
        id: String,
        extra: Map<String, String> = emptyMap(),
        timeoutMs: Long = defaultTimeoutMs,
    ): List<ExternalSubtitle> {
        val url = buildResourceUrl(addon.baseUrl(), "subtitles", type, id, extra)
        val body = executeGet(url, timeoutMs)
        val root = parseJsonObject(body)
        val subs = root["subtitles"] as? JsonArray ?: return emptyList()
        return subs.mapNotNull { el ->
            (el as? JsonObject)?.let { parseSubtitle(it, addon.manifest.id) }
        }
    }

    suspend fun fetchAndParseSubtitle(
        subtitle: ExternalSubtitle,
        timeoutMs: Long = defaultTimeoutMs,
    ): SubtitleParseResult {
        val raw = try {
            executeGet(subtitle.url, timeoutMs)
        } catch (e: StremioAddonException) {
            return SubtitleParseResult.UnsupportedGraceful(
                detectedFormat = subtitle.format.name,
                reason = e.errorCode,
            )
        } catch (_: Exception) {
            return SubtitleParseResult.UnsupportedGraceful(
                detectedFormat = subtitle.format.name,
                reason = "subtitle_fetch_error",
            )
        }
        return SubtitleParser.parseExternal(rawContent = raw, hintedFormat = subtitle.format)
    }

    private fun resolveAddonType(
        manifest: AddonManifest,
        resourceName: String,
        requestedType: String,
        id: String,
    ): String? {
        if (manifest.supportsResource(resourceName, requestedType, id)) return requestedType
        val alternate = when (requestedType.trim().lowercase()) {
            "series" -> "show"
            "show" -> "series"
            else -> null
        } ?: return null
        return if (manifest.supportsResource(resourceName, alternate, id)) alternate else null
    }

    suspend fun fetchMetaParallel(
        addons: List<AddonDescriptor>,
        type: String,
        id: String,
        perAddonTimeoutMs: Long = defaultTimeoutMs,
    ): MetaItem? = supervisorScope {
        val eligible = addons.mapNotNull { addon ->
            resolveAddonType(addon.manifest, "meta", type, id)?.let { addon to it }
        }
        val deferred = eligible.map { (addon, addonType) ->
            async(Dispatchers.IO) {
                runCatching { fetchMeta(addon, addonType, id, perAddonTimeoutMs) }.getOrNull()
            }
        }
        deferred.awaitAll().firstOrNull { it != null }
    }

    suspend fun fetchStreamsParallel(
        addons: List<AddonDescriptor>,
        type: String,
        id: String,
        perAddonTimeoutMs: Long = defaultTimeoutMs,
    ): AddonFanOutResult<AddonStream> = supervisorScope {
        val eligible = addons.mapNotNull { addon ->
            resolveAddonType(addon.manifest, "stream", type, id)?.let { addon to it }
        }
        val results = eligible.map { (addon, addonType) ->
            async(Dispatchers.IO) {
                val outcome = try {
                    Result.success(fetchStreams(addon, addonType, id, perAddonTimeoutMs))
                } catch (e: Exception) {
                    Result.failure(e)
                }
                addon to outcome
            }
        }.awaitAll()

        val items = mutableListOf<AddonStream>()
        val failures = mutableListOf<AddonFailure>()
        for ((addon, outcome) in results) {
            if (outcome.isSuccess) {
                items.addAll(outcome.getOrThrow())
            } else {
                failures.add(toAddonFailure(addon.manifest.id, outcome.exceptionOrNull()))
            }
        }
        AddonFanOutResult(items = items, failures = failures)
    }

    suspend fun fetchSubtitlesParallel(
        addons: List<AddonDescriptor>,
        type: String,
        id: String,
        extra: Map<String, String> = emptyMap(),
        perAddonTimeoutMs: Long = defaultTimeoutMs,
    ): AddonFanOutResult<ExternalSubtitle> = supervisorScope {
        val eligible = addons.mapNotNull { addon ->
            resolveAddonType(addon.manifest, "subtitles", type, id)?.let { addon to it }
        }
        val results = eligible.map { (addon, addonType) ->
            async(Dispatchers.IO) {
                val outcome = try {
                    Result.success(fetchSubtitles(addon, addonType, id, extra, perAddonTimeoutMs))
                } catch (e: Exception) {
                    Result.failure(e)
                }
                addon to outcome
            }
        }.awaitAll()

        val items = mutableListOf<ExternalSubtitle>()
        val failures = mutableListOf<AddonFailure>()
        for ((addon, outcome) in results) {
            if (outcome.isSuccess) {
                items.addAll(outcome.getOrThrow())
            } else {
                failures.add(toAddonFailure(addon.manifest.id, outcome.exceptionOrNull()))
            }
        }
        AddonFanOutResult(items = items, failures = failures)
    }

    /**
     * Queries every eligible subtitle addon concurrently and emits each addon's subtitles as soon
     * as it responds, so a slow or failing addon never delays or discards a faster addon's tracks.
     */
    fun fetchSubtitlesIncremental(
        addons: List<AddonDescriptor>,
        type: String,
        id: String,
        extra: Map<String, String> = emptyMap(),
        perAddonTimeoutMs: Long = defaultTimeoutMs,
    ): Flow<List<ExternalSubtitle>> = channelFlow {
        val eligible = addons.mapNotNull { addon ->
            resolveAddonType(addon.manifest, "subtitles", type, id)?.let { addon to it }
        }
        for ((addon, addonType) in eligible) {
            launch(Dispatchers.IO) {
                val items = try {
                    fetchSubtitles(addon, addonType, id, extra, perAddonTimeoutMs)
                } catch (_: Exception) {
                    emptyList()
                }
                if (items.isNotEmpty()) {
                    send(items)
                }
            }
        }
    }

    suspend fun searchCatalogsParallel(
        addons: List<AddonDescriptor>,
        query: String,
        typeFilter: String? = null,
        perAddonTimeoutMs: Long = defaultTimeoutMs,
    ): AddonFanOutResult<MetaPreview> = supervisorScope {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@supervisorScope AddonFanOutResult(emptyList())

        val targets = addons.flatMap { addon ->
            addon.manifest.catalogs
                .filter { catalog ->
                    catalog.supportsSearch() && (typeFilter == null || catalog.type == typeFilter)
                }
                .map { catalog -> addon to catalog }
        }

        val results = targets.map { (addon, catalog) ->
            async(Dispatchers.IO) {
                val outcome = try {
                    Result.success(
                        fetchCatalog(
                            addon = addon,
                            type = catalog.type,
                            catalogId = catalog.id,
                            extra = mapOf("search" to trimmed),
                            timeoutMs = perAddonTimeoutMs,
                        ),
                    )
                } catch (e: Exception) {
                    Result.failure(e)
                }
                addon to outcome
            }
        }.awaitAll()

        val seen = LinkedHashMap<String, MetaPreview>()
        val failures = mutableListOf<AddonFailure>()
        for ((addon, outcome) in results) {
            if (outcome.isSuccess) {
                for (meta in outcome.getOrThrow()) {
                    seen.putIfAbsent("${meta.type}:${meta.id}", meta)
                }
            } else {
                failures.add(toAddonFailure(addon.manifest.id, outcome.exceptionOrNull()))
            }
        }
        AddonFanOutResult(items = seen.values.toList(), failures = failures)
    }

    private fun toAddonFailure(addonId: String, err: Throwable?): AddonFailure {
        val addonEx = err as? StremioAddonException
        val timedOut = addonEx?.timedOut == true || err is InterruptedIOException
        val code = when {
            timedOut -> "timeout"
            addonEx != null -> addonEx.errorCode
            else -> "addon_error"
        }
        return AddonFailure(addonId = addonId, timedOut = timedOut, errorCode = code)
    }

    private suspend fun executeGet(url: String, timeoutMs: Long): String = withContext(Dispatchers.IO) {
        val perCallClient = httpClient.newBuilder()
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .connectTimeout(minOf(timeoutMs, 5_000L), TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build()

        val request = Request.Builder()
            .url(url)
            .get()
            .build()

        val call = perCallClient.newCall(request)
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (!cont.isActive) return
                        val timedOut = e is InterruptedIOException
                        cont.resumeWithException(
                            StremioAddonException(
                                errorCode = if (timedOut) "timeout" else "network_error",
                                timedOut = timedOut,
                                cause = e,
                            ),
                        )
                    }

                    override fun onResponse(call: Call, response: Response) {
                        response.use { res ->
                            if (!cont.isActive) return
                            try {
                                val rawBody = res.body?.string().orEmpty()
                                if (!res.isSuccessful) {
                                    cont.resumeWithException(
                                        StremioAddonException(
                                            errorCode = "http_${res.code}",
                                            httpStatus = res.code,
                                        ),
                                    )
                                } else {
                                    cont.resume(rawBody)
                                }
                            } catch (e: IOException) {
                                val timedOut = e is InterruptedIOException
                                cont.resumeWithException(
                                    StremioAddonException(
                                        errorCode = if (timedOut) "timeout" else "network_error",
                                        timedOut = timedOut,
                                        cause = e,
                                    ),
                                )
                            }
                        }
                    }
                },
            )
        }
    }

    private fun parseJsonObject(body: String): JsonObject =
        try {
            json.parseToJsonElement(body).jsonObject
        } catch (e: Exception) {
            throw StremioAddonException(errorCode = "invalid_json", cause = e)
        }

    internal fun buildResourceUrl(
        baseUrl: String,
        resource: String,
        type: String,
        id: String,
        extra: Map<String, String>,
    ): String {
        val cleanBase = baseUrl.trimEnd('/')
        val encodedType = encodePathSegment(type)
        val encodedId = encodePathSegment(id)
        return if (extra.isEmpty()) {
            "$cleanBase/$resource/$encodedType/$encodedId.json"
        } else {
            val extraSegment = extra.entries.joinToString("&") { (k, v) ->
                "${encodePathSegment(k)}=${encodePathSegment(v)}"
            }
            "$cleanBase/$resource/$encodedType/$encodedId/$extraSegment.json"
        }
    }

    private fun normalizeManifestUrl(transportUrl: String): String {
        val trimmed = transportUrl.trim().trimEnd('/')
        return if (trimmed.endsWith("/manifest.json", ignoreCase = true)) {
            trimmed
        } else {
            "$trimmed/manifest.json"
        }
    }

    private fun encodePathSegment(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name())
            .replace("+", "%20")
            .replace("%3A", ":")

    internal fun parseManifest(obj: JsonObject): AddonManifest {
        val id = obj.str("id").orEmpty()
        val version = obj.str("version") ?: "0.0.1"
        val name = obj.str("name") ?: id
        val types = obj.stringList("types")
        val idPrefixes = (obj["idPrefixes"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }

        val resources = (obj["resources"] as? JsonArray)?.mapNotNull { el ->
            when (el) {
                is JsonPrimitive -> el.contentOrNull?.let { ManifestResource(name = it) }
                is JsonObject -> el.str("name")?.let { resName ->
                    ManifestResource(
                        name = resName,
                        types = (el["types"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull },
                        idPrefixes = (el["idPrefixes"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull },
                    )
                }
                else -> null
            }
        }.orEmpty()

        val catalogs = (obj["catalogs"] as? JsonArray)?.mapNotNull { el ->
            (el as? JsonObject)?.let(::parseManifestCatalog)
        }.orEmpty()

        val hintsObj = obj["behaviorHints"] as? JsonObject
        val behaviorHints = ManifestBehaviorHints(
            adult = hintsObj?.bool("adult") ?: false,
            p2p = hintsObj?.bool("p2p") ?: false,
            configurable = hintsObj?.bool("configurable") ?: false,
            configurationRequired = hintsObj?.bool("configurationRequired") ?: false,
        )

        return AddonManifest(
            id = id,
            version = version,
            name = name,
            description = obj.str("description"),
            logo = obj.str("logo"),
            background = obj.str("background"),
            types = types,
            resources = resources,
            idPrefixes = idPrefixes,
            catalogs = catalogs,
            behaviorHints = behaviorHints,
        )
    }

    private fun parseManifestCatalog(obj: JsonObject): ManifestCatalog? {
        val type = obj.str("type") ?: return null
        val id = obj.str("id") ?: return null
        val explicitExtras = (obj["extra"] as? JsonArray)?.mapNotNull { el ->
            (el as? JsonObject)?.let { extraObj ->
                extraObj.str("name")?.let { extraName ->
                    ManifestCatalogExtra(
                        name = extraName,
                        isRequired = extraObj.bool("isRequired") ?: false,
                        options = extraObj.stringList("options"),
                        optionsLimit = extraObj.int("optionsLimit") ?: 1,
                    )
                }
            }
        }.orEmpty()

        val extras = if (explicitExtras.isNotEmpty()) {
            explicitExtras
        } else {
            val supported = obj.stringList("extraSupported")
            val required = obj.stringList("extraRequired").toSet()
            val genres = obj.stringList("genres")
            supported.map { extraName ->
                ManifestCatalogExtra(
                    name = extraName,
                    isRequired = extraName in required,
                    options = if (extraName == "genre") genres else emptyList(),
                )
            }
        }

        return ManifestCatalog(
            type = type,
            id = id,
            name = obj.str("name"),
            extra = extras,
        )
    }

    private fun parseMetaPreview(obj: JsonObject): MetaPreview? {
        val id = obj.str("id") ?: return null
        val type = obj.str("type") ?: return null
        val name = obj.str("name") ?: id
        return MetaPreview(
            id = id,
            type = type,
            name = name,
            poster = obj.str("poster"),
            posterShape = obj.str("posterShape") ?: "poster",
            background = obj.str("background"),
            logo = obj.str("logo"),
            description = obj.str("description"),
            releaseInfo = obj.strOrNum("releaseInfo"),
            imdbRating = obj.strOrNum("imdbRating"),
            originalLanguage = com.velvet.core.model.tracks.LanguageCodes.normalizeMetadata(obj.str("originalLanguage"))
                ?: com.velvet.core.model.tracks.LanguageCodes.normalizeMetadata(obj.str("language")),
            genres = obj.stringList("genres"),
        )
    }

    private fun parseMetaItem(obj: JsonObject): MetaItem? {
        val id = obj.str("id") ?: return null
        val type = obj.str("type") ?: return null
        val name = obj.str("name") ?: id
        val videos = (obj["videos"] as? JsonArray)?.mapNotNull { el ->
            (el as? JsonObject)?.let { v ->
                v.str("id")?.let { vid ->
                    VideoEpisode(
                        id = vid,
                        title = v.str("title") ?: v.str("name"),
                        season = v.int("season"),
                        episode = v.int("episode") ?: v.int("number"),
                        releasedIso = v.str("released"),
                        thumbnail = v.str("thumbnail"),
                        overview = v.str("overview") ?: v.str("description"),
                    )
                }
            }
        }.orEmpty()

        val hintsObj = obj["behaviorHints"] as? JsonObject
        val behaviorHints = MetaBehaviorHints(
            defaultVideoId = hintsObj?.str("defaultVideoId"),
            hasScheduledVideos = hintsObj?.bool("hasScheduledVideos") ?: false,
        )

        return MetaItem(
            id = id,
            type = type,
            name = name,
            poster = obj.str("poster"),
            posterShape = obj.str("posterShape") ?: "poster",
            background = obj.str("background"),
            logo = obj.str("logo"),
            description = obj.str("description"),
            releaseInfo = obj.strOrNum("releaseInfo"),
            runtime = obj.strOrNum("runtime"),
            releasedIso = obj.str("released"),
            imdbRating = obj.strOrNum("imdbRating"),
            originalLanguage = com.velvet.core.model.tracks.LanguageCodes.normalizeMetadata(obj.str("originalLanguage"))
                ?: com.velvet.core.model.tracks.LanguageCodes.normalizeMetadata(obj.str("language")),
            genres = obj.stringList("genres"),
            cast = obj.stringList("cast"),
            directors = obj.stringList("director"),
            writers = obj.stringList("writer"),
            videos = videos,
            behaviorHints = behaviorHints,
        )
    }

    private fun parseAddonStream(
        obj: JsonObject,
        addon: AddonDescriptor,
        seriesInfo: SeriesInfo?,
    ): AddonStream? {
        val hintsObj = obj["behaviorHints"] as? JsonObject
        val proxyHeadersObj = hintsObj?.get("proxyHeaders") as? JsonObject
        val requestHeadersObj = proxyHeadersObj?.get("request") as? JsonObject
        val requestHeaders = requestHeadersObj?.entries
            ?.mapNotNull { (k, v) -> v.jsonPrimitive.contentOrNull?.let { k to it } }
            ?.toMap()
            .orEmpty()

        val behaviorHints = StreamBehaviorHints(
            notWebReady = hintsObj?.bool("notWebReady") ?: false,
            bingeGroup = hintsObj?.str("bingeGroup"),
            proxyHeadersRequest = requestHeaders,
            filename = hintsObj?.str("filename"),
            videoHash = hintsObj?.str("videoHash"),
            videoSize = hintsObj?.long("videoSize"),
            countryWhitelist = hintsObj?.stringList("countryWhitelist").orEmpty(),
        )

        val rawUrl = obj.str("url")
        val infoHash = obj.str("infoHash")

        val source: StreamSource = when {
            !rawUrl.isNullOrBlank() && (
                rawUrl.startsWith("http://", ignoreCase = true) ||
                    rawUrl.startsWith("https://", ignoreCase = true)
                ) -> {
                StreamSource.DirectHttp(
                    url = rawUrl,
                    requestHeaders = behaviorHints.proxyHeadersRequest,
                    notWebReady = behaviorHints.notWebReady,
                    bingeGroup = behaviorHints.bingeGroup,
                )
            }
            !infoHash.isNullOrBlank() -> {
                val fileIdx = obj.int("fileIdx")?.takeIf { it >= 0 }
                val sources = obj.stringList("sources")
                StreamSource.RemoteTorrent(
                    infoHash = infoHash,
                    fileIdx = fileIdx,
                    sources = sources,
                    seriesInfo = seriesInfo,
                    bingeGroup = behaviorHints.bingeGroup,
                )
            }
            else -> return null
        }

        val inlineSubtitles = (obj["subtitles"] as? JsonArray)?.mapNotNull { el ->
            (el as? JsonObject)?.let { parseSubtitle(it, addon.manifest.id) }
        }.orEmpty()

        return AddonStream(
            addonId = addon.manifest.id,
            addonName = addon.manifest.name,
            name = obj.str("name"),
            description = obj.str("description") ?: obj.str("title"),
            source = source,
            subtitles = inlineSubtitles,
            behaviorHints = behaviorHints,
        )
    }

    private fun parseSubtitle(obj: JsonObject, addonId: String): ExternalSubtitle? {
        val url = obj.str("url") ?: return null
        val id = obj.str("id") ?: TelemetryRedactor.hashToken(url)
        val lang = obj.str("lang") ?: "und"
        val declared = SubtitleFormat.fromDeclaredFormat(obj.str("mimeType") ?: obj.str("format"))
        val format = if (declared != SubtitleFormat.UNSUPPORTED) {
            declared
        } else {
            SubtitleFormat.fromUrlOrExtension(url)
        }
        return ExternalSubtitle(
            id = id,
            lang = lang,
            url = url,
            label = obj.str("label"),
            addonId = addonId,
            format = format,
        )
    }

    /**
     * Parses episode/season info from Stremio video IDs:
     * - `tt<imdb>:<season>:<episode>` -> `SeriesInfo(season, episode)`
     * - `tmdb:<id>:<season>:<episode>` or `tvdb:<id>:<season>:<episode>` -> `SeriesInfo(season, episode)`
     * - `kitsu:<animeId>:<episode>` / `mal:<animeId>:<episode>` / `anidb:<animeId>:<episode>` ->
     *   `SeriesInfo(season = null, episode = episode)` (never treats `<animeId>` as a season number!)
     * - All other shapes (movies, bare series ids) -> `null`.
     */
    internal fun parseSeriesInfoFromVideoId(videoId: String): SeriesInfo? {
        val parts = videoId.trim().split(':')
        if (parts.size < 3) return null
        val prefix = parts[0].lowercase()
        return when {
            prefix in ANIME_ABSOLUTE_ID_PREFIXES -> {
                if (parts.size == 3) {
                    val episode = parts[2].toIntOrNull()?.takeIf { it >= 0 } ?: return null
                    SeriesInfo(season = null, episode = episode)
                } else {
                    val season = parts[parts.size - 2].toIntOrNull()?.takeIf { it >= 0 } ?: return null
                    val episode = parts[parts.size - 1].toIntOrNull()?.takeIf { it >= 0 } ?: return null
                    SeriesInfo(season = season, episode = episode)
                }
            }
            prefix in PREFIXED_SEASON_EPISODE_IDS -> {
                if (parts.size < 4) return null
                val season = parts[2].toIntOrNull()?.takeIf { it >= 0 } ?: return null
                val episode = parts[3].toIntOrNull()?.takeIf { it >= 0 } ?: return null
                SeriesInfo(season = season, episode = episode)
            }
            parts.size == 3 -> {
                val season = parts[1].toIntOrNull()?.takeIf { it >= 0 } ?: return null
                val episode = parts[2].toIntOrNull()?.takeIf { it >= 0 } ?: return null
                SeriesInfo(season = season, episode = episode)
            }
            else -> null
        }
    }

    companion object {
        const val DEFAULT_ADDON_TIMEOUT_MS = 8_000L
        private val ANIME_ABSOLUTE_ID_PREFIXES = setOf("kitsu", "mal", "anidb", "anilist")
        private val PREFIXED_SEASON_EPISODE_IDS = setOf("tmdb", "tvdb", "trakt")

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }
}

internal fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

internal fun JsonObject.strOrNum(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

internal fun JsonObject.bool(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.booleanOrNull

internal fun JsonObject.int(key: String): Int? =
    (this[key] as? JsonPrimitive)?.intOrNull

internal fun JsonObject.long(key: String): Long? =
    (this[key] as? JsonPrimitive)?.longOrNull

internal fun JsonObject.stringList(key: String): List<String> =
    (this[key] as? JsonArray)?.mapNotNull { el ->
        (el as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    }.orEmpty()
