package com.velvet.core.stremio

import com.velvet.core.model.TraktClientCredentials
import com.velvet.core.model.TraktMediaIds
import com.velvet.core.model.TraktMediaType
import com.velvet.core.model.TraktScrobbleAction
import com.velvet.core.model.TraktScrobbleRequest
import com.velvet.core.model.TraktWatchlistMutation
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class TraktClientTest {
    private lateinit var apiServer: MockWebServer
    private lateinit var authServer: MockWebServer
    private lateinit var client: TraktClient
    private val creds = TraktClientCredentials("test-trakt-client-id", "test-trakt-client-secret")

    @Before
    fun setUp() {
        apiServer = MockWebServer().apply { start() }
        authServer = MockWebServer().apply { start() }
        client = TraktClient(
            apiBaseUrl = apiServer.url("").toString().trimEnd('/'),
            authBaseUrl = authServer.url("").toString().trimEnd('/'),
        )
    }

    @After
    fun tearDown() {
        apiServer.shutdown()
        authServer.shutdown()
    }

    @Test
    fun oauthRoutesHitAuthHostOnlyAndResourceRoutesHitApiHostOnly() = runTest {
        authServer.enqueue(
            MockResponse().setBody(
                """{"device_code":"dev123","user_code":"ABCD-1234","verification_url":"https://trakt.tv/activate","expires_in":600,"interval":5}""",
            ),
        )
        authServer.enqueue(MockResponse().setResponseCode(400))
        authServer.enqueue(MockResponse().setResponseCode(429))
        authServer.enqueue(
            MockResponse().setBody(
                """{"access_token":"tok_acc","refresh_token":"tok_ref","expires_in":7776000,"created_at":1760000000}""",
            ),
        )
        authServer.enqueue(
            MockResponse().setBody(
                """{"access_token":"tok_acc_2","refresh_token":"tok_ref_2","expires_in":7776000,"created_at":1760001000}""",
            ),
        )

        val code = client.requestDeviceCode(creds)
        assertEquals("ABCD-1234", code.userCode)
        assertEquals(TraktDevicePollResult.Pending, client.pollDeviceToken(creds, code.deviceCode))
        assertEquals(TraktDevicePollResult.SlowDown, client.pollDeviceToken(creds, code.deviceCode))
        val auth = client.pollDeviceToken(creds, code.deviceCode) as TraktDevicePollResult.Authorized
        assertEquals("tok_acc", auth.token.accessToken)
        val refreshed = client.refreshToken(creds, auth.token.refreshToken)
        assertEquals("tok_acc_2", refreshed.accessToken)

        assertEquals(5, authServer.requestCount)
        assertEquals(0, apiServer.requestCount)
    }

    @Test
    fun scrobbleTreatsHttp409AsAlreadyRecorded() = runTest {
        apiServer.enqueue(MockResponse().setResponseCode(409).setBody("""{"expires_at":"2026-12-08T12:00:00Z"}"""))
        val res = client.scrobble(
            creds,
            "tok_acc",
            TraktScrobbleRequest(
                action = TraktScrobbleAction.STOP,
                mediaType = TraktMediaType.MOVIE,
                ids = TraktMediaIds(imdb = "tt9001"),
                progressPercent = 95.0,
                sessionId = "s409",
                occurredAtEpochMs = 1_760_000_000_000L,
            ),
        )
        assertTrue(res.historyEntryRecorded)
        assertTrue(res.alreadyRecorded)
    }

    @Test
    fun watchlistPaginationFetchesAllPagesAndFailsClosedOnPartialError() = runTest {
        apiServer.enqueue(
            MockResponse()
                .addHeader("X-Pagination-Page-Count", "2")
                .setBody("""[{"listed_at":"2026-12-08T09:00:00.000Z","type":"movie","movie":{"title":"Page 1","year":2025,"ids":{"imdb":"tt9001","trakt":101}}}]"""),
        )
        apiServer.enqueue(
            MockResponse()
                .addHeader("X-Pagination-Page-Count", "2")
                .setBody("""[{"listed_at":"2026-12-08T09:05:00.000Z","type":"show","show":{"title":"Page 2","year":2024,"ids":{"imdb":"tt9002","trakt":102}}}]"""),
        )

        val allItems = client.getWatchlist(creds, "tok_acc")
        assertEquals(listOf("tt9001", "tt9002"), allItems.map { it.id })
        assertTrue(apiServer.takeRequest().path!!.contains("page=1"))
        assertTrue(apiServer.takeRequest().path!!.contains("page=2"))

        // Partial page-2 failure must throw (never return truncated page 1).
        apiServer.enqueue(
            MockResponse()
                .addHeader("X-Pagination-Page-Count", "2")
                .setBody("""[{"listed_at":"2026-12-08T09:00:00.000Z","type":"movie","movie":{"title":"Page 1","year":2025,"ids":{"imdb":"tt9001","trakt":101}}}]"""),
        )
        apiServer.enqueue(MockResponse().setResponseCode(500).setBody("server-error"))
        try {
            client.getWatchlist(creds, "tok_acc")
            fail("Expected partial pagination failure to throw TraktApiException")
        } catch (e: TraktApiException) {
            assertEquals("http_500", e.errorCode)
        }

        // Exceeding 100-page safety limit must throw instead of silently truncating.
        apiServer.enqueue(
            MockResponse()
                .addHeader("X-Pagination-Page-Count", "101")
                .setBody("[]"),
        )
        try {
            client.getWatchlist(creds, "tok_acc")
            fail("Expected >100 pages to throw pagination_limit_exceeded")
        } catch (e: TraktApiException) {
            assertEquals("pagination_limit_exceeded", e.errorCode)
        }
    }

    @Test
    fun watchlistMutationParsesNotFoundCounts() = runTest {
        apiServer.enqueue(
            MockResponse().setBody(
                """{"added":{"movies":0,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[{"ids":{"imdb":"tt0000000"}}],"shows":[]}}""",
            ),
        )
        val counts = client.addToWatchlist(
            creds,
            "tok_acc",
            TraktWatchlistMutation(
                add = true,
                itemId = "tt0000000",
                type = "movie",
                ids = TraktMediaIds(imdb = "tt0000000"),
                createdAtEpochMs = 1L,
            ),
        )
        assertEquals(0, counts.addedMovies)
        assertEquals(1, counts.notFoundMovies)
        assertEquals(1, counts.totalNotFound)
    }

    @Test
    fun fetchRatingsParsesMovieAndShowWithoutUserAuth() = runTest {
        apiServer.enqueue(MockResponse().setBody("""{"rating":8.74215,"votes":42150}"""))
        apiServer.enqueue(MockResponse().setBody("""{"rating":9.12,"votes":18900}"""))

        val movie = client.fetchRatings("client-key-1", "movie", "tt1234567")
        org.junit.Assert.assertNotNull(movie)
        assertEquals(8.74215, movie!!.rating, 0.0001)
        assertEquals(42150, movie.votes)
        val movieReq = apiServer.takeRequest()
        assertEquals("/movies/tt1234567/ratings", movieReq.path)
        assertEquals("client-key-1", movieReq.getHeader("trakt-api-key"))
        assertEquals("2", movieReq.getHeader("trakt-api-version"))
        assertEquals(null, movieReq.getHeader("authorization"))

        val show = client.fetchRatings("client-key-1", "series", "tt7654321")
        org.junit.Assert.assertNotNull(show)
        assertEquals(9.12, show!!.rating, 0.0001)
        assertEquals(18900, show.votes)
        val showReq = apiServer.takeRequest()
        assertEquals("/shows/tt7654321/ratings", showReq.path)
    }

    @Test
    fun fetchRatingsMakesNoRequestWhenClientIdBlankOrIdInvalidAndHandles404OrZeroVotes() = runTest {
        assertEquals(null, client.fetchRatings("", "movie", "tt1234567"))
        assertEquals(null, client.fetchRatings("   ", "series", "tt1234567"))
        assertEquals(null, client.fetchRatings("client-key-1", "movie", "kitsu:55"))
        assertEquals(null, client.fetchRatings("client-key-1", "channel", "tt1234567"))
        assertEquals("no HTTP request sent when unconfigured or non-IMDb", 0, apiServer.requestCount)

        apiServer.enqueue(MockResponse().setResponseCode(404))
        assertEquals(null, client.fetchRatings("client-key-1", "movie", "tt9999999"))

        apiServer.enqueue(MockResponse().setBody("""{"rating":8.5,"votes":0}"""))
        assertEquals(null, client.fetchRatings("client-key-1", "movie", "tt8888888"))
    }
}
