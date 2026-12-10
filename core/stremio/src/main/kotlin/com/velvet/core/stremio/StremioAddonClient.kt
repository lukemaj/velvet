package com.velvet.core.stremio

import com.velvet.core.model.*
import com.velvet.core.model.tracks.LanguageCodes
import java.io.IOException
import java.io.InterruptedIOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request

data class AddonFailure(val addonId: String, val timedOut: Boolean, val errorCode: String)
data class AddonFanOutResult<T>(val items: List<T>, val failures: List<AddonFailure> = emptyList())
class StremioAddonException(val errorCode: String, val httpStatus: Int? = null, val timedOut: Boolean = false, cause: Throwable? = null) : IOException(errorCode, cause)

/**
 * Pure Kotlin Stremio Addon Protocol client supporting parallel manifest, catalog, meta,
 * stream, and subtitles requests with per-addon timeouts and full `behaviorHints` parsing.
 */
class StremioAddonClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val json: Json = SharedJson,
    private val defaultTimeoutMs: Long = DEFAULT_ADDON_TIMEOUT_MS,
) {
    suspend fun fetchManifest(transportUrl: String, timeoutMs: Long = defaultTimeoutMs): AddonManifest {
        val trimmed = transportUrl.trim().trimEnd('/')
        val url = if (trimmed.endsWith("/manifest.json", ignoreCase = true)) trimmed else "$trimmed/manifest.json"
        return parseManifest(getJsonObject(url, timeoutMs))
    }

    suspend fun fetchCatalog(
        addon: AddonDescriptor,
        type: String,
        catalogId: String,
        extra: Map<String, String> = emptyMap(),
        timeoutMs: Long = defaultTimeoutMs,
        clockMs: () -> Long = System::currentTimeMillis,
        onFetched: ((fetchedAtMs: Long, fetchSeq: Long) -> Unit)? = null,
    ): List<MetaPreview> {
        val sourceKey = MetaPreview.catalogSourceKey(addon.manifest.id, addon.transportUrl, type, catalogId)
        val obj = getJsonObject(buildResourceUrl(addon.baseUrl(), "catalog", type, catalogId, extra), timeoutMs)
        val fetchedAtMs = clockMs()
        val fetchSeq = CatalogLanguageEvidence.nextFetchSeq()
        val fetchEpoch = CatalogLanguageEvidence.currentProcessEpoch()
        onFetched?.invoke(fetchedAtMs, fetchSeq)
        return obj.arr("metas")?.mapNotNull { (it as? JsonObject)?.let { item -> parseMetaPreview(item, sourceKey, fetchedAtMs, fetchSeq, fetchEpoch) } }.orEmpty()
    }

    suspend fun fetchMeta(
        addon: AddonDescriptor,
        type: String,
        id: String,
        timeoutMs: Long = defaultTimeoutMs,
    ): MetaItem? {
        val body = executeGet(buildResourceUrl(addon.baseUrl(), "meta", type, id, emptyMap()), timeoutMs)
        if (body.isBlank()) return null
        return json.parseObjectOrThrow(body) { StremioAddonException("invalid_json", cause = it) }
            .obj("meta")?.let(::parseMetaItem)
    }

    suspend fun fetchStreams(
        addon: AddonDescriptor,
        type: String,
        id: String,
        timeoutMs: Long = defaultTimeoutMs,
    ): List<AddonStream> {
        val seriesInfo = parseSeriesInfoFromVideoId(id)
        return getJsonObject(buildResourceUrl(addon.baseUrl(), "stream", type, id, emptyMap()), timeoutMs)
            .arr("streams")?.mapNotNull { (it as? JsonObject)?.let { s -> parseAddonStream(s, addon, seriesInfo) } }.orEmpty()
    }

    suspend fun fetchSubtitles(
        addon: AddonDescriptor,
        type: String,
        id: String,
        extra: Map<String, String> = emptyMap(),
        timeoutMs: Long = defaultTimeoutMs,
    ): List<ExternalSubtitle> =
        getJsonObject(buildResourceUrl(addon.baseUrl(), "subtitles", type, id, extra), timeoutMs)
            .arr("subtitles")?.mapNotNull { (it as? JsonObject)?.let { s -> parseSubtitle(s, addon.manifest.id) } }.orEmpty()

    suspend fun fetchAndParseSubtitle(
        subtitle: ExternalSubtitle,
        timeoutMs: Long = defaultTimeoutMs,
    ): SubtitleParseResult {
        val raw = try {
            executeGet(subtitle.url, timeoutMs)
        } catch (e: StremioAddonException) {
            return SubtitleParseResult.UnsupportedGraceful(subtitle.format.name, e.errorCode)
        } catch (_: Exception) {
            return SubtitleParseResult.UnsupportedGraceful(subtitle.format.name, "subtitle_fetch_error")
        }
        return SubtitleParser.parseExternal(rawContent = raw, hintedFormat = subtitle.format)
    }

    private fun resolveAddonType(manifest: AddonManifest, resource: String, type: String, id: String): String? {
        if (manifest.supportsResource(resource, type, id)) return type
        val alt = when (type.trim().lowercase()) {
            "series" -> "show"
            "show" -> "series"
            else -> return null
        }
        return if (manifest.supportsResource(resource, alt, id)) alt else null
    }

    private fun eligibleFor(addons: List<AddonDescriptor>, resource: String, type: String, id: String) =
        addons.mapNotNull { addon -> resolveAddonType(addon.manifest, resource, type, id)?.let { addon to it } }

    /**
     * Queries eligible meta addons concurrently and returns the first non-null [MetaItem] in addon
     * priority order, merging language/country evidence from any already-completed lower-priority
     * response with the same id and normalized media type. When [lateScope] and [onLateMeta] are
     * provided and the initial hit has no explicit original language, slower lower-priority addon
     * responses continue on [lateScope] without delaying return and invoke [onLateMeta] if they
     * add explicit language or change country evidence; otherwise slower requests cancel immediately.
     */
    suspend fun fetchMetaParallel(
        addons: List<AddonDescriptor>,
        type: String,
        id: String,
        perAddonTimeoutMs: Long = defaultTimeoutMs,
        lateScope: CoroutineScope? = null,
        onLateStart: (() -> Unit)? = null,
        onLateMeta: (suspend (MetaItem) -> Unit)? = null,
        onLateComplete: (suspend (allPersisted: Boolean) -> Unit)? = null,
    ): MetaItem? {
        val eligible = eligibleFor(addons, "meta", type, id)
        if (eligible.isEmpty()) return null
        if (lateScope == null || onLateMeta == null) {
            return supervisorScope {
                runMetaParallel(
                    this, eligible, type, id, perAddonTimeoutMs,
                    lateScope = null, onLateStart = null, onLateMeta = null, onLateComplete = null,
                )
            }
        }
        return runMetaParallel(
            lateScope, eligible, type, id, perAddonTimeoutMs,
            lateScope = lateScope, onLateStart = onLateStart, onLateMeta = onLateMeta, onLateComplete = onLateComplete,
        )
    }

    private sealed interface MetaFetchOutcome {
        data class Hit(val item: MetaItem) : MetaFetchOutcome
        data object Absent : MetaFetchOutcome
        data object TransientFailure : MetaFetchOutcome
    }

    private suspend fun runMetaParallel(
        launchScope: CoroutineScope,
        eligible: List<Pair<AddonDescriptor, String>>,
        requestedType: String,
        id: String,
        perAddonTimeoutMs: Long,
        lateScope: CoroutineScope?,
        onLateStart: (() -> Unit)?,
        onLateMeta: (suspend (MetaItem) -> Unit)?,
        onLateComplete: (suspend (allPersisted: Boolean) -> Unit)?,
    ): MetaItem? {
        val jobs = eligible.map { (addon, addonType) ->
            launchScope.async(Dispatchers.IO) {
                try {
                    val item = fetchMeta(addon, addonType, id, perAddonTimeoutMs)
                        ?.takeIf { matchesRequestedMeta(requestedType, id, it) }
                    if (item != null) MetaFetchOutcome.Hit(item) else MetaFetchOutcome.Absent
                } catch (e: CancellationException) {
                    throw e
                } catch (e: StremioAddonException) {
                    val status = e.httpStatus
                    val transient = e.timedOut || status == null || status == 408 || status == 429 || status >= 500
                    if (transient) MetaFetchOutcome.TransientFailure else MetaFetchOutcome.Absent
                } catch (_: Throwable) {
                    MetaFetchOutcome.TransientFailure
                }
            }
        }
        var handedOff = false
        var anyTransientFailure = false
        try {
            for (i in jobs.indices) {
                val outcome = jobs[i].await()
                if (outcome is MetaFetchOutcome.TransientFailure) {
                    anyTransientFailure = true
                    continue
                }
                if (outcome is MetaFetchOutcome.Hit) {
                    var merged: MetaItem = outcome.item
                    val pending = mutableListOf<Deferred<MetaFetchOutcome>>()
                    for (j in i + 1 until jobs.size) {
                        if (jobs[j].isCompleted && !jobs[j].isCancelled) {
                            @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
                            when (val other = runCatching { jobs[j].getCompleted() }.getOrNull()) {
                                is MetaFetchOutcome.Hit -> if (matchesSameMeta(merged, other.item)) {
                                    merged = merged.mergeLanguageMetadata(other.item)
                                }
                                is MetaFetchOutcome.TransientFailure -> anyTransientFailure = true
                                MetaFetchOutcome.Absent, null -> Unit
                            }
                        } else if (lateScope != null && onLateMeta != null && merged.originalLanguage == null) {
                            pending.add(jobs[j])
                        } else {
                            jobs[j].cancel()
                        }
                    }
                    if (lateScope != null && onLateMeta != null && merged.originalLanguage == null && (pending.isNotEmpty() || anyTransientFailure)) {
                        handedOff = true
                        onLateStart?.invoke()
                        val baseline = merged
                        val mergeMutex = Mutex()
                        var latest = baseline
                        val anyPersistFailed = java.util.concurrent.atomic.AtomicBoolean(false)
                        val anyLateTransient = java.util.concurrent.atomic.AtomicBoolean(anyTransientFailure)
                        lateScope.launch(Dispatchers.IO) {
                            val watchers = pending.map { job ->
                                launch {
                                    val otherOutcome = try {
                                        job.await()
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Throwable) {
                                        MetaFetchOutcome.TransientFailure
                                    }
                                    if (otherOutcome is MetaFetchOutcome.TransientFailure) {
                                        anyLateTransient.set(true)
                                        return@launch
                                    }
                                    val other = (otherOutcome as? MetaFetchOutcome.Hit)?.item ?: return@launch
                                    if (!matchesSameMeta(baseline, other)) return@launch
                                    val updated = mergeMutex.withLock {
                                        if (latest.originalLanguage != null && !anyPersistFailed.get()) return@withLock null
                                        val next = latest.mergeLanguageMetadata(other)
                                        if (next == latest) null else {
                                            latest = next
                                            next
                                        }
                                    }
                                    if (updated != null) {
                                        val persisted = try {
                                            onLateMeta(updated)
                                            true
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (_: Throwable) {
                                            anyPersistFailed.set(true)
                                            false
                                        }
                                        if (persisted && updated.originalLanguage != null) {
                                            pending.forEach { it.cancel() }
                                        }
                                    }
                                }
                            }
                            watchers.joinAll()
                            val hasExplicit = mergeMutex.withLock { latest.originalLanguage != null }
                            val completedCleanly = !anyPersistFailed.get() && (hasExplicit || !anyLateTransient.get())
                            try {
                                onLateComplete?.invoke(completedCleanly)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Throwable) {
                            }
                        }
                    } else {
                        pending.forEach { it.cancel() }
                    }
                    return merged
                }
            }
            return null
        } finally {
            if (!handedOff) jobs.forEach { it.cancel() }
        }
    }

    private fun matchesRequestedMeta(requestedType: String, requestedId: String, candidate: MetaItem): Boolean =
        candidate.id == requestedId && WatchlistKey.normalizeType(candidate.type) == WatchlistKey.normalizeType(requestedType)

    private fun matchesSameMeta(primary: MetaItem, other: MetaItem): Boolean =
        other.id == primary.id && WatchlistKey.normalizeType(other.type) == WatchlistKey.normalizeType(primary.type)

    suspend fun fetchStreamsParallel(
        addons: List<AddonDescriptor>,
        type: String,
        id: String,
        perAddonTimeoutMs: Long = defaultTimeoutMs,
    ): AddonFanOutResult<AddonStream> = fanOut(eligibleFor(addons, "stream", type, id)) { (addon, addonType) ->
        addon.manifest.id to fetchStreams(addon, addonType, id, perAddonTimeoutMs)
    }

    suspend fun fetchSubtitlesParallel(
        addons: List<AddonDescriptor>,
        type: String,
        id: String,
        extra: Map<String, String> = emptyMap(),
        perAddonTimeoutMs: Long = defaultTimeoutMs,
    ): AddonFanOutResult<ExternalSubtitle> = fanOut(eligibleFor(addons, "subtitles", type, id)) { (addon, addonType) ->
        addon.manifest.id to fetchSubtitles(addon, addonType, id, extra, perAddonTimeoutMs)
    }

    fun fetchSubtitlesIncremental(
        addons: List<AddonDescriptor>,
        type: String,
        id: String,
        extra: Map<String, String> = emptyMap(),
        perAddonTimeoutMs: Long = defaultTimeoutMs,
    ): Flow<List<ExternalSubtitle>> = channelFlow {
        for ((addon, addonType) in eligibleFor(addons, "subtitles", type, id)) {
            launch(Dispatchers.IO) {
                val items = try {
                    fetchSubtitles(addon, addonType, id, extra, perAddonTimeoutMs)
                } catch (_: Exception) {
                    emptyList()
                }
                if (items.isNotEmpty()) send(items)
            }
        }
    }

    /**
     * Searches every catalog that supports search at once. Each time a catalog answers, emits everything
     * found so far in the order the catalogs are installed, without duplicates, so a slow or timed-out
     * addon never holds back the others and the final order does not depend on which answered first.
     */
    fun searchCatalogsIncremental(
        addons: List<AddonDescriptor>,
        query: String,
        typeFilter: String? = null,
        perAddonTimeoutMs: Long = defaultTimeoutMs,
        clockMs: () -> Long = System::currentTimeMillis,
    ): Flow<List<MetaPreview>> = channelFlow {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@channelFlow
        val targets = addons.flatMap { addon ->
            addon.manifest.catalogs.filter { it.supportsSearch() && (typeFilter == null || it.type == typeFilter) }.map { addon to it }
        }
        val answered = arrayOfNulls<List<MetaPreview>>(targets.size)
        val lock = kotlinx.coroutines.sync.Mutex()
        targets.forEachIndexed { position, (addon, catalog) ->
            launch(Dispatchers.IO) {
                val items = try {
                    fetchCatalog(addon, catalog.type, catalog.id, mapOf("search" to trimmed), perAddonTimeoutMs, clockMs = clockMs)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
                if (items.isEmpty()) return@launch
                // Under one lock so snapshots go out in the order they were built: the last one is the fullest.
                lock.lock()
                try {
                    answered[position] = items
                    val seen = LinkedHashMap<String, MetaPreview>()
                    for (batch in answered) {
                        batch?.forEach { item ->
                            val key = "${item.type}:${item.id}"
                            seen[key] = seen[key]?.mergeLanguageMetadata(item) ?: item
                        }
                    }
                    send(seen.values.toList())
                } finally {
                    lock.unlock()
                }
            }
        }
    }

    suspend fun searchCatalogsParallel(
        addons: List<AddonDescriptor>,
        query: String,
        typeFilter: String? = null,
        perAddonTimeoutMs: Long = defaultTimeoutMs,
        clockMs: () -> Long = System::currentTimeMillis,
    ): AddonFanOutResult<MetaPreview> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return AddonFanOutResult(emptyList())
        val targets = addons.flatMap { addon ->
            addon.manifest.catalogs
                .filter { it.supportsSearch() && (typeFilter == null || it.type == typeFilter) }
                .map { addon to it }
        }
        val raw = fanOut(targets) { (addon, catalog) ->
            addon.manifest.id to fetchCatalog(addon, catalog.type, catalog.id, mapOf("search" to trimmed), perAddonTimeoutMs, clockMs = clockMs)
        }
        val seen = LinkedHashMap<String, MetaPreview>(raw.items.size)
        for (meta in raw.items) {
            val key = "${meta.type}:${meta.id}"
            seen[key] = seen[key]?.mergeLanguageMetadata(meta) ?: meta
        }
        return AddonFanOutResult(items = seen.values.toList(), failures = raw.failures)
    }

    private suspend fun <K, T> fanOut(
        targets: List<K>,
        addonIdOf: (K) -> String = { (it as Pair<*, *>).let { p -> (p.first as AddonDescriptor).manifest.id } },
        fetch: suspend (K) -> Pair<String, List<T>>,
    ): AddonFanOutResult<T> = supervisorScope {
        val results = targets.map { target ->
            async(Dispatchers.IO) {
                val id = addonIdOf(target)
                try {
                    id to Result.success(fetch(target).second)
                } catch (e: Exception) {
                    id to Result.failure(e)
                }
            }
        }.awaitAll()
        val items = mutableListOf<T>()
        val failures = mutableListOf<AddonFailure>()
        for ((addonId, outcome) in results) {
            if (outcome.isSuccess) items.addAll(outcome.getOrThrow())
            else failures.add(toAddonFailure(addonId, outcome.exceptionOrNull()))
        }
        AddonFanOutResult(items = items, failures = failures)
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

    private suspend fun getJsonObject(url: String, timeoutMs: Long): JsonObject =
        json.parseObjectOrThrow(executeGet(url, timeoutMs)) { StremioAddonException("invalid_json", cause = it) }

    private suspend fun executeGet(url: String, timeoutMs: Long): String {
        val perCallClient = httpClient.newBuilder()
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .connectTimeout(minOf(timeoutMs, 5_000L), TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build()
        val resp = perCallClient.executeText(Request.Builder().url(url).get().build()) { e ->
            val timedOut = e is InterruptedIOException
            StremioAddonException(if (timedOut) "timeout" else "network_error", timedOut = timedOut, cause = e)
        }
        if (!resp.isSuccessful) throw StremioAddonException("http_${resp.code}", httpStatus = resp.code)
        return resp.body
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
            val extraSeg = extra.entries.joinToString("&") { (k, v) -> "${encodePathSegment(k)}=${encodePathSegment(v)}" }
            "$cleanBase/$resource/$encodedType/$encodedId/$extraSeg.json"
        }
    }

    private fun encodePathSegment(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20").replace("%3A", ":")

    internal fun parseManifest(obj: JsonObject): AddonManifest {
        val id = obj.str("id").orEmpty()
        val resources = obj.arr("resources")?.mapNotNull { el ->
            when (el) {
                is JsonPrimitive -> el.contentOrNull?.let { ManifestResource(name = it) }
                is JsonObject -> el.str("name")?.let { resName ->
                    ManifestResource(
                        name = resName,
                        types = el.arr("types")?.mapNotNull { it.jsonPrimitive.contentOrNull },
                        idPrefixes = el.arr("idPrefixes")?.mapNotNull { it.jsonPrimitive.contentOrNull },
                    )
                }
                else -> null
            }
        }.orEmpty()
        val hints = obj.obj("behaviorHints")
        return AddonManifest(
            id = id,
            version = obj.str("version") ?: "0.0.1",
            name = obj.str("name") ?: id,
            description = obj.str("description"),
            logo = obj.str("logo"),
            background = obj.str("background"),
            types = obj.stringList("types"),
            resources = resources,
            idPrefixes = obj.arr("idPrefixes")?.mapNotNull { it.jsonPrimitive.contentOrNull },
            catalogs = obj.arr("catalogs")?.mapNotNull { (it as? JsonObject)?.let(::parseManifestCatalog) }.orEmpty(),
            behaviorHints = ManifestBehaviorHints(
                adult = hints?.bool("adult") ?: false,
                p2p = hints?.bool("p2p") ?: false,
                configurable = hints?.bool("configurable") ?: false,
                configurationRequired = hints?.bool("configurationRequired") ?: false,
            ),
        )
    }

    private fun parseManifestCatalog(obj: JsonObject): ManifestCatalog? {
        val type = obj.str("type") ?: return null
        val id = obj.str("id") ?: return null
        val explicitExtras = obj.arr("extra")?.mapNotNull { el ->
            (el as? JsonObject)?.let { e ->
                e.str("name")?.let { name ->
                    ManifestCatalogExtra(name, e.bool("isRequired") ?: false, e.stringList("options"), e.int("optionsLimit") ?: 1)
                }
            }
        }.orEmpty()
        val extras = explicitExtras.ifEmpty {
            val required = obj.stringList("extraRequired").toSet()
            val genres = obj.stringList("genres")
            obj.stringList("extraSupported").map { name ->
                ManifestCatalogExtra(name, name in required, if (name == "genre") genres else emptyList())
            }
        }
        return ManifestCatalog(type = type, id = id, name = obj.str("name"), extra = extras)
    }

    private fun parseMetaPreview(obj: JsonObject, sourceKey: String, fetchedAtMs: Long, fetchSeq: Long, fetchEpoch: Long): MetaPreview? {
        val id = obj.str("id") ?: return null
        val type = obj.str("type") ?: return null
        val explicitLang = obj.explicitOriginalLanguage()
        val countries = countryValues(obj["country"]) + countryValues(obj["countries"])
        val countryLanguage = LanguageCodes.languageFromCountries(countries)
        val countryPresent = LanguageCodes.hasCountryMetadata(countries)
        return MetaPreview(
            id = id, type = type, name = obj.str("name") ?: id, poster = obj.str("poster"),
            posterShape = obj.str("posterShape") ?: "poster", background = obj.str("background"),
            logo = obj.str("logo"), description = obj.str("description"),
            releaseInfo = obj.strOrNum("releaseInfo"), imdbRating = obj.strOrNum("imdbRating"),
            originalLanguage = explicitLang,
            genres = obj.stringList("genres"),
            countryLanguage = countryLanguage,
            countryMetadataPresent = countryPresent,
            languageSources = mapOf(
                sourceKey to CatalogLanguageEvidence(
                    originalLanguage = explicitLang,
                    countryMetadataPresent = countryPresent,
                    countryLanguage = countryLanguage,
                    fetchedAtMs = fetchedAtMs,
                    fromCache = false,
                    fetchSeq = fetchSeq,
                    fetchEpoch = fetchEpoch,
                ),
            ),
        )
    }

    private fun parseMetaItem(obj: JsonObject): MetaItem? {
        val id = obj.str("id") ?: return null
        val type = obj.str("type") ?: return null
        val videos = obj.arr("videos")?.mapNotNull { el ->
            (el as? JsonObject)?.let { v ->
                v.str("id")?.let { vid ->
                    VideoEpisode(vid, v.str("title") ?: v.str("name"), v.int("season"), v.int("episode") ?: v.int("number"), v.str("released"), v.str("thumbnail"), v.str("overview") ?: v.str("description"))
                }
            }
        }.orEmpty()
        val hints = obj.obj("behaviorHints")
        val countries = countryValues(obj["country"]) + countryValues(obj["countries"])
        return MetaItem(
            id = id, type = type, name = obj.str("name") ?: id, poster = obj.str("poster"),
            posterShape = obj.str("posterShape") ?: "poster", background = obj.str("background"),
            logo = obj.str("logo"), description = obj.str("description"),
            releaseInfo = obj.strOrNum("releaseInfo"), runtime = obj.strOrNum("runtime"),
            releasedIso = obj.str("released"), imdbRating = obj.strOrNum("imdbRating"),
            originalLanguage = obj.explicitOriginalLanguage(),
            genres = obj.stringList("genres"), cast = obj.stringList("cast").ifEmpty { linkNames(obj, "Cast") },
            directors = obj.stringList("director"), writers = obj.stringList("writer"), videos = videos,
            behaviorHints = MetaBehaviorHints(hints?.str("defaultVideoId"), hints?.bool("hasScheduledVideos") ?: false),
            countryLanguage = LanguageCodes.languageFromCountries(countries),
            countryMetadataPresent = LanguageCodes.hasCountryMetadata(countries),
        )
    }

    private fun JsonObject.explicitOriginalLanguage(): String? =
        LanguageCodes.normalizeMetadata(str("originalLanguage")) ?: LanguageCodes.normalizeMetadata(str("language"))

    private fun countryValues(el: JsonElement?): List<String> = when (el) {
        is JsonPrimitive -> el.contentOrNull?.takeIf { it.isNotBlank() }?.let(::listOf).orEmpty()
        is JsonArray -> el.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() } }
        else -> emptyList()
    }

    /** Names from the meta's `links` of [category] (Stremio's newer form of the `cast` list). */
    private fun linkNames(obj: JsonObject, category: String): List<String> =
        obj.arr("links").orEmpty().mapNotNull { el ->
            (el as? JsonObject)?.takeIf { it.str("category").equals(category, ignoreCase = true) }?.str("name")?.trim()
        }.distinct()

    private fun parseAddonStream(obj: JsonObject, addon: AddonDescriptor, seriesInfo: SeriesInfo?): AddonStream? {
        val hintsObj = obj.obj("behaviorHints")
        val requestHeaders = hintsObj?.obj("proxyHeaders")?.obj("request")?.entries
            ?.mapNotNull { (k, v) -> v.jsonPrimitive.contentOrNull?.let { k to it } }?.toMap().orEmpty()
        val hints = StreamBehaviorHints(
            hintsObj?.bool("notWebReady") ?: false, hintsObj?.str("bingeGroup"), requestHeaders,
            hintsObj?.str("filename"), hintsObj?.str("videoHash"), hintsObj?.long("videoSize"),
            hintsObj?.stringList("countryWhitelist").orEmpty(),
        )
        val rawUrl = obj.str("url")
        val infoHash = obj.str("infoHash")
        val source: StreamSource = when {
            !rawUrl.isNullOrBlank() && (rawUrl.startsWith("http://", true) || rawUrl.startsWith("https://", true)) ->
                StreamSource.DirectHttp(rawUrl, hints.proxyHeadersRequest, hints.notWebReady, hints.bingeGroup)
            !infoHash.isNullOrBlank() ->
                StreamSource.RemoteTorrent(infoHash, obj.int("fileIdx")?.takeIf { it >= 0 }, obj.stringList("sources"), seriesInfo, hints.bingeGroup)
            else -> return null
        }
        val inlineSubs = obj.arr("subtitles")?.mapNotNull { (it as? JsonObject)?.let { s -> parseSubtitle(s, addon.manifest.id) } }.orEmpty()
        return AddonStream(addon.manifest.id, addon.manifest.name, obj.str("name"), obj.str("description") ?: obj.str("title"), source, inlineSubs, hints)
    }

    private fun parseSubtitle(obj: JsonObject, addonId: String): ExternalSubtitle? {
        val url = obj.str("url") ?: return null
        val declared = SubtitleFormat.fromDeclaredFormat(obj.str("mimeType") ?: obj.str("format"))
        val format = if (declared != SubtitleFormat.UNSUPPORTED) declared else SubtitleFormat.fromUrlOrExtension(url)
        return ExternalSubtitle(obj.str("id") ?: TelemetryRedactor.hashToken(url), obj.str("lang") ?: "und", url, obj.str("label"), addonId, format)
    }

    internal fun parseSeriesInfoFromVideoId(videoId: String): SeriesInfo? {
        val parts = videoId.trim().split(':')
        if (parts.size < 3) return null
        val prefix = parts[0].lowercase()
        fun num(i: Int) = parts[i].toIntOrNull()?.takeIf { it >= 0 }
        fun pair(si: Int, ei: Int) = num(si)?.let { s -> num(ei)?.let { e -> SeriesInfo(s, e) } }
        return when {
            prefix in ANIME_ABSOLUTE_ID_PREFIXES -> if (parts.size == 3) num(2)?.let { SeriesInfo(null, it) } else pair(parts.size - 2, parts.size - 1)
            prefix in PREFIXED_SEASON_EPISODE_IDS -> if (parts.size < 4) null else pair(2, 3)
            parts.size == 3 -> pair(1, 2)
            else -> null
        }
    }

    companion object {
        const val DEFAULT_ADDON_TIMEOUT_MS = 8_000L
        private val ANIME_ABSOLUTE_ID_PREFIXES = setOf("kitsu", "mal", "anidb", "anilist")
        private val PREFIXED_SEASON_EPISODE_IDS = setOf("tmdb", "tvdb", "trakt")

        fun defaultHttpClient(): OkHttpClient = defaultStremioHttpClient(retryOnConnectionFailure = true)
    }
}
