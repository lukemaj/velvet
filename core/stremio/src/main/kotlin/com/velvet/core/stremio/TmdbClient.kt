package com.velvet.core.stremio

import com.velvet.core.model.TmdbCastMember
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Pure Kotlin TMDB credits client for the player's cast overlay. Uses only the key the viewer
 * supplied: a v4 read access token (a JWT, sent as a Bearer header) or a v3 API key (sent as the
 * `api_key` query parameter). Never logs the key or a URL that carries it.
 *
 * A series episode returns that episode's credits: the regular cast followed by its guest stars.
 */
class TmdbClient(
    private val httpClient: OkHttpClient = defaultStremioHttpClient(),
    private val apiBaseUrl: String = DEFAULT_API_BASE_URL,
    private val json: Json = SharedJson,
) {
    /**
     * Returns the cast for a Stremio [id] (`tt…` IMDb or `tmdb:<n>`) of [type] `movie` or `series`,
     * or null when the key is blank, the title is unknown to TMDB, or the request fails.
     */
    suspend fun fetchCast(apiKey: String, type: String, id: String, season: Int?, episode: Int?): List<TmdbCastMember>? {
        val key = apiKey.trim().ifEmpty { return null }
        val series = when (type.trim().lowercase()) { "movie" -> false; "series", "show", "tv" -> true; else -> return null }
        return try {
            val tmdbId = resolveTmdbId(key, series, id.trim()) ?: return null
            val path = when {
                !series -> listOf("movie", "$tmdbId", "credits")
                season != null && episode != null -> listOf("tv", "$tmdbId", "season", "$season", "episode", "$episode", "credits")
                else -> listOf("tv", "$tmdbId", "credits")
            }
            get(key, path)?.let(::parseCredits)
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    private suspend fun resolveTmdbId(key: String, series: Boolean, id: String): Long? {
        val prefixed = id.lowercase().removePrefix("tmdb:").takeIf { it != id.lowercase() }
        if (prefixed != null) return prefixed.substringBefore(':').toLongOrNull()
        val imdb = id.substringBefore(':').takeIf { IMDB_ID_REGEX.matches(it) } ?: return null
        val found = get(key, listOf("find", imdb), mapOf("external_source" to "imdb_id")) ?: return null
        val results = found.arr(if (series) "tv_results" else "movie_results") ?: return null
        return (results.firstOrNull() as? JsonObject)?.long("id")
    }

    private suspend fun get(key: String, path: List<String>, query: Map<String, String> = emptyMap()): JsonObject? {
        val base = apiBaseUrl.trimEnd('/').toHttpUrlOrNull() ?: return null
        val url: HttpUrl = base.newBuilder().apply {
            addPathSegment("3"); path.forEach(::addPathSegment)
            query.forEach { (k, v) -> addQueryParameter(k, v) }
            if (!isBearerToken(key)) addQueryParameter("api_key", key)
        }.build()
        val request = Request.Builder().url(url).header("accept", "application/json").apply {
            if (isBearerToken(key)) header("Authorization", "Bearer $key")
        }.get().build()
        val resp = httpClient.executeText(request)
        if (!resp.isSuccessful) return null
        return runCatching { json.parseToJsonElement(resp.body).jsonObject }.getOrNull()
    }

    /**
     * Regular cast in billing order, then the episode's guest stars. Everyone is kept when they fit
     * in [MAX_PEOPLE]; otherwise guests keep at least half the places (more if there are few regulars),
     * so a long regular cast never pushes them out. A person is one TMDB `id`: a guest who
     * is also listed as a regular appears once, as a regular; different people who share a name stay.
     */
    internal fun parseCredits(root: JsonObject): List<TmdbCastMember> {
        val seen = HashSet<String>()
        fun people(key: String, guest: Boolean): List<TmdbCastMember> =
            root.arr(key).orEmpty().mapIndexedNotNull { i, el ->
                val o = el as? JsonObject ?: return@mapIndexedNotNull null
                val name = o.strictStr("name")?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapIndexedNotNull null
                val character = o.strictStr("character")?.trim()?.takeIf { it.isNotEmpty() }
                val photo = o.strictStr("profile_path")?.trim()?.takeIf { it.startsWith("/") && it.length > 1 }
                val identity = o.long("id")?.let { "id:$it" } ?: "name:${name.lowercase()}|${character.orEmpty().lowercase()}"
                Triple(o.int("order") ?: i, identity, TmdbCastMember(name, character, photo, guest))
            }.sortedBy { it.first }.filter { seen.add(it.second) }.map { it.third }
        val regulars = people("cast", guest = false)
        val allGuests = people("guest_stars", guest = true)
        val guestPlaces = maxOf(MAX_PEOPLE / 2, MAX_PEOPLE - regulars.size)
        val guests = allGuests.take(guestPlaces)
        return regulars.take(MAX_PEOPLE - guests.size) + guests
    }

    companion object {
        const val DEFAULT_API_BASE_URL = "https://api.themoviedb.org"
        const val IMAGE_BASE_URL = "https://image.tmdb.org/t/p/"
        const val MAX_PEOPLE = 40

        /** TMDB v4 read access tokens are JWTs; v3 API keys are 32 hex characters. */
        fun isBearerToken(key: String): Boolean = key.trim().startsWith("eyJ")

        /** Full image URL for a [TmdbCastMember.profilePath] at TMDB's `w185` size. */
        fun profileUrl(profilePath: String): String = "${IMAGE_BASE_URL}w185$profilePath"
    }
}
