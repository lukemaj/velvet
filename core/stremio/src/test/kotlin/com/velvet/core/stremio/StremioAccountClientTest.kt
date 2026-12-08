package com.velvet.core.stremio

import com.velvet.core.model.LibraryItemState
import com.velvet.core.model.StremioLibraryItem
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class StremioAccountClientTest {
    private lateinit var apiServer: MockWebServer
    private lateinit var linkServer: MockWebServer
    private lateinit var client: StremioAccountClient
    private val json = Json { ignoreUnknownKeys = true }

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
    fun qrSignInFlow_distinguishesPending101FromExpired102() = runTest {
        linkServer.enqueue(
            MockResponse().setBody(
                """{"result":{"code":"ABCD","link":"https://link.stremio.com/ABCD","qrcode":"https://link.stremio.com/qr/ABCD"}}""",
            ),
        )
        linkServer.enqueue(
            MockResponse().setBody("""{"error":{"code":101,"message":"Link code not found"}}"""),
        )
        linkServer.enqueue(
            MockResponse().setBody("""{"error":{"code":102,"message":"Link code not valid anymore"}}"""),
        )
        linkServer.enqueue(
            MockResponse().setBody("""{"result":{"authKey":"stremio_auth_key_123"}}"""),
        )

        val qr = client.createQrLink()
        assertEquals("ABCD", qr.code)
        assertNull(client.readQrLink("ABCD"))

        try {
            client.readQrLink("ABCD")
            fail("Expected expired QR code 102 to throw StremioAccountException instead of polling forever")
        } catch (e: StremioAccountException) {
            assertEquals("qr_expired", e.errorCode)
            assertEquals(102L, e.apiErrorCode)
        }

        val authKey = client.readQrLink("ABCD")
        assertEquals("stremio_auth_key_123", authKey)
    }

    @Test
    fun putLibraryItems_requiresPositiveSuccessAcknowledgementAndPreservesUnknownFields() = runTest {
        val originalJson = """
            {
              "_id": "tt0099",
              "name": "Series With Extra Hints",
              "type": "series",
              "removed": false,
              "temp": false,
              "_ctime": "2026-12-08T08:00:00.000Z",
              "_mtime": "2026-12-08T09:00:00.000Z",
              "customTopField": "preserve-me",
              "state": {
                "lastWatched": "2026-12-08T08:30:00.000Z",
                "timeWatched": 1000,
                "timeOffset": 2000,
                "overallTimeWatched": 5000,
                "timesWatched": 0,
                "flaggedWatched": 0,
                "duration": 3600000,
                "video_id": "tt0099:1:1",
                "noNotif": false
              },
              "behaviorHints": {
                "defaultVideoId": "tt0099:1:1",
                "featuredVideoId": "tt0099:1:5",
                "hasScheduledVideos": true,
                "isLive": false
              }
            }
        """.trimIndent()
        val parsed = client.parseLibraryItem(json.parseToJsonElement(originalJson).jsonObject)!!
        val mutated = parsed.copy(
            mtimeEpochMs = 1_760_000_000_000L,
            state = parsed.state.copy(timeOffsetMs = 99_000L),
        )
        val serialized = client.serializeLibraryItem(mutated)
        assertEquals("preserve-me", serialized["customTopField"]?.jsonPrimitive?.content)
        val hints = serialized["behaviorHints"]!!.jsonObject
        assertEquals("tt0099:1:5", hints["featuredVideoId"]?.jsonPrimitive?.content)
        assertEquals("true", hints["hasScheduledVideos"]?.jsonPrimitive?.content)
        assertEquals("false", hints["isLive"]?.jsonPrimitive?.content)
        assertEquals("99000", serialized["state"]!!.jsonObject["timeOffset"]?.jsonPrimitive?.content)

        // Positive vs unacknowledged datastorePut responses:
        apiServer.enqueue(MockResponse().setBody("""{"result":{}}"""))
        apiServer.enqueue(MockResponse().setBody("""{"result":{"success":false}}"""))
        apiServer.enqueue(MockResponse().setBody("""{"result":{"success":true}}"""))

        assertFalse(client.putLibraryItems("auth-k", listOf(mutated)))
        assertFalse(client.putLibraryItems("auth-k", listOf(mutated)))
        assertTrue(client.putLibraryItems("auth-k", listOf(mutated)))
    }

    @Test
    fun getUserAndAddonCollectionWorkWithoutLeakingRawErrorText() = runTest {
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
            MockResponse().setBody("""{"error":{"code":999,"message":"sensitive-server-stacktrace"}}"""),
        )
        try {
            client.getAddonCollection("auth-k")
            fail("Expected StremioAccountException")
        } catch (e: StremioAccountException) {
            assertEquals("api_error_999", e.errorCode)
            assertFalse((e.message ?: "").contains("sensitive-server"))
        }
    }
}
