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

private val IMDB_ID = Regex("^tt[0-9]{7,}$")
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
                // Both ends are required by the schema; a span missing one is ignored.
                val span = root.objectOrNull(key) ?: return@mapNotNull null
                val start = span.long("start_ms") ?: return@mapNotNull null
                val end = span.long("end_ms") ?: return@mapNotNull null
                if (!wellFormed(start, end, query.durationMs)) return@mapNotNull null
                SkipEvidence.Segment(source, type, start, end)
            }
        val scene = root.objectOrNull("post_credits")?.let { obj ->
            // A scene only protects, so a malformed end is dropped rather than the scene.
            obj.long("start_ms")?.takeIf { it >= 0 }?.let { start ->
                SkipEvidence.ProtectedScene(source, start, obj.long("end_ms")?.takeIf { it > start })
            }
        }
        return segments + listOfNotNull(scene)
    }
}

/**
 * TheIntroDB `GET /v4/media` (`api.theintrodb.org`, OpenAPI 4.0.0). `/v4` is the current version;
 * `/v2` and `/v3` are frozen compatibility endpoints. Reads need no key; an optional key only adds
 * the caller's own submissions, so Velvet sends none. Each type holds a list of spans, read per the
 * spec's `Timestamp` schema: intro and recap need an end (a null or 0 start is the beginning),
 * credits and preview need a start (a null end is the end of the media), and a 0 end for intro or
 * recap, a 0 start for credits or preview, or both 0 means "no segment". A gap between two
 * `credits` spans is a mid- or post-credits scene, which
 * [com.velvet.core.model.skip.SkipSegmentMerger] protects.
 *
 * `duration_ms` asks for the closest release cut, but when none is within 5 minutes the service
 * answers for its most submitted cut instead. With `details=true` the answer carries
 * `group_duration_ms`; an answer for a cut more than [CUT_TOLERANCE_MS] away from this file is
 * dropped. A 404 means nothing is known.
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
                addQueryParameter("duration_ms", query.durationMs.toString())
                addQueryParameter("details", "true")
            }.build()
        val (code, body) = http.getText(url)
        if (code == 404) return emptyList()
        if (code != 200) throw SkipSourceException("theintrodb http_$code")
        val root = body.parseObject()
        val cutMs = root.long("group_duration_ms")?.takeIf { it > 0 }
        if (cutMs != null && kotlin.math.abs(cutMs - query.durationMs) > CUT_TOLERANCE_MS) {
            return listOf(SkipEvidence.OtherCut(source))
        }
        return listOf(
            "intro" to SkipSegmentType.INTRO,
            "recap" to SkipSegmentType.RECAP,
            "credits" to SkipSegmentType.CREDITS,
            "preview" to SkipSegmentType.PREVIEW,
        ).flatMap { (key, type) ->
            (root[key] as? JsonArray).orEmpty().mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                // A present but non-numeric value is invalid; only JSON null or an absent field
                // means "start of media" / "end of media".
                if (obj.isInvalidTimestamp("start_ms") || obj.isInvalidTimestamp("end_ms")) return@mapNotNull null
                span(type, obj.long("start_ms"), obj.long("end_ms"), query.durationMs)
            }
        }
    }

    private fun span(type: SkipSegmentType, start: Long?, end: Long?, durationMs: Long): SkipEvidence.Segment? {
        if ((start ?: 0L) < 0 || (end ?: 0L) < 0) return null
        val segment = when (type) {
            SkipSegmentType.INTRO, SkipSegmentType.RECAP ->
                if (end == null || end == 0L) null else SkipEvidence.Segment(source, type, start?.takeIf { it > 0 }, end)
            SkipSegmentType.CREDITS, SkipSegmentType.PREVIEW ->
                if (start == null || start == 0L || end == 0L) null else SkipEvidence.Segment(source, type, start, end)
        } ?: return null
        return segment.takeIf { wellFormed(it.startMs ?: 0L, it.endMs, durationMs) }
    }

    companion object {
        /** Encodes of one cut differ by seconds; a larger gap means another cut or frame rate. */
        const val CUT_TOLERANCE_MS = 30_000L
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
    private val kitsuResolver: KitsuMalResolver? = null,
) : SkipSegmentSource {
    override val source = SkipSource.ANI_SKIP

    override suspend fun fetch(query: SkipQuery): List<SkipEvidence> {
        val anime = query.anime ?: query.kitsu?.let { kitsu ->
            if (kitsu.kitsuId < 1 || kitsu.episode < 0) return emptyList()
            val malId = kitsuResolver?.resolveMalId(kitsu.kitsuId) ?: return emptyList()
            SkipQuery.AnimeEpisode(malId, kitsu.episode)
        } ?: return emptyList()
        if (anime.malId < 1 || anime.episode < 0) return emptyList()
        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegments("skip-times/${anime.malId}/${anime.episode}")
            .addQueryParameter("types", "op")
            .addQueryParameter("types", "ed")
            .addQueryParameter("types", "recap")
            .addQueryParameter("episodeLength", (query.durationMs / 1000).toString())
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
            // Both ends are required by the schema; a malformed result is dropped, not the lookup.
            val start = interval.seconds("startTime") ?: return@mapNotNull null
            val end = interval.seconds("endTime") ?: return@mapNotNull null
            if (!wellFormed(start, end, query.durationMs)) return@mapNotNull null
            SkipEvidence.Segment(source, type, start, end)
        }
    }
}

/** A span starts at 0 or later, ends after it (or runs to the end when [end] is null) and starts within the media. */
private fun wellFormed(start: Long, end: Long?, durationMs: Long): Boolean =
    start >= 0 && start < durationMs && (end == null || end > start)

internal fun String.parseObject(): JsonObject =
    try {
        json.parseToJsonElement(this).jsonObject
    } catch (e: IllegalArgumentException) {
        throw SkipSourceException("malformed body", e)
    }

internal fun JsonObject.objectOrNull(key: String): JsonObject? = this[key] as? JsonObject

private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull

private fun JsonObject.isInvalidTimestamp(key: String): Boolean {
    val value = this[key] ?: return false
    if (value is kotlinx.serialization.json.JsonNull) return false
    return (value as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull == null
}

private fun JsonObject.seconds(key: String): Long? =
    (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull?.takeIf { it.isFinite() }?.let { (it * 1000).roundToLong() }

/** GET that cancels the call when the coroutine is cancelled (the repository times sources out). */
internal suspend fun OkHttpClient.getText(
    url: HttpUrl,
    accept: String = "application/json",
): Pair<Int, String> = withContext(Dispatchers.IO) {
    val call = newCall(Request.Builder().url(url).header("Accept", accept).get().build())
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
