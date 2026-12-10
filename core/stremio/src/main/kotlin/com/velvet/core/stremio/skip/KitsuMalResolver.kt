package com.velvet.core.stremio.skip

import com.velvet.core.model.skip.KitsuMalCache
import com.velvet.core.model.skip.KitsuMalCacheEntry
import com.velvet.core.stremio.arr
import com.velvet.core.stremio.obj
import com.velvet.core.stremio.strictStr
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

fun interface KitsuMalResolver {
    suspend fun resolveMalId(kitsuId: Long): Long?
}

class InMemoryKitsuMalCache : KitsuMalCache {
    private val entries = ConcurrentHashMap<Long, KitsuMalCacheEntry>()
    override suspend fun get(kitsuId: Long): KitsuMalCacheEntry? = entries[kitsuId]
    override suspend fun put(kitsuId: Long, malId: Long?, updatedAtMs: Long) {
        entries[kitsuId] = KitsuMalCacheEntry(malId = malId, updatedAtMs = updatedAtMs)
    }
}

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
        return locks[kitsuId.hashCode() and (LOCK_STRIPES - 1)].withLock {
            readCache(kitsuId)?.let { cached ->
                if (cached.malId != null) return@withLock cached.malId
                if ((nowMs() - cached.updatedAtMs) in 0 until negativeTtlMs) return@withLock null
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
            val data = body.parseObject().arr("data") ?: throw SkipSourceException("kitsu malformed body")
            var malId: Long? = null
            var sawMalformed = false
            for (element in data) {
                val attrs = (element as? JsonObject)?.obj("attributes")
                val site = attrs?.strictStr("externalSite")?.trim()
                if (attrs == null || site.isNullOrEmpty()) {
                    sawMalformed = true
                    continue
                }
                if (site != MAL_ANIME_SITE) continue
                val parsed = (attrs["externalId"] as? JsonPrimitive)?.content?.trim()?.toLongOrNull()?.takeIf { it >= 1L }
                if (parsed != null) {
                    malId = parsed
                    break
                } else {
                    sawMalformed = true
                }
            }
            if (malId == null && sawMalformed) throw SkipSourceException("kitsu malformed mapping")
            writeCache(kitsuId, malId)
            malId
        }
    }

    private suspend fun readCache(kitsuId: Long): KitsuMalCacheEntry? = try {
        cache.get(kitsuId)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private suspend fun writeCache(kitsuId: Long, malId: Long?) = try {
        cache.put(kitsuId, malId, nowMs())
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://kitsu.io/api/edge"
        const val MAL_ANIME_SITE = "myanimelist/anime"
        const val JSON_API_MEDIA_TYPE = "application/vnd.api+json"
        const val DEFAULT_NEGATIVE_TTL_MS = 7L * 24 * 60 * 60 * 1_000L
        private const val LOCK_STRIPES = 32
    }
}
