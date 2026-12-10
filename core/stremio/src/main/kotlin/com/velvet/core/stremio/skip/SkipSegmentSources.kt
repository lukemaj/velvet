package com.velvet.core.stremio.skip

import com.velvet.core.model.skip.SkipEvidence
import com.velvet.core.model.skip.SkipQuery
import com.velvet.core.model.skip.SkipSegmentType
import com.velvet.core.model.skip.SkipSource
import com.velvet.core.stremio.IMDB_ID_REGEX
import com.velvet.core.stremio.SharedJson
import com.velvet.core.stremio.arr
import com.velvet.core.stremio.bool
import com.velvet.core.stremio.executeText
import com.velvet.core.stremio.obj
import com.velvet.core.stremio.parseObjectOrThrow
import com.velvet.core.stremio.strictLong
import java.io.IOException
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

interface SkipSegmentSource {
    val source: SkipSource
    suspend fun fetch(query: SkipQuery): List<SkipEvidence>
}

class SkipSourceException(message: String, cause: Throwable? = null) : IOException(message, cause)

class IntroDbSource(
    private val http: OkHttpClient,
    private val baseUrl: String = "https://api.introdb.app",
) : SkipSegmentSource {
    override val source = SkipSource.INTRO_DB

    override suspend fun fetch(query: SkipQuery): List<SkipEvidence> {
        val imdbId = query.imdbId?.takeIf { IMDB_ID_REGEX.matches(it) } ?: return emptyList()
        val episode = query.episode
        if (episode != null && (episode.season < 1 || episode.episode < 1)) return emptyList()
        val url = baseUrl.toHttpUrl().newBuilder().addPathSegment("segments")
            .addQueryParameter("imdb_id", imdbId)
            .apply {
                if (episode == null) addQueryParameter("is_movie", "true")
                else {
                    addQueryParameter("season", episode.season.toString())
                    addQueryParameter("episode", episode.episode.toString())
                }
            }.build()
        val (code, body) = http.getText(url)
        if (code != 200) throw SkipSourceException("introdb http_$code")
        val root = body.parseObject()
        val segments = listOf("intro" to SkipSegmentType.INTRO, "recap" to SkipSegmentType.RECAP, "outro" to SkipSegmentType.CREDITS)
            .mapNotNull { (key, type) ->
                val span = root.obj(key) ?: return@mapNotNull null
                val start = span.strictLong("start_ms") ?: return@mapNotNull null
                val end = span.strictLong("end_ms") ?: return@mapNotNull null
                if (!wellFormed(start, end, query.durationMs)) return@mapNotNull null
                SkipEvidence.Segment(source, type, start, end)
            }
        val scene = root.obj("post_credits")?.let { o ->
            o.strictLong("start_ms")?.takeIf { it >= 0 }?.let { start ->
                SkipEvidence.ProtectedScene(source, start, o.strictLong("end_ms")?.takeIf { it > start })
            }
        }
        return segments + listOfNotNull(scene)
    }
}

class TheIntroDbSource(
    private val http: OkHttpClient,
    private val baseUrl: String = "https://api.theintrodb.org/v4",
) : SkipSegmentSource {
    override val source = SkipSource.THE_INTRO_DB

    override suspend fun fetch(query: SkipQuery): List<SkipEvidence> {
        val imdbId = query.imdbId?.takeIf { IMDB_ID_REGEX.matches(it) } ?: return emptyList()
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
        val cutMs = root.strictLong("group_duration_ms")?.takeIf { it > 0 }
        if (cutMs != null && abs(cutMs - query.durationMs) > CUT_TOLERANCE_MS) {
            return listOf(SkipEvidence.OtherCut(source))
        }
        return listOf(
            "intro" to SkipSegmentType.INTRO,
            "recap" to SkipSegmentType.RECAP,
            "credits" to SkipSegmentType.CREDITS,
            "preview" to SkipSegmentType.PREVIEW,
        ).flatMap { (key, type) ->
            root.arr(key).orEmpty().mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                if (obj.isInvalidTimestamp("start_ms") || obj.isInvalidTimestamp("end_ms")) return@mapNotNull null
                span(type, obj.strictLong("start_ms"), obj.strictLong("end_ms"), query.durationMs)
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
        const val CUT_TOLERANCE_MS = 30_000L
    }
}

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
        if (root.bool("found") == false) return emptyList()
        return root.arr("results").orEmpty().mapNotNull { el ->
            val result = el as? JsonObject ?: return@mapNotNull null
            val type = when ((result["skipType"] as? JsonPrimitive)?.content) {
                "op" -> SkipSegmentType.INTRO
                "ed" -> SkipSegmentType.CREDITS
                "recap" -> SkipSegmentType.RECAP
                else -> return@mapNotNull null
            }
            val interval = result.obj("interval") ?: return@mapNotNull null
            val start = interval.seconds("startTime") ?: return@mapNotNull null
            val end = interval.seconds("endTime") ?: return@mapNotNull null
            if (!wellFormed(start, end, query.durationMs)) return@mapNotNull null
            SkipEvidence.Segment(source, type, start, end)
        }
    }
}

private fun wellFormed(start: Long, end: Long?, durationMs: Long): Boolean =
    start >= 0 && start < durationMs && (end == null || end > start)

internal fun String.parseObject(): JsonObject =
    SharedJson.parseObjectOrThrow(this) { SkipSourceException("malformed body", it) }

private fun JsonObject.isInvalidTimestamp(key: String): Boolean {
    val value = this[key] ?: return false
    if (value is JsonNull) return false
    return strictLong(key) == null
}

private fun JsonObject.seconds(key: String): Long? =
    (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull?.takeIf { it.isFinite() }?.let { (it * 1000).roundToLong() }

internal suspend fun OkHttpClient.getText(url: HttpUrl, accept: String = "application/json"): Pair<Int, String> {
    val resp = executeText(Request.Builder().url(url).header("Accept", accept).get().build()) {
        SkipSourceException("network_error", it)
    }
    return resp.code to resp.body
}
