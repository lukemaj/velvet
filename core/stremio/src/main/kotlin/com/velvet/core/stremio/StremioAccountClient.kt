package com.velvet.core.stremio

import com.velvet.core.model.AddonDescriptor
import com.velvet.core.model.AddonFlags
import com.velvet.core.model.LibraryItemState
import com.velvet.core.model.StremioLibraryItem
import com.velvet.core.model.StremioQrLinkCode
import com.velvet.core.model.StremioUser
import com.velvet.core.model.TelemetryRedactor
import java.io.IOException
import java.net.URLEncoder
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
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
import okhttp3.RequestBody.Companion.toRequestBody

data class StremioAuthSession(
    val authKey: String,
    val user: StremioUser,
) {
    override fun toString(): String = "StremioAuthSession(user=$user, authKey=[REDACTED])"
}

class StremioAccountException(
    message: String,
    val apiErrorCode: Long? = null,
    val httpStatus: Int? = null,
    cause: Throwable? = null,
) : IOException(TelemetryRedactor.redactText(message), cause)

/**
 * Pure Kotlin Stremio account & datastore client matching `Stremio/stremio-core`:
 * - QR sign-in (`link.stremio.com/api/v2/create|read`)
 * - User & Trakt link inspection (`api.strem.io/api/getUser`, `login`, `logout`)
 * - Addon collection (`api.strem.io/api/addonCollectionGet`)
 * - Library datastore sync (`datastoreMeta`, `datastoreGet`, `datastorePut`)
 */
