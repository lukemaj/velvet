package com.velvet.core.stremio

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MdbListClientTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun fetchRatingsParsesTomatoesPopcornImdbAndMetacriticForMovieAndShow() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "title": "Movie Fixture",
                  "language": "de",
                  "spoken_language": "de",
                  "ratings": [
                    { "source": "trakt", "value": 87, "score": 87, "votes": 63034 },
                    { "source": "imdb", "value": 8.4, "score": 84.0, "votes": 120000 },
                    { "source": "tomatoes", "value": 94, "score": 94, "votes": 210 },
                    { "source": "tomatoesaudience", "value": 91, "score": 91, "votes": 50000 },
                    { "source": "metacritic", "value": 82, "score": 82, "votes": 48 }
                  ]
                }
                """.trimIndent(),
            ),
        )
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "title": "Show Fixture",
                  "language": "ja",
                  "ratings": [
                    { "source": "tomatoes", "value": 88, "votes": 90 },
                    { "source": "popcorn", "value": 95, "votes": 8000 },
                    { "source": "metacritic", "score": 79, "votes": 25 }
                  ]
                }
                """.trimIndent(),
            ),
        )
        val client = MdbListClient(
            apiBaseUrl = server.url("/").toString().trimEnd('/'),
            minRequestIntervalMs = 0L,
        )

        val movie = client.fetchRatings("mdb-key-1", "movie", "tt1234567")
        assertNotNull(movie)
        assertEquals(8.7, movie!!.trakt!!, 0.001)
        assertEquals(63034, movie.traktVotes)
        assertEquals(94, movie.rtCritics)
        assertEquals(91, movie.rtAudience)
        assertEquals(8.4, movie.imdb!!, 0.001)
        assertEquals(82, movie.metacritic)
        assertEquals("de", movie.originalLanguage)
        val movieReq = server.takeRequest()
        assertEquals("/imdb/movie/tt1234567?apikey=mdb-key-1", movieReq.path)

        val show = client.fetchRatings("mdb-key-1", "series", "tt7654321")
        assertNotNull(show)
        assertEquals(88, show!!.rtCritics)
        assertEquals(95, show.rtAudience)
        assertNull(show.imdb)
        assertEquals(79, show.metacritic)
        assertEquals("ja", show.originalLanguage)
        val showReq = server.takeRequest()
        assertEquals("/imdb/show/tt7654321?apikey=mdb-key-1", showReq.path)
    }

    @Test
    fun fetchRatingsMakesZeroRequestsWhenUnconfiguredOrNonImdbAndHandles404OrZeroVotes() = runBlocking {
        val client = MdbListClient(
            apiBaseUrl = server.url("/").toString().trimEnd('/'),
            minRequestIntervalMs = 0L,
        )

        assertNull(client.fetchRatings("", "movie", "tt1234567"))
        assertNull(client.fetchRatings("   ", "series", "tt1234567"))
        assertNull(client.fetchRatings("mdb-key-1", "movie", "kitsu:55"))
        assertNull(client.fetchRatings("mdb-key-1", "channel", "tt1234567"))
        assertEquals("zero HTTP requests when unconfigured or invalid ID", 0, server.requestCount)

        server.enqueue(MockResponse().setResponseCode(404))
        assertNull(client.fetchRatings("mdb-key-1", "movie", "tt9999999"))

        server.enqueue(
            MockResponse().setBody(
                """{"ratings":[{"source":"tomatoes","value":90,"votes":0},{"source":"imdb","value":0,"votes":10}]}""",
            ),
        )
        assertNull(client.fetchRatings("mdb-key-1", "movie", "tt8888888"))
    }

    @Test
    fun fetchRatingsEnforcesIntervalThrottleDailyCapDeduplicationAnd429Cooldown() = runBlocking {
        val clock = AtomicLong(1_000_000L)
        val sleptMs = mutableListOf<Long>()
        val client = MdbListClient(
            apiBaseUrl = server.url("/").toString().trimEnd('/'),
            minRequestIntervalMs = 500L,
            maxRequestsPerDay = 2,
            rateLimitCooldownMs = 30_000L,
            clockMs = { clock.get() },
            sleeper = { ms ->
                sleptMs += ms
                clock.addAndGet(ms)
            },
        )

        // 1. Concurrent requests for the same title deduplicate into one HTTP call.
        server.enqueue(
            MockResponse()
                .setBodyDelay(100, TimeUnit.MILLISECONDS)
                .setBody("""{"ratings":[{"source":"tomatoes","value":92,"votes":100}]}"""),
        )
        val (a, b) = listOf(
            async { client.fetchRatings("key", "movie", "tt1111111") },
            async { client.fetchRatings("key", "movie", "tt1111111") },
        ).awaitAll()
        assertEquals(92, a?.rtCritics)
        assertEquals(92, b?.rtCritics)
        assertEquals("concurrent lookups for same title share one HTTP request", 1, server.requestCount)

        // 2. Immediate second distinct title sleeps for minRequestIntervalMs (500 ms).
        server.enqueue(MockResponse().setBody("""{"ratings":[{"source":"metacritic","value":80,"votes":40}]}"""))
        val second = client.fetchRatings("key", "movie", "tt2222222")
        assertEquals(80, second?.metacritic)
        assertEquals(listOf(500L), sleptMs)
        assertEquals(2, server.requestCount)

        // 3. Third title exceeds maxRequestsPerDay=2 -> returns null with zero extra HTTP calls.
        val capped = client.fetchRatings("key", "movie", "tt3333333")
        assertNull(capped)
        assertEquals("daily cap prevents extra HTTP requests", 2, server.requestCount)

        // 4. Separate client receiving HTTP 429 enters cooldown and skips subsequent requests.
        val rateLimitedClient = MdbListClient(
            apiBaseUrl = server.url("/").toString().trimEnd('/'),
            minRequestIntervalMs = 0L,
            rateLimitCooldownMs = 30_000L,
            clockMs = { clock.get() },
        )
        server.enqueue(MockResponse().setResponseCode(429))
        assertNull(rateLimitedClient.fetchRatings("key", "movie", "tt4444444"))
        val countAfter429 = server.requestCount
        assertNull(rateLimitedClient.fetchRatings("key", "movie", "tt5555555"))
        assertEquals("429 cooldown blocks immediate retry storm", countAfter429, server.requestCount)
        assertTrue(countAfter429 == 3)
    }

    @Test
    fun parseTraktScoreAlwaysDividesZeroToHundredScaleAtAllBoundaries() {
        val client = MdbListClient(apiBaseUrl = server.url("/").toString().trimEnd('/'))

        fun traktFor(rawJson: String): Double? =
            client.parseRatingsResponse(
                """{"ratings":[{"source":"trakt","value":$rawJson,"score":$rawJson,"votes":500}]}""",
            )?.trakt

        assertNull("0 is rejected", traktFor("0"))
        assertEquals("10 on 0..100 scale is 1.0, not 10.0", 1.0, traktFor("10")!!, 0.0001)
        assertEquals("87 on 0..100 scale is 8.7", 8.7, traktFor("87")!!, 0.0001)
        assertEquals("100 on 0..100 scale is 10.0", 10.0, traktFor("100")!!, 0.0001)
        assertNull(">100 is rejected", traktFor("101"))
        assertNull("null is rejected", traktFor("null"))
    }

    @Test
    fun zeroPercentTomatoesPopcornAndZeroMetacriticWithVotesAreValid() {
        val client = MdbListClient(apiBaseUrl = server.url("/").toString().trimEnd('/'))

        val withVotes = client.parseRatingsResponse(
            """
            {
              "ratings": [
                { "source": "tomatoes", "value": 0, "score": 0, "votes": 42 },
                { "source": "tomatoesaudience", "value": 0, "score": 0, "votes": 120 },
                { "source": "metacritic", "value": 0, "score": 0, "votes": 15 }
              ]
            }
            """.trimIndent(),
        )
        assertNotNull(withVotes)
        assertEquals(0, withVotes!!.rtCritics)
        assertEquals(0, withVotes.rtAudience)
        assertEquals(0, withVotes.metacritic)

        val withoutVotes = client.parseRatingsResponse(
            """
            {
              "ratings": [
                { "source": "tomatoes", "value": 0, "score": 0, "votes": 0 },
                { "source": "popcorn", "value": 0, "score": 0 },
                { "source": "metacritic", "value": 0, "score": 0, "votes": 0 }
              ]
            }
            """.trimIndent(),
        )
        assertNull("0 without positive votes is ignored", withoutVotes)
    }

    @Test
    fun cancelledLeadingDeduplicatedCallerDoesNotReturnNullToWaitingCaller() = runBlocking {
        // Seed one request so the second request hits the throttle sleeper, giving us a deterministic
        // pause point to cancel the leading caller while a second caller is awaiting the same key.
        val clock = AtomicLong(1_000_000L)
        val leaderPaused = CompletableDeferred<Unit>()
        val releaseSleeper = CompletableDeferred<Unit>()
        val sleepCalls = AtomicInteger(0)
        val client = MdbListClient(
            apiBaseUrl = server.url("/").toString().trimEnd('/'),
            minRequestIntervalMs = 500L,
            clockMs = { clock.get() },
            sleeper = { ms ->
                if (sleepCalls.incrementAndGet() == 1) {
                    leaderPaused.complete(Unit)
                    releaseSleeper.await()
                }
                clock.addAndGet(ms)
            },
        )
        server.enqueue(MockResponse().setBody("""{"ratings":[{"source":"imdb","value":7.5,"votes":100}]}"""))
        assertNotNull(client.fetchRatings("key", "movie", "tt1000001"))

        server.enqueue(MockResponse().setBody("""{"ratings":[{"source":"tomatoes","value":88,"votes":200}]}"""))

        val leader = async(start = CoroutineStart.UNDISPATCHED) {
            client.fetchRatings("key", "movie", "tt2000002")
        }
        leaderPaused.await()

        val follower = async(start = CoroutineStart.UNDISPATCHED) {
            client.fetchRatings("key", "movie", "tt2000002")
        }

        // Cancel the leading caller while the follower is still waiting.
        leader.cancelAndJoin()
        releaseSleeper.complete(Unit)

        val followerResult = follower.await()
        assertNotNull("waiting caller must take over and receive real ratings", followerResult)
        assertEquals(88, followerResult!!.rtCritics)
    }

    @Test
    fun parseOriginalLanguageNormalizesSpokenAndLanguageSeparatelyAndRejectsInvalidCodes() {
        val client = MdbListClient(apiBaseUrl = server.url("/").toString().trimEnd('/'))

        assertEquals(
            "blank spoken_language falls through to full-name language",
            "ja",
            client.parseRatingsResponse("""{"spoken_language":"   ","language":"Japanese"}""")?.originalLanguage,
        )
        assertEquals(
            "TMDB xx spoken_language falls through to language",
            "de",
            client.parseRatingsResponse("""{"spoken_language":"xx","language":"de"}""")?.originalLanguage,
        )
        assertEquals(
            "und spoken_language falls through to Norwegian nb -> no",
            "no",
            client.parseRatingsResponse("""{"spoken_language":"und","language":"nb"}""")?.originalLanguage,
        )
        assertNull(
            "TMDB xx with no valid fallback returns null",
            client.parseRatingsResponse("""{"spoken_language":"xx","language":"unknown"}"""),
        )
        assertEquals(
            "missing spoken_language and language falls back to unambiguous countryLanguage",
            "ja",
            client.parseRatingsResponse("""{"spoken_language":"xx","language":null,"country":"JP"}""")?.countryLanguage,
        )
        assertNull(
            "explicit spoken_language leaves countryLanguage null",
            client.parseRatingsResponse("""{"spoken_language":"en","country":"JP"}""")?.countryLanguage,
        )
        val ambiguousCa = client.parseRatingsResponse("""{"spoken_language":null,"language":null,"country":"CA"}""")
        assertNotNull("ambiguous country preserves countryMetadataPresent=true", ambiguousCa)
        assertNull("ambiguous country leaves countryLanguage null", ambiguousCa?.countryLanguage)
        assertTrue(ambiguousCa?.countryMetadataPresent == true)
        val ambiguousCoProd = client.parseRatingsResponse("""{"spoken_language":null,"language":null,"country":"Japan, USA"}""")
        assertNotNull(ambiguousCoProd)
        assertNull(ambiguousCoProd?.countryLanguage)
        assertTrue(ambiguousCoProd?.countryMetadataPresent == true)
        assertNull(
            "placeholder country N/A with no ratings returns null (countryMetadataPresent=false)",
            client.parseRatingsResponse("""{"spoken_language":null,"language":null,"country":"N/A"}"""),
        )
        val placeholderWithImdb = client.parseRatingsResponse("""{"spoken_language":null,"language":null,"country":"N/A","ratings":[{"source":"imdb","value":8.0,"votes":100}]}""")
        assertNotNull(placeholderWithImdb)
        assertNull(placeholderWithImdb?.countryLanguage)
        assertEquals(false, placeholderWithImdb?.countryMetadataPresent)
    }
}
