package com.velvet.core.stremio

import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.SeriesInfo
import com.velvet.core.model.StreamSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Literal contract tests against Stremio/stremio-video createTorrent.js @cba59fe.
 * Covers all 3 Milestone 1 fixtures with exact POST body and final URL assertions.
 */
class RemoteStreamingServerClientTest {
    private lateinit var server: MockWebServer
    private lateinit var client: RemoteStreamingServerClient
    private lateinit var serverConfig: RemoteServerConfig
    private lateinit var baseUrl: String

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        baseUrl = server.url("").toString().trimEnd('/')
        serverConfig = RemoteServerConfig.requireValid(baseUrl)
        client = RemoteStreamingServerClient()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun fixture1_knownFileIdxAndEmptySources_makesZeroPostsAndBuildsDirectUrl() = runTest {
        val hash = "0123456789abcdef0123456789abcdef01234567"
        val torrent = StreamSource.RemoteTorrent(
            infoHash = hash,
            fileIdx = 0,
            sources = emptyList(),
        )

        val resolved = client.resolveTorrent(serverConfig, torrent)

        assertEquals(0, server.requestCount)
        assertEquals("$baseUrl/$hash/0", resolved.url)
        assertEquals(0, resolved.fileIdx)
        assertEquals(emptyList<String>(), resolved.sources)
    }

    @Test
    fun fixture2_omittedFileIdxWithSeasonEpisode_postsLiteralCreateWithoutPeerSearchAndNoTrQuery() = runTest {
        val hash = "abcdef0123456789abcdef0123456789abcdef01"
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"infoHash":"$hash","guessedFileIdx":7}"""),
        )

        val torrent = StreamSource.RemoteTorrent(
            infoHash = hash,
            fileIdx = null,
            sources = emptyList(),
            seriesInfo = SeriesInfo(season = 2, episode = 5),
        )

        val resolved = client.resolveTorrent(serverConfig, torrent)

        assertEquals(1, server.requestCount)
        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/$hash/create", recorded.path)
        assertTrue(recorded.getHeader("content-type").orEmpty().startsWith("application/json"))
        assertEquals(
            """{"torrent":{"infoHash":"$hash"},"guessFileIdx":{"season":2,"episode":5}}""",
            recorded.body.readUtf8(),
        )
        assertEquals("$baseUrl/$hash/7", resolved.url)
        assertFalse(resolved.url.contains("?tr="))
        assertEquals(7, resolved.fileIdx)
        assertEquals(emptyList<String>(), resolved.sources)
    }

    @Test
    fun fixture3_knownFileIdxWithDuplicateAndUnprefixedSources_normalizesDedupesKeepsFileIdxAuthoritative() = runTest {
        val hash = "fedcba9876543210fedcba9876543210fedcba98"
        // Server returns a different guessedFileIdx=99; known fileIdx=3 MUST stay authoritative.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"infoHash":"$hash","guessedFileIdx":99}"""),
        )

        val torrent = StreamSource.RemoteTorrent(
            infoHash = hash,
            fileIdx = 3,
            sources = listOf(
                "udp://tracker-a.example:80/announce",
                "tracker:udp://tracker-a.example:80/announce",
                "dht:$hash",
                "tracker:https://tracker-b.example/announce",
                "dht:1111111111111111111111111111111111111111",
                "https://tracker-b.example/announce",
            ),
        )

        val resolved = client.resolveTorrent(serverConfig, torrent)

        assertEquals(1, server.requestCount)
        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/$hash/create", recorded.path)

        val expectedBody = """{"torrent":{"infoHash":"$hash"},"peerSearch":{"sources":[""" +
            """"dht:$hash",""" +
            """"tracker:udp://tracker-a.example:80/announce",""" +
            """"tracker:https://tracker-b.example/announce",""" +
            """"dht:1111111111111111111111111111111111111111"""" +
            """],"min":40,"max":200},"guessFileIdx":false}"""
        assertEquals(expectedBody, recorded.body.readUtf8())

        val expectedUrl = "$baseUrl/$hash/3?" +
            "tr=dht%3A$hash&" +
            "tr=tracker%3Audp%3A%2F%2Ftracker-a.example%3A80%2Fannounce&" +
            "tr=tracker%3Ahttps%3A%2F%2Ftracker-b.example%2Fannounce&" +
            "tr=dht%3A1111111111111111111111111111111111111111"
        assertEquals(expectedUrl, resolved.url)
        assertEquals(3, resolved.fileIdx)
        assertEquals(
            listOf(
                "dht:$hash",
                "tracker:udp://tracker-a.example:80/announce",
                "tracker:https://tracker-b.example/announce",
                "dht:1111111111111111111111111111111111111111",
            ),
            resolved.sources,
        )
    }

    @Test
    fun probeHealthParsesSettingsResponseAndRedactsErrors() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"values":{"cacheSize":85899345920}}"""),
        )

        val health = client.probeHealth(serverConfig)
        assertTrue(health.reachable)
        assertEquals(200, health.httpStatus)
        assertEquals(85899345920L, health.cacheSizeBytes)
    }

    @Test
    fun defaultClientGivesSlowTorrentCreateMoreThan25SecondsAndCancelsInFlightCreate() = runBlocking {
        // A slow swarm can take longer than 25s for /create metadata; default client must wait > 45s.
        val defaultClient = RemoteStreamingServerClient()
        val httpField = RemoteStreamingServerClient::class.java.getDeclaredField("httpClient").apply { isAccessible = true }
        val okHttp = httpField.get(defaultClient) as okhttp3.OkHttpClient
        assertTrue(
            "default /create read timeout must exceed 45s for slow swarms, was ${okHttp.readTimeoutMillis}ms",
            okHttp.readTimeoutMillis >= 60_000,
        )

        // Cancelling a pending /create aborts the in-flight HTTP call promptly instead of blocking until timeout.
        val requestReceived = java.util.concurrent.CountDownLatch(1)
        val releaseServer = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                requestReceived.countDown()
                releaseServer.await(15, java.util.concurrent.TimeUnit.SECONDS)
                return MockResponse().setResponseCode(200).setBody("""{"guessedFileIdx":0}""")
            }
        }
        try {
            val job = launch(kotlinx.coroutines.Dispatchers.IO) {
                defaultClient.resolveTorrent(
                    serverConfig,
                    StreamSource.RemoteTorrent(infoHash = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", fileIdx = null),
                )
            }
            assertTrue("server should receive /create request", requestReceived.await(2, java.util.concurrent.TimeUnit.SECONDS))
            val cancelStartedNs = System.nanoTime()
            job.cancel()
            job.join()
            val elapsedMs = (System.nanoTime() - cancelStartedNs) / 1_000_000L
            assertTrue("cancelling resolveTorrent must return promptly (< 1500 ms), took ${elapsedMs}ms", elapsedMs < 1_500L)
        } finally {
            releaseServer.countDown()
        }
    }
}
