package com.velvet.core.stremio.skip

import com.velvet.core.model.skip.SkipEvidence
import com.velvet.core.model.skip.SkipQuery
import com.velvet.core.model.skip.SkipSegmentType
import com.velvet.core.model.skip.SkipSource
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** One skip-timestamp provider. Returns no evidence when the query has nothing it can look up. */
interface SkipSegmentSource {
    val source: SkipSource

    /** @throws SkipSourceException on a network failure, an unexpected HTTP status or a bad body. */
    suspend fun fetch(query: SkipQuery): List<SkipEvidence>
}

class SkipSourceException(message: String, cause: Throwable? = null) : IOException(message, cause)

private val IMDB_ID = Regex("^tt[0-9]{7,8}$")
private val json = Json { ignoreUnknownKeys = true }

/**
 * IntroDB, `GET /segments` (`api.introdb.app`, OpenAPI 1.0.0). Reads need no key. Episodes by IMDb
 * id plus season and episode (both at least 1), movies with `is_movie=true`. `outro` is credits;
 * `post_credits` is the scene to protect.
 */
class IntroDbSource(
    private val http: OkHttpClient,
    private val baseUrl: String = "https://api.introdb.app",
) : SkipSegmentSource {
    override val source = SkipSource.INTRO_DB

    override suspend fun fetch(query: SkipQuery): List<SkipEvidence> {
        val imdbId = query.imdbId?.takeIf { IMDB_ID.matches(it) } ?: return emptyList()
        val episode = query.episode
        if (episode != null && (episode.season < 1 || episode.episode < 1)) return emptyList()
        val url = baseUrl.toHttpUrl().newBuilder().addPathSegment("segments")
            .addQueryParameter("imdb_id", imdbId)
            .apply {
                if (episode == null) {
                    addQueryParameter("is_movie", "true")
                } else {
                    addQueryParameter("season", episode.season.toString())
                    addQueryParameter("episode", episode.episode.toString())
                }
            }.build()
        val (code, body) = http.getText(url)
        if (code != 200) throw SkipSourceException("introdb http_$code")
        val root = body.parseObject()
        val segments = listOf("intro" to SkipSegmentType.INTRO, "recap" to SkipSegmentType.RECAP, "outro" to SkipSegmentType.CREDITS)
            .mapNotNull { (key, type) ->
                root.objectOrNull(key)?.let { SkipEvidence.Segment(source, type, it.long("start_ms"), it.long("end_ms")) }
            }
        val scene = root.objectOrNull("post_credits")?.let { obj ->
            obj.long("start_ms")?.let { SkipEvidence.ProtectedScene(source, it, obj.long("end_ms")) }
        }
        return segments + listOfNotNull(scene)
    }
}

/**
 * TheIntroDB `GET /v4/media` (`api.theintrodb.org`, OpenAPI 4.0.0). `/v4` is the current version;
 * `/v2` and `/v3` are frozen compatibility endpoints. Reads need no key; an optional key only adds
 * the caller's own submissions, so Velvet sends none. Each type holds a list of spans with a null
 * `start_ms` meaning the start and a null `end_ms` the end; a gap between two `credits` spans is a
 * mid- or post-credits scene, which [com.velvet.core.model.skip.SkipSegmentMerger] protects.
 * `duration_ms` selects the release cut. A 404 means nothing is known.
 */
