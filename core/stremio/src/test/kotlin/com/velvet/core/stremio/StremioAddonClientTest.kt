package com.velvet.core.stremio

import com.velvet.core.model.AddonDescriptor
import com.velvet.core.model.AddonManifest
import com.velvet.core.model.ManifestCatalog
import com.velvet.core.model.ManifestCatalogExtra
import com.velvet.core.model.ManifestResource
import com.velvet.core.model.MetaItem
import com.velvet.core.model.SeriesInfo
import com.velvet.core.model.StreamSource
import com.velvet.core.model.SubtitleFormat
import com.velvet.core.model.SubtitleParseResult
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class StremioAddonClientTest {
    private lateinit var fastServer: MockWebServer
    private lateinit var slowServer: MockWebServer
    private lateinit var failingServer: MockWebServer
    private lateinit var client: StremioAddonClient

    @Before
    fun setUp() {
        fastServer = MockWebServer().apply { start() }
        slowServer = MockWebServer().apply { start() }
        failingServer = MockWebServer().apply { start() }
        client = StremioAddonClient()
    }

    @After
    fun tearDown() {
        fastServer.shutdown()
        slowServer.shutdown()
        failingServer.shutdown()
    }

    @Test
    fun parseSeriesInfoFromVideoId_handlesImdbTmdbAndAnimeKitsuIdsCorrectly() {
        assertEquals(SeriesInfo(season = 2, episode = 5), client.parseSeriesInfoFromVideoId("tt1234567:2:5"))
        assertEquals(SeriesInfo(season = 1, episode = 4), client.parseSeriesInfoFromVideoId("tmdb:99999:1:4"))
        assertEquals(SeriesInfo(season = null, episode = 7), client.parseSeriesInfoFromVideoId("kitsu:12345:7"))
        assertEquals(SeriesInfo(season = null, episode = 12), client.parseSeriesInfoFromVideoId("mal:888:12"))
        assertNull(client.parseSeriesInfoFromVideoId("kitsu:12345"))
        assertNull(client.parseSeriesInfoFromVideoId("tt1234567"))
    }

    @Test
    fun fetchManifest_parsesShortAndFullResourcesAndCatalogs() = runTest {
        fastServer.enqueue(
            MockResponse().setBody(
                """
                {
                  "id": "org.velvet.test.addon",
                  "version": "1.2.3",
                  "name": "Test Addon",
                  "types": ["movie", "series"],
                  "idPrefixes": ["tt"],
                  "resources": [
                    "catalog",
                    { "name": "meta", "types": ["movie"], "idPrefixes": ["tt"] },
                    { "name": "stream", "types": ["movie", "series"] },
                    "subtitles"
                  ],
                  "catalogs": [
                    {
                      "type": "movie",
                      "id": "top",
                      "name": "Top Movies",
                      "extra": [
                        { "name": "search", "isRequired": false },
                        { "name": "genre", "options": ["Action", "Sci-Fi"] }
                      ]
                    }
                  ]
                }
                """.trimIndent(),
            ),
        )

        val manifest = client.fetchManifest(fastServer.url("/manifest.json").toString())
        assertEquals("org.velvet.test.addon", manifest.id)
        assertTrue(manifest.supportsResource("meta", "movie", "tt12345"))
        assertFalse(manifest.supportsResource("meta", "series", "tt12345"))
        assertTrue(manifest.supportsResource("stream", "series", "tt12345:1:1"))
        assertTrue(manifest.catalogs.single().supportsSearch())
    }

    @Test
    fun fetchStreamsParallel_honorsBehaviorHintsPerAddonTimeoutsAndAllowlistedErrorCodes() = runTest {
        val syntheticInfoHash = java.security.MessageDigest.getInstance("SHA-256")
            .digest("velvet-test-remote-torrent-fixture".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(40)
        fastServer.enqueue(
            MockResponse().setBody(
                """
                {
                  "streams": [
                    {
                      "name": "Direct 4K",
                      "title": "HDR10+ Direct",
                      "url": "https://cdn.example.invalid/video.mkv",
                      "behaviorHints": {
                        "notWebReady": true,
                        "bingeGroup": "group-hdr-4k",
                        "proxyHeaders": {
                          "request": {
                            "Authorization": "Bearer secret-stream-header",
                            "Referer": "https://ref.example.invalid/"
                          }
                        }
                      },
                      "subtitles": [
                        {
                          "id": "inline_en",
                          "lang": "eng",
                          "url": "https://cdn.example.invalid/sub.vtt"
                        }
                      ]
                    },
                    {
                      "name": "Remote Torrent",
                      "infoHash": "$syntheticInfoHash",
                      "fileIdx": 2,
                      "sources": ["tracker:udp://tracker.example.invalid:80"],
                      "behaviorHints": {
                        "bingeGroup": "group-remote-torrent"
                      }
                    }
                  ]
                }
                """.trimIndent(),
            ),
        )
        slowServer.enqueue(
            MockResponse()
                .setBody("""{"streams":[]}""")
                .setBodyDelay(2_000L, TimeUnit.MILLISECONDS),
        )
        failingServer.enqueue(MockResponse().setResponseCode(503).setBody("private-upstream-error-text"))

        val addons = listOf(
            streamAddon("fast.addon", fastServer.url("/manifest.json").toString()),
            streamAddon("slow.addon", slowServer.url("/manifest.json").toString()),
            streamAddon("fail.addon", failingServer.url("/manifest.json").toString()),
        )

        val result = client.fetchStreamsParallel(
            addons = addons,
            type = "series",
            id = "tt1234567:2:5",
            perAddonTimeoutMs = 300L,
        )

        assertEquals(2, result.items.size)
        assertEquals(2, result.failures.size)
        assertTrue(result.failures.any { it.addonId == "slow.addon" && it.timedOut && it.errorCode == "timeout" })
        assertTrue(result.failures.any { it.addonId == "fail.addon" && !it.timedOut && it.errorCode == "http_503" })
        assertTrue(result.failures.none { it.errorCode.contains("private-upstream") })

        val direct = result.items[0]
        val directSrc = direct.source as StreamSource.DirectHttp
        assertTrue(directSrc.notWebReady)
        assertEquals("group-hdr-4k", directSrc.bingeGroup)
        assertEquals("Bearer secret-stream-header", directSrc.requestHeaders["Authorization"])
        assertFalse(direct.toString().contains("secret-stream-header"))
        assertEquals(SubtitleFormat.WEBVTT, direct.subtitles.single().format)

        val remote = result.items[1]
        val remoteSrc = remote.source as StreamSource.RemoteTorrent
        assertEquals(2, remoteSrc.fileIdx)
        assertEquals(2, remoteSrc.seriesInfo?.season)
        assertEquals(5, remoteSrc.seriesInfo?.episode)
        assertEquals("group-remote-torrent", remoteSrc.bingeGroup)
    }

    @Test
    fun fetchSubtitlesAndCatalogSearchAndMetaWorkInParallel() = runTest {
        fastServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path!!.startsWith("/subtitles/") -> MockResponse().setBody(
                    """
                    {
                      "subtitles": [
                        { "id": "s1", "lang": "eng", "url": "${fastServer.url("/files/en.srt")}" },
                        { "id": "s2", "lang": "pol", "url": "${fastServer.url("/files/pl.bin")}" }
                      ]
                    }
                    """.trimIndent(),
                )
                request.path == "/files/en.srt" -> MockResponse().setBody(
                    "1\n00:00:02,000 --> 00:00:05,000\nHello world\n",
                )
                request.path == "/files/pl.bin" -> MockResponse().setBody("BAD\u0000DATA")
                request.path!!.startsWith("/catalog/movie/top/search=") -> MockResponse().setBody(
                    """
                    {
                      "metas": [
                        { "id": "tt0001", "type": "movie", "name": "Orbit", "imdbRating": 8.1 }
                      ]
                    }
                    """.trimIndent(),
                )
                request.path == "/meta/movie/tt0001.json" -> MockResponse().setBody(
                    """
                    {
                      "meta": {
                        "id": "tt0001",
                        "type": "movie",
                        "name": "Orbit",
                        "cast": ["Actor A", "Actor B"],
                        "videos": []
                      }
                    }
                    """.trimIndent(),
                )
                else -> MockResponse().setResponseCode(404)
            }
        }

        val addon = AddonDescriptor(
            transportUrl = fastServer.url("/manifest.json").toString(),
            manifest = AddonManifest(
                id = "all.in.one",
                version = "1.0.0",
                name = "All",
                types = listOf("movie"),
                resources = listOf(ManifestResource("catalog"), ManifestResource("meta"), ManifestResource("subtitles")),
                catalogs = listOf(
                    ManifestCatalog(
                        type = "movie",
                        id = "top",
                        extra = listOf(ManifestCatalogExtra("search")),
                    ),
                ),
            ),
        )

        val subs = client.fetchSubtitlesParallel(listOf(addon), "movie", "tt0001")
        assertEquals(2, subs.items.size)
        val parsedSrt = client.fetchAndParseSubtitle(subs.items[0])
        assertTrue(parsedSrt is SubtitleParseResult.Supported)
        assertEquals("Hello world", (parsedSrt as SubtitleParseResult.Supported).track.cuesAt(3_000L).single().text)

        val parsedUnsupported = client.fetchAndParseSubtitle(subs.items[1])
        assertTrue(parsedUnsupported is SubtitleParseResult.UnsupportedGraceful)

        val search = client.searchCatalogsParallel(listOf(addon), "Orbit")
        assertEquals(1, search.items.size)
        assertEquals("tt0001", search.items.single().id)

        val meta = client.fetchMetaParallel(listOf(addon), "movie", "tt0001")
        assertNotNull(meta)
        assertEquals(listOf("Actor A", "Actor B"), meta!!.cast)
    }

    @Test
    fun metaCastFallsBackToCastLinksWhenTheCastListIsMissing() = kotlinx.coroutines.runBlocking {
        fastServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/meta/series/tt0002.json" -> MockResponse().setBody(
                    """
                    {
                      "meta": {
                        "id": "tt0002", "type": "series", "name": "Fixture",
                        "links": [
                          { "name": "Drama", "category": "Genres", "url": "stremio:///search?search=Drama" },
                          { "name": "Wren Ashby", "category": "Cast", "url": "stremio:///search?search=Wren" },
                          { "name": "Noor Kovan", "category": "cast", "url": "stremio:///search?search=Noor" },
                          { "name": "Dario Marlowe", "category": "Directors", "url": "stremio:///search?search=Dario" }
                        ]
                      }
                    }
                    """.trimIndent(),
                )
                else -> MockResponse().setResponseCode(404)
            }
        }
        val addon = AddonDescriptor(
            transportUrl = fastServer.url("/manifest.json").toString(),
            manifest = AddonManifest(id = "meta.only", version = "1.0.0", name = "Meta", types = listOf("series"), resources = listOf(ManifestResource("meta"))),
        )
        val meta = client.fetchMetaParallel(listOf(addon), "series", "tt0002")
        assertEquals(listOf("Wren Ashby", "Noor Kovan"), meta!!.cast)
    }

    @Test
    fun metaAndCatalogFallBackToUnambiguousSingleCountryWhenLanguageMissing() = kotlinx.coroutines.runBlocking {
        fastServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/meta/series/tt9999051.json" -> MockResponse().setBody(
                    """{"meta":{"id":"tt9999051","type":"series","name":"Fixture Anime","country":"Japan"}}""",
                )
                "/meta/movie/tt9999052.json" -> MockResponse().setBody(
                    """{"meta":{"id":"tt9999052","type":"movie","name":"Fixture CoProd","country":"Japan, USA"}}""",
                )
                "/meta/movie/tt9999053.json" -> MockResponse().setBody(
                    """{"meta":{"id":"tt9999053","type":"movie","name":"Fixture Explicit","language":"English","country":"Japan"}}""",
                )
                "/meta/series/tt9999054.json" -> MockResponse().setBody(
                    """{"meta":{"id":"tt9999054","type":"series","name":"Fixture Bilingual","country":"Canada"}}""",
                )
                "/meta/movie/tt9999055.json" -> MockResponse().setBody(
                    """{"meta":{"id":"tt9999055","type":"movie","name":"Fixture Split Fields","country":"Japan","countries":["Japan","USA"]}}""",
                )
                "/meta/movie/tt9999056.json" -> MockResponse().setBody(
                    """{"meta":{"id":"tt9999056","type":"movie","name":"Fixture Agreeing Fields","country":"Japan","countries":["Japan"]}}""",
                )
                "/meta/series/tt9999057.json" -> MockResponse().setBody(
                    """{"meta":{"id":"tt9999057","type":"series","name":"Fixture Placeholder","country":"N/A"}}""",
                )
                "/meta/series/tt9999058.json" -> MockResponse().setBody(
                    """{"meta":{"id":"tt9999058","type":"series","name":"Fixture Placeholder Plus Country","country":"N/A","countries":["Japan"]}}""",
                )
                "/catalog/series/top.json" -> MockResponse().setBody(
                    """{"metas":[{"id":"tt9999051","type":"series","name":"Fixture Anime","country":"Japan"}]}""",
                )
                else -> MockResponse().setResponseCode(404)
            }
        }
        val addon = AddonDescriptor(
            transportUrl = fastServer.url("/manifest.json").toString(),
            manifest = AddonManifest(
                id = "meta.country",
                version = "1.0.0",
                name = "Meta",
                types = listOf("movie", "series"),
                resources = listOf(ManifestResource("meta"), ManifestResource("catalog")),
            ),
        )
        val animeMeta = client.fetchMeta(addon, "series", "tt9999051")
        assertNull("country-only meta leaves explicit originalLanguage null", animeMeta?.originalLanguage)
        assertEquals("ja", animeMeta?.countryLanguage)
        assertTrue(animeMeta?.countryMetadataPresent == true)
        assertEquals("ja", animeMeta?.effectiveOriginalLanguage)
        val coProdMeta = client.fetchMeta(addon, "movie", "tt9999052")
        assertNull("multi-country co-production stays null", coProdMeta?.effectiveOriginalLanguage)
        assertTrue("co-production meta records countryMetadataPresent=true", coProdMeta?.countryMetadataPresent == true)
        val explicitMeta = client.fetchMeta(addon, "movie", "tt9999053")
        assertEquals("explicit language beats country fallback", "en", explicitMeta?.originalLanguage)
        assertEquals("ja", explicitMeta?.countryLanguage)
        assertEquals("en", explicitMeta?.effectiveOriginalLanguage)
        assertNull("multilingual country stays null", client.fetchMeta(addon, "series", "tt9999054")?.effectiveOriginalLanguage)
        assertNull("country plus disagreeing countries list stays null", client.fetchMeta(addon, "movie", "tt9999055")?.effectiveOriginalLanguage)
        assertEquals("country plus agreeing countries list resolves", "ja", client.fetchMeta(addon, "movie", "tt9999056")?.countryLanguage)
        val placeholderMeta = client.fetchMeta(addon, "series", "tt9999057")
        assertNull("N/A placeholder has no countryLanguage", placeholderMeta?.countryLanguage)
        assertTrue("N/A placeholder must record countryMetadataPresent=false", placeholderMeta?.countryMetadataPresent == false)
        val placeholderPlusCountry = client.fetchMeta(addon, "series", "tt9999058")
        assertEquals("N/A in country plus Japan in countries must resolve to ja", "ja", placeholderPlusCountry?.countryLanguage)
        assertTrue(placeholderPlusCountry?.countryMetadataPresent == true)
        val catalogPreview = client.fetchCatalog(addon, "series", "top").single()
        assertNull(catalogPreview.originalLanguage)
        assertEquals("ja", catalogPreview.countryLanguage)
        assertEquals("ja", catalogPreview.effectiveOriginalLanguage)
    }

    @Test
    fun fetchMetaParallelMergesAlreadyCompletedLowerPriorityLanguageEvidence() = kotlinx.coroutines.runBlocking {
        // Higher-priority addon (slower) returns only country="Japan"; lower-priority addon (faster, already
        // completed) returns explicit language="French". Preferred display fields stay from addon 1 while
        // explicit French outranks the country fallback.
        val primary = MockWebServer().apply { start() }
        val secondary = MockWebServer().apply { start() }
        try {
            primary.enqueue(
                MockResponse()
                    .setBodyDelay(250L, TimeUnit.MILLISECONDS)
                    .setBody("""{"meta":{"id":"tt9999051","type":"movie","name":"Primary Display","country":"Japan"}}"""),
            )
            secondary.enqueue(
                MockResponse()
                    .setBody("""{"meta":{"id":"tt9999051","type":"movie","name":"Secondary Display","language":"French"}}"""),
            )
            val primaryAddon = AddonDescriptor(
                transportUrl = primary.url("/manifest.json").toString(),
                manifest = AddonManifest(id = "meta.primary", version = "1.0.0", name = "Primary", types = listOf("movie"), resources = listOf(ManifestResource("meta"))),
            )
            val secondaryAddon = AddonDescriptor(
                transportUrl = secondary.url("/manifest.json").toString(),
                manifest = AddonManifest(id = "meta.secondary", version = "1.0.0", name = "Secondary", types = listOf("movie"), resources = listOf(ManifestResource("meta"))),
            )
            val merged = client.fetchMetaParallel(listOf(primaryAddon, secondaryAddon), "movie", "tt9999051")
            assertNotNull(merged)
            assertEquals("Primary Display", merged!!.name)
            assertEquals("fr", merged.originalLanguage)
            assertEquals("fr", merged.effectiveOriginalLanguage)

            // Same sequence when secondary already returned an ambiguous co-production ("Japan, USA") -> clears ja.
            primary.enqueue(
                MockResponse()
                    .setBodyDelay(250L, TimeUnit.MILLISECONDS)
                    .setBody("""{"meta":{"id":"tt9999052","type":"movie","name":"Primary CoProd","country":"Japan"}}"""),
            )
            secondary.enqueue(
                MockResponse()
                    .setBody("""{"meta":{"id":"tt9999052","type":"movie","name":"Secondary CoProd","country":"Japan, USA"}}"""),
            )
            val mergedCoProd = client.fetchMetaParallel(listOf(primaryAddon, secondaryAddon), "movie", "tt9999052")
            assertNotNull(mergedCoProd)
            assertEquals("Primary CoProd", mergedCoProd!!.name)
            assertNull(mergedCoProd.originalLanguage)
            assertTrue(mergedCoProd.countryMetadataPresent)
            assertNull(mergedCoProd.countryLanguage)

            // A lower-priority addon returning a DIFFERENT title ID must NOT pollute the preferred title's language.
            primary.enqueue(
                MockResponse()
                    .setBodyDelay(250L, TimeUnit.MILLISECONDS)
                    .setBody("""{"meta":{"id":"fixture-a","type":"movie","name":"Fixture A","country":"Japan"}}"""),
            )
            secondary.enqueue(
                MockResponse()
                    .setBody("""{"meta":{"id":"fixture-b","type":"movie","name":"Fixture B","language":"French"}}"""),
            )
            val mismatched = client.fetchMetaParallel(listOf(primaryAddon, secondaryAddon), "movie", "fixture-a")
            assertNotNull(mismatched)
            assertEquals("fixture-a", mismatched!!.id)
            assertNull("mismatched lower-priority id must not inject explicit language", mismatched.originalLanguage)
            assertEquals("ja", mismatched.countryLanguage)

            // Same addon-local ID with DIFFERENT normalized media type (movie vs series) must NOT merge.
            primary.enqueue(
                MockResponse()
                    .setBodyDelay(250L, TimeUnit.MILLISECONDS)
                    .setBody("""{"meta":{"id":"fixture-c","type":"movie","name":"Fixture Movie","country":"Japan"}}"""),
            )
            secondary.enqueue(
                MockResponse()
                    .setBody("""{"meta":{"id":"fixture-c","type":"series","name":"Fixture Series","language":"French"}}"""),
            )
            val mismatchedType = client.fetchMetaParallel(listOf(primaryAddon, secondaryAddon), "movie", "fixture-c")
            assertNotNull(mismatchedType)
            assertNull("series response must not inject explicit language into movie with same id", mismatchedType!!.originalLanguage)
            assertEquals("ja", mismatchedType.countryLanguage)

            // Mismatched PRIMARY addon response (wrong id or wrong normalized type) must be rejected so
            // a matching lower-priority addon supplies the requested title and its original language.
            primary.enqueue(
                MockResponse()
                    .setBody("""{"meta":{"id":"fixture-b","type":"movie","name":"Wrong Primary","language":"English"}}"""),
            )
            secondary.enqueue(
                MockResponse()
                    .setBody("""{"meta":{"id":"fixture-a","type":"movie","name":"Matching Secondary","language":"Japanese"}}"""),
            )
            val rejectedPrimaryId = client.fetchMetaParallel(listOf(primaryAddon, secondaryAddon), "movie", "fixture-a")
            assertNotNull(rejectedPrimaryId)
            assertEquals("fixture-a", rejectedPrimaryId!!.id)
            assertEquals("Matching secondary must win over mismatched primary id", "ja", rejectedPrimaryId.originalLanguage)

            primary.enqueue(
                MockResponse()
                    .setBody("""{"meta":{"id":"fixture-e","type":"series","name":"Wrong Primary Type","language":"English"}}"""),
            )
            secondary.enqueue(
                MockResponse()
                    .setBody("""{"meta":{"id":"fixture-e","type":"movie","name":"Matching Movie","language":"Japanese"}}"""),
            )
            val rejectedPrimaryType = client.fetchMetaParallel(listOf(primaryAddon, secondaryAddon), "movie", "fixture-e")
            assertNotNull(rejectedPrimaryType)
            assertEquals("movie", rejectedPrimaryType!!.type)
            assertEquals("Matching secondary must win over mismatched primary type", "ja", rejectedPrimaryType.originalLanguage)

            // Same ID with show/series alias DOES merge.
            val seriesPrimaryAddon = AddonDescriptor(
                transportUrl = primary.url("/manifest.json").toString(),
                manifest = AddonManifest(id = "meta.series.primary", version = "1.0.0", name = "Series Primary", types = listOf("series"), resources = listOf(ManifestResource("meta"))),
            )
            val showSecondaryAddon = AddonDescriptor(
                transportUrl = secondary.url("/manifest.json").toString(),
                manifest = AddonManifest(id = "meta.show.secondary", version = "1.0.0", name = "Show Secondary", types = listOf("show"), resources = listOf(ManifestResource("meta"))),
            )
            primary.enqueue(
                MockResponse()
                    .setBodyDelay(250L, TimeUnit.MILLISECONDS)
                    .setBody("""{"meta":{"id":"fixture-d","type":"series","name":"Fixture Series","country":"Japan"}}"""),
            )
            secondary.enqueue(
                MockResponse()
                    .setBody("""{"meta":{"id":"fixture-d","type":"show","name":"Fixture Show","language":"French"}}"""),
            )
            val aliasedSeries = client.fetchMetaParallel(listOf(seriesPrimaryAddon, showSecondaryAddon), "series", "fixture-d")
            assertNotNull(aliasedSeries)
            assertEquals("Fixture Series", aliasedSeries!!.name)
            assertEquals("show/series alias must merge explicit language", "fr", aliasedSeries.originalLanguage)
        } finally {
            primary.shutdown(); secondary.shutdown()
        }
    }

    @Test
    fun fetchMetaParallelDeliversLateLowerPriorityLanguageWithoutDelayingPrimary() = kotlinx.coroutines.runBlocking {
        val primary = MockWebServer().apply { start() }
        val secondary = MockWebServer().apply { start() }
        try {
            val primaryAddon = AddonDescriptor(
                transportUrl = primary.url("/manifest.json").toString(),
                manifest = AddonManifest(id = "meta.primary", version = "1.0.0", name = "Primary", types = listOf("movie"), resources = listOf(ManifestResource("meta"))),
            )
            val secondaryAddon = AddonDescriptor(
                transportUrl = secondary.url("/manifest.json").toString(),
                manifest = AddonManifest(id = "meta.secondary", version = "1.0.0", name = "Secondary", types = listOf("movie"), resources = listOf(ManifestResource("meta"))),
            )

            // Primary answers fast with country="Japan"; secondary is delayed 600ms with explicit French.
            primary.enqueue(
                MockResponse()
                    .setBody("""{"meta":{"id":"tt9999051","type":"movie","name":"Primary Display","country":"Japan"}}"""),
            )
            secondary.enqueue(
                MockResponse()
                    .setBodyDelay(600L, TimeUnit.MILLISECONDS)
                    .setBody("""{"meta":{"id":"tt9999051","type":"movie","name":"Secondary Display","language":"French"}}"""),
            )
            val lateExplicit = CompletableDeferred<MetaItem>()
            val startNs = System.nanoTime()
            val initial = client.fetchMetaParallel(
                addons = listOf(primaryAddon, secondaryAddon),
                type = "movie",
                id = "tt9999051",
                lateScope = this,
                onLateMeta = { item, _ -> lateExplicit.complete(item) },
            )
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            assertNotNull(initial)
            assertEquals("Primary Display", initial!!.name)
            assertNull(initial.originalLanguage)
            assertEquals("ja", initial.countryLanguage)
            assertTrue("Primary hit must return promptly without waiting for 600ms secondary (took ${elapsedMs}ms)", elapsedMs < 400L)

            val updated = withTimeout(3_000L) { lateExplicit.await() }
            assertEquals("Primary Display", updated.name)
            assertEquals("Delayed lower-priority addon must deliver explicit fr via onLateMeta", "fr", updated.originalLanguage)

            // Same when delayed secondary reveals a mixed co-production ("Japan, USA") -> clears ja fallback.
            primary.enqueue(
                MockResponse()
                    .setBody("""{"meta":{"id":"tt9999052","type":"movie","name":"Primary CoProd","country":"Japan"}}"""),
            )
            secondary.enqueue(
                MockResponse()
                    .setBodyDelay(400L, TimeUnit.MILLISECONDS)
                    .setBody("""{"meta":{"id":"tt9999052","type":"movie","name":"Secondary CoProd","country":"Japan, USA"}}"""),
            )
            val lateCoProd = CompletableDeferred<MetaItem>()
            val initialCoProd = client.fetchMetaParallel(
                addons = listOf(primaryAddon, secondaryAddon),
                type = "movie",
                id = "tt9999052",
                lateScope = this,
                onLateMeta = { item, _ -> lateCoProd.complete(item) },
            )
            assertEquals("ja", initialCoProd?.countryLanguage)
            val updatedCoProd = withTimeout(3_000L) { lateCoProd.await() }
            assertNull(updatedCoProd.originalLanguage)
            assertTrue(updatedCoProd.countryMetadataPresent)
            assertNull("Delayed co-production must clear country fallback", updatedCoProd.countryLanguage)

            // If onLateMeta throws when persisting explicit language, onLateComplete must report allPersisted=false.
            primary.enqueue(
                MockResponse()
                    .setBody("""{"meta":{"id":"tt9999053","type":"movie","name":"Primary Fail","country":"Japan"}}"""),
            )
            secondary.enqueue(
                MockResponse()
                    .setBodyDelay(250L, TimeUnit.MILLISECONDS)
                    .setBody("""{"meta":{"id":"tt9999053","type":"movie","name":"Secondary Fail","language":"French"}}"""),
            )
            val allPersistedResult = CompletableDeferred<Boolean>()
            val initialFail = client.fetchMetaParallel(
                addons = listOf(primaryAddon, secondaryAddon),
                type = "movie",
                id = "tt9999053",
                lateScope = this,
                onLateMeta = { _, _ -> throw IllegalStateException("simulated persistence failure") },
                onLateComplete = { allPersistedResult.complete(it) },
            )
            assertEquals("ja", initialFail?.countryLanguage)
            assertFalse(
                "onLateComplete must report allPersisted=false when onLateMeta failed",
                withTimeout(3_000L) { allPersistedResult.await() },
            )

            // Secondary addon timeout must report allPersisted=false so retry eligibility is preserved,
            // whereas a definitive 404 reports allPersisted=true.
            primary.enqueue(
                MockResponse()
                    .setBody("""{"meta":{"id":"tt9999054","type":"movie","name":"Primary No Lang"}}"""),
            )
            secondary.enqueue(
                MockResponse()
                    .setHeadersDelay(600L, TimeUnit.MILLISECONDS)
                    .setBody("""{"meta":{"id":"tt9999054","type":"movie","name":"Secondary Late","language":"Japanese"}}"""),
            )
            val timeoutComplete = CompletableDeferred<Boolean>()
            val timeoutHit = client.fetchMetaParallel(
                addons = listOf(primaryAddon, secondaryAddon),
                type = "movie",
                id = "tt9999054",
                perAddonTimeoutMs = 200L,
                lateScope = this,
                onLateMeta = { _, _ -> },
                onLateComplete = { timeoutComplete.complete(it) },
            )
            assertNotNull(timeoutHit)
            assertFalse(
                "Secondary timeout must report completedCleanly=false so cache stays retryable",
                withTimeout(3_000L) { timeoutComplete.await() },
            )

            primary.enqueue(
                MockResponse()
                    .setBody("""{"meta":{"id":"tt9999055","type":"movie","name":"Primary 404 Check"}}"""),
            )
            secondary.enqueue(
                MockResponse()
                    .setHeadersDelay(120L, TimeUnit.MILLISECONDS)
                    .setResponseCode(404),
            )
            val notFoundComplete = CompletableDeferred<Boolean>()
            client.fetchMetaParallel(
                addons = listOf(primaryAddon, secondaryAddon),
                type = "movie",
                id = "tt9999055",
                perAddonTimeoutMs = 1_000L,
                lateScope = this,
                onLateMeta = { _, _ -> },
                onLateComplete = { notFoundComplete.complete(it) },
            )
            assertTrue(
                "Definitive 404 from secondary addon must report completedCleanly=true",
                withTimeout(3_000L) { notFoundComplete.await() },
            )

            // Both 200 {} and zero-byte 200 "" from secondary addon are Absent (not transient failures)
            // and must report completedCleanly=true so Room does not repeat lookups on restart.
            for ((caseId, body) in listOf("tt9999056" to "{}", "tt9999057" to "")) {
                primary.enqueue(
                    MockResponse()
                        .setBody("""{"meta":{"id":"$caseId","type":"movie","name":"Primary Empty Check"}}"""),
                )
                secondary.enqueue(
                    MockResponse()
                        .setHeadersDelay(120L, TimeUnit.MILLISECONDS)
                        .setBody(body),
                )
                val emptyComplete = CompletableDeferred<Boolean>()
                client.fetchMetaParallel(
                    addons = listOf(primaryAddon, secondaryAddon),
                    type = "movie",
                    id = caseId,
                    perAddonTimeoutMs = 1_000L,
                    lateScope = this,
                    onLateMeta = { _, _ -> },
                    onLateComplete = { emptyComplete.complete(it) },
                )
                assertTrue(
                    "HTTP 200 with body='$body' from secondary addon must report completedCleanly=true",
                    withTimeout(3_000L) { emptyComplete.await() },
                )
            }
        } finally {
            primary.shutdown(); secondary.shutdown()
        }
    }

    @Test
    fun parseSubtitleUsesDeclaredFormatAndMimeTypeForExtensionlessUrls() = kotlinx.coroutines.runBlocking {
        fastServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/subtitles/movie/tt0009.json" -> MockResponse().setBody(
                    """
                    {
                      "subtitles": [
                        { "id": "vtt-fmt", "lang": "eng", "url": "https://subs.invalid/dl/1", "format": "webvtt" },
                        { "id": "vtt-mime", "lang": "pol", "url": "https://subs.invalid/dl/2", "mimeType": "text/vtt; charset=utf-8" },
                        { "id": "ass-fmt", "lang": "jpn", "url": "https://subs.invalid/dl/3", "format": "ass" },
                        { "id": "unknown", "lang": "eng", "url": "https://subs.invalid/dl/4" }
                      ]
                    }
                    """.trimIndent(),
                )
                else -> MockResponse().setResponseCode(404)
            }
        }
        val addon = subtitleAddon("subs.declared", fastServer.url("/manifest.json").toString())
        val subs = client.fetchSubtitles(addon, "movie", "tt0009")
        assertEquals(4, subs.size)
        assertEquals(com.velvet.core.model.SubtitleFormat.WEBVTT, subs[0].format)
        assertEquals(com.velvet.core.model.SubtitleFormat.WEBVTT, subs[1].format)
        assertEquals(com.velvet.core.model.SubtitleFormat.SSA_ASS, subs[2].format)
        assertEquals(com.velvet.core.model.SubtitleFormat.UNSUPPORTED, subs[3].format)
    }

    @Test
    fun fetchSubtitlesIncrementalEmitsFastAddonBeforeSlowAddonTimesOut() = kotlinx.coroutines.runBlocking {
        fastServer.enqueue(
            MockResponse().setBody(
                """{"subtitles":[{"id":"fast-1","lang":"eng","url":"https://fast.invalid/1.srt"}]}""",
            ),
        )
        slowServer.enqueue(
            MockResponse()
                .setBodyDelay(5_000, java.util.concurrent.TimeUnit.MILLISECONDS)
                .setBody("""{"subtitles":[{"id":"slow-1","lang":"pol","url":"https://slow.invalid/1.srt"}]}"""),
        )
        val fast = subtitleAddon("fast.subs", fastServer.url("/manifest.json").toString())
        val slow = subtitleAddon("slow.subs", slowServer.url("/manifest.json").toString())

        val collected = mutableListOf<com.velvet.core.model.ExternalSubtitle>()
        kotlinx.coroutines.withTimeoutOrNull(400L) {
            client.fetchSubtitlesIncremental(listOf(fast, slow), "movie", "tt0010", perAddonTimeoutMs = 5_000L)
                .collect { collected += it }
        }
        assertEquals(listOf("fast-1"), collected.map { it.id })
    }

    @Test
    fun searchCatalogsIncrementalEmitsFastAddonBeforeSlowAddonAnswers() = kotlinx.coroutines.runBlocking {
        fastServer.enqueue(MockResponse().setBody("""{"metas":[{"id":"tt0001","type":"movie","name":"Orbit"}]}"""))
        slowServer.enqueue(
            MockResponse()
                .setBodyDelay(5_000, TimeUnit.MILLISECONDS)
                .setBody("""{"metas":[{"id":"tt0002","type":"movie","name":"Orbit Two"}]}"""),
        )
        val fast = searchAddon("fast.search", fastServer.url("/manifest.json").toString())
        val slow = searchAddon("slow.search", slowServer.url("/manifest.json").toString())

        val collected = mutableListOf<List<String>>()
        kotlinx.coroutines.withTimeoutOrNull(1_000L) {
            client.searchCatalogsIncremental(listOf(slow, fast), "Orbit", perAddonTimeoutMs = 5_000L).collect { snapshot -> collected += snapshot.map { it.id } }
        }
        assertEquals(listOf(listOf("tt0001")), collected)
        assertEquals("/catalog/movie/top/search=Orbit.json", fastServer.takeRequest().path)
    }

    @Test
    fun searchCatalogsIncrementalEndsInInstalledOrderWhicheverCatalogAnswersFirst() = kotlinx.coroutines.runBlocking {
        for (firstIsSlow in listOf(true, false)) {
            val a = MockWebServer().apply { start() }
            val b = MockWebServer().apply { start() }
            try {
                a.enqueue(MockResponse().setBodyDelay(if (firstIsSlow) 300L else 0L, TimeUnit.MILLISECONDS)
                    .setBody("""{"metas":[{"id":"tt0001","type":"movie","name":"Heat A"},{"id":"tt0009","type":"movie","name":"Shared A"}]}"""))
                b.enqueue(MockResponse().setBodyDelay(if (firstIsSlow) 0L else 300L, TimeUnit.MILLISECONDS)
                    .setBody("""{"metas":[{"id":"tt0009","type":"movie","name":"Shared B"},{"id":"tt0002","type":"movie","name":"Heat B"}]}"""))
                val snapshots = client.searchCatalogsIncremental(
                    listOf(searchAddon("a.search", a.url("/manifest.json").toString()), searchAddon("b.search", b.url("/manifest.json").toString())),
                    "Heat",
                ).toList()
                assertEquals(2, snapshots.size)
                assertEquals(listOf("Heat A", "Shared A", "Heat B"), snapshots.last().map { it.name })
            } finally {
                a.shutdown(); b.shutdown()
            }
        }
    }

    @Test
    fun searchCatalogsMergesDuplicateTitleLanguageAndCountryEvidenceInBothOrders() = kotlinx.coroutines.runBlocking {
        for (firstIsSlow in listOf(true, false)) {
            val a = MockWebServer().apply { start() }
            val b = MockWebServer().apply { start() }
            try {
                // Addon A returns single-country Japan; Addon B returns co-production Japan, USA.
                // Also test tt9999052 where Addon A omits language and Addon B supplies explicit English.
                val bodyA = """{"metas":[{"id":"tt9999051","type":"movie","name":"Shared A","country":"Japan"},{"id":"tt9999052","type":"movie","name":"Bare A"}]}"""
                val bodyB = """{"metas":[{"id":"tt9999051","type":"movie","name":"Shared B","country":"Japan, USA"},{"id":"tt9999052","type":"movie","name":"Explicit B","language":"English"}]}"""
                a.enqueue(MockResponse().setBodyDelay(if (firstIsSlow) 200L else 0L, TimeUnit.MILLISECONDS).setBody(bodyA))
                b.enqueue(MockResponse().setBodyDelay(if (firstIsSlow) 0L else 200L, TimeUnit.MILLISECONDS).setBody(bodyB))
                val addons = listOf(
                    searchAddon("a.search", a.url("/manifest.json").toString()),
                    searchAddon("b.search", b.url("/manifest.json").toString()),
                )

                val snapshots = client.searchCatalogsIncremental(addons, "Shared").toList()
                assertEquals(2, snapshots.size)
                val finalById = snapshots.last().associateBy { it.id }
                assertEquals(setOf("tt9999051", "tt9999052"), finalById.keys)
                val shared = finalById.getValue("tt9999051")
                assertEquals("installed-order card name preserved", "Shared A", shared.name)
                assertTrue("merged card preserves countryMetadataPresent=true", shared.countryMetadataPresent)
                assertNull("co-production from second addon clears single-country ja guess (firstIsSlow=$firstIsSlow)", shared.countryLanguage)
                val explicit = finalById.getValue("tt9999052")
                assertEquals("Bare A", explicit.name)
                assertEquals("explicit language from second addon preserved", "en", explicit.originalLanguage)

                // Same guarantee for searchCatalogsParallel.
                a.enqueue(MockResponse().setBody(bodyA))
                b.enqueue(MockResponse().setBody(bodyB))
                val parallel = client.searchCatalogsParallel(addons, "Shared").items.associateBy { it.id }
                assertTrue(parallel.getValue("tt9999051").countryMetadataPresent)
                assertNull(parallel.getValue("tt9999051").countryLanguage)
                assertEquals("en", parallel.getValue("tt9999052").originalLanguage)
            } finally {
                a.shutdown(); b.shutdown()
            }
        }
    }

    private fun searchAddon(id: String, url: String) = AddonDescriptor(
        transportUrl = url,
        manifest = AddonManifest(
            id = id, version = "1.0.0", name = id, types = listOf("movie"),
            resources = listOf(ManifestResource("catalog")),
            catalogs = listOf(ManifestCatalog(type = "movie", id = "top", extra = listOf(ManifestCatalogExtra("search")))),
        ),
    )

    @Test
    fun parallelQueriesAskEachAddonInItsOwnSeriesOrShowWord() = runTest {
        fastServer.enqueue(
            MockResponse().setBody(
                """{"streams":[{"name":"Series Stream","url":"https://cdn.example/s1.mkv"}]}""",
            ),
        )
        slowServer.enqueue(
            MockResponse().setBody(
                """{"streams":[{"name":"Show Stream","url":"https://cdn.example/s2.mkv"}]}""",
            ),
        )
        val seriesAddon = AddonDescriptor(
            transportUrl = fastServer.url("/manifest.json").toString(),
            manifest = AddonManifest(
                id = "addon.series",
                version = "1.0.0",
                name = "Series Addon",
                types = listOf("series"),
                resources = listOf(ManifestResource("stream"), ManifestResource("meta"), ManifestResource("subtitles")),
            ),
        )
        val showAddon = AddonDescriptor(
            transportUrl = slowServer.url("/manifest.json").toString(),
            manifest = AddonManifest(
                id = "addon.show",
                version = "1.0.0",
                name = "Show Addon",
                types = listOf("show"),
                resources = listOf(ManifestResource("stream"), ManifestResource("meta"), ManifestResource("subtitles")),
            ),
        )

        val streams = client.fetchStreamsParallel(listOf(seriesAddon, showAddon), "series", "tt1234567:1:1")
        assertEquals(listOf("Series Stream", "Show Stream"), streams.items.map { it.name })
        assertEquals("/stream/series/tt1234567:1:1.json", fastServer.takeRequest().path)
        assertEquals("/stream/show/tt1234567:1:1.json", slowServer.takeRequest().path)

        slowServer.enqueue(
            MockResponse().setBody(
                """{"meta":{"id":"tt1234567","type":"show","name":"Show Meta"}}""",
            ),
        )
        val meta = client.fetchMetaParallel(listOf(showAddon), "series", "tt1234567")
        assertEquals("Show Meta", meta?.name)
        assertEquals("/meta/show/tt1234567.json", slowServer.takeRequest().path)

        fastServer.enqueue(
            MockResponse().setBody(
                """{"subtitles":[{"id":"sub-series","lang":"eng","url":"https://cdn.example/a.srt"}]}""",
            ),
        )
        slowServer.enqueue(
            MockResponse().setBody(
                """{"subtitles":[{"id":"sub-show","lang":"pol","url":"https://cdn.example/b.srt"}]}""",
            ),
        )
        val subs = client.fetchSubtitlesParallel(listOf(seriesAddon, showAddon), "series", "tt1234567:1:1")
        assertEquals(listOf("sub-series", "sub-show"), subs.items.map { it.id })
        assertEquals("/subtitles/series/tt1234567:1:1.json", fastServer.takeRequest().path)
        assertEquals("/subtitles/show/tt1234567:1:1.json", slowServer.takeRequest().path)
    }

    @Test
    fun fetchMetaParallel_returnsFirstHitInPriorityOrderAndCancelsHungLowerPriorityAddon() = kotlinx.coroutines.runBlocking {
        val releaseHung = java.util.concurrent.CountDownLatch(1)
        try {
            fastServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse()
                        .setBodyDelay(40, TimeUnit.MILLISECONDS)
                        .setBody("""{"meta":{"id":"tt5555555","type":"movie","name":"Priority Hit"}}""")
            }
            slowServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    releaseHung.await(10, TimeUnit.SECONDS)
                    return MockResponse().setBody("""{"meta":{"id":"tt5555555","type":"movie","name":"Hung Lower Priority"}}""")
                }
            }
            failingServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setResponseCode(404)
            }
            fun metaAddon(id: String, server: MockWebServer) = AddonDescriptor(
                transportUrl = server.url("/manifest.json").toString(),
                manifest = AddonManifest(id, "1.0.0", id, types = listOf("movie"), resources = listOf(ManifestResource("meta"))),
            )
            // Higher-priority failing addon (404) -> fast addon -> hung 8s addon: must return fast addon in <500ms.
            val startMs = System.nanoTime()
            val result = client.fetchMetaParallel(
                addons = listOf(metaAddon("fail", failingServer), metaAddon("fast", fastServer), metaAddon("hung", slowServer)),
                type = "movie",
                id = "tt5555555",
                perAddonTimeoutMs = 8_000L,
            )
            val elapsedMs = (System.nanoTime() - startMs) / 1_000_000L
            assertEquals("Priority Hit", result?.name)
            assertTrue("Expected fast cancel (<500ms), took ${elapsedMs}ms", elapsedMs < 500L)
        } finally {
            releaseHung.countDown()
        }
    }

    @Test
    fun fetchCatalogTracksPerCatalogLanguageSourcesSoSameCatalogReplacesAndDistinctCatalogsMerge() = kotlinx.coroutines.runBlocking {
        val catA = MockWebServer().apply { start() }
        val catB = MockWebServer().apply { start() }
        try {
            val addonA = AddonDescriptor(
                transportUrl = catA.url("/manifest.json").toString(),
                manifest = AddonManifest(
                    id = "catalog.alpha",
                    version = "1.0.0",
                    name = "Alpha",
                    types = listOf("movie"),
                    resources = listOf(ManifestResource("catalog")),
                    catalogs = listOf(
                        ManifestCatalog(
                            type = "movie",
                            id = "top",
                            name = "Top",
                            extra = listOf(ManifestCatalogExtra(name = "search")),
                        ),
                    ),
                ),
            )
            val addonB = AddonDescriptor(
                transportUrl = catB.url("/manifest.json").toString(),
                manifest = AddonManifest(
                    id = "catalog.beta",
                    version = "1.0.0",
                    name = "Beta",
                    types = listOf("movie"),
                    resources = listOf(ManifestResource("catalog")),
                    catalogs = listOf(
                        ManifestCatalog(
                            type = "movie",
                            id = "top",
                            name = "Top",
                            extra = listOf(ManifestCatalogExtra(name = "search")),
                        ),
                    ),
                ),
            )

            // Same catalog corrects "Japan, USA" -> "Japan" -> merged preview replaces superseded ambiguity with "ja".
            catA.enqueue(MockResponse().setBody("""{"metas":[{"id":"tt9999066","type":"movie","name":"Source Replace","country":"Japan, USA"}]}"""))
            catA.enqueue(MockResponse().setBody("""{"metas":[{"id":"tt9999066","type":"movie","name":"Source Replace","country":"Japan"}]}"""))
            val firstFromA = client.fetchCatalog(addonA, "movie", "top", mapOf("search" to "Source")).single()
            val secondFromA = client.fetchCatalog(addonA, "movie", "top", mapOf("search" to "Source")).single()
            assertEquals(1, firstFromA.languageSources.size)
            assertFalse("Source key must not leak raw transport URL", firstFromA.languageSources.keys.single().contains("http"))
            assertNull(firstFromA.countryLanguage)
            assertTrue(firstFromA.countryMetadataPresent)
            val corrected = firstFromA.mergeLanguageMetadata(secondFromA)
            assertEquals("Same catalog correcting Japan, USA -> Japan must resolve to ja", "ja", corrected.countryLanguage)
            assertTrue(corrected.countryMetadataPresent)

            // Distinct catalogs (Alpha=Japan, Beta=Japan, USA) keep both sources and resolve to ambiguous in either order.
            catB.enqueue(MockResponse().setBody("""{"metas":[{"id":"tt9999066","type":"movie","name":"Source Replace","country":"Japan, USA"}]}"""))
            val fromB = client.fetchCatalog(addonB, "movie", "top", mapOf("search" to "Source")).single()
            val ab = secondFromA.mergeLanguageMetadata(fromB)
            val ba = fromB.mergeLanguageMetadata(secondFromA)
            assertNull("Distinct catalogs disagreeing must stay ambiguous (A then B)", ab.countryLanguage)
            assertTrue(ab.countryMetadataPresent)
            assertNull("Distinct catalogs disagreeing must stay ambiguous (B then A)", ba.countryLanguage)
            assertTrue(ba.countryMetadataPresent)
        } finally {
            catA.shutdown(); catB.shutdown()
        }
    }

    private fun subtitleAddon(id: String, url: String) = AddonDescriptor(
        transportUrl = url,
        manifest = AddonManifest(
            id = id,
            version = "1.0.0",
            name = id,
            types = listOf("movie", "series"),
            resources = listOf(ManifestResource("subtitles")),
        ),
    )

    private fun streamAddon(id: String, url: String) = AddonDescriptor(
        transportUrl = url,
        manifest = AddonManifest(
            id = id,
            version = "1.0.0",
            name = id,
            types = listOf("movie", "series"),
            resources = listOf(ManifestResource("stream")),
        ),
    )

    private fun addonAt(server: MockWebServer, id: String, resource: String) = AddonDescriptor(
        transportUrl = server.url("/manifest.json").toString(),
        manifest = AddonManifest(id = id, version = "1.0.0", name = id, types = listOf("movie", "show"), resources = listOf(ManifestResource(resource))),
    )

    /** Answers with [body] only once [gate] opens. */
    private fun heldBack(gate: java.util.concurrent.CountDownLatch, body: String) = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            gate.await(5, TimeUnit.SECONDS)
            return MockResponse().setBody(body)
        }
    }

    @Test
    fun streamsAreEmittedAsAddonsAnswerInInstalledOrderAndEndWithOneCompleteBatch() = kotlinx.coroutines.runBlocking {
        val gate = java.util.concurrent.CountDownLatch(1)
        slowServer.dispatcher = heldBack(gate, """{"streams":[{"name":"Slow","url":"https://slow.invalid/a.mkv"}]}""")
        fastServer.enqueue(MockResponse().setBody("""{"streams":[{"name":"Fast","url":"https://fast.invalid/a.mkv"}]}"""))
        failingServer.enqueue(MockResponse().setResponseCode(503))
        val addons = listOf(addonAt(slowServer, "slow", "stream"), addonAt(fastServer, "fast", "stream"), addonAt(failingServer, "failing", "stream"))

        val batches = mutableListOf<AddonStreamBatch>()
        withTimeout(8_000L) {
            client.fetchStreamsIncremental(addons, "movie", "tt0000001").collect {
                batches += it
                gate.countDown()
            }
        }
        assertEquals(listOf(listOf("Fast"), listOf("Slow", "Fast")), batches.map { b -> b.result.items.map { it.name } }.distinct())
        assertEquals("only the last batch is complete", batches.indices.map { it == batches.lastIndex }, batches.map { it.complete })
        assertEquals(listOf(AddonFailure("failing", timedOut = false, errorCode = "http_503")), batches.last().result.failures)
    }

    @Test
    fun aStreamLookupWithNothingToFindStillCompletes() = kotlinx.coroutines.runBlocking {
        failingServer.enqueue(MockResponse().setResponseCode(503))
        assertEquals(listOf(true), client.fetchStreamsIncremental(listOf(addonAt(failingServer, "failing", "stream")), "movie", "tt1").toList().map { it.complete })
        assertEquals(listOf(true), client.fetchStreamsIncremental(emptyList(), "movie", "tt1").toList().map { it.complete })
    }

    @Test
    fun aSeriesIsAskedForInTheWordTheAddonDeclares() = kotlinx.coroutines.runBlocking {
        fastServer.enqueue(MockResponse().setBody("""{"streams":[{"name":"Fast","url":"https://fast.invalid/a.mkv"}]}"""))
        assertEquals(1, client.fetchStreamsIncremental(listOf(addonAt(fastServer, "fast", "stream")), "series", "tt1:1:1").toList().last().result.items.size)
        assertEquals("/stream/show/tt1:1:1.json", fastServer.takeRequest().path)
    }

    @Test
    fun aHungPreferredMetaAddonYieldsToAFastOneAndUpgradesItWhenItAnswers() = kotlinx.coroutines.runBlocking {
        val gate = java.util.concurrent.CountDownLatch(1)
        slowServer.dispatcher = heldBack(gate, """{"meta":{"id":"tt0000002","type":"movie","name":"Preferred"}}""")
        fastServer.enqueue(MockResponse().setBody("""{"meta":{"id":"tt0000002","type":"movie","name":"Fast","language":"French"}}"""))
        val late = CompletableDeferred<Pair<MetaItem, Boolean>>()
        val finished = CompletableDeferred<Boolean>()

        val first = withTimeout(4_000L) {
            client.fetchMetaParallel(
                listOf(addonAt(slowServer, "preferred", "meta"), addonAt(fastServer, "fast", "meta")), "movie", "tt0000002",
                priorityGraceMs = 100L,
                lateScope = this@runBlocking,
                onLateMeta = { item, replacesContent -> late.complete(item to replacesContent) },
                onLateComplete = { finished.complete(it) },
            )
        }
        assertEquals("Fast", first?.name)
        assertFalse(late.isCompleted)

        gate.countDown()
        val (item, replacesContent) = withTimeout(4_000L) { late.await() }
        assertEquals("Preferred", item.name)
        assertEquals("what the fast addon knew is kept", "fr", item.originalLanguage)
        assertTrue(replacesContent)
        assertTrue(withTimeout(4_000L) { finished.await() })
    }

    @Test
    fun aPreferredMetaAddonThatAnswersWithinTheGraceStillWins() = kotlinx.coroutines.runBlocking {
        slowServer.enqueue(MockResponse().setHeadersDelay(200, TimeUnit.MILLISECONDS).setBody("""{"meta":{"id":"tt0000003","type":"movie","name":"Preferred"}}"""))
        fastServer.enqueue(MockResponse().setBody("""{"meta":{"id":"tt0000003","type":"movie","name":"Fast"}}"""))
        val addons = listOf(addonAt(slowServer, "preferred", "meta"), addonAt(fastServer, "fast", "meta"))
        assertEquals("Preferred", client.fetchMetaParallel(addons, "movie", "tt0000003", priorityGraceMs = 5_000L)?.name)
    }

    @Test
    fun aBlockingDnsLookupCannotOutlastTheAddonTimeout() = kotlinx.coroutines.runBlocking {
        val gate = java.util.concurrent.CountDownLatch(1)
        val stuck = StremioAddonClient(
            okhttp3.OkHttpClient.Builder().dns(object : okhttp3.Dns {
                override fun lookup(hostname: String): List<java.net.InetAddress> {
                    gate.await(20, TimeUnit.SECONDS)
                    throw java.net.UnknownHostException(hostname)
                }
            }).build(),
        )
        try {
            val failure = withTimeout(4_000L) { runCatching { stuck.fetchManifest("http://stuck.invalid", timeoutMs = 200L) }.exceptionOrNull() }
            assertTrue("was $failure", failure is StremioAddonException && failure.timedOut && failure.errorCode == "timeout")
        } finally {
            gate.countDown()
        }
    }
}
