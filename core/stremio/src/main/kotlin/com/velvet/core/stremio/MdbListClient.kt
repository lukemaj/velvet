package com.velvet.core.stremio

import com.velvet.core.model.MdbListRatings
import com.velvet.core.model.TelemetryRedactor
import com.velvet.core.model.tracks.LanguageCodes
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Pure Kotlin MDBList API client (`GET /imdb/{movie|show}/{imdb_id}`) with pacing, daily cap,
 * HTTP 429 cooldown, and in-flight deduplication. Never embeds or logs API keys.
 */
class MdbListClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val apiBaseUrl: String = DEFAULT_API_BASE_URL,
    private val json: Json = SharedJson,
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

    suspend fun fetchRatings(apiKey: String, type: String, imdbId: String): MdbListRatings? {
        val cleanKey = apiKey.trim().ifEmpty { return null }
        val cleanId = imdbId.trim().takeIf { IMDB_ID_REGEX.matches(it) } ?: return null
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
                    coroutineContext.ensureActive()
                    continue
                }
            }
            return try {
                executeThrottled(cleanKey, mediaType, cleanId).also { created.complete(it) }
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

    private suspend fun executeThrottled(apiKey: String, mediaType: String, imdbId: String): MdbListRatings? {
        val allowed = throttleMutex.withLock {
            val now = clockMs()
            pruneOldTimestamps(now)
            if (now < cooldownUntilMs || requestTimestampsMs.size >= maxRequestsPerDay) return@withLock false
            if (lastRequestAtMs != Long.MIN_VALUE) {
                val waitMs = (lastRequestAtMs + minRequestIntervalMs) - now
                if (waitMs > 0L) sleeper(waitMs)
            }
            val sendAt = clockMs()
            pruneOldTimestamps(sendAt)
            if (sendAt < cooldownUntilMs || requestTimestampsMs.size >= maxRequestsPerDay) return@withLock false
            lastRequestAtMs = sendAt
            requestTimestampsMs.addLast(sendAt)
            true
        }
        if (!allowed) return null

        val request = Request.Builder()
            .url("${apiBaseUrl.trimEnd('/')}/imdb/$mediaType/$imdbId?apikey=$apiKey")
            .header("accept", "application/json")
            .get()
            .build()
        return try {
            val resp = httpClient.executeText(request)
            if (resp.code == 429) {
                throttleMutex.withLock { cooldownUntilMs = maxOf(cooldownUntilMs, clockMs() + rateLimitCooldownMs) }
                return null
            }
            if (!resp.isSuccessful) return null
            parseRatingsResponse(resp.body)
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            null
        } catch (e: Exception) {
            TelemetryRedactor.redactText(e.message.orEmpty())
            null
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
        val originalLanguage = LanguageCodes.normalizeMetadata(root.strictStr("spoken_language"))
            ?: LanguageCodes.normalizeMetadata(root.strictStr("language"))

        var trakt: Double? = null
        var traktVotes: Int? = null
        var rtCritics: Int? = null
        var rtAudience: Int? = null
        var imdb: Double? = null
        var metacritic: Int? = null

        root.arr("ratings")?.forEach { element ->
            val obj = element as? JsonObject ?: return@forEach
            val source = obj.strictStr("source")?.trim()?.lowercase() ?: return@forEach
            val votes = obj.int("votes")
            if (votes != null && votes <= 0) return@forEach
            val hasPositiveVotes = votes != null && votes > 0
            val value = obj.double("value")
            val raw = value ?: obj.double("score")
            fun pct(): Int? = raw?.roundToInt()?.takeIf { it in 1..100 || (it == 0 && hasPositiveVotes) }

            when (source) {
                "trakt" -> raw?.takeIf { it.isFinite() && it > 0.0 && it <= 100.0 }?.div(10.0)?.let {
                    trakt = it
                    traktVotes = votes?.takeIf { v -> v > 0 }
                }
                "tomatoes" -> pct()?.let { rtCritics = it }
                "tomatoesaudience", "popcorn" -> pct()?.let { rtAudience = it }
                "imdb" -> value?.takeIf { it.isFinite() && it > 0.0 && it <= 10.0 }?.let { imdb = it }
                "metacritic" -> pct()?.let { metacritic = it }
            }
        }

        return MdbListRatings(trakt, traktVotes, rtCritics, rtAudience, imdb, metacritic, originalLanguage = originalLanguage)
            .takeUnless { it.isEmpty }
    }

    companion object {
        const val DEFAULT_API_BASE_URL = "https://api.mdblist.com"
        const val DEFAULT_MIN_REQUEST_INTERVAL_MS = 500L
        const val DEFAULT_MAX_REQUESTS_PER_DAY = 900
        const val DEFAULT_RATE_LIMIT_COOLDOWN_MS = 60_000L
        private const val DAY_MS = 24L * 60L * 60L * 1000L

        fun defaultHttpClient(): OkHttpClient = defaultStremioHttpClient()
    }
}
