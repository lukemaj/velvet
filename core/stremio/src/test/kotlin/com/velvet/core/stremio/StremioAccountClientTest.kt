package com.velvet.core.stremio

import com.velvet.core.model.LibraryItemState
import com.velvet.core.model.StremioLibraryItem
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class StremioAccountClientTest {
    private lateinit var apiServer: MockWebServer
    private lateinit var linkServer: MockWebServer
    private lateinit var client: StremioAccountClient

    @Before
    fun setUp() {
        apiServer = MockWebServer().apply { start() }
        linkServer = MockWebServer().apply { start() }
        client = StremioAccountClient(
            apiBaseUrl = apiServer.url("/api").toString(),
            linkApiBaseUrl = linkServer.url("/api").toString(),
        )
    }

    @After
    fun tearDown() {
        apiServer.shutdown()
        linkServer.shutdown()
    }

    @Test
    fun qrSignInFlow_createAndPollUntilAuthKey() = runTest {
        linkServer.enqueue(
            MockResponse().setBody(
                """{"result":{"code":"ABCD","link":"https://link.stremio.com/ABCD","qrcode":"https://link.stremio.com/qr/ABCD"}}""",
            ),
        )
        linkServer.enqueue(
            MockResponse().setBody("""{"error":{"code":101,"message":"Link code not found"}}"""),
        )
        linkServer.enqueue(
            MockResponse().setBody("""{"result":{"authKey":"stremio_auth_key_123"}}"""),
        )

        val qr = client.createQrLink()
        assertEquals("ABCD", qr.code)
        val createReq = linkServer.takeRequest()
        assertEquals("/api/v2/create?type=Create", createReq.path)

        val pending = client.readQrLink("ABCD")
        assertNull(pending)
        val readReq1 = linkServer.takeRequest()
        assertEquals("/api/v2/read?type=Read&code=ABCD", readReq1.path)

        val authKey = client.readQrLink("ABCD")
        assertEquals("stremio_auth_key_123", authKey)
    }

    @Test
    fun getUserAndAddonCollectionAndDatastoreRoundTrip() = runTest {
        apiServer.enqueue(
            MockResponse().setBody(
                """
                {
                  "result": {
                    "_id": "u123",
                    "email": "user@example.invalid",
                    "trakt": {
                      "created_at": 1760000000,
                      "expires_in": 7776000,
                      "access_token": "stremio-trakt-linked-token"
                    }
                  }
                }
                """.trimIndent(),
            ),
        )
        val user = client.getUser("auth-k")
        assertTrue(user.traktLinked)
        assertFalse(user.toString().contains("user@example.invalid"))

        apiServer.enqueue(
            MockResponse().setBody(
                """
                {
                  "result": {
                    "addons": [
                      {
                        "transportUrl": "https://addon.example.invalid/manifest.json",
                        "transportName": "http",
                        "manifest": {
                          "id": "com.example.addon",
                          "version": "1.0.0",
                          "name": "Example",
                          "types": ["movie"],
                          "resources": ["stream"]
                        }
                      }
                    ],
                    "lastModified": "2026-12-08T10:00:00.000Z"
                  }
                }
                """.trimIndent(),
            ),
        )
        val addons = client.getAddonCollection("auth-k")
        assertEquals(1, addons.size)
        assertEquals("https://addon.example.invalid/manifest.json", addons.single().transportUrl)

        apiServer.enqueue(
            MockResponse().setBody(
                """
                {
                  "result": [
                    {
                      "_id": "tt001",
                      "name": "Movie One",
                      "type": "movie",
                      "removed": true,
                      "temp": false,
                      "_ctime": "2026-12-08T08:00:00.000Z",
                      "_mtime": "2026-12-08T09:00:00.000Z",
                      "state": {
                        "lastWatched": "2026-12-08T08:30:00.000Z",
                        "timeWatched": 1000,
                        "timeOffset": 0,
                        "overallTimeWatched": 5000,
                        "timesWatched": 1,
                        "flaggedWatched": 1,
                        "duration": 7200000,
                        "video_id": "tt001",
                        "noNotif": false
                      }
                    }
                  ]
                }
                """.trimIndent(),
            ),
        )
        val items = client.getLibraryItems("auth-k", all = true)
        assertEquals(1, items.size)
        assertTrue(items.single().removed)
        assertEquals(1, items.single().state.timesWatched)

        apiServer.enqueue(MockResponse().setBody("""{"result":{"success":true}}"""))
        val putOk = client.putLibraryItems(
            "auth-k",
            listOf(
                StremioLibraryItem(
                    id = "tt002",
                    name = "Movie Two",
                    type = "movie",
                    removed = false,
                    temp = false,
                    mtimeEpochMs = 1_760_000_000_000L,
                    state = LibraryItemState(timeOffsetMs = 120_000L, durationMs = 6_000_000L),
                ),
            ),
        )
        assertTrue(putOk)

        // Drain the first 3 requests, inspect datastorePut body.
        apiServer.takeRequest()
        apiServer.takeRequest()
        apiServer.takeRequest()
        val putReq = apiServer.takeRequest()
        assertEquals("/api/datastorePut", putReq.path)
        val putBody = putReq.body.readUtf8()
        assertTrue(putBody.contains("\"collection\":\"libraryItem\""))
        assertTrue(putBody.contains("\"_id\":\"tt002\""))
        assertTrue(putBody.contains("\"timeOffset\":120000"))
    }
}
