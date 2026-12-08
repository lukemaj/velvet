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
import org.junit.Before
import org.junit.Test

class TraktClientTest {
    private lateinit var server: MockWebServer
    private lateinit var client: TraktClient
    private val creds = TraktClientCredentials("test-trakt-client-id", "test-trakt-client-secret")

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        client = TraktClient(apiBaseUrl = server.url("").toString().trimEnd('/'))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun deviceCodeOAuthFlow_handlesPendingSlowDownAndAuthorized() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"device_code":"dev123","user_code":"ABCD-1234","verification_url":"https://trakt.tv/activate","expires_in":600,"interval":5}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(400))
        server.enqueue(MockResponse().setResponseCode(429))
        server.enqueue(
            MockResponse().setBody(
                """{"access_token":"tok_acc","refresh_token":"tok_ref","expires_in":7776000,"created_at":1760000000}""",
            ),
        )

        val code = client.requestDeviceCode(creds)
        assertEquals("ABCD-1234", code.userCode)
        assertEquals(TraktDevicePollResult.Pending, client.pollDeviceToken(creds, code.deviceCode))
        assertEquals(TraktDevicePollResult.SlowDown, client.pollDeviceToken(creds, code.deviceCode))

        val auth = client.pollDeviceToken(creds, code.deviceCode)
        assertTrue(auth is TraktDevicePollResult.Authorized)
        assertEquals("tok_acc", (auth as TraktDevicePollResult.Authorized).token.accessToken)

        val req = server.takeRequest()
        assertEquals("2", req.getHeader("trakt-api-version"))
        assertEquals("test-trakt-client-id", req.getHeader("trakt-api-key"))
    }

    @Test
    fun scrobbleWatchlistAndPersonalListsEndpointsWork() = runTest {
        server.enqueue(MockResponse().setBody("""{"action":"scrobble","progress":91.5}"""))
        server.enqueue(
            MockResponse().setBody(
                """{"all":"2026-12-08T10:00:00.000Z","movies":{"watchlisted_at":"2026-12-08T09:00:00.000Z"},"shows":{"watchlisted_at":"2026-12-08T08:00:00.000Z"},"lists":{"updated_at":"2026-12-08T07:00:00.000Z"}}""",
            ),
        )
        server.enqueue(
            MockResponse().setBody(
                """[{"listed_at":"2026-12-08T09:00:00.000Z","type":"movie","movie":{"title":"Orbital","year":2025,"ids":{"imdb":"tt9001","trakt":101}}}]""",
            ),
        )
        server.enqueue(MockResponse().setBody("""{"added":{"movies":1,"shows":0}}"""))
        server.enqueue(MockResponse().setBody("""{"deleted":{"movies":1,"shows":0}}"""))
        server.enqueue(
            MockResponse().setBody(
                """[{"name":"4K Picks","description":"HDR showcase","item_count":1,"updated_at":"2026-12-08T07:00:00.000Z","ids":{"trakt":555,"slug":"4k-picks"}}]""",
            ),
        )
        server.enqueue(
            MockResponse().setBody(
                """[{"rank":1,"listed_at":"2026-12-08T07:00:00.000Z","type":"show","show":{"title":"Signal","year":2024,"ids":{"imdb":"tt9002","trakt":202}}}]""",
            ),
        )

        val scrobbleRes = client.scrobble(
            creds,
            "tok_acc",
            TraktScrobbleRequest(
                action = TraktScrobbleAction.STOP,
                mediaType = TraktMediaType.MOVIE,
                ids = TraktMediaIds(imdb = "tt9001"),
                progressPercent = 91.5,
                sessionId = "s1",
                occurredAtEpochMs = 1_760_000_000_000L,
            ),
        )
        assertTrue(scrobbleRes.historyEntryRecorded)

        val activities = client.getLastActivities(creds, "tok_acc")
        assertEquals("2026-12-08T09:00:00.000Z", activities.moviesWatchlistedAtIso)

        val watchlist = client.getWatchlist(creds, "tok_acc")
        assertEquals(1, watchlist.size)
        assertEquals("tt9001", watchlist.single().id)

        val addCounts = client.addToWatchlist(
            creds,
            "tok_acc",
            TraktWatchlistMutation(add = true, itemId = "tt9001", type = "movie", ids = TraktMediaIds(imdb = "tt9001"), createdAtEpochMs = 1L),
        )
        assertEquals(1, addCounts.addedMovies)

        val removeCounts = client.removeFromWatchlist(
            creds,
            "tok_acc",
            TraktWatchlistMutation(add = false, itemId = "tt9001", type = "movie", ids = TraktMediaIds(imdb = "tt9001"), createdAtEpochMs = 2L),
        )
        assertEquals(1, removeCounts.deletedMovies)

        val lists = client.getPersonalLists(creds, "tok_acc")
        assertEquals(1, lists.size)
        assertEquals("555", lists.single().id)

        val listItems = client.getPersonalListItems(creds, "tok_acc", "555")
        assertEquals(1, listItems.size)
        assertEquals("series", listItems.single().type)
        assertEquals("tt9002", listItems.single().id)

        val scrobbleReq = server.takeRequest()
        assertEquals("/scrobble/stop", scrobbleReq.path)
        assertEquals("Bearer tok_acc", scrobbleReq.getHeader("authorization"))
    }
}