class StremioAccountClient(
    private val httpClient: OkHttpClient = OkHttpClient(),
    private val apiBaseUrl: String = DEFAULT_API_BASE_URL,
    private val linkApiBaseUrl: String = DEFAULT_LINK_API_BASE_URL,
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val addonClient: StremioAddonClient = StremioAddonClient(httpClient, json),
) {
    suspend fun createQrLink(): StremioQrLinkCode = withContext(Dispatchers.IO) {
        val url = "${linkApiBaseUrl.trimEnd('/')}/v2/create?type=Create"
        val result = executeGetResult(url)
        val obj = result.jsonObject
        val code = obj.str("code") ?: throw StremioAccountException("QR link response missing code")
        val link = obj.str("link") ?: throw StremioAccountException("QR link response missing link")
        val qrcode = obj.str("qrcode").orEmpty()
        StremioQrLinkCode(code = code, link = link, qrCodeUrl = qrcode)
    }

    /**
     * Polls `link.stremio.com/api/v2/read?type=Read&code=<code>`.
     * Returns the Stremio `authKey` once linked, or `null` if the user has not completed linking yet.
     */
    suspend fun readQrLink(code: String): String? = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(code, Charsets.UTF_8.name())
        val url = "${linkApiBaseUrl.trimEnd('/')}/v2/read?type=Read&code=$encoded"
        val request = Request.Builder().url(url).get().build()
        val body = executeRaw(request)
        val root = parseRootObject(body, "link_read")
        val errorObj = root["error"] as? JsonObject
        if (errorObj != null) {
            val apiCode = errorObj.long("code")
            // Stremio link API returns error code 101 / "not found" / pending while waiting for scan.
            if (apiCode == 101L || apiCode == 102L || errorObj.str("message")?.contains("not", ignoreCase = true) == true) {
                return@withContext null
            }
            throw StremioAccountException(
                message = "Stremio QR link error: code=$apiCode",
                apiErrorCode = apiCode,
            )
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
            ?: throw StremioAccountException("Login response missing authKey")
        val userObj = result["user"] as? JsonObject
            ?: throw StremioAccountException("Login response missing user")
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
        val result = executePostResult("datastorePut", payload).jsonObject
        result.bool("success") ?: true
    }

    suspend fun logout(authKey: String): Boolean = withContext(Dispatchers.IO) {
        val payload = buildJsonObject {
            put("type", JsonPrimitive("Logout"))
            put("authKey", JsonPrimitive(authKey))
        }
        val result = executePostResult("logout", payload).jsonObject
        result.bool("success") ?: true
    }

    private fun executeGetResult(url: String): kotlinx.serialization.json.JsonElement {
        val request = Request.Builder().url(url).get().build()
        val body = executeRaw(request)
        val root = parseRootObject(body, "get")
        return unwrapApiResult(root)
    }

    private fun executePostResult(path: String, payload: JsonObject): kotlinx.serialization.json.JsonElement {
        val url = "${apiBaseUrl.trimEnd('/')}/$path"
        val bodyStr = json.encodeToString(JsonObject.serializer(), payload)
        val request = Request.Builder()
            .url(url)
            .header("content-type", "application/json")
            .post(bodyStr.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val raw = executeRaw(request)
        val root = parseRootObject(raw, path)
        return unwrapApiResult(root)
    }

    private fun executeRaw(request: Request): String =
        try {
            httpClient.newCall(request).execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw StremioAccountException(
                        message = "Stremio API failed with HTTP ${response.code}",
                        httpStatus = response.code,
                    )
                }
                rawBody
            }
        } catch (e: StremioAccountException) {
            throw e
        } catch (e: IOException) {
            throw StremioAccountException(
                message = "Stremio API network error: ${e.javaClass.simpleName}",
                cause = e,
            )
        }

    private fun parseRootObject(body: String, label: String): JsonObject =
        try {
            json.parseToJsonElement(body).jsonObject
        } catch (e: Exception) {
            throw StremioAccountException("Invalid JSON in Stremio $label response", cause = e)
        }

    private fun unwrapApiResult(root: JsonObject): kotlinx.serialization.json.JsonElement {
        val err = root["error"] as? JsonObject
        if (err != null) {
            val code = err.long("code")
            val msg = err.str("message") ?: "unknown"
            throw StremioAccountException(
                message = "Stremio API error code=$code message=$msg",
                apiErrorCode = code,
            )
        }
        return root["result"]
            ?: throw StremioAccountException("Stremio API response missing result")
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
        )
    }

    internal fun serializeLibraryItem(item: StremioLibraryItem): JsonObject = buildJsonObject {
        put("_id", JsonPrimitive(item.id))
        put("name", JsonPrimitive(item.name))
        put("type", JsonPrimitive(item.type))
        if (item.poster != null) put("poster", JsonPrimitive(item.poster)) else put("poster", JsonNull)
        put("posterShape", JsonPrimitive(item.posterShape))
        put("removed", JsonPrimitive(item.removed))
        put("temp", JsonPrimitive(item.temp))
        put("_ctime", item.ctimeEpochMs?.let { JsonPrimitive(Instant.ofEpochMilli(it).toString()) } ?: JsonNull)
        put("_mtime", JsonPrimitive(Instant.ofEpochMilli(item.mtimeEpochMs).toString()))
        put(
            "state",
            buildJsonObject {
                put(
                    "lastWatched",
                    item.state.lastWatchedEpochMs?.let { JsonPrimitive(Instant.ofEpochMilli(it).toString()) }
                        ?: JsonNull,
                )
                put("timeWatched", JsonPrimitive(item.state.timeWatchedMs))
                put("timeOffset", JsonPrimitive(item.state.timeOffsetMs))
                put("overallTimeWatched", JsonPrimitive(item.state.overallTimeWatchedMs))
                put("timesWatched", JsonPrimitive(item.state.timesWatched))
                put("flaggedWatched", JsonPrimitive(item.state.flaggedWatched))
                put("duration", JsonPrimitive(item.state.durationMs))
                if (item.state.videoId != null) {
                    put("video_id", JsonPrimitive(item.state.videoId))
                } else {
                    put("video_id", JsonNull)
                }
                if (item.state.watchedBitfield != null) {
                    put("watched", JsonPrimitive(item.state.watchedBitfield))
                } else {
                    put("watched", JsonNull)
                }
                put("noNotif", JsonPrimitive(item.state.noNotif))
            },
        )
        put(
            "behaviorHints",
            buildJsonObject {
                item.defaultVideoId?.let { put("defaultVideoId", JsonPrimitive(it)) }
            },
        )
    }

    private fun parseIsoOrEpochMs(raw: String): Long? =
        raw.toLongOrNull() ?: runCatching { Instant.parse(raw).toEpochMilli() }.getOrNull()

    companion object {
        const val DEFAULT_API_BASE_URL = "https://api.strem.io/api"
        const val DEFAULT_LINK_API_BASE_URL = "https://link.stremio.com/api"
        const val LIBRARY_COLLECTION = "libraryItem"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
