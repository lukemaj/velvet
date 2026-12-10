package com.velvet.core.stremio

import com.velvet.core.model.TmdbCastMember
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/** TMDB credits fixtures use invented people; the shapes follow TMDB's `find` and `credits` responses. */
class TmdbClientTest {
    private lateinit var server: MockWebServer
    private lateinit var client: TmdbClient

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        client = TmdbClient(apiBaseUrl = server.url("/").toString())
    }

    @After
    fun tearDown() = server.shutdown()

    private fun json(body: String, code: Int = 200) = MockResponse().setResponseCode(code).setBody(body)

    private val episodeCredits = """
        {
          "id": 9001,
          "cast": [
            { "id": 2, "name": "Tobias Brandt", "character": "Harbour Master", "profile_path": null, "order": 1 },
            { "id": 1, "name": "Ines Vey", "character": "The Surveyor", "profile_path": "/p1.jpg", "order": 0 },
            { "name": "", "character": "Nobody", "order": 2 }
          ],
          "crew": [ { "name": "Crew Person", "job": "Director" } ],
          "guest_stars": [
            { "id": 3, "name": "Mara Solano", "character": "Ferry Captain", "profile_path": "/g1.jpg", "order": 0 },
            { "id": 1, "name": "Ines Vey", "character": "Also listed as guest", "order": 1 }
          ]
        }
    """.trimIndent()

    @Test
    fun episodeCastIncludesGuestStarsAfterRegularsWithV3KeyAsQueryParameter() = runBlocking {
        server.enqueue(json("""{ "movie_results": [], "tv_results": [ { "id": 4242 } ] }"""))
        server.enqueue(json(episodeCredits))

        val cast = client.fetchCast("0123456789abcdef0123456789abcdef", "series", "tt7654321", season = 2, episode = 5)

        assertEquals(
            listOf(
                TmdbCastMember("Ines Vey", "The Surveyor", "/p1.jpg", guest = false),
                TmdbCastMember("Tobias Brandt", "Harbour Master", null, guest = false),
                TmdbCastMember("Mara Solano", "Ferry Captain", "/g1.jpg", guest = true),
            ),
            cast,
        )
        val find = server.takeRequest()
        assertEquals("/3/find/tt7654321", find.requestUrl!!.encodedPath)
        assertEquals("imdb_id", find.requestUrl!!.queryParameter("external_source"))
        assertEquals("0123456789abcdef0123456789abcdef", find.requestUrl!!.queryParameter("api_key"))
        assertNull(find.getHeader("Authorization"))
        val credits = server.takeRequest()
        assertEquals("/3/tv/4242/season/2/episode/5/credits", credits.requestUrl!!.encodedPath)
    }

    @Test
    fun readAccessTokenIsSentAsBearerAndNeverInTheUrl() = runBlocking {
        server.enqueue(json("""{ "movie_results": [ { "id": 77 } ], "tv_results": [] }"""))
        server.enqueue(json("""{ "id": 77, "cast": [ { "name": "Selin Duret", "character": "Diver", "profile_path": "/s.jpg" } ] }"""))

        val cast = client.fetchCast("eyJhbGciOiJIUzI1NiJ9.fixture.token", "movie", "tt0000077", season = null, episode = null)

        assertEquals(listOf(TmdbCastMember("Selin Duret", "Diver", "/s.jpg")), cast)
        val find = server.takeRequest()
        assertEquals("Bearer eyJhbGciOiJIUzI1NiJ9.fixture.token", find.getHeader("Authorization"))
        assertNull(find.requestUrl!!.queryParameter("api_key"))
        assertEquals("/3/movie/77/credits", server.takeRequest().requestUrl!!.encodedPath)
    }

    @Test
    fun tmdbPrefixedIdSkipsTheImdbLookup() = runBlocking {
        server.enqueue(json("""{ "cast": [ { "name": "Arlo Hale" } ], "guest_stars": [] }"""))
        val cast = client.fetchCast("k", "series", "tmdb:31337", season = 1, episode = 1)
        assertEquals(listOf(TmdbCastMember("Arlo Hale")), cast)
        assertEquals("/3/tv/31337/season/1/episode/1/credits", server.takeRequest().requestUrl!!.encodedPath)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun blankKeyUnknownIdsAndFailuresReturnNull() = runBlocking {
        assertNull(client.fetchCast("  ", "movie", "tt0000077", null, null))
        assertNull(client.fetchCast("k", "movie", "kitsu:12", null, null))
        assertNull(client.fetchCast("k", "channel", "tt0000077", null, null))
        assertEquals("no request without a key or a usable id", 0, server.requestCount)

        server.enqueue(json("""{ "movie_results": [], "tv_results": [] }"""))
        assertNull("title unknown to TMDB", client.fetchCast("k", "movie", "tt0000078", null, null))

        server.enqueue(json("""{ "status_message": "Invalid API key" }""", code = 401))
        assertNull("rejected key", client.fetchCast("bad", "movie", "tt0000079", null, null))

        server.enqueue(json("""{ "movie_results": [ { "id": 5 } ] }"""))
        server.enqueue(json("not json"))
        assertNull("garbled credits", client.fetchCast("k", "movie", "tt0000080", null, null))
    }

    @Test
    fun guestStarsSurviveALongRegularCastAndNamesakesStayDistinctByTmdbId() {
        val regulars = (0 until 45).joinToString(",") { """{ "id": ${1000 + it}, "name": "Regular $it", "order": $it }""" }
        val root = kotlinx.serialization.json.Json.parseToJsonElement(
            """
            {
              "cast": [ $regulars, { "id": 7, "name": "Sam Ortiz", "character": "Lighthouse Keeper", "order": 99 } ],
              "guest_stars": [
                { "id": 8, "name": "Sam Ortiz", "character": "Ferry Pilot", "order": 0 },
                { "id": 1003, "name": "Regular 3", "character": "Same person as a regular", "order": 1 }
              ]
            }
            """.trimIndent(),
        ).let { it as kotlinx.serialization.json.JsonObject }

        val cast = client.parseCredits(root)

        assertEquals(TmdbClient.MAX_PEOPLE, cast.size)
        assertEquals("the guest namesake (a different TMDB id) is kept", listOf(TmdbCastMember("Sam Ortiz", "Ferry Pilot", guest = true)), cast.filter { it.guest })
        assertEquals("a guest who is also a regular appears once", 1, cast.count { it.name == "Regular 3" })
        assertEquals("Regular 0", cast.first().name)
    }

    @Test
    fun capKeepsEveryoneWhoFitsAndGuestsKeepAtLeastHalf() {
        fun credits(regulars: Int, guests: Int): Pair<Int, Int> {
            val r = (0 until regulars).joinToString(",") { """{ "id": ${it + 1}, "name": "R$it", "order": $it }""" }
            val g = (0 until guests).joinToString(",") { """{ "id": ${it + 10_000}, "name": "G$it", "order": $it }""" }
            val root = kotlinx.serialization.json.Json.parseToJsonElement("""{ "cast": [ $r ], "guest_stars": [ $g ] }""") as kotlinx.serialization.json.JsonObject
            val cast = client.parseCredits(root)
            return cast.count { !it.guest } to cast.count { it.guest }
        }
        // (regulars, guests) in -> (regulars, guests) shown
        assertEquals(5 to 21, credits(5, 21))
        assertEquals(20 to 20, credits(20, 20))
        assertEquals(39 to 1, credits(45, 1))
        assertEquals(20 to 20, credits(45, 30))
        assertEquals(10 to 30, credits(10, 45))
        assertEquals(0 to 40, credits(0, 50))
        assertEquals(40 to 0, credits(50, 0))
        assertEquals(0 to 0, credits(0, 0))
    }

    @Test
    fun profileUrlUsesTmdbImageHost() {
        assertEquals("https://image.tmdb.org/t/p/w185/p1.jpg", TmdbClient.profileUrl("/p1.jpg"))
    }
}
