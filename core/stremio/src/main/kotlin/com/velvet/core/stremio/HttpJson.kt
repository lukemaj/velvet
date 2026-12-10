package com.velvet.core.stremio

import java.io.IOException
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okio.BufferedSink

internal val SharedJson: Json = Json { ignoreUnknownKeys = true }
internal val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
internal val IMDB_ID_REGEX = Regex("^tt[0-9]{7,}$")

internal data class HttpTextResponse(
    val code: Int,
    val body: String,
    val headers: Headers,
) {
    val isSuccessful: Boolean get() = code in 200..299
    val serverDateEpochMs: Long? get() = headers.getDate("Date")?.time
}

internal fun defaultStremioHttpClient(
    connectTimeoutSec: Long = 10L,
    readTimeoutSec: Long = 15L,
    writeTimeoutSec: Long = 15L,
    callTimeoutSec: Long? = 20L,
    retryOnConnectionFailure: Boolean = false,
): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(connectTimeoutSec, TimeUnit.SECONDS)
    .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
    .writeTimeout(writeTimeoutSec, TimeUnit.SECONDS)
    .apply { if (callTimeoutSec != null) callTimeout(callTimeoutSec, TimeUnit.SECONDS) }
    .retryOnConnectionFailure(retryOnConnectionFailure)
    .build()

internal fun oneShotJsonBody(body: String): RequestBody {
    val bytes = body.toByteArray(Charsets.UTF_8)
    return object : RequestBody() {
        override fun contentType() = JSON_MEDIA_TYPE
        override fun contentLength() = bytes.size.toLong()
        override fun isOneShot(): Boolean = true
        override fun writeTo(sink: BufferedSink) {
            sink.write(bytes)
        }
    }
}

internal suspend fun <T> OkHttpClient.executeBlocking(
    request: Request,
    mapFailure: (IOException) -> Throwable = { it },
    onResponse: (Response) -> T,
): T = withContext(Dispatchers.IO) {
    val response = try {
        newCall(request).execute()
    } catch (e: IOException) {
        throw mapFailure(e)
    }
    response.use { res -> onResponse(res) }
}

internal suspend fun <T> OkHttpClient.executeCancellable(
    request: Request,
    mapFailure: (IOException) -> Throwable = { it },
    onResponse: (Response) -> T,
): T = withContext(Dispatchers.IO) {
    val call = newCall(request)
    suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(mapFailure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        if (!cont.isActive) return
                        try {
                            cont.resume(onResponse(res))
                        } catch (t: Throwable) {
                            if (cont.isActive) cont.resumeWithException(t)
                        }
                    }
                }
            },
        )
    }
}

internal suspend fun OkHttpClient.executeText(
    request: Request,
    cancellable: Boolean = true,
    mapFailure: (IOException) -> Throwable = { it },
): HttpTextResponse {
    val parse: (Response) -> HttpTextResponse = { res ->
        val body = try {
            res.body?.string().orEmpty()
        } catch (e: IOException) {
            throw mapFailure(e)
        }
        HttpTextResponse(code = res.code, body = body, headers = res.headers)
    }
    return if (cancellable) executeCancellable(request, mapFailure, parse) else executeBlocking(request, mapFailure, parse)
}

internal fun Json.parseObjectOrThrow(body: String, onError: (Exception) -> Throwable): JsonObject =
    try {
        parseToJsonElement(body).jsonObject
    } catch (e: Exception) {
        throw onError(e)
    }

internal fun Json.parseArrayOrThrow(body: String, onError: (Exception) -> Throwable): JsonArray =
    try {
        parseToJsonElement(body).jsonArray
    } catch (e: Exception) {
        throw onError(e)
    }

internal fun parseIsoEpochMs(raw: String): Long? =
    runCatching { Instant.parse(raw).toEpochMilli() }.getOrNull()

internal fun parseIsoOrEpochMs(raw: String): Long? =
    raw.toLongOrNull() ?: parseIsoEpochMs(raw)

internal fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

internal fun JsonObject.strictStr(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

internal fun JsonObject.strOrNum(key: String): String? = str(key)

internal fun JsonObject.bool(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.booleanOrNull

internal fun JsonObject.int(key: String): Int? =
    (this[key] as? JsonPrimitive)?.intOrNull

internal fun JsonObject.long(key: String): Long? =
    (this[key] as? JsonPrimitive)?.longOrNull

internal fun JsonObject.strictLong(key: String): Long? =
    (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull

internal fun JsonObject.double(key: String): Double? =
    (this[key] as? JsonPrimitive)?.doubleOrNull

internal fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

internal fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray

internal fun JsonObject.stringList(key: String): List<String> =
    arr(key)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() } }.orEmpty()
