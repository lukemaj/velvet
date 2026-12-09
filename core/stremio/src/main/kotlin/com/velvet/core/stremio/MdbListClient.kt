package com.velvet.core.stremio

import com.velvet.core.model.MdbListRatings
import com.velvet.core.model.TelemetryRedactor
import com.velvet.core.model.tracks.LanguageCodes
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Pure Kotlin MDBList API client (`GET /imdb/{movie|show}/{imdb_id}`) with:
 * - Zero network requests when [apiKey] is blank or [imdbId] is not an IMDb ID.
 * - Request pacing ([minRequestIntervalMs]), daily request cap ([maxRequestsPerDay]), HTTP 429
 *   cooldown, and in-flight deduplication so browsing never burns the ~1000/day free tier.
 * - Never embeds or logs API keys.
 */
class MdbListClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val apiBaseUrl: String = DEFAULT_API_BASE_URL,
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val minRequestIntervalMs: Long = DEFAULT_MIN_REQUEST_INTERVAL_MS,
    private val maxRequestsPerDay: Int = DEFAULT_MAX_REQUESTS_PER_DAY,
    private val rateLimitCooldownMs: Long = DEFAULT_RATE_LIMIT_COOLDOWN_MS,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val sleeper: suspend (Long) -> Unit = { delay(it) },
) {
    private val throttleMutex = Mutex()
    private var lastRequestAtMs: Long = Long.MIN_VALUE
    private var cooldownUntilMs: Long = 0L
    private val requestTimestampsMs = ArrayDeque<Long>()
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<MdbListRatings?>>()

    /**
     * Fetches Rotten Tomatoes critics (Tomatometer), RT audience (Popcornmeter), IMDb, and
     * Metacritic scores for ([type], [imdbId]). Returns null when unconfigured, unsupported,
     * throttled by daily cap / HTTP 429 cooldown, 404, or when no ratings exist.
     */
    suspend fun fetchRatings(
        apiKey: String,
        type: String,
        imdbId: String,
    ): MdbListRatings? {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) return null
        val cleanId = imdbId.trim()
        if (!IMDB_ID_REGEX.matches(cleanId)) return null
        val mediaType = when (type.trim().lowercase()) {
            "movie" -> "movie"
            "series", "show" -> "show"
            else -> return null
        }

        val dedupeKey = "$mediaType:$cleanId"
        while (true) {
            val created = CompletableDeferred<MdbListRatings?>()
            val existing = inFlight.putIfAbsent(dedupeKey, created)
            if (existing != null) {
                try {
                    return existing.await()
                } catch (e: CancellationException) {
                    // Only rethrow if this caller was cancelled; if the leading caller cancelled
                    // while we are still active, loop and take over the lookup.
                    coroutineContext.ensureActive()
                    continue
                }
            }

            return try {
                val result = executeThrottled(cleanKey, mediaType, cleanId)
                created.complete(result)
                result
            } catch (e: CancellationException) {
                inFlight.remove(dedupeKey, created)
                created.cancel(e)
                throw e
            } catch (_: Throwable) {
                created.complete(null)
                null
            } finally {
                inFlight.remove(dedupeKey, created)
            }
        }
    }

    private suspend fun executeThrottled(
        apiKey: String,
        mediaType: String,
        imdbId: String,
    ): MdbListRatings? {
        val allowed = throttleMutex.withLock {
            val now = clockMs()
            if (now < cooldownUntilMs) return@withLock false
            pruneOldTimestamps(now)
            if (requestTimestampsMs.size >= maxRequestsPerDay) return@withLock false
            if (lastRequestAtMs != Long.MIN_VALUE) {
                val waitMs = (lastRequestAtMs + minRequestIntervalMs) - now
                if (waitMs > 0L) sleeper(waitMs)
            }
            val sendAt = clockMs()
            pruneOldTimestamps(sendAt)
            if (sendAt < cooldownUntilMs || requestTimestampsMs.size >= maxRequestsPerDay) {
                return@withLock false
            }
            lastRequestAtMs = sendAt
            requestTimestampsMs.addLast(sendAt)
            true
        }
        if (!allowed) return null

        return withContext(Dispatchers.IO) {
            val url = "${apiBaseUrl.trimEnd('/')}/imdb/$mediaType/$imdbId?apikey=$apiKey"
            val request = Request.Builder()
                .url(url)
                .header("accept", "application/json")
                .get()
                .build()
            try {
                httpClient.newCall(request).execute().use { response ->
                    if (response.code == 429) {
                        throttleMutex.withLock {
                            cooldownUntilMs = maxOf(cooldownUntilMs, clockMs() + rateLimitCooldownMs)
                        }
                        return@withContext null
                    }
                    if (response.code == 404 || !response.isSuccessful) return@withContext null
                    val body = response.body?.string().orEmpty()
                    parseRatingsResponse(body)
                }
            } catch (_: IOException) {
                null
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                TelemetryRedactor.redactText(e.message.orEmpty())
                null
            }
        }
    }

    private fun pruneOldTimestamps(nowMs: Long) {
        val cutoff = nowMs - DAY_MS
        while (requestTimestampsMs.isNotEmpty() && requestTimestampsMs.first() < cutoff) {
            requestTimestampsMs.removeFirst()
        }
    }

    internal fun parseRatingsResponse(body: String): MdbListRatings? {
        if (body.isBlank()) return null
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        val originalLanguage = LanguageCodes.normalizeMetadata(root.str("spoken_language"))
            ?: LanguageCodes.normalizeMetadata(root.str("language"))
        val ratings = root["ratings"] as? JsonArray

        var trakt: Double? = null
        var traktVotes: Int? = null
        var rtCritics: Int? = null
        var rtAudience: Int? = null
        var imdb: Double? = null
        var metacritic: Int? = null

        if (ratings != null) {
            for (element in ratings) {
                val obj = element as? JsonObject ?: continue
                val source = obj.str("source")?.trim()?.lowercase() ?: continue
                val votes = obj.int("votes")
                if (votes != null && votes <= 0) continue
                val hasPositiveVotes = votes != null && votes > 0
                val value = obj.double("value")
                val score = obj.double("score")

                when (source) {
                    "trakt" -> {
                        // MDBList always reports Trakt on a 0..100 scale (e.g. 87 -> 8.7, 10 -> 1.0).
                        val raw = value ?: score
                        val tenPoint = raw
                            ?.takeIf { it.isFinite() && it > 0.0 && it <= 100.0 }
                            ?.div(10.0)
                        if (tenPoint != null) {
                            trakt = tenPoint
                            traktVotes = votes?.takeIf { it > 0 }
                        }
                    }
                    "tomatoes" -> {
                        val pct = (value ?: score)?.roundToInt()?.takeIf { it in 1..100 || (it == 0 && hasPositiveVotes) }
                        if (pct != null) rtCritics = pct
                    }
                    "tomatoesaudience", "popcorn" -> {
                        val pct = (value ?: score)?.roundToInt()?.takeIf { it in 1..100 || (it == 0 && hasPositiveVotes) }
                        if (pct != null) rtAudience = pct
                    }
                    "imdb" -> {
                        val tenPoint = value?.takeIf { it.isFinite() && it > 0.0 && it <= 10.0 }
                        if (tenPoint != null) imdb = tenPoint
                    }
                    "metacritic" -> {
                        val metaScore = (value ?: score)?.roundToInt()?.takeIf { it in 1..100 || (it == 0 && hasPositiveVotes) }
                        if (metaScore != null) metacritic = metaScore
                    }
                }
            }
        }

        val parsed = MdbListRatings(
            trakt = trakt,
            traktVotes = traktVotes,
            rtCritics = rtCritics,
            rtAudience = rtAudience,
            imdb = imdb,
            metacritic = metacritic,
            originalLanguage = originalLanguage,
        )
        return parsed.takeUnless { it.isEmpty }
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.double(key: String): Double? =
        (this[key] as? JsonPrimitive)?.doubleOrNull

    companion object {
        const val DEFAULT_API_BASE_URL = "https://api.mdblist.com"
        const val DEFAULT_MIN_REQUEST_INTERVAL_MS = 500L
        const val DEFAULT_MAX_REQUESTS_PER_DAY = 900
        const val DEFAULT_RATE_LIMIT_COOLDOWN_MS = 60_000L
        private const val DAY_MS = 24L * 60L * 60L * 1000L
        private val IMDB_ID_REGEX = Regex("^tt[0-9]{7,}$")

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }
}
