package com.velvet.core.stremio

import com.velvet.core.model.PersonalList
import com.velvet.core.model.PersonalListItem
import com.velvet.core.model.TraktClientCredentials
import com.velvet.core.model.TraktDeviceCode
import com.velvet.core.model.TraktLastActivities
import com.velvet.core.model.TraktMediaIds
import com.velvet.core.model.TraktMediaType
import com.velvet.core.model.TraktRating
import com.velvet.core.model.TraktScrobbleAction
import com.velvet.core.model.TraktScrobbleRequest
import com.velvet.core.model.TraktScrobbleResult
import com.velvet.core.model.TraktToken
import com.velvet.core.model.TraktWatchlistMutation
import com.velvet.core.model.WatchlistItem
import com.velvet.core.model.WatchlistSource
import java.io.IOException
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink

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
    val addedMovies: Int = 0,
    val addedShows: Int = 0,
    val existingMovies: Int = 0,
    val existingShows: Int = 0,
    val deletedMovies: Int = 0,
    val deletedShows: Int = 0,
    val notFoundMovies: Int = 0,
    val notFoundShows: Int = 0,
) {
    val totalNotFound: Int
        get() = notFoundMovies + notFoundShows
}

data class TraktHistoryEntry(
    val historyId: Long,
    val watchedAtEpochMs: Long,
    val mediaType: TraktMediaType,
    val ids: TraktMediaIds,
    val season: Int? = null,
    val episode: Int? = null,
)

class TraktApiException(
    val errorCode: String,
    val httpStatus: Int? = null,
    cause: Throwable? = null,
    /** Trakt server clock from the error response `Date` header, when a response arrived. */
    val serverDateEpochMs: Long? = null,
) : IOException(errorCode, cause)

/**
 * Pure Kotlin Trakt API v2 client with zero embedded secrets:
 * - OAuth routes (`/oauth/device/code`, `/oauth/device/token`, `/oauth/token`) target [authBaseUrl] (`https://auth.trakt.tv`).
 * - Resource routes (`/scrobble`, `/sync`, `/users`) target [apiBaseUrl] (`https://api.trakt.tv`).
 * - Full pagination for watchlist and personal lists (`X-Pagination-Page-Count`) failing closed on partial errors.
 * - HTTP 409 on scrobble treated as already recorded.
 */
class TraktClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val apiBaseUrl: String = DEFAULT_API_BASE_URL,
    private val authBaseUrl: String = DEFAULT_AUTH_BASE_URL,
    private val json: Json = Json { ignoreUnknownKeys = true },
) {
    suspend fun requestDeviceCode(
        credentials: TraktClientCredentials,
    ): TraktDeviceCode = withContext(Dispatchers.IO) {
        val payload = buildJsonObject {
            put("client_id", JsonPrimitive(credentials.clientId))
        }
        val body = executeJson(
            baseUrl = authBaseUrl,
            method = "POST",
            path = "/oauth/device/code",
            credentials = credentials,
            accessToken = null,
            payload = payload,
        ).body
        val obj = parseObject(body)
        TraktDeviceCode(
            deviceCode = obj.str("device_code") ?: throw TraktApiException("missing_device_code"),
            userCode = obj.str("user_code") ?: throw TraktApiException("missing_user_code"),
            verificationUrl = obj.str("verification_url") ?: "https://trakt.tv/activate",
            expiresInSec = obj.int("expires_in") ?: 600,
            intervalSec = obj.int("interval") ?: 5,
        )
    }

    suspend fun pollDeviceToken(
        credentials: TraktClientCredentials,
        deviceCode: String,
    ): TraktDevicePollResult = withContext(Dispatchers.IO) {
        val payload = buildJsonObject {
            put("code", JsonPrimitive(deviceCode))
            put("client_id", JsonPrimitive(credentials.clientId))
            put("client_secret", JsonPrimitive(credentials.clientSecret))
        }
        val request = buildRequest(
            baseUrl = authBaseUrl,
            method = "POST",
            path = "/oauth/device/token",
            credentials = credentials,
            accessToken = null,
            payload = payload,
        )
        try {
            httpClient.newCall(request).execute().use { response ->
                val raw = response.body?.string().orEmpty()
                when (response.code) {
                    200 -> TraktDevicePollResult.Authorized(parseToken(parseObject(raw)))
                    400 -> TraktDevicePollResult.Pending
                    404 -> TraktDevicePollResult.InvalidCode
                    409 -> TraktDevicePollResult.AlreadyUsed
                    410 -> TraktDevicePollResult.Expired
                    418 -> TraktDevicePollResult.Denied
                    429 -> TraktDevicePollResult.SlowDown
                    else -> throw TraktApiException(
                        errorCode = "http_${response.code}",
                        httpStatus = response.code,
                    )
                }
            }
        } catch (e: TraktApiException) {
            throw e
        } catch (e: IOException) {
            throw TraktApiException(errorCode = "network_error", cause = e)
        }
    }

    suspend fun refreshToken(
        credentials: TraktClientCredentials,
        refreshToken: String,
    ): TraktToken = withContext(Dispatchers.IO) {
        val payload = buildJsonObject {
            put("refresh_token", JsonPrimitive(refreshToken))
            put("client_id", JsonPrimitive(credentials.clientId))
            put("client_secret", JsonPrimitive(credentials.clientSecret))
            put("grant_type", JsonPrimitive("refresh_token"))
        }
        val body = executeJson(
            baseUrl = authBaseUrl,
            method = "POST",
            path = "/oauth/token",
            credentials = credentials,
            accessToken = null,
            payload = payload,
        ).body
        parseToken(parseObject(body))
    }

    /**
     * Fetches the public Trakt rating and vote count for a movie or show by IMDb ID
     * (`GET /movies/{id}/ratings` or `GET /shows/{id}/ratings`). Uses only [clientId] (no user
     * OAuth token). Returns null without any network call when [clientId] is blank, [type] is
     * unsupported, or [imdbId] is not an IMDb ID, and returns null on HTTP 404 or zero votes.
     */
    suspend fun fetchRatings(
        clientId: String,
        type: String,
        imdbId: String,
    ): TraktRating? = withContext(Dispatchers.IO) {
        val cleanClientId = clientId.trim()
        if (cleanClientId.isEmpty()) return@withContext null
        val cleanId = imdbId.trim()
        if (!IMDB_ID_REGEX.matches(cleanId)) return@withContext null
        val segment = when (type.trim().lowercase()) {
            "movie" -> "movies"
            "series", "show" -> "shows"
            else -> return@withContext null
        }
        val request = Request.Builder()
            .url("${apiBaseUrl.trimEnd('/')}/$segment/$cleanId/ratings")
            .header("content-type", "application/json")
            .header("trakt-api-version", TRAKT_API_VERSION)
            .header("trakt-api-key", cleanClientId)
            .get()
            .build()
        val body = try {
            httpClient.newCall(request).execute().use { response ->
                if (response.code == 404) return@withContext null
                if (!response.isSuccessful) {
                    throw TraktApiException(
                        errorCode = "http_${response.code}",
                        httpStatus = response.code,
                        serverDateEpochMs = response.headers.getDate("Date")?.time,
                    )
                }
                response.body?.string().orEmpty()
            }
        } catch (e: TraktApiException) {
            throw e
        } catch (e: IOException) {
            throw TraktApiException(errorCode = "network_error", cause = e)
        }
        val obj = parseObject(body)
        val rating = (obj["rating"] as? JsonPrimitive)?.doubleOrNull ?: return@withContext null
        val votes = obj.int("votes") ?: return@withContext null
        if (!rating.isFinite() || rating <= 0.0 || rating > 10.0 || votes <= 0) return@withContext null
        TraktRating(rating = rating, votes = votes)
    }

    suspend fun scrobble(
        credentials: TraktClientCredentials,
        accessToken: String,
        request: TraktScrobbleRequest,
    ): TraktScrobbleResult = withContext(Dispatchers.IO) {
        val endpoint = when (request.action) {
            TraktScrobbleAction.START -> "/scrobble/start"
            TraktScrobbleAction.PAUSE -> "/scrobble/pause"
            TraktScrobbleAction.STOP -> "/scrobble/stop"
        }
        val payload = buildScrobblePayload(request)
        val httpReq = buildRequest(
            baseUrl = apiBaseUrl,
            method = "POST",
            path = endpoint,
            credentials = credentials,
            accessToken = accessToken,
            payload = payload,
        )
        try {
            httpClient.newCall(httpReq).execute().use { response ->
                // Status and Date come from the headers, so neither depends on reading the body.
                val serverDate = response.headers.getDate("Date")?.time
                if (!response.isSuccessful && response.code != 409) {
                    throw TraktApiException(
                        errorCode = "http_${response.code}",
                        httpStatus = response.code,
                        serverDateEpochMs = serverDate,
                    )
                }
                if (response.code == 409) {
                    // HTTP 409 Conflict indicates Trakt already recorded a recent scrobble for this item.
                    // The status line decides: a lost or unreadable body still reports the conflict
                    // (without timestamps). Parse `watched_at` and `expires_at` when present so callers
                    // can resolve the exact history ID and never let one entry satisfy two plays.
                    val conflictRaw = try {
                        response.body?.string()
                    } catch (_: IOException) {
                        null
                    }
                    val conflictObj = conflictRaw?.let { runCatching { parseObject(it) }.getOrNull() }
                    val conflictWatchedAt = conflictObj?.str("watched_at")?.let(::parseIsoEpochMs)
                    val conflictExpiresAt = conflictObj?.str("expires_at")?.let(::parseIsoEpochMs)
                    return@withContext TraktScrobbleResult(
                        action = "scrobble",
                        progressPercent = request.progressPercent,
                        historyEntryRecorded = true,
                        alreadyRecorded = true,
                        historyId = null,
                        conflictWatchedAtEpochMs = conflictWatchedAt,
                        conflictExpiresAtEpochMs = conflictExpiresAt,
                        serverDateEpochMs = serverDate,
                    )
                }
                val raw = try {
                    response.body?.string().orEmpty()
                } catch (e: IOException) {
                    throw TraktApiException(errorCode = "network_error", httpStatus = response.code, cause = e, serverDateEpochMs = serverDate)
                }
                val obj = try {
                    parseObject(raw)
                } catch (e: TraktApiException) {
                    // A 2xx with an unreadable body still carries Trakt's clock for the replay bound.
                    throw TraktApiException(errorCode = e.errorCode, httpStatus = response.code, cause = e, serverDateEpochMs = serverDate)
                }
                val actionStr = obj.str("action") ?: request.action.name.lowercase()
                val progress = (obj["progress"] as? JsonPrimitive)?.doubleOrNull ?: request.progressPercent
                TraktScrobbleResult(
                    action = actionStr,
                    progressPercent = progress,
                    historyEntryRecorded = actionStr.equals("scrobble", ignoreCase = true) || request.completesHistoryEntry,
                    alreadyRecorded = false,
                    historyId = obj.long("id"),
                    serverDateEpochMs = serverDate,
                )
            }
        } catch (e: TraktApiException) {
            throw e
        } catch (e: IOException) {
            throw TraktApiException(errorCode = "network_error", cause = e)
        }
    }

    suspend fun getAccountSlug(
        credentials: TraktClientCredentials,
        accessToken: String,
    ): String = withContext(Dispatchers.IO) {
        val body = executeJson(
            baseUrl = apiBaseUrl,
            method = "GET",
            path = "/users/settings",
            credentials = credentials,
            accessToken = accessToken,
            payload = null,
        ).body
        val obj = parseObject(body)
        val user = obj["user"] as? JsonObject
        val ids = user?.get("ids") as? JsonObject
        ids?.str("slug") ?: user?.str("username")
            ?: throw TraktApiException("missing_user_slug")
    }

    suspend fun getHistory(
        credentials: TraktClientCredentials,
        accessToken: String,
        mediaType: TraktMediaType? = null,
        itemIds: TraktMediaIds? = null,
        startAtEpochMs: Long? = null,
        endAtEpochMs: Long? = null,
        limit: Int = 100,
    ): List<TraktHistoryEntry> = withContext(Dispatchers.IO) {
        val pathBase = when (mediaType) {
            TraktMediaType.MOVIE -> if (itemIds?.trakt != null) "/sync/history/movies/${itemIds.trakt}" else "/sync/history/movies"
            TraktMediaType.SHOW -> if (itemIds?.trakt != null) "/sync/history/shows/${itemIds.trakt}" else "/sync/history/shows"
            TraktMediaType.EPISODE -> if (itemIds?.trakt != null) "/sync/history/shows/${itemIds.trakt}" else "/sync/history/episodes"
            null -> "/sync/history"
        }
        val queryParts = mutableListOf<String>()
        if (startAtEpochMs != null) {
            queryParts.add("start_at=${Instant.ofEpochMilli(startAtEpochMs)}")
        }
        if (endAtEpochMs != null) {
            queryParts.add("end_at=${Instant.ofEpochMilli(endAtEpochMs)}")
        }
        val pathPrefix = if (queryParts.isEmpty()) pathBase else "$pathBase?${queryParts.joinToString("&")}"
        fetchAllPages(
            pathPrefix = pathPrefix,
            credentials = credentials,
            accessToken = accessToken,
            pageLimit = limit.coerceIn(1, DEFAULT_PAGE_LIMIT),
            parser = ::parseHistoryEntry,
        )
    }

    suspend fun getLastActivities(
        credentials: TraktClientCredentials,
        accessToken: String,
    ): TraktLastActivities = withContext(Dispatchers.IO) {
        val body = executeJson(
            baseUrl = apiBaseUrl,
            method = "GET",
            path = "/sync/last_activities",
            credentials = credentials,
            accessToken = accessToken,
            payload = null,
        ).body
        val obj = parseObject(body)
        val movies = obj["movies"] as? JsonObject
        val shows = obj["shows"] as? JsonObject
        val episodes = obj["episodes"] as? JsonObject
        val lists = obj["lists"] as? JsonObject
        TraktLastActivities(
            allIso = obj.str("all"),
            moviesWatchedAtIso = movies?.str("watched_at"),
            moviesWatchlistedAtIso = movies?.str("watchlisted_at"),
            showsWatchlistedAtIso = shows?.str("watchlisted_at"),
            episodesWatchedAtIso = episodes?.str("watched_at"),
            listsUpdatedAtIso = lists?.str("updated_at"),
        )
    }

    suspend fun getWatchlist(
        credentials: TraktClientCredentials,
        accessToken: String,
    ): List<WatchlistItem> = withContext(Dispatchers.IO) {
        fetchAllPages(
            pathPrefix = "/sync/watchlist",
            credentials = credentials,
            accessToken = accessToken,
            parser = ::parseWatchlistItem,
        )
    }

    suspend fun addToWatchlist(
        credentials: TraktClientCredentials,
        accessToken: String,
        mutation: TraktWatchlistMutation,
    ): TraktSyncCounts = withContext(Dispatchers.IO) {
        val payload = buildWatchlistMutationPayload(mutation)
        val body = executeJson(
            baseUrl = apiBaseUrl,
            method = "POST",
            path = "/sync/watchlist",
            credentials = credentials,
            accessToken = accessToken,
            payload = payload,
        ).body
        parseSyncCounts(parseObject(body))
    }

    suspend fun removeFromWatchlist(
        credentials: TraktClientCredentials,
        accessToken: String,
        mutation: TraktWatchlistMutation,
    ): TraktSyncCounts = withContext(Dispatchers.IO) {
        val payload = buildWatchlistMutationPayload(mutation)
        val body = executeJson(
            baseUrl = apiBaseUrl,
            method = "POST",
            path = "/sync/watchlist/remove",
            credentials = credentials,
            accessToken = accessToken,
            payload = payload,
        ).body
        parseSyncCounts(parseObject(body))
    }

    suspend fun getPersonalLists(
        credentials: TraktClientCredentials,
        accessToken: String,
    ): List<PersonalList> = withContext(Dispatchers.IO) {
        fetchAllPages(
            pathPrefix = "/users/me/lists",
            credentials = credentials,
            accessToken = accessToken,
            parser = ::parsePersonalList,
        )
    }

    suspend fun getPersonalListItems(
        credentials: TraktClientCredentials,
        accessToken: String,
        listId: String,
    ): List<PersonalListItem> = withContext(Dispatchers.IO) {
        fetchAllPages(
            pathPrefix = "/users/me/lists/$listId/items",
            credentials = credentials,
            accessToken = accessToken,
            parser = { obj -> parsePersonalListItem(listId, obj) },
        )
    }

    private fun <T> fetchAllPages(
        pathPrefix: String,
        credentials: TraktClientCredentials,
        accessToken: String,
        pageLimit: Int = DEFAULT_PAGE_LIMIT,
        parser: (JsonObject) -> T?,
    ): List<T> {
        val collected = mutableListOf<T>()
        var page = 1
        var totalPages = 1
        while (page <= totalPages) {
            if (page > MAX_PAGINATION_PAGES) {
                throw TraktApiException("pagination_limit_exceeded")
            }
            val sep = if (pathPrefix.contains('?')) '&' else '?'
            val resp = executeJson(
                baseUrl = apiBaseUrl,
                method = "GET",
                path = "$pathPrefix${sep}page=$page&limit=$pageLimit",
                credentials = credentials,
                accessToken = accessToken,
                payload = null,
            )
            val array = parseArray(resp.body)
            for (el in array) {
                (el as? JsonObject)?.let(parser)?.let(collected::add)
            }
            val headerPageCount = resp.pageCount
            if (headerPageCount != null && headerPageCount > 0) {
                if (headerPageCount > MAX_PAGINATION_PAGES) {
                    throw TraktApiException("pagination_limit_exceeded")
                }
                totalPages = headerPageCount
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
        when (request.mediaType) {
            TraktMediaType.MOVIE -> {
                put("movie", buildJsonObject { put("ids", serializeIds(request.ids)) })
            }
            TraktMediaType.SHOW -> {
                put("show", buildJsonObject { put("ids", serializeIds(request.ids)) })
            }
            TraktMediaType.EPISODE -> {
                put("show", buildJsonObject { put("ids", serializeIds(request.ids)) })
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

    private fun buildWatchlistMutationPayload(mutation: TraktWatchlistMutation): JsonObject = buildJsonObject {
        val key = if (mutation.type.equals("series", ignoreCase = true) || mutation.type.equals("show", ignoreCase = true)) {
            "shows"
        } else {
            "movies"
        }
        put(
            key,
            buildJsonArray {
                add(buildJsonObject { put("ids", serializeIds(mutation.ids)) })
            },
        )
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
    ): Request {
        val url = "${baseUrl.trimEnd('/')}$path"
        val builder = Request.Builder()
            .url(url)
            .header("content-type", "application/json")
            .header("trakt-api-version", TRAKT_API_VERSION)
            .header("trakt-api-key", credentials.clientId)
        if (!accessToken.isNullOrBlank()) {
            builder.header("authorization", "Bearer $accessToken")
        }
        when (method) {
            "GET" -> builder.get()
            "POST" -> {
                val raw = json.encodeToString(JsonObject.serializer(), payload ?: buildJsonObject {})
                builder.post(oneShotJsonBody(raw))
            }
            else -> throw IllegalArgumentException("Unsupported HTTP method $method")
        }
        return builder.build()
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

    private data class JsonHttpResponse(
        val body: String,
        val pageCount: Int?,
    )

    private fun executeJson(
        baseUrl: String,
        method: String,
        path: String,
        credentials: TraktClientCredentials,
        accessToken: String?,
        payload: JsonObject?,
    ): JsonHttpResponse {
        val request = buildRequest(baseUrl, method, path, credentials, accessToken, payload)
        return try {
            httpClient.newCall(request).execute().use { response ->
                // Status and headers are known before the body: a failure reports its status even
                // when the body never arrives.
                if (!response.isSuccessful) {
                    throw TraktApiException(
                        errorCode = "http_${response.code}",
                        httpStatus = response.code,
                        serverDateEpochMs = response.headers.getDate("Date")?.time,
                    )
                }
                val pageCount = response.header("X-Pagination-Page-Count")?.toIntOrNull()
                val raw = response.body?.string().orEmpty()
                JsonHttpResponse(body = raw, pageCount = pageCount)
            }
        } catch (e: TraktApiException) {
            throw e
        } catch (e: IOException) {
            throw TraktApiException(errorCode = "network_error", cause = e)
        }
    }

    private fun parseObject(body: String): JsonObject =
        try {
            json.parseToJsonElement(body).jsonObject
        } catch (e: Exception) {
            throw TraktApiException(errorCode = "invalid_json", cause = e)
        }

    private fun parseArray(body: String): JsonArray =
        try {
            json.parseToJsonElement(body).jsonArray
        } catch (e: Exception) {
            throw TraktApiException(errorCode = "invalid_json", cause = e)
        }

    private fun parseToken(obj: JsonObject): TraktToken = TraktToken(
        accessToken = obj.str("access_token") ?: throw TraktApiException("missing_access_token"),
        refreshToken = obj.str("refresh_token") ?: throw TraktApiException("missing_refresh_token"),
        expiresInSec = obj.long("expires_in") ?: 7_776_000L,
        createdAtEpochSec = obj.long("created_at") ?: Instant.now().epochSecond,
    )

    private fun parseIds(obj: JsonObject?): TraktMediaIds = TraktMediaIds(
        imdb = obj?.str("imdb"),
        trakt = obj?.long("trakt"),
        tmdb = obj?.long("tmdb"),
        tvdb = obj?.long("tvdb"),
        slug = obj?.str("slug"),
    )

    private fun parseWatchlistItem(obj: JsonObject): WatchlistItem? {
        val rawType = obj.str("type") ?: return null
        val (stremioType, mediaObj) = when (rawType) {
            "movie" -> "movie" to (obj["movie"] as? JsonObject)
            "show" -> "series" to (obj["show"] as? JsonObject)
            else -> return null
        }
        val media = mediaObj ?: return null
        val ids = parseIds(media["ids"] as? JsonObject)
        val contentId = ids.primaryContentId()
        return WatchlistItem(
            id = contentId,
            type = stremioType,
            title = media.str("title") ?: contentId,
            year = media.int("year"),
            ids = ids,
            listedAtEpochMs = obj.str("listed_at")?.let(::parseIsoEpochMs) ?: 0L,
            source = WatchlistSource.TRAKT,
        )
    }

    private fun parsePersonalList(obj: JsonObject): PersonalList? {
        val ids = obj["ids"] as? JsonObject ?: return null
        val traktId = ids.long("trakt")?.toString() ?: ids.str("slug") ?: return null
        val slug = ids.str("slug") ?: traktId
        val name = obj.str("name") ?: slug
        return PersonalList(
            id = traktId,
            slug = slug,
            name = name,
            description = obj.str("description"),
            itemCount = obj.int("item_count") ?: 0,
            updatedAtEpochMs = obj.str("updated_at")?.let(::parseIsoEpochMs) ?: 0L,
        )
    }

    private fun parsePersonalListItem(listId: String, obj: JsonObject): PersonalListItem? {
        val rawType = obj.str("type") ?: return null
        val (stremioType, mediaObj) = when (rawType) {
            "movie" -> "movie" to (obj["movie"] as? JsonObject)
            "show" -> "series" to (obj["show"] as? JsonObject)
            else -> return null
        }
        val media = mediaObj ?: return null
        val ids = parseIds(media["ids"] as? JsonObject)
        val contentId = ids.primaryContentId()
        return PersonalListItem(
            listId = listId,
            rank = obj.int("rank") ?: 0,
            id = contentId,
            type = stremioType,
            title = media.str("title") ?: contentId,
            year = media.int("year"),
            ids = ids,
            listedAtEpochMs = obj.str("listed_at")?.let(::parseIsoEpochMs) ?: 0L,
        )
    }

    private fun parseHistoryEntry(obj: JsonObject): TraktHistoryEntry? {
        val historyId = obj.long("id") ?: return null
        val watchedAt = obj.str("watched_at")?.let(::parseIsoEpochMs) ?: 0L
        val rawType = obj.str("type") ?: return null
        return when (rawType) {
            "movie" -> {
                val movie = obj["movie"] as? JsonObject ?: return null
                TraktHistoryEntry(
                    historyId = historyId,
                    watchedAtEpochMs = watchedAt,
                    mediaType = TraktMediaType.MOVIE,
                    ids = parseIds(movie["ids"] as? JsonObject),
                )
            }
            "episode" -> {
                val show = obj["show"] as? JsonObject ?: return null
                val ep = obj["episode"] as? JsonObject
                TraktHistoryEntry(
                    historyId = historyId,
                    watchedAtEpochMs = watchedAt,
                    mediaType = TraktMediaType.EPISODE,
                    ids = parseIds(show["ids"] as? JsonObject),
                    season = ep?.int("season"),
                    episode = ep?.int("number"),
                )
            }
            else -> null
        }
    }

    private fun parseSyncCounts(obj: JsonObject): TraktSyncCounts {
        val added = obj["added"] as? JsonObject
        val existing = obj["existing"] as? JsonObject
        val deleted = obj["deleted"] as? JsonObject
        val notFound = obj["not_found"] as? JsonObject
        return TraktSyncCounts(
            addedMovies = added?.int("movies") ?: 0,
            addedShows = added?.int("shows") ?: 0,
            existingMovies = existing?.int("movies") ?: 0,
            existingShows = existing?.int("shows") ?: 0,
            deletedMovies = deleted?.int("movies") ?: 0,
            deletedShows = deleted?.int("shows") ?: 0,
            notFoundMovies = (notFound?.get("movies") as? JsonArray)?.size ?: 0,
            notFoundShows = (notFound?.get("shows") as? JsonArray)?.size ?: 0,
        )
    }

    private fun parseIsoEpochMs(raw: String): Long? =
        runCatching { Instant.parse(raw).toEpochMilli() }.getOrNull()

    companion object {
        const val DEFAULT_API_BASE_URL = "https://api.trakt.tv"
        const val DEFAULT_AUTH_BASE_URL = "https://auth.trakt.tv"
        const val TRAKT_API_VERSION = "2"
        private const val DEFAULT_PAGE_LIMIT = 100
        private const val MAX_PAGINATION_PAGES = 100
        private val IMDB_ID_REGEX = Regex("^tt[0-9]{7,}$")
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
