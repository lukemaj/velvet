package com.velvet.core.stremio

import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.StreamSource
import com.velvet.core.model.TelemetryRedactor
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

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
    private val json: Json = Json { ignoreUnknownKeys = true },
) {
    suspend fun resolveTorrent(
        serverConfig: RemoteServerConfig,
        torrent: StreamSource.RemoteTorrent,
    ): ResolvedStream = withContext(Dispatchers.IO) {
        val infoHash = torrent.infoHash
        val knownFileIdx = torrent.fileIdx

        // Fast path: known finite fileIdx and empty sources -> zero POST /create requests.
        if (torrent.sources.isEmpty() && knownFileIdx != null) {
            return@withContext buildTorrent(
                serverConfig = serverConfig,
                infoHash = infoHash,
                fileIdx = knownFileIdx,
                sources = emptyList(),
            )
        }

        val normalizedSources = if (torrent.sources.isNotEmpty()) {
            normalizeAndDeduplicateSources(infoHash, torrent.sources)
        } else {
            null
        }

        val requestPayload = buildCreateRequestJson(
            infoHash = infoHash,
            knownFileIdx = knownFileIdx,
            normalizedSources = normalizedSources,
            seriesInfo = torrent.seriesInfo,
        )

        val createUrl = "${serverConfig.baseUrl}/${encodeUriComponent(infoHash)}/create"
        val request = Request.Builder()
            .url(createUrl)
            .header("content-type", "application/json")
            .post(requestPayload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val responseBody = executeCancellable(httpClient, request) { code, rawBody ->
            if (code !in 200..299) {
                throw RemoteServerException(
                    message = "Remote server /create failed with HTTP $code",
                    httpStatus = code,
                )
            }
            rawBody
        }

        val resolvedFileIdx = if (knownFileIdx == null) {
            val parsed = try {
                json.parseToJsonElement(responseBody).jsonObject
            } catch (e: Exception) {
                throw RemoteServerException("Invalid JSON from remote server /create", cause = e)
            }
            val guessed = parsed["guessedFileIdx"]?.jsonPrimitive?.intOrNull
                ?: throw RemoteServerException("Remote server /create response missing numeric guessedFileIdx")
            if (guessed < 0) {
                throw RemoteServerException("Remote server /create returned negative guessedFileIdx=$guessed")
            }
            guessed
        } else {
            // Known fileIdx stays authoritative after POST /create.
            knownFileIdx
        }

        buildTorrent(
            serverConfig = serverConfig,
            infoHash = infoHash,
            fileIdx = resolvedFileIdx,
            sources = normalizedSources ?: emptyList(),
        )
    }

    suspend fun probeHealth(serverConfig: RemoteServerConfig): ServerHealth = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${serverConfig.baseUrl}/settings")
            .get()
            .build()
        val probeClient = if (httpClient.readTimeoutMillis > HEALTH_READ_TIMEOUT_MS) {
            httpClient.newBuilder()
                .readTimeout(HEALTH_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .build()
        } else {
            httpClient
        }
        try {
            probeClient.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext ServerHealth(
                        reachable = false,
                        httpStatus = response.code,
                        errorSummary = "HTTP ${response.code}",
                    )
                }
                val cacheSize = runCatching {
                    json.parseToJsonElement(body).jsonObject["values"]
                        ?.jsonObject?.get("cacheSize")
                        ?.jsonPrimitive?.content?.toLongOrNull()
                }.getOrNull()
                ServerHealth(
                    reachable = true,
                    httpStatus = response.code,
                    cacheSizeBytes = cacheSize,
                )
            }
        } catch (e: IOException) {
            ServerHealth(
                reachable = false,
                errorSummary = TelemetryRedactor.redactText(e.message ?: e.javaClass.simpleName),
            )
        }
    }

    internal fun buildCreateRequestJson(
        infoHash: String,
        knownFileIdx: Int?,
        normalizedSources: List<String>?,
        seriesInfo: com.velvet.core.model.SeriesInfo?,
    ): String {
        val obj: JsonObject = buildJsonObject {
            put(
                "torrent",
                buildJsonObject {
                    put("infoHash", JsonPrimitive(infoHash))
                },
            )
            if (normalizedSources != null) {
                put(
                    "peerSearch",
                    buildJsonObject {
                        put("sources", JsonArray(normalizedSources.map { JsonPrimitive(it) }))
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

    private fun normalizeAndDeduplicateSources(
        infoHash: String,
        sources: List<String>,
    ): List<String> {
        val result = LinkedHashSet<String>(sources.size + 1)
        result.add("dht:$infoHash")
        for (source in sources) {
            val normalized = if (source.startsWith("tracker:") || source.startsWith("dht:")) {
                source
            } else {
                "tracker:$source"
            }
            result.add(normalized)
        }
        return result.toList()
    }

    private fun buildTorrent(
        serverConfig: RemoteServerConfig,
        infoHash: String,
        fileIdx: Int,
        sources: List<String>,
    ): ResolvedStream {
        val query = if (sources.isNotEmpty()) {
            "?" + sources.joinToString("&") { source ->
                "tr=${URLEncoder.encode(source, Charsets.UTF_8.name())}"
            }
        } else {
            ""
        }
        val finalUrl = "${serverConfig.baseUrl}/${encodeUriComponent(infoHash)}/$fileIdx$query"
        return ResolvedStream(
            url = finalUrl,
            infoHash = infoHash,
            fileIdx = fileIdx,
            sources = sources,
        )
    }

    private fun encodeUriComponent(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name())
            .replace("+", "%20")
            .replace("%21", "!")
            .replace("%27", "'")
            .replace("%28", "(")
            .replace("%29", ")")
            .replace("%7E", "~")

    private suspend fun <T> executeCancellable(
        client: OkHttpClient,
        request: Request,
        handle: (code: Int, rawBody: String) -> T,
    ): T = suspendCancellableCoroutine { cont ->
        val call = client.newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!cont.isActive) return
                    cont.resumeWithException(
                        RemoteServerException(
                            message = "Remote server /create network error: ${e.javaClass.simpleName}",
                            cause = e,
                        ),
                    )
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        if (!cont.isActive) return
                        try {
                            val rawBody = res.body?.string().orEmpty()
                            cont.resume(handle(res.code, rawBody))
                        } catch (e: RemoteServerException) {
                            cont.resumeWithException(e)
                        } catch (e: IOException) {
                            cont.resumeWithException(
                                RemoteServerException(
                                    message = "Remote server /create network error: ${e.javaClass.simpleName}",
                                    cause = e,
                                ),
                            )
                        }
                    }
                }
            },
        )
    }

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        const val PEER_SEARCH_MIN = 40
        const val PEER_SEARCH_MAX = 200
        const val CREATE_READ_TIMEOUT_SECONDS = 60L
        const val HEALTH_READ_TIMEOUT_MS = 10_000L

        fun defaultHttpClient(): OkHttpClient =
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(CREATE_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .build()
    }
}
