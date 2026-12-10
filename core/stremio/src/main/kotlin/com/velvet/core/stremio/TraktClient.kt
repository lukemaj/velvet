package com.velvet.core.stremio

import com.velvet.core.model.*
import java.io.IOException
import java.time.Instant
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.*
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** Captured Trakt session identity attached to every credential-bearing request via [TraktSessionInterceptor]. */
data class TraktRequestSession(val sessionId: String, val attachBearer: Boolean = true)

/** Coroutine-scoped Trakt session context read by [TraktClient] when building credential-bearing requests. */
class TraktSessionContext(val session: TraktRequestSession) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TraktSessionContext>
}

/** Thrown by [TraktSessionInterceptor] when the live Trakt session no longer matches the request's captured session. */
class TraktSessionInvalidatedException(message: String = "trakt_session_invalidated") : IOException(message)

/**
 * Single enforcement boundary for credential-bearing Trakt requests: verifies the request's captured
 * [TraktRequestSession] tag right before network dispatch (including any OkHttp follow-up), attaches
 * `Authorization: Bearer <token>` when [TraktRequestSession.attachBearer] is true, and aborts with
 * [TraktSessionInvalidatedException] if the session changed or its token was cleared.
 */
class TraktSessionInterceptor(
    private val resolveCurrentToken: (expectedSessionId: String) -> String?,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val req = chain.request()
        val tagged = req.tag(TraktRequestSession::class.java) ?: return chain.proceed(req)
        val liveToken = resolveCurrentToken(tagged.sessionId)?.takeIf { it.isNotBlank() }
            ?: throw TraktSessionInvalidatedException()
        val builder = req.newBuilder()
        if (tagged.attachBearer) builder.header("authorization", "Bearer $liveToken") else builder.removeHeader("authorization")
        return chain.proceed(builder.build())
    }
}

sealed interface TraktDevicePollResult {
    data class Authorized(val token: TraktToken) : TraktDevicePollResult
    data object Pending : TraktDevicePollResult
    data object SlowDown : TraktDevicePollResult
    data object Expired : TraktDevicePollResult
    data object Denied : TraktDevicePollResult
    data object AlreadyUsed : TraktDevicePollResult
    data object InvalidCode : TraktDevicePollResult
}

data class TraktSyncCounts(
    val addedMovies: Int = 0, val addedShows: Int = 0, val existingMovies: Int = 0, val existingShows: Int = 0,
    val deletedMovies: Int = 0, val deletedShows: Int = 0, val notFoundMovies: Int = 0, val notFoundShows: Int = 0,
) {
    val totalNotFound: Int get() = notFoundMovies + notFoundShows
}

data class TraktHistoryEntry(
    val historyId: Long, val watchedAtEpochMs: Long, val mediaType: TraktMediaType, val ids: TraktMediaIds,
    val season: Int? = null, val episode: Int? = null,
)

class TraktApiException(val errorCode: String, val httpStatus: Int? = null, cause: Throwable? = null, val serverDateEpochMs: Long? = null) : IOException(errorCode, cause)

/**
 * Pure Kotlin Trakt API v2 client with zero embedded secrets.
 */
