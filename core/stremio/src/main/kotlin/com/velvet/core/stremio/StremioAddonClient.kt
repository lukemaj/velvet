package com.velvet.core.stremio

import com.velvet.core.model.*
import com.velvet.core.model.tracks.LanguageCodes
import java.io.IOException
import java.io.InterruptedIOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request

data class AddonFailure(val addonId: String, val timedOut: Boolean, val errorCode: String)
data class AddonFanOutResult<T>(val items: List<T>, val failures: List<AddonFailure> = emptyList())

/** Everything the stream addons have answered so far, in installed-addon order. The last batch of a lookup is [complete]. */
data class AddonStreamBatch(val result: AddonFanOutResult<AddonStream>, val complete: Boolean)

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
     * response with the same id and normalized media type. Once any addon has a hit, addons of higher
     * priority get at most [priorityGraceMs] more before the best hit so far is returned.
     *
     * When [lateScope] and [onLateMeta] are provided, slower addons that can still improve the hit
     * continue on [lateScope] without delaying return: every higher-priority addon, and lower-priority
     * ones while the hit has no explicit original language. [onLateMeta] gets the improved item, with
     * `replacesContent` true when a higher-priority addon supplied it and false when only language or
     * country evidence changed. All other slower requests cancel immediately.
     */
    suspend fun fetchMetaParallel(
        addons: List<AddonDescriptor>,
        type: String,
        id: String,
        perAddonTimeoutMs: Long = defaultTimeoutMs,
        priorityGraceMs: Long = DEFAULT_PRIORITY_GRACE_MS,
        lateScope: CoroutineScope? = null,
        onLateStart: (() -> Unit)? = null,
        onLateMeta: (suspend (item: MetaItem, replacesContent: Boolean) -> Unit)? = null,
        onLateComplete: (suspend (allPersisted: Boolean) -> Unit)? = null,
    ): MetaItem? {
        val eligible = eligibleFor(addons, "meta", type, id)
        if (eligible.isEmpty()) return null
        if (lateScope == null || onLateMeta == null) {
            return supervisorScope {
                runMetaParallel(
                    this, eligible, type, id, perAddonTimeoutMs, priorityGraceMs,
                    lateScope = null, onLateStart = null, onLateMeta = null, onLateComplete = null,
                )
            }
        }
        return runMetaParallel(
            lateScope, eligible, type, id, perAddonTimeoutMs, priorityGraceMs,
            lateScope = lateScope, onLateStart = onLateStart, onLateMeta = onLateMeta, onLateComplete = onLateComplete,
        )
    }

    private sealed interface MetaFetchOutcome {
        data class Hit(val item: MetaItem) : MetaFetchOutcome
        data object Absent : MetaFetchOutcome
        data object TransientFailure : MetaFetchOutcome
    }

    /**
     * Index of the first hit in priority order, or null when no addon has the title. From the first hit
     * on, addons ahead of it get at most [graceMs]; then the best hit that has arrived wins.
     */
    private suspend fun CoroutineScope.awaitBestHit(jobs: List<Deferred<MetaFetchOutcome>>, graceMs: Long): Int? {
        var grace: Job? = null
        try {
            while (true) {
                val graceOver = grace?.isCompleted == true
                val open = jobs.filterNot { it.isCompleted }
                val hit = jobs.indices.firstOrNull { jobs[it] !in open && jobs[it].await() is MetaFetchOutcome.Hit }
                if (hit != null) {
                    if (graceOver || jobs.subList(0, hit).none { it in open }) return hit
                    // Wall-clock time, like the requests it bounds.
                    if (grace == null) grace = launch(Dispatchers.IO) { delay(graceMs) }
                } else if (open.isEmpty()) {
                    return null
                }
                select<Unit> {
                    open.forEach { it.onJoin { } }
                    grace?.onJoin { }
                }
            }
        } finally {
            grace?.cancel()
        }
    }

    private suspend fun runMetaParallel(
        launchScope: CoroutineScope,
        eligible: List<Pair<AddonDescriptor, String>>,
        requestedType: String,
        id: String,
        perAddonTimeoutMs: Long,
        priorityGraceMs: Long,
        lateScope: CoroutineScope?,
        onLateStart: (() -> Unit)?,
        onLateMeta: (suspend (item: MetaItem, replacesContent: Boolean) -> Unit)?,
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
        try {
            val winner = coroutineScope { awaitBestHit(jobs, priorityGraceMs) } ?: return null
            var merged = (jobs[winner].await() as MetaFetchOutcome.Hit).item
            var anyTransientFailure = false
            val open = mutableListOf<Int>()
            for (j in jobs.indices) {
                if (j == winner) continue
                if (!jobs[j].isCompleted) { open += j; continue }
                when (val other = jobs[j].await()) {
                    // A higher-priority hit that landed after the choice was made still upgrades it below.
                    is MetaFetchOutcome.Hit -> if (j < winner) open += j else if (matchesSameMeta(merged, other.item)) merged = merged.mergeLanguageMetadata(other.item)
                    MetaFetchOutcome.TransientFailure -> anyTransientFailure = true
                    MetaFetchOutcome.Absent -> Unit
                }
            }
            if (lateScope == null || onLateMeta == null) return merged
            val pending = open.filter { it < winner || merged.originalLanguage == null }
            if (pending.isEmpty() && (merged.originalLanguage != null || !anyTransientFailure)) return merged
            handedOff = true
            (open - pending.toSet()).forEach { jobs[it].cancel() }
            onLateStart?.invoke()
            lateScope.launch(Dispatchers.IO) {
                finishLateMeta(jobs, pending, winner, merged, anyTransientFailure, onLateMeta, onLateComplete)
            }
            return merged
        } finally {
            if (!handedOff) jobs.forEach { it.cancel() }
        }
    }

    private suspend fun finishLateMeta(
        jobs: List<Deferred<MetaFetchOutcome>>,
        pending: List<Int>,
        winner: Int,
        baseline: MetaItem,
        anyTransientFailure: Boolean,
        onLateMeta: suspend (item: MetaItem, replacesContent: Boolean) -> Unit,
        onLateComplete: (suspend (allPersisted: Boolean) -> Unit)?,
    ) {
        val mergeMutex = Mutex()
        var latest = baseline
        var contentFrom = winner
        val anyPersistFailed = AtomicBoolean(false)
        val anyLateTransient = AtomicBoolean(anyTransientFailure)
        supervisorScope {
            for (position in pending) launch {
                val outcome = try {
                    jobs[position].await()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    MetaFetchOutcome.TransientFailure
                }
                if (outcome is MetaFetchOutcome.TransientFailure) anyLateTransient.set(true)
                val other = (outcome as? MetaFetchOutcome.Hit)?.item?.takeIf { matchesSameMeta(baseline, it) } ?: return@launch
                // Held while persisting, so a language merge can never overtake or undo a content upgrade.
                mergeMutex.withLock {
                    val upgrades = position < contentFrom
                    if (!upgrades && latest.originalLanguage != null && !anyPersistFailed.get()) return@withLock
                    val next = if (upgrades) other.mergeLanguageMetadata(latest) else latest.mergeLanguageMetadata(other)
                    if (upgrades) contentFrom = position
                    if (next == latest) return@withLock
                    latest = next
                    try {
                        onLateMeta(next, upgrades)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        anyPersistFailed.set(true)
                        return@withLock
                    }
                    // With an explicit language only better content is still worth waiting for.
                    if (next.originalLanguage != null) pending.forEach { if (it > contentFrom) jobs[it].cancel() }
                }
            }
        }
        val completedCleanly = !anyPersistFailed.get() && (latest.originalLanguage != null || !anyLateTransient.get())
        try {
            onLateComplete?.invoke(completedCleanly)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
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

    /**
     * Asks every stream addon at once. Each time one answers with streams, emits everything found so far
     * in installed-addon order. The last batch, and only the last, is complete: every addon has answered,
     * failed or timed out by then, and its result equals what [fetchStreamsParallel] returns.
     */
    fun fetchStreamsIncremental(
        addons: List<AddonDescriptor>,
        type: String,
        id: String,
        perAddonTimeoutMs: Long = defaultTimeoutMs,
    ): Flow<AddonStreamBatch> = channelFlow {
        val targets = eligibleFor(addons, "stream", type, id)
        if (targets.isEmpty()) return@channelFlow send(AddonStreamBatch(AddonFanOutResult(emptyList()), complete = true))
        val answered = arrayOfNulls<AddonFanOutResult<AddonStream>>(targets.size)
        val lock = Mutex()
        targets.forEachIndexed { position, (addon, addonType) ->
            launch(Dispatchers.IO) {
                val answer = try {
                    AddonFanOutResult(fetchStreams(addon, addonType, id, perAddonTimeoutMs))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AddonFanOutResult(emptyList(), listOf(toAddonFailure(addon.manifest.id, e)))
                }
                // Under one lock so batches go out in the order they were built: the last one is the fullest.
                lock.withLock {
                    answered[position] = answer
                    val complete = answered.all { it != null }
                    if (answer.items.isEmpty() && !complete) return@withLock
                    val soFar = answered.filterNotNull()
                    send(AddonStreamBatch(AddonFanOutResult(soFar.flatMap { it.items }, soFar.flatMap { it.failures }), complete))
                }
            }
        }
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
        // OkHttp's own timeouts cannot interrupt a blocking DNS lookup; leaving the coroutine can.
        // On Dispatchers.IO so the limit is wall-clock time whatever the caller runs on.
        val resp = withContext(Dispatchers.IO) {
            withTimeoutOrNull(timeoutMs) {
                perCallClient.executeText(Request.Builder().url(url).get().build()) { e ->
                    val timedOut = e is InterruptedIOException
                    StremioAddonException(if (timedOut) "timeout" else "network_error", timedOut = timedOut, cause = e)
                }
            }
        } ?: throw StremioAddonException("timeout", timedOut = true)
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
        const val DEFAULT_PRIORITY_GRACE_MS = 500L
        private val ANIME_ABSOLUTE_ID_PREFIXES = setOf("kitsu", "mal", "anidb", "anilist")
        private val PREFIXED_SEASON_EPISODE_IDS = setOf("tmdb", "tvdb", "trakt")

        fun defaultHttpClient(): OkHttpClient = defaultStremioHttpClient(retryOnConnectionFailure = true)
    }
}
