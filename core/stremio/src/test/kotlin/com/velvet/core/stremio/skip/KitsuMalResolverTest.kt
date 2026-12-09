package com.velvet.core.stremio.skip

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

class KitsuMalResolverTest {
    private val server = MockWebServer().apply { start() }
    private val http = OkHttpClient()

    @After
    fun tearDown() = server.shutdown()

    private fun fixture(name: String): String =
        requireNotNull(javaClass.getResource("/skip/$name")) { "missing fixture $name" }.readText()

    private fun base() = server.url("api/edge").toString().trimEnd('/')

    private fun assertFails(block: suspend () -> Unit) = runBlocking {
        try {
            block()
            fail("expected SkipSourceException")
        } catch (_: SkipSourceException) {
        }
    }

    @Test
    fun resolvesMalIdFromRecordedKitsuMappingAndCachesAcrossCalls() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody(fixture("kitsu-mapping-found.json")))
        val cache = InMemoryKitsuMalCache()
        val resolver = KitsuEdgeMalResolver(http = http, cache = cache, baseUrl = base())

        assertEquals(21L, resolver.resolveMalId(12L))
        val request = server.takeRequest()
        assertEquals("/api/edge/anime/12/mappings?filter%5BexternalSite%5D=myanimelist%2Fanime", request.path)
        assertEquals("application/vnd.api+json", request.getHeader("Accept"))

        // Second lookup and a fresh resolver sharing the same cache both hit cache with zero HTTP calls.
        assertEquals(21L, resolver.resolveMalId(12L))
        val secondResolver = KitsuEdgeMalResolver(http = http, cache = cache, baseUrl = base())
        assertEquals(21L, secondResolver.resolveMalId(12L))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun ignoresNonMyAnimeListAnimeSitesAndPicksMatchingEntry() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"data":[
                    {"id":"1","type":"mappings","attributes":{"externalSite":"anilist/anime","externalId":"999"}},
                    {"id":"2","type":"mappings","attributes":{"externalSite":"myanimelist/manga","externalId":"888"}},
                    {"id":"3","type":"mappings","attributes":{"externalSite":"myanimelist/anime","externalId":"not-a-number"}},
                    {"id":"4","type":"mappings","attributes":{"externalSite":"myanimelist/anime","externalId":"42"}}
                ]}""",
            ),
        )
        val resolver = KitsuEdgeMalResolver(http = http, baseUrl = base())
        assertEquals(42L, resolver.resolveMalId(77L))
    }

    @Test
    fun emptyAndNotFoundResponsesReturnNullAndNegativeCacheUntilTtlExpires() = runBlocking {
        var clock = 1_000L
        val cache = InMemoryKitsuMalCache()
        val resolver = KitsuEdgeMalResolver(
            http = http,
            cache = cache,
            baseUrl = base(),
            nowMs = { clock },
            negativeTtlMs = 60_000L,
        )

        server.enqueue(MockResponse().setResponseCode(200).setBody(fixture("kitsu-mapping-empty.json")))
        assertNull(resolver.resolveMalId(99L))
        assertNull(resolver.resolveMalId(99L))
        assertEquals(1, server.requestCount)

        // 404 is also a confirmed absence and cached for negativeTtlMs.
        server.enqueue(MockResponse().setResponseCode(404).setBody(fixture("kitsu-mapping-not-found.json")))
        assertNull(resolver.resolveMalId(999_999_999L))
        assertNull(resolver.resolveMalId(999_999_999L))
        assertEquals(2, server.requestCount)

        // Once the negative TTL expires, a new lookup hits Kitsu again and caches a newly added mapping.
        clock += 60_000L
        server.enqueue(MockResponse().setResponseCode(200).setBody(fixture("kitsu-mapping-found.json")))
        assertEquals(21L, resolver.resolveMalId(99L))
        assertEquals(3, server.requestCount)
    }

    @Test
    fun transientErrorsThrowSkipSourceExceptionAndAreNotCached() = runBlocking {
        val cache = InMemoryKitsuMalCache()
        val resolver = KitsuEdgeMalResolver(http = http, cache = cache, baseUrl = base())

        server.enqueue(MockResponse().setResponseCode(500))
        assertFails { resolver.resolveMalId(12L) }

        server.enqueue(MockResponse().setResponseCode(429))
        assertFails { resolver.resolveMalId(12L) }

        server.enqueue(MockResponse().setResponseCode(200).setBody("<html>bad</html>"))
        assertFails { resolver.resolveMalId(12L) }

        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"meta":{"count":0}}"""))
        assertFails { resolver.resolveMalId(12L) }

        // None of the transient errors cached a negative row, so the next try succeeds.
        server.enqueue(MockResponse().setResponseCode(200).setBody(fixture("kitsu-mapping-found.json")))
        assertEquals(21L, resolver.resolveMalId(12L))
        assertEquals(5, server.requestCount)
    }

    @Test
    fun malformedMalMappingEntryThrowsAndIsNotNegativeCached() = runBlocking {
        val cache = InMemoryKitsuMalCache()
        val resolver = KitsuEdgeMalResolver(http = http, cache = cache, baseUrl = base())

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"data":[{"id":"1","type":"mappings","attributes":{"externalSite":"myanimelist/anime","externalId":"not-a-number"}}]}""",
            ),
        )
        assertFails { resolver.resolveMalId(12L) }
        assertNull("malformed MAL entry must not write a negative cache row", cache.get(12L))

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"data":[{"id":"1","type":"mappings","attributes":{"externalSite":"myanimelist/anime","externalId":"0"}}]}""",
            ),
        )
        assertFails { resolver.resolveMalId(12L) }
        assertNull(cache.get(12L))

        // Subsequent clean response succeeds immediately without waiting for the 7-day negative TTL.
        server.enqueue(MockResponse().setResponseCode(200).setBody(fixture("kitsu-mapping-found.json")))
        assertEquals(21L, resolver.resolveMalId(12L))
        assertEquals(3, server.requestCount)
    }

    @Test
    fun concurrentLookupsForSameKitsuIdCoalesceIntoOneRequest() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBodyDelay(50, TimeUnit.MILLISECONDS)
                .setBody(fixture("kitsu-mapping-found.json")),
        )
        val resolver = KitsuEdgeMalResolver(http = http, baseUrl = base())
        val results = (1..4).map { async { resolver.resolveMalId(12L) } }.awaitAll()
        assertEquals(listOf(21L, 21L, 21L, 21L), results)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun invalidKitsuIdsMakeZeroRequests() = runBlocking {
        val resolver = KitsuEdgeMalResolver(http = http, baseUrl = base())
        assertNull(resolver.resolveMalId(0L))
        assertNull(resolver.resolveMalId(-5L))
        assertEquals(0, server.requestCount)
    }
}