class TheIntroDbSource(
    private val http: OkHttpClient,
    private val baseUrl: String = "https://api.theintrodb.org/v4",
) : SkipSegmentSource {
    override val source = SkipSource.THE_INTRO_DB

    override suspend fun fetch(query: SkipQuery): List<SkipEvidence> {
        val imdbId = query.imdbId?.takeIf { IMDB_ID.matches(it) } ?: return emptyList()
        val episode = query.episode
        if (episode != null && (episode.season < 0 || episode.episode < 0)) return emptyList()
        val url = baseUrl.toHttpUrl().newBuilder().addPathSegment("media")
            .addQueryParameter("imdb_id", imdbId)
            .apply {
                if (episode != null) {
                    addQueryParameter("season", episode.season.toString())
                    addQueryParameter("episode", episode.episode.toString())
                }
                query.durationMs?.let { addQueryParameter("duration_ms", it.toString()) }
            }.build()
        val (code, body) = http.getText(url)
        if (code == 404) return emptyList()
        if (code != 200) throw SkipSourceException("theintrodb http_$code")
        val root = body.parseObject()
        return listOf(
            "intro" to SkipSegmentType.INTRO,
            "recap" to SkipSegmentType.RECAP,
            "credits" to SkipSegmentType.CREDITS,
            "preview" to SkipSegmentType.PREVIEW,
        ).flatMap { (key, type) ->
            (root[key] as? JsonArray).orEmpty().mapNotNull { element ->
                (element as? JsonObject)?.let { SkipEvidence.Segment(source, type, it.long("start_ms"), it.long("end_ms")) }
            }
        }
    }
}

/**
 * AniSkip `GET /v2/skip-times/{malId}/{episode}` (`api.aniskip.com`, OpenAPI v2.5.1). Reads need no
 * key. Asks for `op`, `ed` and `recap` only: `mixed-op` and `mixed-ed` play over story content, so
 * skipping them would skip the episode. Times are seconds; `episodeLength` 0 accepts any cut.
 * A 404 (`found: false`) means nothing is known.
 */
class AniSkipSource(
    private val http: OkHttpClient,
    private val baseUrl: String = "https://api.aniskip.com/v2",
) : SkipSegmentSource {
    override val source = SkipSource.ANI_SKIP

    override suspend fun fetch(query: SkipQuery): List<SkipEvidence> {
        val anime = query.anime ?: return emptyList()
        if (anime.malId < 1 || anime.episode < 0) return emptyList()
        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegments("skip-times/${anime.malId}/${anime.episode}")
            .addQueryParameter("types", "op")
            .addQueryParameter("types", "ed")
            .addQueryParameter("types", "recap")
            .addQueryParameter("episodeLength", ((query.durationMs ?: 0L) / 1000).toString())
            .build()
        val (code, body) = http.getText(url)
        if (code == 404) return emptyList()
        if (code != 200) throw SkipSourceException("aniskip http_$code")
        val root = body.parseObject()
        if ((root["found"] as? JsonPrimitive)?.booleanOrNull == false) return emptyList()
        return (root["results"] as? JsonArray).orEmpty().mapNotNull { element ->
            val result = element as? JsonObject ?: return@mapNotNull null
            val type = when ((result["skipType"] as? JsonPrimitive)?.content) {
                "op" -> SkipSegmentType.INTRO
                "ed" -> SkipSegmentType.CREDITS
                "recap" -> SkipSegmentType.RECAP
                else -> return@mapNotNull null
            }
            val interval = result.objectOrNull("interval") ?: return@mapNotNull null
            SkipEvidence.Segment(source, type, interval.seconds("startTime"), interval.seconds("endTime"))
        }
    }
}

private fun String.parseObject(): JsonObject =
    try {
        json.parseToJsonElement(this).jsonObject
    } catch (e: IllegalArgumentException) {
        throw SkipSourceException("malformed body", e)
    }

private fun JsonObject.objectOrNull(key: String): JsonObject? = this[key] as? JsonObject

private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull

private fun JsonObject.seconds(key: String): Long? =
    (this[key] as? JsonPrimitive)?.doubleOrNull?.let { (it * 1000).roundToLong() }

/** GET that cancels the call when the coroutine is cancelled (the repository times sources out). */
private suspend fun OkHttpClient.getText(url: HttpUrl): Pair<Int, String> = withContext(Dispatchers.IO) {
    val call = newCall(Request.Builder().url(url).header("Accept", "application/json").get().build())
    suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(SkipSourceException("network_error", e))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        try {
                            val body = it.body?.string().orEmpty()
                            if (cont.isActive) cont.resume(it.code to body)
                        } catch (e: IOException) {
                            if (cont.isActive) cont.resumeWithException(SkipSourceException("network_error", e))
                        }
                    }
                }
            },
        )
    }
}