class TraktClient private constructor(
    private val httpClient: OkHttpClient,
    private val apiBaseUrl: String,
    private val authBaseUrl: String,
    private val json: Json,
    private val requireSessionContext: Boolean,
) {
    constructor(
        httpClient: OkHttpClient = defaultHttpClient(),
        apiBaseUrl: String = DEFAULT_API_BASE_URL,
        authBaseUrl: String = DEFAULT_AUTH_BASE_URL,
        json: Json = SharedJson,
    ) : this(httpClient, apiBaseUrl, authBaseUrl, json, requireSessionContext = false)

    /** Returns a [TraktClient] sharing the same connection pool with redirects disabled and [TraktSessionInterceptor] enforcing every credential-bearing network exchange. */
    fun withSessionGuard(resolveCurrentToken: (expectedSessionId: String) -> String?): TraktClient {
        val guard = TraktSessionInterceptor(resolveCurrentToken)
        return TraktClient(
            httpClient = httpClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor(guard)
                .addNetworkInterceptor(guard)
                .build(),
            apiBaseUrl = apiBaseUrl,
            authBaseUrl = authBaseUrl,
            json = json,
            requireSessionContext = true,
        )
    }
    suspend fun requestDeviceCode(credentials: TraktClientCredentials): TraktDeviceCode {
        val obj = parseObject(executeJson(authBaseUrl, "POST", "/oauth/device/code", credentials, null, buildJsonObject { put("client_id", JsonPrimitive(credentials.clientId)) }).body)
        return TraktDeviceCode(obj.str("device_code") ?: throw TraktApiException("missing_device_code"), obj.str("user_code") ?: throw TraktApiException("missing_user_code"), obj.str("verification_url") ?: "https://trakt.tv/activate", obj.int("expires_in") ?: 600, obj.int("interval") ?: 5)
    }

    suspend fun pollDeviceToken(credentials: TraktClientCredentials, deviceCode: String): TraktDevicePollResult {
        val request = buildRequest(authBaseUrl, "POST", "/oauth/device/token", credentials, null, buildJsonObject {
            put("code", JsonPrimitive(deviceCode)); put("client_id", JsonPrimitive(credentials.clientId)); put("client_secret", JsonPrimitive(credentials.clientSecret))
        })
        val resp = httpClient.executeText(request, cancellable = false) { TraktApiException("network_error", cause = it) }
        return when (resp.code) {
            200 -> TraktDevicePollResult.Authorized(parseToken(parseObject(resp.body)))
            400 -> TraktDevicePollResult.Pending; 404 -> TraktDevicePollResult.InvalidCode; 409 -> TraktDevicePollResult.AlreadyUsed
            410 -> TraktDevicePollResult.Expired; 418 -> TraktDevicePollResult.Denied; 429 -> TraktDevicePollResult.SlowDown
            else -> throw TraktApiException("http_${resp.code}", httpStatus = resp.code)
        }
    }

    suspend fun refreshToken(credentials: TraktClientCredentials, refreshToken: String): TraktToken = parseToken(
        parseObject(executeJson(authBaseUrl, "POST", "/oauth/token", credentials, null, buildJsonObject {
            put("refresh_token", JsonPrimitive(refreshToken)); put("client_id", JsonPrimitive(credentials.clientId))
            put("client_secret", JsonPrimitive(credentials.clientSecret)); put("grant_type", JsonPrimitive("refresh_token"))
        }, requireSessionTag = true).body),
    )

    suspend fun fetchRatings(clientId: String, type: String, imdbId: String): TraktRating? {
        val cleanClientId = clientId.trim().ifEmpty { return null }
        val cleanId = imdbId.trim().takeIf { IMDB_ID_REGEX.matches(it) } ?: return null
        val segment = when (type.trim().lowercase()) { "movie" -> "movies"; "series", "show" -> "shows"; else -> return null }
        val request = Request.Builder().url("${apiBaseUrl.trimEnd('/')}/$segment/$cleanId/ratings")
            .header("content-type", "application/json").header("trakt-api-version", TRAKT_API_VERSION).header("trakt-api-key", cleanClientId).get().build()
        val resp = httpClient.executeBlocking(request, { TraktApiException("network_error", cause = it) }) { res ->
            if (res.code == 404) return@executeBlocking null
            if (!res.isSuccessful) throw TraktApiException("http_${res.code}", res.code, serverDateEpochMs = res.headers.getDate("Date")?.time)
            res.body?.string().orEmpty()
        } ?: return null
        val obj = parseObject(resp); val rating = obj.double("rating") ?: return null; val votes = obj.int("votes") ?: return null
        return if (!rating.isFinite() || rating <= 0.0 || rating > 10.0 || votes <= 0) null else TraktRating(rating, votes)
    }

    suspend fun scrobble(credentials: TraktClientCredentials, accessToken: String, request: TraktScrobbleRequest): TraktScrobbleResult {
        val endpoint = when (request.action) {
            TraktScrobbleAction.START -> "/scrobble/start"; TraktScrobbleAction.PAUSE -> "/scrobble/pause"; TraktScrobbleAction.STOP -> "/scrobble/stop"
        }
        val session = currentCoroutineContext()[TraktSessionContext]?.session
        val httpReq = buildRequest(apiBaseUrl, "POST", endpoint, credentials, accessToken, buildScrobblePayload(request), session)
        return httpClient.executeBlocking(httpReq, { if (it is TraktSessionInvalidatedException) it else TraktApiException("network_error", cause = it) }) { res ->
            val serverDate = res.headers.getDate("Date")?.time
            if (!res.isSuccessful && res.code != 409) throw TraktApiException("http_${res.code}", res.code, serverDateEpochMs = serverDate)
            if (res.code == 409) {
                val c = runCatching { res.body?.string()?.let(::parseObject) }.getOrNull()
                return@executeBlocking TraktScrobbleResult("scrobble", request.progressPercent, true, true, null, c?.str("watched_at")?.let(::parseIsoEpochMs), c?.str("expires_at")?.let(::parseIsoEpochMs), serverDate)
            }
            val raw = try { res.body?.string().orEmpty() } catch (e: IOException) { throw TraktApiException("network_error", res.code, e, serverDate) }
            val obj = try { parseObject(raw) } catch (e: TraktApiException) { throw TraktApiException(e.errorCode, res.code, e, serverDate) }
            val actionStr = obj.str("action") ?: request.action.name.lowercase()
            TraktScrobbleResult(actionStr, obj.double("progress") ?: request.progressPercent, actionStr.equals("scrobble", true) || request.completesHistoryEntry, false, obj.long("id"), serverDateEpochMs = serverDate)
        }
    }

    suspend fun getAccountSlug(credentials: TraktClientCredentials, accessToken: String): String {
        val user = parseObject(executeJson(apiBaseUrl, "GET", "/users/settings", credentials, accessToken, null, bypassSessionGuard = true).body).obj("user")
        return user?.obj("ids")?.str("slug") ?: user?.str("username") ?: throw TraktApiException("missing_user_slug")
    }

    suspend fun getHistory(
        credentials: TraktClientCredentials,
        accessToken: String,
        mediaType: TraktMediaType? = null,
        itemIds: TraktMediaIds? = null,
        startAtEpochMs: Long? = null,
        endAtEpochMs: Long? = null,
        limit: Int = 100,
    ): List<TraktHistoryEntry> {
        val pathBase = when (mediaType) {
            TraktMediaType.MOVIE -> if (itemIds?.trakt != null) "/sync/history/movies/${itemIds.trakt}" else "/sync/history/movies"
            TraktMediaType.SHOW -> if (itemIds?.trakt != null) "/sync/history/shows/${itemIds.trakt}" else "/sync/history/shows"
            TraktMediaType.EPISODE -> if (itemIds?.trakt != null) "/sync/history/shows/${itemIds.trakt}" else "/sync/history/episodes"
            null -> "/sync/history"
        }
        val query = buildList {
            startAtEpochMs?.let { add("start_at=${Instant.ofEpochMilli(it)}") }
            endAtEpochMs?.let { add("end_at=${Instant.ofEpochMilli(it)}") }
        }
        val prefix = if (query.isEmpty()) pathBase else "$pathBase?${query.joinToString("&")}"
        return fetchAllPages(prefix, credentials, accessToken, limit.coerceIn(1, DEFAULT_PAGE_LIMIT), ::parseHistoryEntry)
    }

    suspend fun getLastActivities(credentials: TraktClientCredentials, accessToken: String): TraktLastActivities {
        val obj = parseObject(executeJson(apiBaseUrl, "GET", "/sync/last_activities", credentials, accessToken, null).body)
        return TraktLastActivities(
            allIso = obj.str("all"),
            moviesWatchedAtIso = obj.obj("movies")?.str("watched_at"),
            moviesWatchlistedAtIso = obj.obj("movies")?.str("watchlisted_at"),
            showsWatchlistedAtIso = obj.obj("shows")?.str("watchlisted_at"),
            episodesWatchedAtIso = obj.obj("episodes")?.str("watched_at"),
            listsUpdatedAtIso = obj.obj("lists")?.str("updated_at"),
        )
    }

    suspend fun getWatchlist(credentials: TraktClientCredentials, accessToken: String): List<WatchlistItem> =
        fetchAllPages("/sync/watchlist", credentials, accessToken, parser = ::parseWatchlistItem)

    suspend fun addToWatchlist(
        credentials: TraktClientCredentials,
        accessToken: String,
        mutation: TraktWatchlistMutation,
    ): TraktSyncCounts = parseSyncCounts(
        parseObject(executeJson(apiBaseUrl, "POST", "/sync/watchlist", credentials, accessToken, buildWatchlistPayload(mutation)).body),
    )

    suspend fun removeFromWatchlist(
        credentials: TraktClientCredentials,
        accessToken: String,
        mutation: TraktWatchlistMutation,
    ): TraktSyncCounts = parseSyncCounts(
        parseObject(executeJson(apiBaseUrl, "POST", "/sync/watchlist/remove", credentials, accessToken, buildWatchlistPayload(mutation)).body),
    )

    suspend fun getPersonalLists(credentials: TraktClientCredentials, accessToken: String): List<PersonalList> =
        fetchAllPages("/users/me/lists", credentials, accessToken, parser = ::parsePersonalList)

    suspend fun getPersonalListItems(
        credentials: TraktClientCredentials,
        accessToken: String,
        listId: String,
    ): List<PersonalListItem> = fetchAllPages("/users/me/lists/$listId/items", credentials, accessToken) {
        parsePersonalListItem(listId, it)
    }

    private suspend fun <T> fetchAllPages(
        pathPrefix: String,
        credentials: TraktClientCredentials,
        accessToken: String,
        pageLimit: Int = DEFAULT_PAGE_LIMIT,
        parser: (JsonObject) -> T?,
    ): List<T> {
        val collected = mutableListOf<T>()
        var page = 1
        var totalPages = 1
        val sep = if (pathPrefix.contains('?')) '&' else '?'
        while (page <= totalPages) {
            if (page > MAX_PAGINATION_PAGES) throw TraktApiException("pagination_limit_exceeded")
            val resp = executeJson(apiBaseUrl, "GET", "$pathPrefix${sep}page=$page&limit=$pageLimit", credentials, accessToken, null)
            val array = json.parseArrayOrThrow(resp.body) { TraktApiException("invalid_json", cause = it) }
            array.forEach { (it as? JsonObject)?.let(parser)?.let(collected::add) }
            val headerCount = resp.headers["X-Pagination-Page-Count"]?.toIntOrNull()
            if (headerCount != null && headerCount > 0) {
                if (headerCount > MAX_PAGINATION_PAGES) throw TraktApiException("pagination_limit_exceeded")
                totalPages = headerCount
            } else if (array.size < pageLimit) {
                break
            } else {
                totalPages = page + 1
            }
            page++
        }
        return collected
    }

    private fun buildScrobblePayload(request: TraktScrobbleRequest): JsonObject = buildJsonObject {
        val idsObj = buildJsonObject { put("ids", serializeIds(request.ids)) }
        when (request.mediaType) {
            TraktMediaType.MOVIE -> put("movie", idsObj)
            TraktMediaType.SHOW -> put("show", idsObj)
            TraktMediaType.EPISODE -> {
                put("show", idsObj)
                put(
                    "episode",
                    buildJsonObject {
                        request.season?.let { put("season", JsonPrimitive(it)) }
                        request.episode?.let { put("number", JsonPrimitive(it)) }
                    },
                )
            }
        }
        put("progress", JsonPrimitive(request.progressPercent.coerceIn(0.0, 100.0)))
    }

    private fun buildWatchlistPayload(mutation: TraktWatchlistMutation): JsonObject = buildJsonObject {
        val key = if (mutation.type.equals("series", true) || mutation.type.equals("show", true)) "shows" else "movies"
        put(key, buildJsonArray { add(buildJsonObject { put("ids", serializeIds(mutation.ids)) }) })
    }

    private fun serializeIds(ids: TraktMediaIds): JsonObject = buildJsonObject {
        ids.imdb?.let { put("imdb", JsonPrimitive(it)) }
        ids.trakt?.let { put("trakt", JsonPrimitive(it)) }
        ids.tmdb?.let { put("tmdb", JsonPrimitive(it)) }
        ids.tvdb?.let { put("tvdb", JsonPrimitive(it)) }
        ids.slug?.let { put("slug", JsonPrimitive(it)) }
    }

    private fun buildRequest(
        baseUrl: String,
        method: String,
        path: String,
        credentials: TraktClientCredentials,
        accessToken: String?,
        payload: JsonObject?,
        session: TraktRequestSession? = null,
        bypassSessionGuard: Boolean = false,
        requireSessionTag: Boolean = false,
    ): Request = Request.Builder()
        .url("${baseUrl.trimEnd('/')}$path")
        .header("content-type", "application/json")
        .header("trakt-api-version", TRAKT_API_VERSION)
        .header("trakt-api-key", credentials.clientId)
        .apply {
            if (!accessToken.isNullOrBlank() || requireSessionTag) {
                when {
                    session != null -> tag(TraktRequestSession::class.java, session)
                    requireSessionContext && !bypassSessionGuard -> throw TraktSessionInvalidatedException("missing_trakt_session_context")
                    !accessToken.isNullOrBlank() -> header("authorization", "Bearer $accessToken")
                }
            }
            when (method) {
                "GET" -> get()
                "POST" -> post(oneShotJsonBody(json.encodeToString(JsonObject.serializer(), payload ?: buildJsonObject {})))
                else -> throw IllegalArgumentException("Unsupported HTTP method $method")
            }
        }.build()

    private suspend fun executeJson(
        baseUrl: String,
        method: String,
        path: String,
        credentials: TraktClientCredentials,
        accessToken: String?,
        payload: JsonObject?,
        bypassSessionGuard: Boolean = false,
        requireSessionTag: Boolean = false,
    ): HttpTextResponse {
        val session = if (bypassSessionGuard) null else currentCoroutineContext()[TraktSessionContext]?.session
        val req = buildRequest(baseUrl, method, path, credentials, accessToken, payload, session, bypassSessionGuard, requireSessionTag)
        return httpClient.executeBlocking(req, { if (it is TraktSessionInvalidatedException) it else TraktApiException("network_error", cause = it) }) { res ->
            if (!res.isSuccessful) {
                throw TraktApiException("http_${res.code}", res.code, serverDateEpochMs = res.headers.getDate("Date")?.time)
            }
            HttpTextResponse(res.code, res.body?.string().orEmpty(), res.headers)
        }
    }

    private fun parseObject(body: String): JsonObject =
        json.parseObjectOrThrow(body) { TraktApiException("invalid_json", cause = it) }

    private fun parseToken(obj: JsonObject): TraktToken = TraktToken(
        accessToken = obj.str("access_token") ?: throw TraktApiException("missing_access_token"),
        refreshToken = obj.str("refresh_token") ?: throw TraktApiException("missing_refresh_token"),
        expiresInSec = obj.long("expires_in") ?: 7_776_000L,
        createdAtEpochSec = obj.long("created_at") ?: Instant.now().epochSecond,
    )

    private fun parseIds(obj: JsonObject?): TraktMediaIds =
        TraktMediaIds(obj?.str("imdb"), obj?.long("trakt"), obj?.long("tmdb"), obj?.long("tvdb"), obj?.str("slug"))

    private fun parseMediaEnvelope(obj: JsonObject): Triple<String, JsonObject, TraktMediaIds>? {
        val (stremioType, media) = when (obj.str("type")) {
            "movie" -> "movie" to obj.obj("movie")
            "show" -> "series" to obj.obj("show")
            else -> return null
        }
        return media?.let { Triple(stremioType, it, parseIds(it.obj("ids"))) }
    }

    private fun parseWatchlistItem(obj: JsonObject): WatchlistItem? = parseMediaEnvelope(obj)?.let { (type, media, ids) ->
        val id = ids.primaryContentId()
        WatchlistItem(id, type, media.str("title") ?: id, media.int("year"), ids = ids, listedAtEpochMs = obj.str("listed_at")?.let(::parseIsoEpochMs) ?: 0L, source = WatchlistSource.TRAKT)
    }

    private fun parsePersonalList(obj: JsonObject): PersonalList? {
        val ids = obj.obj("ids") ?: return null
        val id = ids.long("trakt")?.toString() ?: ids.str("slug") ?: return null
        val slug = ids.str("slug") ?: id
        return PersonalList(id, slug, obj.str("name") ?: slug, obj.str("description"), obj.int("item_count") ?: 0, obj.str("updated_at")?.let(::parseIsoEpochMs) ?: 0L)
    }

    private fun parsePersonalListItem(listId: String, obj: JsonObject): PersonalListItem? = parseMediaEnvelope(obj)?.let { (type, media, ids) ->
        val id = ids.primaryContentId()
        PersonalListItem(listId, obj.int("rank") ?: 0, id, type, media.str("title") ?: id, media.int("year"), ids = ids, listedAtEpochMs = obj.str("listed_at")?.let(::parseIsoEpochMs) ?: 0L)
    }

    private fun parseHistoryEntry(obj: JsonObject): TraktHistoryEntry? {
        val historyId = obj.long("id") ?: return null
        val watchedAt = obj.str("watched_at")?.let(::parseIsoEpochMs) ?: 0L
        return when (obj.str("type")) {
            "movie" -> obj.obj("movie")?.let { TraktHistoryEntry(historyId, watchedAt, TraktMediaType.MOVIE, parseIds(it.obj("ids"))) }
            "episode" -> obj.obj("show")?.let { show ->
                val ep = obj.obj("episode")
                TraktHistoryEntry(historyId, watchedAt, TraktMediaType.EPISODE, parseIds(show.obj("ids")), ep?.int("season"), ep?.int("number"))
            }
            else -> null
        }
    }

    private fun parseSyncCounts(obj: JsonObject): TraktSyncCounts {
        val a = obj.obj("added"); val e = obj.obj("existing"); val d = obj.obj("deleted"); val n = obj.obj("not_found")
        return TraktSyncCounts(a?.int("movies") ?: 0, a?.int("shows") ?: 0, e?.int("movies") ?: 0, e?.int("shows") ?: 0, d?.int("movies") ?: 0, d?.int("shows") ?: 0, n?.arr("movies")?.size ?: 0, n?.arr("shows")?.size ?: 0)
    }

    companion object {
        const val DEFAULT_API_BASE_URL = "https://api.trakt.tv"
        const val DEFAULT_AUTH_BASE_URL = "https://auth.trakt.tv"
        const val TRAKT_API_VERSION = "2"
        private const val DEFAULT_PAGE_LIMIT = 100
        private const val MAX_PAGINATION_PAGES = 100

        fun defaultHttpClient(): OkHttpClient = defaultStremioHttpClient()
    }
}
