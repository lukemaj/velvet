package com.velvet.core.stremio

import com.velvet.core.model.*
import java.io.IOException
import java.net.URLEncoder
import java.time.Instant
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

data class StremioAuthSession(val authKey: String, val user: StremioUser) {
    override fun toString(): String = "StremioAuthSession(user=$user, authKey=[REDACTED])"
}

class StremioAccountException(val errorCode: String, val apiErrorCode: Long? = null, val httpStatus: Int? = null, cause: Throwable? = null) : IOException(errorCode, cause)

/**
 * Pure Kotlin Stremio account & datastore client matching `Stremio/stremio-core`.
 */
class StremioAccountClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val apiBaseUrl: String = DEFAULT_API_BASE_URL,
    private val linkApiBaseUrl: String = DEFAULT_LINK_API_BASE_URL,
    private val json: Json = SharedJson,
    private val addonClient: StremioAddonClient = StremioAddonClient(httpClient, json),
) {
    suspend fun createQrLink(): StremioQrLinkCode {
        val obj = unwrapApiResult(executeGetObject("${linkApiBaseUrl.trimEnd('/')}/v2/create?type=Create")).jsonObject
        return StremioQrLinkCode(
            code = obj.str("code") ?: throw StremioAccountException("qr_missing_code"),
            link = obj.str("link") ?: throw StremioAccountException("qr_missing_link"),
            qrCodeUrl = obj.str("qrcode").orEmpty(),
        )
    }

    /** Returns `authKey` once linked, `null` ONLY on pending code 101; other errors throw [StremioAccountException]. */
    suspend fun readQrLink(code: String): String? {
        val encoded = URLEncoder.encode(code, Charsets.UTF_8.name())
        val root = executeGetObject("${linkApiBaseUrl.trimEnd('/')}/v2/read?type=Read&code=$encoded")
        root.obj("error")?.let { err ->
            val apiCode = err.long("code")
            if (apiCode == QR_CODE_PENDING) return null
            val name = if (apiCode == QR_CODE_EXPIRED) "qr_expired" else "qr_api_error_${apiCode ?: "unknown"}"
            throw StremioAccountException(errorCode = name, apiErrorCode = apiCode)
        }
        return root.obj("result")?.str("authKey")
    }

    suspend fun loginWithPassword(email: String, password: String): StremioAuthSession {
        val result = executePostResult(
            "login",
            buildJsonObject {
                put("type", JsonPrimitive("Login"))
                put("email", JsonPrimitive(email))
                put("password", JsonPrimitive(password))
                put("facebook", JsonPrimitive(false))
            },
        ).jsonObject
        val authKey = result.str("authKey") ?: throw StremioAccountException("login_missing_auth_key")
        val userObj = result.obj("user") ?: throw StremioAccountException("login_missing_user")
        return StremioAuthSession(authKey = authKey, user = parseUser(userObj))
    }

    suspend fun getUser(authKey: String): StremioUser = parseUser(
        executePostResult(
            "getUser",
            buildJsonObject {
                put("type", JsonPrimitive("GetUser"))
                put("authKey", JsonPrimitive(authKey))
            },
        ).jsonObject,
    )

    suspend fun getAddonCollection(authKey: String, update: Boolean = true): List<AddonDescriptor> {
        val result = executePostResult(
            "addonCollectionGet",
            buildJsonObject {
                put("type", JsonPrimitive("AddonCollectionGet"))
                put("authKey", JsonPrimitive(authKey))
                put("update", JsonPrimitive(update))
            },
        ).jsonObject
        return result.arr("addons")?.mapNotNull { (it as? JsonObject)?.let(::parseAddonDescriptor) }.orEmpty()
    }

    suspend fun getLibraryMeta(authKey: String): Map<String, Long> {
        val result = executePostResult(
            "datastoreMeta",
            buildJsonObject {
                put("authKey", JsonPrimitive(authKey))
                put("collection", JsonPrimitive(LIBRARY_COLLECTION))
            },
        ).jsonArray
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
        return map
    }

    suspend fun getLibraryItems(
        authKey: String,
        ids: List<String> = emptyList(),
        all: Boolean = ids.isEmpty(),
    ): List<StremioLibraryItem> {
        val result = executePostResult(
            "datastoreGet",
            buildJsonObject {
                put("authKey", JsonPrimitive(authKey))
                put("collection", JsonPrimitive(LIBRARY_COLLECTION))
                put("ids", JsonArray(ids.map(::JsonPrimitive)))
                put("all", JsonPrimitive(all))
            },
        ).jsonArray
        return result.mapNotNull { (it as? JsonObject)?.let(::parseLibraryItem) }
    }

    suspend fun putLibraryItems(authKey: String, changes: List<StremioLibraryItem>): Boolean {
        if (changes.isEmpty()) return true
        val payload = buildJsonObject {
            put("authKey", JsonPrimitive(authKey))
            put("collection", JsonPrimitive(LIBRARY_COLLECTION))
            put("changes", buildJsonArray { changes.forEach { add(serializeLibraryItem(it)) } })
        }
        val result = executePostResult("datastorePut", payload, oneShot = true) as? JsonObject
            ?: throw StremioAccountException("datastore_put_invalid_result")
        return result.bool("success") == true
    }

    suspend fun logout(authKey: String): Boolean {
        val result = executePostResult(
            "logout",
            buildJsonObject {
                put("type", JsonPrimitive("Logout"))
                put("authKey", JsonPrimitive(authKey))
            },
        ) as? JsonObject
        return result?.bool("success") == true
    }

    private suspend fun executeGetObject(url: String): JsonObject =
        json.parseObjectOrThrow(executeRaw(Request.Builder().url(url).get().build())) {
            StremioAccountException("invalid_json", cause = it)
        }

    private suspend fun executePostResult(path: String, payload: JsonObject, oneShot: Boolean = false): JsonElement {
        val bodyStr = json.encodeToString(JsonObject.serializer(), payload)
        val reqBody = if (oneShot) oneShotJsonBody(bodyStr) else bodyStr.toRequestBody(JSON_MEDIA_TYPE)
        val request = Request.Builder()
            .url("${apiBaseUrl.trimEnd('/')}/$path")
            .header("content-type", "application/json")
            .post(reqBody)
            .build()
        val root = json.parseObjectOrThrow(executeRaw(request)) { StremioAccountException("invalid_json", cause = it) }
        return unwrapApiResult(root)
    }

    private suspend fun executeRaw(request: Request): String {
        val resp = httpClient.executeText(request, cancellable = false) { e ->
            (e as? StremioAccountException) ?: StremioAccountException("network_error", cause = e)
        }
        if (!resp.isSuccessful) throw StremioAccountException("http_${resp.code}", httpStatus = resp.code)
        return resp.body
    }

    private fun unwrapApiResult(root: JsonObject): JsonElement {
        root.obj("error")?.let { err ->
            val code = err.long("code")
            throw StremioAccountException("api_error_${code ?: "unknown"}", apiErrorCode = code)
        }
        return root["result"] ?: throw StremioAccountException("missing_result")
    }

    private fun parseUser(obj: JsonObject): StremioUser {
        val trakt = obj.obj("trakt")
        val expiresAt = trakt?.long("created_at")?.let { c -> trakt.long("expires_in")?.let { c + it } }
        return StremioUser(
            id = obj.str("_id") ?: "unknown",
            email = obj.str("email"),
            traktLinked = !trakt?.str("access_token").isNullOrBlank(),
            traktExpiresAtEpochSec = expiresAt,
            lastModifiedIso = obj.str("lastModified"),
        )
    }

    private fun parseAddonDescriptor(obj: JsonObject): AddonDescriptor? {
        val transportUrl = obj.str("transportUrl") ?: return null
        val manifestObj = obj.obj("manifest") ?: return null
        val flags = obj.obj("flags")
        return AddonDescriptor(
            transportUrl = transportUrl,
            transportName = obj.str("transportName") ?: "http",
            manifest = addonClient.parseManifest(manifestObj),
            flags = AddonFlags(flags?.bool("official") ?: false, flags?.bool("protected") ?: false),
        )
    }

    internal fun parseLibraryItem(obj: JsonObject): StremioLibraryItem? {
        val id = obj.str("_id") ?: return null
        val stateObj = obj.obj("state")
        val state = LibraryItemState(
            lastWatchedEpochMs = stateObj?.str("lastWatched")?.let(::parseIsoOrEpochMs) ?: stateObj?.long("lastWatched"),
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
        return StremioLibraryItem(
            id = id,
            name = obj.str("name") ?: id,
            type = obj.str("type") ?: "other",
            poster = obj.str("poster"),
            posterShape = obj.str("posterShape") ?: "poster",
            removed = obj.bool("removed") ?: false,
            temp = obj.bool("temp") ?: false,
            ctimeEpochMs = obj.str("_ctime")?.let(::parseIsoOrEpochMs) ?: obj.long("_ctime"),
            mtimeEpochMs = obj.str("_mtime")?.let(::parseIsoOrEpochMs) ?: obj.long("_mtime") ?: 0L,
            state = state,
            defaultVideoId = obj.obj("behaviorHints")?.str("defaultVideoId"),
            rawWireJson = json.encodeToString(JsonObject.serializer(), obj),
        )
    }

    internal fun serializeLibraryItem(item: StremioLibraryItem): JsonObject {
        val baseObj: Map<String, JsonElement> = item.rawWireJson
            ?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() }.orEmpty()
        val mergedState = LinkedHashMap<String, JsonElement>((baseObj["state"] as? JsonObject).orEmpty()).apply {
            put("lastWatched", item.state.lastWatchedEpochMs?.let { JsonPrimitive(Instant.ofEpochMilli(it).toString()) } ?: JsonNull)
            put("timeWatched", JsonPrimitive(item.state.timeWatchedMs))
            put("timeOffset", JsonPrimitive(item.state.timeOffsetMs))
            put("overallTimeWatched", JsonPrimitive(item.state.overallTimeWatchedMs))
            put("timesWatched", JsonPrimitive(item.state.timesWatched))
            put("flaggedWatched", JsonPrimitive(item.state.flaggedWatched))
            put("duration", JsonPrimitive(item.state.durationMs))
            put("video_id", item.state.videoId?.let(::JsonPrimitive) ?: JsonNull)
            put("watched", item.state.watchedBitfield?.let(::JsonPrimitive) ?: JsonNull)
            put("noNotif", JsonPrimitive(item.state.noNotif))
        }
        val mergedHints = LinkedHashMap<String, JsonElement>((baseObj["behaviorHints"] as? JsonObject).orEmpty()).apply {
            item.defaultVideoId?.let { put("defaultVideoId", JsonPrimitive(it)) }
        }
        val mergedRoot = LinkedHashMap<String, JsonElement>(baseObj).apply {
            put("_id", JsonPrimitive(item.id))
            put("name", JsonPrimitive(item.name))
            put("type", JsonPrimitive(item.type))
            put("poster", item.poster?.let(::JsonPrimitive) ?: JsonNull)
            put("posterShape", JsonPrimitive(item.posterShape))
            put("removed", JsonPrimitive(item.removed))
            put("temp", JsonPrimitive(item.temp))
            put("_ctime", item.ctimeEpochMs?.let { JsonPrimitive(Instant.ofEpochMilli(it).toString()) } ?: JsonNull)
            put("_mtime", JsonPrimitive(Instant.ofEpochMilli(item.mtimeEpochMs).toString()))
            put("state", JsonObject(mergedState))
            put("behaviorHints", JsonObject(mergedHints))
        }
        return JsonObject(mergedRoot)
    }

    companion object {
        const val DEFAULT_API_BASE_URL = "https://api.strem.io/api"
        const val DEFAULT_LINK_API_BASE_URL = "https://link.stremio.com/api"
        const val LIBRARY_COLLECTION = "libraryItem"
        private const val QR_CODE_PENDING = 101L
        private const val QR_CODE_EXPIRED = 102L

        fun defaultHttpClient(): OkHttpClient = defaultStremioHttpClient()
    }
}
