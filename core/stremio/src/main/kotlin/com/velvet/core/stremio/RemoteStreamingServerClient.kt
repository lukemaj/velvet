package com.velvet.core.stremio

import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.SeriesInfo
import com.velvet.core.model.StreamSource
import com.velvet.core.model.TelemetryRedactor
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

data class ResolvedStream(
    val url: String,
    val infoHash: String,
    val fileIdx: Int,
    val sources: List<String>,
) {
    override fun toString(): String =
        "ResolvedStream(url=${TelemetryRedactor.redactUrl(url)}, fileIdx=$fileIdx, sourceCount=${sources.size})"
}

data class ServerHealth(
    val reachable: Boolean,
    val httpStatus: Int? = null,
    val cacheSizeBytes: Long? = null,
    val errorSummary: String? = null,
)

class RemoteServerException(
    message: String,
    val httpStatus: Int? = null,
    cause: Throwable? = null,
) : IOException(TelemetryRedactor.redactText(message), cause)

/**
 * Pure Kotlin remote Stremio streaming server client matching
 * Stremio/stremio-video `src/withStreamingServer/createTorrent.js` @cba59fe.
 */
class RemoteStreamingServerClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val json: Json = SharedJson,
) {
    suspend fun resolveTorrent(
        serverConfig: RemoteServerConfig,
        torrent: StreamSource.RemoteTorrent,
    ): ResolvedStream = withContext(Dispatchers.IO) {
        val infoHash = torrent.infoHash
        val knownFileIdx = torrent.fileIdx
        if (torrent.sources.isEmpty() && knownFileIdx != null) {
            return@withContext buildTorrent(serverConfig, infoHash, knownFileIdx, emptyList())
        }

        val normalizedSources = torrent.sources.takeIf { it.isNotEmpty() }?.let { normalizeSources(infoHash, it) }
        val payload = buildCreateRequestJson(infoHash, knownFileIdx, normalizedSources, torrent.seriesInfo)
        val request = Request.Builder()
            .url("${serverConfig.baseUrl}/${encodeUriComponent(infoHash)}/create")
            .header("content-type", "application/json")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val resp = httpClient.executeText(request) { e ->
            RemoteServerException("Remote server /create network error: ${e.javaClass.simpleName}", cause = e)
        }
        if (!resp.isSuccessful) {
            throw RemoteServerException("Remote server /create failed with HTTP ${resp.code}", httpStatus = resp.code)
        }

        val resolvedFileIdx = knownFileIdx ?: run {
            val parsed = json.parseObjectOrThrow(resp.body) { e ->
                RemoteServerException("Invalid JSON from remote server /create", cause = e)
            }
            val guessed = parsed.int("guessedFileIdx")
                ?: throw RemoteServerException("Remote server /create response missing numeric guessedFileIdx")
            if (guessed < 0) throw RemoteServerException("Remote server /create returned negative guessedFileIdx=$guessed")
            guessed
        }
        buildTorrent(serverConfig, infoHash, resolvedFileIdx, normalizedSources.orEmpty())
    }

    suspend fun probeHealth(serverConfig: RemoteServerConfig): ServerHealth {
        val request = Request.Builder().url("${serverConfig.baseUrl}/settings").get().build()
        val probeClient = if (httpClient.readTimeoutMillis > HEALTH_READ_TIMEOUT_MS) {
            httpClient.newBuilder().readTimeout(HEALTH_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS).build()
        } else {
            httpClient
        }
        return try {
            val resp = probeClient.executeText(request)
            if (!resp.isSuccessful) {
                return ServerHealth(reachable = false, httpStatus = resp.code, errorSummary = "HTTP ${resp.code}")
            }
            val cacheSize = runCatching {
                json.parseToJsonElement(resp.body).jsonObject.obj("values")
                    ?.get("cacheSize")?.jsonPrimitive?.content?.toLongOrNull()
            }.getOrNull()
            ServerHealth(reachable = true, httpStatus = resp.code, cacheSizeBytes = cacheSize)
        } catch (e: IOException) {
            ServerHealth(reachable = false, errorSummary = TelemetryRedactor.redactText(e.message ?: e.javaClass.simpleName))
        }
    }

    internal fun buildCreateRequestJson(
        infoHash: String,
        knownFileIdx: Int?,
        normalizedSources: List<String>?,
        seriesInfo: SeriesInfo?,
    ): String {
        val obj = buildJsonObject {
            put("torrent", buildJsonObject { put("infoHash", JsonPrimitive(infoHash)) })
            if (normalizedSources != null) {
                put(
                    "peerSearch",
                    buildJsonObject {
                        put("sources", JsonArray(normalizedSources.map(::JsonPrimitive)))
                        put("min", JsonPrimitive(PEER_SEARCH_MIN))
                        put("max", JsonPrimitive(PEER_SEARCH_MAX))
                    },
                )
            }
            if (knownFileIdx == null) {
                put(
                    "guessFileIdx",
                    buildJsonObject {
                        seriesInfo?.season?.let { put("season", JsonPrimitive(it)) }
                        seriesInfo?.episode?.let { put("episode", JsonPrimitive(it)) }
                    },
                )
            } else {
                put("guessFileIdx", JsonPrimitive(false))
            }
        }
        return json.encodeToString(JsonObject.serializer(), obj)
    }

    private fun normalizeSources(infoHash: String, sources: List<String>): List<String> =
        LinkedHashSet<String>(sources.size + 1).apply {
            add("dht:$infoHash")
            sources.forEach { s ->
                add(if (s.startsWith("tracker:") || s.startsWith("dht:")) s else "tracker:$s")
            }
        }.toList()

    private fun buildTorrent(
        serverConfig: RemoteServerConfig,
        infoHash: String,
        fileIdx: Int,
        sources: List<String>,
    ): ResolvedStream {
        val query = if (sources.isNotEmpty()) {
            "?" + sources.joinToString("&") { "tr=${URLEncoder.encode(it, Charsets.UTF_8.name())}" }
        } else {
            ""
        }
        return ResolvedStream("${serverConfig.baseUrl}/${encodeUriComponent(infoHash)}/$fileIdx$query", infoHash, fileIdx, sources)
    }

    private fun encodeUriComponent(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name())
            .replace("+", "%20")
            .replace("%21", "!")
            .replace("%27", "'")
            .replace("%28", "(")
            .replace("%29", ")")
            .replace("%7E", "~")

    private companion object {
        const val PEER_SEARCH_MIN = 40
        const val PEER_SEARCH_MAX = 200
        const val HEALTH_READ_TIMEOUT_MS = 10_000L

        fun defaultHttpClient(): OkHttpClient = defaultStremioHttpClient(
            readTimeoutSec = 60L,
            writeTimeoutSec = 10L,
            callTimeoutSec = null,
            retryOnConnectionFailure = true,
        )
    }
}
