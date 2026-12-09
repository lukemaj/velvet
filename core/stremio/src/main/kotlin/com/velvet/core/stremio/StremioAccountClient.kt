package com.velvet.core.stremio

import com.velvet.core.model.AddonDescriptor
import com.velvet.core.model.AddonFlags
import com.velvet.core.model.LibraryItemState
import com.velvet.core.model.StremioLibraryItem
import com.velvet.core.model.StremioQrLinkCode
import com.velvet.core.model.StremioUser
import java.io.IOException
import java.net.URLEncoder
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink

data class StremioAuthSession(
    val authKey: String,
    val user: StremioUser,
) {
    override fun toString(): String = "StremioAuthSession(user=$user, authKey=[REDACTED])"
}

class StremioAccountException(
    val errorCode: String,
    val apiErrorCode: Long? = null,
    val httpStatus: Int? = null,
    cause: Throwable? = null,
) : IOException(errorCode, cause)

/**
 * Pure Kotlin Stremio account & datastore client matching `Stremio/stremio-core`:
 * - QR sign-in (`link.stremio.com/api/v2/create|read`)
 * - User & Trakt link inspection (`api.strem.io/api/getUser`, `login`, `logout`)
 * - Addon collection (`api.strem.io/api/addonCollectionGet`)
 * - Library datastore sync (`datastoreMeta`, `datastoreGet`, `datastorePut`) preserving unknown wire fields.
 */
class StremioAccountClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val apiBaseUrl: String = DEFAULT_API_BASE_URL,
    private val linkApiBaseUrl: String = DEFAULT_LINK_API_BASE_URL,
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val addonClient: StremioAddonClient = StremioAddonClient(httpClient, json),
) {
    suspend fun createQrLink(): StremioQrLinkCode = withContext(Dispatchers.IO) {
        val url = "${linkApiBaseUrl.trimEnd('/')}/v2/create?type=Create"
        val result = executeGetResult(url)
        val obj = result.jsonObject
        val code = obj.str("code") ?: throw StremioAccountException("qr_missing_code")
        val link = obj.str("link") ?: throw StremioAccountException("qr_missing_link")
        val qrcode = obj.str("qrcode").orEmpty()
        StremioQrLinkCode(code = code, link = link, qrCodeUrl = qrcode)
    }

    /**
     * Polls `link.stremio.com/api/v2/read?type=Read&code=<code>`.
     * Returns the Stremio `authKey` once linked, or `null` ONLY on exact pending error code 101.
     * Expired/invalid/other error codes throw [StremioAccountException] so callers stop polling.
     */
    suspend fun readQrLink(code: String): String? = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(code, Charsets.UTF_8.name())
        val url = "${linkApiBaseUrl.trimEnd('/')}/v2/read?type=Read&code=$encoded"
        val request = Request.Builder().url(url).get().build()
        val body = executeRaw(request)
        val root = parseRootObject(body)
        val errorObj = root["error"] as? JsonObject
        if (errorObj != null) {
            val apiCode = errorObj.long("code")
            if (apiCode == QR_CODE_PENDING) {
                return@withContext null
            }
            val codeName = when (apiCode) {
                QR_CODE_EXPIRED -> "qr_expired"
                else -> "qr_api_error_${apiCode ?: "unknown"}"
            }
            throw StremioAccountException(errorCode = codeName, apiErrorCode = apiCode)
        }
        val resultObj = root["result"] as? JsonObject ?: return@withContext null
        resultObj.str("authKey")
    }

    suspend fun loginWithPassword(
        email: String,
        password: String,
    ): StremioAuthSession = withContext(Dispatchers.IO) {
        val payload = buildJsonObject {
            put("type", JsonPrimitive("Login"))
            put("email", JsonPrimitive(email))
            put("password", JsonPrimitive(password))
            put("facebook", JsonPrimitive(false))
        }
        val result = executePostResult("login", payload).jsonObject
        val authKey = result.str("authKey")
            ?: throw StremioAccountException("login_missing_auth_key")
        val userObj = result["user"] as? JsonObject
            ?: throw StremioAccountException("login_missing_user")
        StremioAuthSession(authKey = authKey, user = parseUser(userObj))
    }

    suspend fun getUser(authKey: String): StremioUser = withContext(Dispatchers.IO) {
        val payload = buildJsonObject {
            put("type", JsonPrimitive("GetUser"))
            put("authKey", JsonPrimitive(authKey))
        }
        val result = executePostResult("getUser", payload).jsonObject
        parseUser(result)
    }

    suspend fun getAddonCollection(
        authKey: String,
        update: Boolean = true,
    ): List<AddonDescriptor> = withContext(Dispatchers.IO) {
        val payload = buildJsonObject {
            put("type", JsonPrimitive("AddonCollectionGet"))
            put("authKey", JsonPrimitive(authKey))
            put("update", JsonPrimitive(update))
        }
        val result = executePostResult("addonCollectionGet", payload).jsonObject
        val addonsArray = result["addons"] as? JsonArray ?: return@withContext emptyList()
        addonsArray.mapNotNull { el ->
            (el as? JsonObject)?.let(::parseAddonDescriptor)
        }
    }

    suspend fun getLibraryMeta(authKey: String): Map<String, Long> = withContext(Dispatchers.IO) {
        val payload = buildJsonObject {
            put("authKey", JsonPrimitive(authKey))
            put("collection", JsonPrimitive(LIBRARY_COLLECTION))
        }
        val result = executePostResult("datastoreMeta", payload).jsonArray
        val map = LinkedHashMap<String, Long>(result.size)
        for (entry in result) {
            val pair = entry as? JsonArray ?: continue
            if (pair.size < 2) continue
            val id = pair[0].jsonPrimitive.contentOrNull ?: continue
            val mtimeMs = pair[1].jsonPrimitive.longOrNull
                ?: pair[1].jsonPrimitive.contentOrNull?.let(::parseIsoOrEpochMs)
                ?: continue
            map[id] = mtimeMs
        }
        map
    }

    suspend fun getLibraryItems(
        authKey: String,
        ids: List<String> = emptyList(),
        all: Boolean = ids.isEmpty(),
    ): List<StremioLibraryItem> = withContext(Dispatchers.IO) {
        val payload = buildJsonObject {
            put("authKey", JsonPrimitive(authKey))
            put("collection", JsonPrimitive(LIBRARY_COLLECTION))
            put("ids", JsonArray(ids.map { JsonPrimitive(it) }))
            put("all", JsonPrimitive(all))
        }
        val result = executePostResult("datastoreGet", payload).jsonArray
        result.mapNotNull { el ->
            (el as? JsonObject)?.let(::parseLibraryItem)
        }
    }

    /**
     * Pushes library changes to `datastorePut`. Requires explicit `{"result":{"success":true}}`
     * acknowledgement; returns `false` (or throws on transport/API error) if not positively acknowledged.
     */
    suspend fun putLibraryItems(
        authKey: String,
        changes: List<StremioLibraryItem>,
    ): Boolean = withContext(Dispatchers.IO) {
        if (changes.isEmpty()) return@withContext true
        val payload = buildJsonObject {
            put("authKey", JsonPrimitive(authKey))
            put("collection", JsonPrimitive(LIBRARY_COLLECTION))
            put("changes", buildJsonArray { changes.forEach { add(serializeLibraryItem(it)) } })
        }
        val result = executePostResult("datastorePut", payload, oneShot = true) as? JsonObject
            ?: throw StremioAccountException("datastore_put_invalid_result")
        result.bool("success") == true
    }

    suspend fun logout(authKey: String): Boolean = withContext(Dispatchers.IO) {
        val payload = buildJsonObject {
            put("type", JsonPrimitive("Logout"))
            put("authKey", JsonPrimitive(authKey))
        }
        val result = executePostResult("logout", payload) as? JsonObject
        result?.bool("success") == true
    }

    private fun executeGetResult(url: String): JsonElement {
        val request = Request.Builder().url(url).get().build()
        val body = executeRaw(request)
        val root = parseRootObject(body)
        return unwrapApiResult(root)
    }

    private fun executePostResult(
        path: String,
        payload: JsonObject,
        oneShot: Boolean = false,
    ): JsonElement {
        val url = "${apiBaseUrl.trimEnd('/')}/$path"
        val bodyStr = json.encodeToString(JsonObject.serializer(), payload)
        val requestBody = if (oneShot) {
            oneShotJsonBody(bodyStr)
        } else {
            bodyStr.toRequestBody(JSON_MEDIA_TYPE)
        }
        val request = Request.Builder()
            .url(url)
            .header("content-type", "application/json")
            .post(requestBody)
            .build()
        val raw = executeRaw(request)
        val root = parseRootObject(raw)
        return unwrapApiResult(root)
    }

    private fun oneShotJsonBody(body: String): RequestBody {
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

    private fun executeRaw(request: Request): String =
        try {
            httpClient.newCall(request).execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw StremioAccountException(
                        errorCode = "http_${response.code}",
                        httpStatus = response.code,
                    )
                }
                rawBody
            }
        } catch (e: StremioAccountException) {
            throw e
        } catch (e: IOException) {
            throw StremioAccountException(
                errorCode = "network_error",
                cause = e,
            )
        }

    private fun parseRootObject(body: String): JsonObject =
        try {
            json.parseToJsonElement(body).jsonObject
        } catch (e: Exception) {
            throw StremioAccountException(errorCode = "invalid_json", cause = e)
        }

    private fun unwrapApiResult(root: JsonObject): JsonElement {
        val err = root["error"] as? JsonObject
        if (err != null) {
            val code = err.long("code")
            throw StremioAccountException(
                errorCode = "api_error_${code ?: "unknown"}",
                apiErrorCode = code,
            )
        }
        return root["result"]
            ?: throw StremioAccountException(errorCode = "missing_result")
    }

    private fun parseUser(obj: JsonObject): StremioUser {
        val traktObj = obj["trakt"] as? JsonObject
        val traktToken = traktObj?.str("access_token")
        val traktCreatedAt = traktObj?.long("created_at")
        val traktExpiresIn = traktObj?.long("expires_in")
        val traktExpiresAt = if (traktCreatedAt != null && traktExpiresIn != null) {
            traktCreatedAt + traktExpiresIn
        } else {
            null
        }
        return StremioUser(
            id = obj.str("_id") ?: "unknown",
            email = obj.str("email"),
            traktLinked = !traktToken.isNullOrBlank(),
            traktExpiresAtEpochSec = traktExpiresAt,
            lastModifiedIso = obj.str("lastModified"),
        )
    }

    private fun parseAddonDescriptor(obj: JsonObject): AddonDescriptor? {
        val transportUrl = obj.str("transportUrl") ?: return null
        val manifestObj = obj["manifest"] as? JsonObject ?: return null
        val flagsObj = obj["flags"] as? JsonObject
        return AddonDescriptor(
            transportUrl = transportUrl,
            transportName = obj.str("transportName") ?: "http",
            manifest = addonClient.parseManifest(manifestObj),
            flags = AddonFlags(
                official = flagsObj?.bool("official") ?: false,
                protected = flagsObj?.bool("protected") ?: false,
            ),
        )
    }

    internal fun parseLibraryItem(obj: JsonObject): StremioLibraryItem? {
        val id = obj.str("_id") ?: return null
        val name = obj.str("name") ?: id
        val type = obj.str("type") ?: "other"
        val mtimeMs = obj.str("_mtime")?.let(::parseIsoOrEpochMs)
            ?: obj.long("_mtime")
            ?: 0L
        val ctimeMs = obj.str("_ctime")?.let(::parseIsoOrEpochMs)
            ?: obj.long("_ctime")
        val stateObj = obj["state"] as? JsonObject
        val state = LibraryItemState(
            lastWatchedEpochMs = stateObj?.str("lastWatched")?.let(::parseIsoOrEpochMs)
                ?: stateObj?.long("lastWatched"),
            timeWatchedMs = stateObj?.long("timeWatched") ?: 0L,
            timeOffsetMs = stateObj?.long("timeOffset") ?: 0L,
            overallTimeWatchedMs = stateObj?.long("overallTimeWatched") ?: 0L,
            timesWatched = stateObj?.int("timesWatched") ?: 0,
            flaggedWatched = stateObj?.int("flaggedWatched") ?: 0,
            durationMs = stateObj?.long("duration") ?: 0L,
            videoId = stateObj?.str("video_id"),
            watchedBitfield = stateObj?.str("watched"),
            noNotif = stateObj?.bool("noNotif") ?: false,
        )
        val hintsObj = obj["behaviorHints"] as? JsonObject
        return StremioLibraryItem(
            id = id,
            name = name,
            type = type,
            poster = obj.str("poster"),
            posterShape = obj.str("posterShape") ?: "poster",
            removed = obj.bool("removed") ?: false,
            temp = obj.bool("temp") ?: false,
            ctimeEpochMs = ctimeMs,
            mtimeEpochMs = mtimeMs,
            state = state,
            defaultVideoId = hintsObj?.str("defaultVideoId"),
            rawWireJson = json.encodeToString(JsonObject.serializer(), obj),
        )
    }

    /**
     * Merges known mutated fields onto the item's original wire JSON object (when present)
     * so unknown top-level and `behaviorHints` fields (`featuredVideoId`, `hasScheduledVideos`,
     * `isLive`, etc.) survive round-trip writes intact.
     */
    internal fun serializeLibraryItem(item: StremioLibraryItem): JsonObject {
        val baseObj: Map<String, JsonElement> = item.rawWireJson?.let { raw ->
            runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
        }.orEmpty()
        val baseState: Map<String, JsonElement> = (baseObj["state"] as? JsonObject).orEmpty()
        val baseHints: Map<String, JsonElement> = (baseObj["behaviorHints"] as? JsonObject).orEmpty()

        val mergedState = LinkedHashMap<String, JsonElement>(baseState)
        mergedState["lastWatched"] = item.state.lastWatchedEpochMs
            ?.let { JsonPrimitive(Instant.ofEpochMilli(it).toString()) } ?: JsonNull
        mergedState["timeWatched"] = JsonPrimitive(item.state.timeWatchedMs)
        mergedState["timeOffset"] = JsonPrimitive(item.state.timeOffsetMs)
        mergedState["overallTimeWatched"] = JsonPrimitive(item.state.overallTimeWatchedMs)
        mergedState["timesWatched"] = JsonPrimitive(item.state.timesWatched)
        mergedState["flaggedWatched"] = JsonPrimitive(item.state.flaggedWatched)
        mergedState["duration"] = JsonPrimitive(item.state.durationMs)
        mergedState["video_id"] = item.state.videoId?.let(::JsonPrimitive) ?: JsonNull
        mergedState["watched"] = item.state.watchedBitfield?.let(::JsonPrimitive) ?: JsonNull
        mergedState["noNotif"] = JsonPrimitive(item.state.noNotif)

        val mergedHints = LinkedHashMap<String, JsonElement>(baseHints)
        item.defaultVideoId?.let { mergedHints["defaultVideoId"] = JsonPrimitive(it) }

        val mergedRoot = LinkedHashMap<String, JsonElement>(baseObj)
        mergedRoot["_id"] = JsonPrimitive(item.id)
        mergedRoot["name"] = JsonPrimitive(item.name)
        mergedRoot["type"] = JsonPrimitive(item.type)
        mergedRoot["poster"] = item.poster?.let(::JsonPrimitive) ?: JsonNull
        mergedRoot["posterShape"] = JsonPrimitive(item.posterShape)
        mergedRoot["removed"] = JsonPrimitive(item.removed)
        mergedRoot["temp"] = JsonPrimitive(item.temp)
        mergedRoot["_ctime"] = item.ctimeEpochMs
            ?.let { JsonPrimitive(Instant.ofEpochMilli(it).toString()) } ?: JsonNull
        mergedRoot["_mtime"] = JsonPrimitive(Instant.ofEpochMilli(item.mtimeEpochMs).toString())
        mergedRoot["state"] = JsonObject(mergedState)
        mergedRoot["behaviorHints"] = JsonObject(mergedHints)
        return JsonObject(mergedRoot)
    }

    private fun parseIsoOrEpochMs(raw: String): Long? =
        raw.toLongOrNull() ?: runCatching { Instant.parse(raw).toEpochMilli() }.getOrNull()

    companion object {
        const val DEFAULT_API_BASE_URL = "https://api.strem.io/api"
        const val DEFAULT_LINK_API_BASE_URL = "https://link.stremio.com/api"
        const val LIBRARY_COLLECTION = "libraryItem"
        private const val QR_CODE_PENDING = 101L
        private const val QR_CODE_EXPIRED = 102L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }
}
