package com.velvet.core.stremio.skip

import com.velvet.core.model.skip.KitsuMalCache
import com.velvet.core.model.skip.KitsuMalCacheEntry
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

/** Resolves a Kitsu anime id (`kitsu:<id>:<episode>`) to its MyAnimeList anime id for AniSkip. */
fun interface KitsuMalResolver {
    /**
     * Returns the MyAnimeList anime id, or null when Kitsu has no `myanimelist/anime` mapping for
     * [kitsuId].
     *
     * @throws SkipSourceException on network failure, unexpected HTTP status, or malformed JSON.
     */
    suspend fun resolveMalId(kitsuId: Long): Long?
}

/** In-memory [KitsuMalCache] for JVM callers and tests without Room. */
class InMemoryKitsuMalCache : KitsuMalCache {
    private val entries = ConcurrentHashMap<Long, KitsuMalCacheEntry>()

    override suspend fun get(kitsuId: Long): KitsuMalCacheEntry? = entries[kitsuId]

    override suspend fun put(kitsuId: Long, malId: Long?, updatedAtMs: Long) {
        entries[kitsuId] = KitsuMalCacheEntry(malId = malId, updatedAtMs = updatedAtMs)
    }
}

/**
 * Resolves Kitsu anime ids to MyAnimeList anime ids using Kitsu's public keyless Edge JSON:API:
 * `GET https://kitsu.io/api/edge/anime/{kitsuId}/mappings?filter[externalSite]=myanimelist/anime`.
 *
 * Results are persisted in [cache] so each Kitsu series is looked up once. Confirmed absences
 * (HTTP 404 or an empty mapping list) are cached for [negativeTtlMs] to avoid repeated lookups on
 * every episode; transient failures (network errors, 5xx, 429, malformed bodies) throw
 * [SkipSourceException] and are never cached. Concurrent lookups for the same id coalesce behind
 * a striped lock.
 */
class KitsuEdgeMalResolver(
    private val http: OkHttpClient,
    private val cache: KitsuMalCache = InMemoryKitsuMalCache(),
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val negativeTtlMs: Long = DEFAULT_NEGATIVE_TTL_MS,
) : KitsuMalResolver {

    private val locks = Array(LOCK_STRIPES) { Mutex() }

    override suspend fun resolveMalId(kitsuId: Long): Long? {
        if (kitsuId < 1L) return null
        val lock = locks[(kitsuId.hashCode() and (LOCK_STRIPES - 1))]
        return lock.withLock {
            val cached = readCache(kitsuId)
            if (cached != null) {
                if (cached.malId != null) return@withLock cached.malId
                val ageMs = nowMs() - cached.updatedAtMs
                if (ageMs in 0 until negativeTtlMs) return@withLock null
            }

            val url = baseUrl.toHttpUrl().newBuilder()
                .addPathSegments("anime/$kitsuId/mappings")
                .addQueryParameter("filter[externalSite]", MAL_ANIME_SITE)
                .build()
            val (code, body) = http.getText(url, accept = JSON_API_MEDIA_TYPE)
            if (code == 404) {
                writeCache(kitsuId, null)
                return@withLock null
            }
            if (code != 200) throw SkipSourceException("kitsu http_$code")

            val root = body.parseObject()
            val data = root["data"] as? JsonArray ?: throw SkipSourceException("kitsu malformed body")
            var malId: Long? = null
            var sawMalformed = false
            for (element in data) {
                val attrs = (element as? JsonObject)?.objectOrNull("attributes")
                val site = (attrs?.get("externalSite") as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                if (attrs == null || site.isNullOrEmpty()) {
                    sawMalformed = true
                    continue
                }
                if (site != MAL_ANIME_SITE) continue
                val rawId = (attrs["externalId"] as? JsonPrimitive)?.content?.trim()
                val parsed = rawId?.toLongOrNull()?.takeIf { it >= 1L }
                if (parsed != null) {
                    malId = parsed
                    break
                } else {
                    sawMalformed = true
                }
            }
            if (malId == null && sawMalformed) {
                throw SkipSourceException("kitsu malformed mapping")
            }
            writeCache(kitsuId, malId)
            malId
        }
    }

    private suspend fun readCache(kitsuId: Long): KitsuMalCacheEntry? =
        try {
            cache.get(kitsuId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    private suspend fun writeCache(kitsuId: Long, malId: Long?) {
        try {
            cache.put(kitsuId, malId, nowMs())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://kitsu.io/api/edge"
        const val MAL_ANIME_SITE = "myanimelist/anime"
        const val JSON_API_MEDIA_TYPE = "application/vnd.api+json"
        const val DEFAULT_NEGATIVE_TTL_MS = 7L * 24 * 60 * 60 * 1_000L
        private const val LOCK_STRIPES = 32
    }
}
