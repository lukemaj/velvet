package com.velvet.tv.app.data

import com.velvet.core.model.MdbListRatings
import com.velvet.core.model.TraktRating
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies [RealData] does not serve stale ratings indefinitely from its in-memory `metas` /
 * `previews` maps, and always delegates freshness to `client.meta` (whose 24 h TTL governs
 * Trakt and MDBList cache expiry).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RatingsFreshnessTest {

    @Test
    fun ratingsAlwaysDelegatesToMetaRepositoryInsteadOfServingStaleInMemoryCopies() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fixture = adapter(backgroundScope, dispatcher)
        var traktCalls = 0
        var mdbCalls = 0
        var currentTrakt = TraktRating(rating = 8.0, votes = 1000, fetchedAtMs = 1_000L)
        var currentMdb = MdbListRatings(rtCritics = 80, rtAudience = 75, imdb = 8.1, metacritic = 70, fetchedAtMs = 5_000L)

        fixture.traktRatingProvider = { _, _ ->
            traktCalls++
            currentTrakt
        }
        fixture.mdbListRatingsProvider = { _, _ ->
            mdbCalls++
            currentMdb
        }
        runCurrent()

        // Prime details (populates RealData's in-memory `metas` map) and fetch initial ratings.
        val titleId = "movie:tt9000001"
        val details = fixture.real.data.titles.details(titleId)
        assertNotNull("fixture must actually populate RealData.metas for $titleId", details)
        val first = fixture.real.data.titles.ratings(titleId)
        assertNotNull(first)
        assertEquals(
            listOf("Trakt 8.0", "Tomatometer 80%", "Popcornmeter 75%", "IMDb 8.1", "Metacritic 70"),
            first!!.chips(),
        )
        assertEquals("earliest original fetch timestamp must be propagated", 1_000L, first.fetchedAtMs)
        assertEquals(1, traktCalls)
        assertEquals(1, mdbCalls)

        // Simulate 24 h TTL expiry in client.meta returning updated Trakt and MDBList scores.
        currentTrakt = TraktRating(rating = 9.1, votes = 5000)
        currentMdb = MdbListRatings(rtCritics = 95, rtAudience = 92, imdb = 8.8, metacritic = 84)

        val refreshed = fixture.real.data.titles.ratings(titleId)
        assertNotNull(refreshed)
        assertEquals(
            "refreshed ratings from client.meta must replace cached in-memory copies",
            listOf("Trakt 9.1", "Tomatometer 95%", "Popcornmeter 92%", "IMDb 8.8", "Metacritic 84"),
            refreshed!!.chips(),
        )
        assertEquals("must call getTraktRating again rather than short-circuiting", 2, traktCalls)
        assertEquals("must call getMdbListRatings again rather than short-circuiting", 2, mdbCalls)
    }

    @Test
    fun playbackDoesNotWaitOnMdbListAndUsesAlreadyCachedOriginalLanguageOnly() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fixture = adapter(backgroundScope, dispatcher)
        var mdbCalls = 0
        val neverReturns = CompletableDeferred<MdbListRatings?>()
        fixture.mdbListRatingsProvider = { _, _ ->
            mdbCalls++
            neverReturns.await()
        }
        runCurrent()

        // Cold playback must complete immediately without calling or waiting on MDBList (0 ms delay).
        val titleId = "movie:tt9000001"
        val startVirtualMs = testScheduler.currentTime
        val cold = fixture.real.data.titles.playback(titleId, null, null)
        assertNotNull(cold)
        assertEquals("playback must not call MDBList", 0, mdbCalls)
        assertEquals("playback must not wait on an MDBList timeout", 0L, testScheduler.currentTime - startVirtualMs)
        assertNull(cold!!.title.originalLanguage)

        // Once Details / Home ratings lookup caches originalLanguage, playback reads it with zero extra MDBList calls.
        fixture.mdbListRatingsProvider = { _, _ ->
            mdbCalls++
            MdbListRatings(originalLanguage = "ja")
        }
        val enriched = fixture.real.data.titles.ratings(titleId)
        assertEquals("ja", enriched?.originalLanguage)
        assertEquals(1, mdbCalls)

        val warm = fixture.real.data.titles.playback(titleId, null, null)
        assertNotNull(warm)
        assertEquals("ja", warm!!.title.originalLanguage)
        assertEquals("warm playback must reuse cached language with zero extra MDBList calls", 1, mdbCalls)
    }

    @Test
    fun playbackPicksUpOriginalLanguageCachedWhileStreamsWereResolving() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fixture = adapter(backgroundScope, dispatcher)
        val titleId = "movie:tt9000001"
        val streamsGate = CompletableDeferred<Unit>()
        fixture.streamsGate = streamsGate
        fixture.mdbListRatingsProvider = { _, _ -> MdbListRatings(originalLanguage = "ja") }
        runCurrent()

        // User presses Play before Details finishes its MDBList language lookup.
        val playbackJob = async { fixture.real.data.titles.playback(titleId, null, null) }
        runCurrent()
        assertFalse("playback should be waiting on streams, not completed yet", playbackJob.isCompleted)
        assertNull("language is not cached yet before Details finishes", fixture.real.data.titles.cachedOriginalLanguage(titleId))

        // While streams are still resolving, Details finishes its ratings/language lookup.
        val rated = fixture.real.data.titles.ratings(titleId)
        assertEquals("ja", rated?.originalLanguage)
        assertEquals("ja", fixture.real.data.titles.cachedOriginalLanguage(titleId))

        // Streams finish: playback must read the latest cached original language after streams resolve.
        streamsGate.complete(Unit)
        val loaded = playbackJob.await()
        assertNotNull(loaded)
        assertEquals("ja", loaded!!.title.originalLanguage)
    }

    @Test
    fun observeOriginalLanguageEmitsLateLanguageWhenRatingsFinish() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fixture = adapter(backgroundScope, dispatcher)
        val titleId = "movie:tt9000001"
        fixture.mdbListRatingsProvider = { _, _ -> MdbListRatings(originalLanguage = "ja") }
        runCurrent()

        val observed = mutableListOf<com.velvet.feature.api.OriginalLanguage>()
        val job = async {
            fixture.real.data.titles.observeOriginalLanguage(titleId).collect { observed += it }
        }
        runCurrent()
        assertEquals(listOf<com.velvet.feature.api.OriginalLanguage>(com.velvet.feature.api.OriginalLanguage.Unknown), observed)

        fixture.real.data.titles.ratings(titleId)
        runCurrent()
        assertEquals(
            listOf(com.velvet.feature.api.OriginalLanguage.Unknown, com.velvet.feature.api.OriginalLanguage.Explicit("ja")),
            observed,
        )
        job.cancel()
    }

    @Test
    fun metaFetchPreservesOriginalLanguageAlreadyCachedFromCatalogPreview() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fixture = adapter(backgroundScope, dispatcher)
        val titleId = "movie:tt9000001"
        fixture.searchAnswer = listOf(
            com.velvet.core.model.MetaPreview(id = "tt9000001", type = "movie", name = "Fixture Preview", countryLanguage = "ja"),
        )
        runCurrent()

        // Search caches the preview with countryLanguage="ja".
        val searchJob = async { fixture.real.data.search.search("Fixture").collect { } }
        runCurrent()
        assertEquals("ja", fixture.real.data.titles.cachedOriginalLanguage(titleId))

        // Full meta response omits language/country -> details() and playback() must keep "ja" (marked inferred).
        val details = fixture.real.data.titles.details(titleId)
        assertEquals("ja", details?.title?.originalLanguage)
        assertEquals(true, details?.title?.originalLanguageInferred)
        assertEquals("ja", fixture.real.data.titles.cachedOriginalLanguage(titleId))
        val playback = fixture.real.data.titles.playback(titleId, null, null)
        assertEquals("ja", playback?.title?.originalLanguage)
        assertEquals(true, playback?.title?.originalLanguageInferred)
        searchJob.cancel()

        // Explicit catalog language ("en") must NOT be overwritten by a country fallback ("ja") from full meta.
        val fixture2 = adapter(backgroundScope, dispatcher)
        fixture2.searchAnswer = listOf(
            com.velvet.core.model.MetaPreview(id = "tt9000001", type = "movie", name = "Fixture Explicit", originalLanguage = "en"),
        )
        fixture2.metaTransform = { it.copy(originalLanguage = null, countryLanguage = "ja") }
        runCurrent()

        val searchJob2 = async { fixture2.real.data.search.search("Fixture").collect { } }
        runCurrent()
        assertEquals("en", fixture2.real.data.titles.cachedOriginalLanguage(titleId))

        val details2 = fixture2.real.data.titles.details(titleId)
        assertEquals("en", details2?.title?.originalLanguage)
        assertFalse("explicit catalog language must not be marked inferred", details2?.title?.originalLanguageInferred == true)
        val playback2 = fixture2.real.data.titles.playback(titleId, null, null)
        assertEquals("en", playback2?.title?.originalLanguage)
        assertFalse(playback2?.title?.originalLanguageInferred == true)
        searchJob2.cancel()

        // Full meta establishing an ambiguous co-production (countryMetadataPresent=true, countryLanguage=null)
        // must DISCARD an earlier single-country preview guess ("ja").
        val fixture3 = adapter(backgroundScope, dispatcher)
        fixture3.searchAnswer = listOf(
            com.velvet.core.model.MetaPreview(id = "tt9000001", type = "movie", name = "Fixture CoProd", countryLanguage = "ja"),
        )
        fixture3.metaTransform = { it.copy(originalLanguage = null, countryLanguage = null, countryMetadataPresent = true) }
        runCurrent()

        val searchJob3 = async { fixture3.real.data.search.search("Fixture").collect { } }
        runCurrent()
        assertEquals("ja", fixture3.real.data.titles.cachedOriginalLanguage(titleId))

        val details3 = fixture3.real.data.titles.details(titleId)
        assertNull("ambiguous full meta must discard single-country preview guess", details3?.title?.originalLanguage)
        assertNull(fixture3.real.data.titles.cachedOriginalLanguage(titleId))
        assertEquals(com.velvet.feature.api.OriginalLanguage.Unknown, fixture3.real.data.titles.cachedOriginalLanguageState(titleId))
        val playback3 = fixture3.real.data.titles.playback(titleId, null, null)
        assertNull(playback3?.title?.originalLanguage)
        searchJob3.cancel()

        // Full meta with placeholder country ("N/A" -> countryMetadataPresent=false) must PRESERVE preview "ja".
        val fixturePlaceholder = adapter(backgroundScope, dispatcher)
        fixturePlaceholder.searchAnswer = listOf(
            com.velvet.core.model.MetaPreview(id = "tt9000001", type = "movie", name = "Fixture Placeholder", countryLanguage = "ja", countryMetadataPresent = true),
        )
        val placeholderHasMeta = com.velvet.core.model.tracks.LanguageCodes.hasCountryMetadata(listOf("N/A"))
        assertFalse("N/A must not count as country metadata", placeholderHasMeta)
        var placeholderMetaRan = false
        fixturePlaceholder.metaTransform = {
            placeholderMetaRan = true
            it.copy(originalLanguage = null, countryLanguage = null, countryMetadataPresent = placeholderHasMeta)
        }
        runCurrent()

        val placeholderSearch = async { fixturePlaceholder.real.data.search.search("Placeholder").collect { } }
        runCurrent()
        assertEquals("ja", fixturePlaceholder.real.data.titles.cachedOriginalLanguage(titleId))
        val detailsPlaceholder = fixturePlaceholder.real.data.titles.details(titleId)
        assertTrue("seeded full meta response must be fetched and transformed", placeholderMetaRan)
        assertEquals("ja", detailsPlaceholder?.title?.originalLanguage)
        assertEquals(true, detailsPlaceholder?.title?.originalLanguageInferred)
        val playbackPlaceholder = fixturePlaceholder.real.data.titles.playback(titleId, null, null)
        assertEquals("ja", playbackPlaceholder?.title?.originalLanguage)
        placeholderSearch.cancel()

        // Two catalog/search previews disagreeing or establishing a co-production ("Japan" vs "Japan, USA",
        // in either arrival order, or "Japan" vs "USA") must converge to OriginalLanguage.Unknown even when
        // full metadata omits country.
        val pairs = listOf(
            "Japan then Japan, USA" to (
                com.velvet.core.model.MetaPreview(id = "tt9000001", type = "movie", name = "Fixture", countryLanguage = "ja", countryMetadataPresent = true) to
                    com.velvet.core.model.MetaPreview(id = "tt9000001", type = "movie", name = "Fixture", countryLanguage = null, countryMetadataPresent = true)
                ),
            "Japan, USA then Japan" to (
                com.velvet.core.model.MetaPreview(id = "tt9000001", type = "movie", name = "Fixture", countryLanguage = null, countryMetadataPresent = true) to
                    com.velvet.core.model.MetaPreview(id = "tt9000001", type = "movie", name = "Fixture", countryLanguage = "ja", countryMetadataPresent = true)
                ),
            "Japan then USA" to (
                com.velvet.core.model.MetaPreview(id = "tt9000001", type = "movie", name = "Fixture", countryLanguage = "ja", countryMetadataPresent = true) to
                    com.velvet.core.model.MetaPreview(id = "tt9000001", type = "movie", name = "Fixture", countryLanguage = "en", countryMetadataPresent = true)
                ),
            "USA then Japan" to (
                com.velvet.core.model.MetaPreview(id = "tt9000001", type = "movie", name = "Fixture", countryLanguage = "en", countryMetadataPresent = true) to
                    com.velvet.core.model.MetaPreview(id = "tt9000001", type = "movie", name = "Fixture", countryLanguage = "ja", countryMetadataPresent = true)
                ),
        )
        for ((label, pair) in pairs) {
            for (interleaveDetails in listOf(false, true)) {
                val tag = if (interleaveDetails) "$label (interleaved details)" else label
                val f = adapter(backgroundScope, dispatcher)
                f.metaTransform = { it.copy(originalLanguage = null, countryLanguage = null, countryMetadataPresent = false) }
                runCurrent()

                val observed = mutableListOf<com.velvet.feature.api.OriginalLanguage>()
                val obs = async { f.real.data.titles.observeOriginalLanguage(titleId).collect { observed += it } }
                runCurrent()

                f.searchAnswer = listOf(pair.first)
                val s1 = async { f.real.data.search.search("One").collect { } }
                runCurrent()
                s1.cancel()

                if (interleaveDetails) {
                    f.real.data.titles.details(titleId)
                    runCurrent()
                }

                f.searchAnswer = listOf(pair.second)
                val s2 = async { f.real.data.search.search("Two").collect { } }
                runCurrent()
                s2.cancel()

                assertEquals("$tag: cached state must be Unknown", com.velvet.feature.api.OriginalLanguage.Unknown, f.real.data.titles.cachedOriginalLanguageState(titleId))
                assertEquals("$tag: observer last emission must be Unknown", com.velvet.feature.api.OriginalLanguage.Unknown, observed.last())
                assertNull("$tag: Details must be null", f.real.data.titles.details(titleId)?.title?.originalLanguage)
                assertNull("$tag: Playback must be null", f.real.data.titles.playback(titleId, null, null)?.title?.originalLanguage)
                assertNull("$tag: ratings() must be null", f.real.data.titles.ratings(titleId)?.originalLanguage)
                obs.cancel()
            }
        }

        // Single incremental search returning the same title from two addons (Japan vs Japan, USA) in both
        // response orders: StremioAddonClient merges duplicate cards' country evidence, and RealData resolves
        // to OriginalLanguage.Unknown (both Details and Playback stay null when full meta omits country).
        val japanPreview = com.velvet.core.model.MetaPreview(id = "tt9000001", type = "movie", name = "Fixture", countryLanguage = "ja", countryMetadataPresent = true)
        val coProdPreview = com.velvet.core.model.MetaPreview(id = "tt9000001", type = "movie", name = "Fixture", countryLanguage = null, countryMetadataPresent = true)
        val incrementalOrders = listOf(
            "Japan first then merged co-prod" to listOf(listOf(japanPreview), listOf(japanPreview.mergeLanguageMetadata(coProdPreview))),
            "Co-prod first then merged Japan" to listOf(listOf(coProdPreview), listOf(coProdPreview.mergeLanguageMetadata(japanPreview))),
        )
        for ((label, snapshots) in incrementalOrders) {
            val f = adapter(backgroundScope, dispatcher)
            f.metaTransform = { it.copy(originalLanguage = null, countryLanguage = null, countryMetadataPresent = false) }
            f.searchSnapshots = snapshots
            runCurrent()

            val observed = mutableListOf<com.velvet.feature.api.OriginalLanguage>()
            val obs = async { f.real.data.titles.observeOriginalLanguage(titleId).collect { observed += it } }
            val results = mutableListOf<com.velvet.feature.api.SearchResults>()
            val searchJob = async { f.real.data.search.search("Fixture").collect { results += it } }
            runCurrent()
            searchJob.cancel()

            assertTrue("$label: search must emit at least one result", results.isNotEmpty())
            val finalCards = results.last().top + results.last().more
            assertEquals("$label: one card per title", 1, finalCards.size)
            assertNull("$label: final search card must not keep invalidated ja", finalCards.single().originalLanguage)
            assertEquals("$label: cached state must be Unknown", com.velvet.feature.api.OriginalLanguage.Unknown, f.real.data.titles.cachedOriginalLanguageState(titleId))
            assertEquals("$label: observer must end at Unknown", com.velvet.feature.api.OriginalLanguage.Unknown, observed.last())
            assertNull("$label: Details must be null", f.real.data.titles.details(titleId)?.title?.originalLanguage)
            assertNull("$label: Playback must be null", f.real.data.titles.playback(titleId, null, null)?.title?.originalLanguage)
            obs.cancel()
        }

        // Full metadata reporting Japan paired with an ambiguous catalog preview (Japan, USA) must resolve
        // to Unknown in BOTH arrival orders (preview before full meta, and full meta before preview).
        for (previewFirst in listOf(true, false)) {
            val f = adapter(backgroundScope, dispatcher)
            f.metaTransform = { it.copy(originalLanguage = null, countryLanguage = "ja", countryMetadataPresent = true) }
            f.searchAnswer = listOf(coProdPreview)
            runCurrent()

            val observed = mutableListOf<com.velvet.feature.api.OriginalLanguage>()
            val obs = async { f.real.data.titles.observeOriginalLanguage(titleId).collect { observed += it } }
            runCurrent()

            if (previewFirst) {
                val s = async { f.real.data.search.search("Fixture").collect { } }
                runCurrent()
                s.cancel()
                val pb = f.real.data.titles.playback(titleId, null, null)
                assertNull("previewFirst=true: playback must stay Unknown", pb?.title?.originalLanguage)
            } else {
                val pbBefore = f.real.data.titles.playback(titleId, null, null)
                assertEquals("previewFirst=false: starts at ja before co-prod preview arrives", "ja", pbBefore?.title?.originalLanguage)
                val s = async { f.real.data.search.search("Fixture").collect { } }
                runCurrent()
                s.cancel()
                val pbAfter = f.real.data.titles.playback(titleId, null, null)
                assertNull("previewFirst=false: playback must clear to Unknown after co-prod preview", pbAfter?.title?.originalLanguage)
            }

            assertEquals("previewFirst=$previewFirst: cached state must be Unknown", com.velvet.feature.api.OriginalLanguage.Unknown, f.real.data.titles.cachedOriginalLanguageState(titleId))
            assertEquals("previewFirst=$previewFirst: observer must end at Unknown", com.velvet.feature.api.OriginalLanguage.Unknown, observed.last())
            assertNull("previewFirst=$previewFirst: Details must be null", f.real.data.titles.details(titleId)?.title?.originalLanguage)
            obs.cancel()
        }

        // Same catalog parsed through StremioAddonClient correcting "Japan, USA" -> "Japan" across searches
        // (with or without an interleaved details() call) must replace its superseded ambiguity so playback
        // receives "ja", then withdrawing country clears to Unknown.
        val catServer = okhttp3.mockwebserver.MockWebServer().apply { start() }
        try {
            val addonClient = com.velvet.core.stremio.StremioAddonClient()
            val catAddon = com.velvet.core.model.AddonDescriptor(
                transportUrl = catServer.url("/manifest.json").toString(),
                manifest = com.velvet.core.model.AddonManifest(
                    id = "catalog.alpha",
                    version = "1.0.0",
                    name = "Alpha",
                    types = listOf("movie"),
                    resources = listOf(com.velvet.core.model.ManifestResource("catalog")),
                    catalogs = listOf(
                        com.velvet.core.model.ManifestCatalog(
                            type = "movie",
                            id = "search",
                            name = "Search",
                            extra = listOf(com.velvet.core.model.ManifestCatalogExtra(name = "search")),
                        ),
                    ),
                ),
            )
            catServer.enqueue(okhttp3.mockwebserver.MockResponse().setBody("""{"metas":[{"id":"tt9000001","type":"movie","name":"Fixture","country":"Japan, USA"}]}"""))
            catServer.enqueue(okhttp3.mockwebserver.MockResponse().setBody("""{"metas":[{"id":"tt9000001","type":"movie","name":"Fixture","country":"Japan"}]}"""))
            catServer.enqueue(okhttp3.mockwebserver.MockResponse().setBody("""{"metas":[{"id":"tt9000001","type":"movie","name":"Fixture"}]}"""))
            val parsedAmbig = addonClient.fetchCatalog(catAddon, "movie", "search", mapOf("search" to "Fixture"))
            val parsedJapan = addonClient.fetchCatalog(catAddon, "movie", "search", mapOf("search" to "Fixture"))
            val parsedWithdrawn = addonClient.fetchCatalog(catAddon, "movie", "search", mapOf("search" to "Fixture"))

            for (interleaveDetails in listOf(false, true)) {
                val f = adapter(backgroundScope, dispatcher)
                f.metaTransform = { it.copy(originalLanguage = null, countryLanguage = null, countryMetadataPresent = false) }
                runCurrent()

                f.searchAnswer = parsedAmbig
                val s1 = async { f.real.data.search.search("Fixture").collect { } }
                runCurrent()
                s1.cancel()
                assertEquals(com.velvet.feature.api.OriginalLanguage.Unknown, f.real.data.titles.cachedOriginalLanguageState(titleId))
                if (interleaveDetails) {
                    assertNull(f.real.data.titles.details(titleId)?.title?.originalLanguage)
                    runCurrent()
                }

                f.searchAnswer = parsedJapan
                val s2 = async { f.real.data.search.search("Fixture").collect { } }
                runCurrent()
                s2.cancel()
                assertEquals(
                    "interleaveDetails=$interleaveDetails: same catalog correcting Japan, USA -> Japan must resolve to Inferred(ja)",
                    com.velvet.feature.api.OriginalLanguage.Inferred("ja"),
                    f.real.data.titles.cachedOriginalLanguageState(titleId),
                )
                assertEquals(
                    "interleaveDetails=$interleaveDetails: playback must receive ja after same catalog corrects country",
                    "ja",
                    f.real.data.titles.playback(titleId, null, null)?.title?.originalLanguage,
                )

                f.searchAnswer = parsedWithdrawn
                val s3 = async { f.real.data.search.search("Fixture").collect { } }
                runCurrent()
                s3.cancel()
                assertEquals(
                    "interleaveDetails=$interleaveDetails: same catalog withdrawing country must clear to Unknown",
                    com.velvet.feature.api.OriginalLanguage.Unknown,
                    f.real.data.titles.cachedOriginalLanguageState(titleId),
                )
            }

            // Reopening Movies with an older cached page from the same catalog must NOT overwrite a newer
            // live search correction ("Japan, USA" -> "Japan"), whereas a genuinely newer fresh Movies fetch does.
            val fMovies = adapter(backgroundScope, dispatcher)
            val movieRef = com.velvet.core.model.CatalogRef(
                addonId = "catalog.alpha",
                addonName = "Alpha",
                transportUrl = catAddon.transportUrl,
                type = "movie",
                catalogId = "search",
                name = "Search",
            )
            fMovies.showCatalog = movieRef
            fMovies.metaTransform = { it.copy(originalLanguage = null, countryLanguage = null, countryMetadataPresent = false) }
            val ambigAt1000 = parsedAmbig.map { it.withCatalogFreshness(fetchedAtMs = 1_000L, fromCache = false) }
            val japanAt2000 = parsedJapan.map { it.withCatalogFreshness(fetchedAtMs = 2_000L, fromCache = false) }
            var currentPage = com.velvet.core.model.CatalogPage(movieRef, ambigAt1000, fromCache = false, fetchedAtEpochMs = 1_000L)
            fMovies.catalogPageOverride = { ref -> if (ref == movieRef) currentPage else com.velvet.core.model.CatalogPage(ref, emptyList()) }
            runCurrent()

            // 1. Initial Movies open caches "Japan, USA" at t=1000.
            val moviesOpen1 = async { fMovies.real.data.home.rows(com.velvet.feature.api.Section.Movies).collect { } }
            runCurrent()
            moviesOpen1.cancel()
            assertEquals(com.velvet.feature.api.OriginalLanguage.Unknown, fMovies.real.data.titles.cachedOriginalLanguageState(titleId))
            assertNull(fMovies.real.data.titles.playback(titleId, null, null)?.title?.originalLanguage)

            // 2. Fresh search from the same catalog at t=2000 corrects country to "Japan" -> playback gets "ja".
            fMovies.searchAnswer = japanAt2000
            val searchCorrect = async { fMovies.real.data.search.search("Fixture").collect { } }
            runCurrent()
            searchCorrect.cancel()
            assertEquals(com.velvet.feature.api.OriginalLanguage.Inferred("ja"), fMovies.real.data.titles.cachedOriginalLanguageState(titleId))
            assertEquals("ja", fMovies.real.data.titles.playback(titleId, null, null)?.title?.originalLanguage)

            // 3. Reopening Movies replays the older cached page (fromCache=true, fetchedAtMs=1000) -> playback MUST keep "ja".
            currentPage = com.velvet.core.model.CatalogPage(movieRef, ambigAt1000, fromCache = true, fetchedAtEpochMs = 1_000L)
            val moviesOpen2 = async { fMovies.real.data.home.rows(com.velvet.feature.api.Section.Movies).collect { } }
            runCurrent()
            moviesOpen2.cancel()
            assertEquals(
                "Replaying older cached Movies page must keep newer live search ja",
                com.velvet.feature.api.OriginalLanguage.Inferred("ja"),
                fMovies.real.data.titles.cachedOriginalLanguageState(titleId),
            )
            assertEquals("ja", fMovies.real.data.titles.playback(titleId, null, null)?.title?.originalLanguage)

            // 4. Even a same-timestamp cached replay (fromCache=true, fetchedAtMs=2000) must NOT overwrite live search.
            currentPage = com.velvet.core.model.CatalogPage(movieRef, ambigAt1000, fromCache = true, fetchedAtEpochMs = 2_000L)
            val moviesOpen3 = async { fMovies.real.data.home.rows(com.velvet.feature.api.Section.Movies).collect { } }
            runCurrent()
            moviesOpen3.cancel()
            assertEquals(com.velvet.feature.api.OriginalLanguage.Inferred("ja"), fMovies.real.data.titles.cachedOriginalLanguageState(titleId))
            assertEquals("ja", fMovies.real.data.titles.playback(titleId, null, null)?.title?.originalLanguage)

            // 5. A genuinely newer fresh Movies fetch (fromCache=false, fetchedAtMs=3000) DOES supersede t=2000 search.
            currentPage = com.velvet.core.model.CatalogPage(movieRef, ambigAt1000, fromCache = false, fetchedAtEpochMs = 3_000L)
            val moviesOpen4 = async { fMovies.real.data.home.rows(com.velvet.feature.api.Section.Movies).collect { } }
            runCurrent()
            moviesOpen4.cancel()
            assertEquals(com.velvet.feature.api.OriginalLanguage.Unknown, fMovies.real.data.titles.cachedOriginalLanguageState(titleId))
            assertNull(fMovies.real.data.titles.playback(titleId, null, null)?.title?.originalLanguage)
        } finally {
            catServer.shutdown()
        }

        // Late MDBList country payloads parsed through real MdbListClient over MockWebServer:
        // - conflicting ("US") or ambiguous ("CA", "Japan, USA") invalidates addon "ja" fallback to Unknown
        // - placeholder ("N/A", even alongside rating chips) preserves addon "ja" fallback.
        val mdbServer = okhttp3.mockwebserver.MockWebServer().apply { start() }
        try {
            val mdbClient = com.velvet.core.stremio.MdbListClient(
                apiBaseUrl = mdbServer.url("/").toString().trimEnd('/'),
                minRequestIntervalMs = 0L,
            )
            for ((label, payload) in listOf(
                "conflicting US" to """{"spoken_language":null,"language":null,"country":"US"}""",
                "ambiguous CA" to """{"spoken_language":null,"language":null,"country":"CA"}""",
                "ambiguous Japan, USA" to """{"spoken_language":null,"language":null,"country":"Japan, USA"}""",
            )) {
                mdbServer.enqueue(okhttp3.mockwebserver.MockResponse().setBody(payload))
                val fixtureConflict = adapter(backgroundScope, dispatcher)
                fixtureConflict.metaTransform = { it.copy(originalLanguage = null, countryLanguage = "ja", countryMetadataPresent = true) }
                fixtureConflict.mdbListRatingsProvider = { type, id -> mdbClient.fetchRatings("fixture-key", type, id) }
                runCurrent()

                assertEquals("$label: starts on addon ja", "ja", fixtureConflict.real.data.titles.details(titleId)?.title?.originalLanguage)
                val observedConflict = mutableListOf<com.velvet.feature.api.OriginalLanguage>()
                val conflictObs = async { fixtureConflict.real.data.titles.observeOriginalLanguage(titleId).collect { observedConflict += it } }
                runCurrent()
                assertEquals(listOf(com.velvet.feature.api.OriginalLanguage.Inferred("ja")), observedConflict)

                val conflictRatings = fixtureConflict.real.data.titles.ratings(titleId)
                runCurrent()
                assertNull("$label: ratings() must yield null", conflictRatings?.originalLanguage)
                assertEquals(
                    "$label: observer must transition Inferred(ja) -> Unknown",
                    listOf(com.velvet.feature.api.OriginalLanguage.Inferred("ja"), com.velvet.feature.api.OriginalLanguage.Unknown),
                    observedConflict,
                )
                assertEquals(com.velvet.feature.api.OriginalLanguage.Unknown, fixtureConflict.real.data.titles.cachedOriginalLanguageState(titleId))
                assertNull(fixtureConflict.real.data.titles.details(titleId)?.title?.originalLanguage)
                assertNull(fixtureConflict.real.data.titles.playback(titleId, null, null)?.title?.originalLanguage)
                conflictObs.cancel()
            }

            mdbServer.enqueue(
                okhttp3.mockwebserver.MockResponse().setBody(
                    """{"spoken_language":null,"language":null,"country":"N/A","ratings":[{"source":"imdb","value":8.0,"votes":100}]}""",
                ),
            )
            val fixtureMdbPlaceholder = adapter(backgroundScope, dispatcher)
            fixtureMdbPlaceholder.metaTransform = { it.copy(originalLanguage = null, countryLanguage = "ja", countryMetadataPresent = true) }
            fixtureMdbPlaceholder.mdbListRatingsProvider = { type, id -> mdbClient.fetchRatings("fixture-key", type, id) }
            runCurrent()
            assertEquals("ja", fixtureMdbPlaceholder.real.data.titles.details(titleId)?.title?.originalLanguage)
            val observedPlaceholder = mutableListOf<com.velvet.feature.api.OriginalLanguage>()
            val placeholderObs = async { fixtureMdbPlaceholder.real.data.titles.observeOriginalLanguage(titleId).collect { observedPlaceholder += it } }
            runCurrent()
            val placeholderRatings = fixtureMdbPlaceholder.real.data.titles.ratings(titleId)
            runCurrent()
            assertEquals("MDBList N/A placeholder must preserve addon ja fallback", "ja", placeholderRatings?.originalLanguage)
            assertEquals(listOf(com.velvet.feature.api.OriginalLanguage.Inferred("ja")), observedPlaceholder)
            assertEquals(com.velvet.feature.api.OriginalLanguage.Inferred("ja"), fixtureMdbPlaceholder.real.data.titles.cachedOriginalLanguageState(titleId))
            placeholderObs.cancel()
        } finally {
            mdbServer.shutdown()
        }

        // Ambiguous full-meta country list (countryMetadataPresent=true, countryLanguage=null) paired with
        // an MDBList country-only guess ("ja") must stay unknown in BOTH Details and Playback.
        val fixtureAmbiguousWithMdbCountry = adapter(backgroundScope, dispatcher)
        fixtureAmbiguousWithMdbCountry.metaTransform = {
            it.copy(
                originalLanguage = null,
                countryLanguage = null,
                countryMetadataPresent = true,
                mdbListRatings = MdbListRatings(originalLanguage = null, countryLanguage = "ja"),
            )
        }
        runCurrent()
        val detailsAmbiguous = fixtureAmbiguousWithMdbCountry.real.data.titles.details(titleId)
        assertNull("Details must treat ambiguous full meta + MDBList country guess as unknown", detailsAmbiguous?.title?.originalLanguage)
        assertNull(fixtureAmbiguousWithMdbCountry.real.data.titles.cachedOriginalLanguage(titleId))
        val playbackAmbiguous = fixtureAmbiguousWithMdbCountry.real.data.titles.playback(titleId, null, null)
        assertNull("Playback must treat ambiguous full meta + MDBList country guess as unknown", playbackAmbiguous?.title?.originalLanguage)

        // Late full meta (e.g., from cast() after an earlier meta failure) identifying an ambiguous co-production
        // emits OriginalLanguage.Unknown so an active player drops the preview's country guess.
        val fixtureLateInvalidation = adapter(backgroundScope, dispatcher)
        fixtureLateInvalidation.searchAnswer = listOf(
            com.velvet.core.model.MetaPreview(id = "tt9000001", type = "movie", name = "Fixture Late CoProd", countryLanguage = "ja"),
        )
        var failFirstMeta = true
        fixtureLateInvalidation.metaTransform = {
            if (failFirstMeta) {
                failFirstMeta = false
                throw java.io.IOException("transient meta failure")
            }
            it.copy(originalLanguage = null, countryLanguage = null, countryMetadataPresent = true)
        }
        runCurrent()

        val lateSearch = async { fixtureLateInvalidation.real.data.search.search("Late").collect { } }
        runCurrent()
        val observedInvalidation = mutableListOf<com.velvet.feature.api.OriginalLanguage>()
        val obsJob = async {
            fixtureLateInvalidation.real.data.titles.observeOriginalLanguage(titleId).collect { observedInvalidation += it }
        }
        runCurrent()
        val initialPlayback = fixtureLateInvalidation.real.data.titles.playback(titleId, null, null)
        assertEquals("ja", initialPlayback?.title?.originalLanguage)
        assertEquals(true, initialPlayback?.title?.originalLanguageInferred)

        // cast() retries meta(key), receives Japan, USA (countryMetadataPresent=true, countryLanguage=null) -> emits Unknown.
        fixtureLateInvalidation.real.data.titles.cast(titleId, null, null)
        runCurrent()
        assertEquals(
            listOf(com.velvet.feature.api.OriginalLanguage.Inferred("ja"), com.velvet.feature.api.OriginalLanguage.Unknown),
            observedInvalidation,
        )
        assertEquals(com.velvet.feature.api.OriginalLanguage.Unknown, fixtureLateInvalidation.real.data.titles.cachedOriginalLanguageState(titleId))
        obsJob.cancel()
        lateSearch.cancel()

        // A bare library/Continue Watching preview (null language) must NOT hide a later catalog preview's explicit "en".
        val fixture4 = adapter(backgroundScope, dispatcher)
        fixture4.searchAnswer = listOf(
            com.velvet.core.model.MetaPreview(id = "tt9000001", type = "movie", name = "Fixture Bare"),
        )
        fixture4.metaTransform = { it.copy(originalLanguage = null, countryLanguage = "ja", countryMetadataPresent = true) }
        runCurrent()

        // First cache a bare preview (just as Continue Watching / library rows do).
        val bareSearch = async { fixture4.real.data.search.search("Bare").collect { } }
        runCurrent()
        assertNull(fixture4.real.data.titles.cachedOriginalLanguage(titleId))
        bareSearch.cancel()

        // Later a catalog/search result supplies explicit "en" for the same title.
        fixture4.searchAnswer = listOf(
            com.velvet.core.model.MetaPreview(id = "tt9000001", type = "movie", name = "Fixture Catalog", originalLanguage = "en"),
        )
        val catalogSearch = async { fixture4.real.data.search.search("Catalog").collect { } }
        runCurrent()
        assertEquals("en", fixture4.real.data.titles.cachedOriginalLanguage(titleId))

        // Full meta supplies only country="Japan" -> explicit "en" must win.
        val details4 = fixture4.real.data.titles.details(titleId)
        assertEquals("en", details4?.title?.originalLanguage)
        val playback4 = fixture4.real.data.titles.playback(titleId, null, null)
        assertEquals("en", playback4?.title?.originalLanguage)
        catalogSearch.cancel()
    }

    @Test
    fun concurrentFailedRatingsCallDoesNotRevertExplicitCachedOriginalLanguage() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fixture = adapter(backgroundScope, dispatcher)
        val titleId = "movie:tt9000001"
        fixture.metaTransform = { it.copy(originalLanguage = null, countryLanguage = "ja", countryMetadataPresent = true) }
        val detailsGate = CompletableDeferred<MdbListRatings?>()
        val playerGate = CompletableDeferred<MdbListRatings?>()
        var call = 0
        fixture.mdbListRatingsProvider = { _, _ -> if (++call == 1) detailsGate.await() else playerGate.await() }
        runCurrent()

        // Prime meta with Japan-only country fallback.
        val details = fixture.real.data.titles.details(titleId)
        assertEquals("ja", details?.title?.originalLanguage)

        // Both Details and Player have ratings() in flight.
        val detailsRatings = async { fixture.real.data.titles.ratings(titleId) }
        val playerRatings = async { fixture.real.data.titles.ratings(titleId) }
        runCurrent()

        // Details succeeds with explicit English; Player's MDBList call then fails (returns null).
        detailsGate.complete(MdbListRatings(originalLanguage = "en"))
        runCurrent()
        assertEquals("en", detailsRatings.await()?.originalLanguage)
        assertEquals("en", fixture.real.data.titles.cachedOriginalLanguage(titleId))

        playerGate.complete(null)
        runCurrent()
        assertEquals("failed concurrent ratings() must still report live explicit en, not stale ja", "en", playerRatings.await()?.originalLanguage)
        assertEquals("en", fixture.real.data.titles.cachedOriginalLanguage(titleId))

        // Overlapping uncached meta() calls (e.g., Details and ratings() in flight together):
        // First returns explicit French; second returns only country="Japan" and must NOT overwrite "fr".
        val overlap = adapter(backgroundScope, dispatcher)
        val firstMetaGate = CompletableDeferred<Unit>()
        val secondMetaGate = CompletableDeferred<Unit>()
        var metaCall = 0
        overlap.metaTransform = { base ->
            if (++metaCall == 1) {
                firstMetaGate.await()
                base.copy(originalLanguage = "fr", countryLanguage = null, countryMetadataPresent = false)
            } else {
                secondMetaGate.await()
                base.copy(originalLanguage = null, countryLanguage = "ja", countryMetadataPresent = true)
            }
        }
        runCurrent()

        val firstDetails = async { overlap.real.data.titles.details(titleId) }
        val secondRatings = async { overlap.real.data.titles.ratings(titleId) }
        runCurrent()
        // First overlapping meta() finishes with explicit French; cache now holds "fr".
        firstMetaGate.complete(Unit)
        runCurrent()
        assertEquals("fr", overlap.real.data.titles.cachedOriginalLanguage(titleId))

        // Second overlapping meta() finishes later with country="Japan" only; must NOT overwrite "fr".
        secondMetaGate.complete(Unit)
        runCurrent()
        assertEquals("fr", firstDetails.await()?.title?.originalLanguage)
        assertEquals("fr", secondRatings.await()?.originalLanguage)
        assertEquals("both overlapping meta() calls must have executed", 2, metaCall)
        assertEquals("overlapping country-only meta must not overwrite explicit fr", "fr", overlap.real.data.titles.cachedOriginalLanguage(titleId))
        assertEquals("fr", overlap.real.data.titles.details(titleId)?.title?.originalLanguage)
        assertEquals("fr", overlap.real.data.titles.playback(titleId, null, null)?.title?.originalLanguage)
    }

    @Test
    fun lateLowerPriorityMetaUpdateSwitchesObservedLanguageAndClearsCoProduction() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val titleId = "movie:tt9000001"

        // Case 1: MDBList unavailable; primary meta gives country="Japan" fallback; slower lower-priority addon
        // later delivers explicit French via observeMetaUpdates -> RealData emits Explicit("fr").
        val fixtureExplicit = adapter(backgroundScope, dispatcher)
        fixtureExplicit.metaTransform = { it.copy(originalLanguage = null, countryLanguage = "ja", countryMetadataPresent = true) }
        fixtureExplicit.mdbListRatingsProvider = { _, _ -> null }
        runCurrent()

        val initialPlayback = fixtureExplicit.real.data.titles.playback(titleId, null, null)
        assertEquals("ja", initialPlayback?.title?.originalLanguage)
        assertEquals(true, initialPlayback?.title?.originalLanguageInferred)

        val observed = mutableListOf<com.velvet.feature.api.OriginalLanguage>()
        val obsJob = async { fixtureExplicit.real.data.titles.observeOriginalLanguage(titleId).collect { observed += it } }
        runCurrent()
        assertEquals(listOf(com.velvet.feature.api.OriginalLanguage.Inferred("ja")), observed)

        fixtureExplicit.metaUpdates.emit(
            com.velvet.core.data.MetaUpdate(
                accountUserId = "user-a",
                item = com.velvet.core.model.MetaItem(
                    id = "tt9000001",
                    type = "movie",
                    name = "Orbital Horizon",
                    originalLanguage = "fr",
                    countryLanguage = "ja",
                    countryMetadataPresent = true,
                ),
            ),
        )
        runCurrent()
        assertEquals(
            listOf(
                com.velvet.feature.api.OriginalLanguage.Inferred("ja"),
                com.velvet.feature.api.OriginalLanguage.Explicit("fr"),
            ),
            observed,
        )
        assertEquals(com.velvet.feature.api.OriginalLanguage.Explicit("fr"), fixtureExplicit.real.data.titles.cachedOriginalLanguageState(titleId))
        assertEquals("fr", fixtureExplicit.real.data.titles.details(titleId)?.title?.originalLanguage)
        assertEquals("fr", fixtureExplicit.real.data.titles.playback(titleId, null, null)?.title?.originalLanguage)
        obsJob.cancel()

        // Case 2: Slower lower-priority addon reveals ambiguous co-production ("Japan, USA") -> clears ja to Unknown.
        val fixtureCoProd = adapter(backgroundScope, dispatcher)
        fixtureCoProd.metaTransform = { it.copy(originalLanguage = null, countryLanguage = "ja", countryMetadataPresent = true) }
        fixtureCoProd.mdbListRatingsProvider = { _, _ -> null }
        runCurrent()

        val initialCoProd = fixtureCoProd.real.data.titles.playback(titleId, null, null)
        assertEquals("ja", initialCoProd?.title?.originalLanguage)
        val observedCoProd = mutableListOf<com.velvet.feature.api.OriginalLanguage>()
        val obsCoProdJob = async { fixtureCoProd.real.data.titles.observeOriginalLanguage(titleId).collect { observedCoProd += it } }
        runCurrent()

        fixtureCoProd.metaUpdates.emit(
            com.velvet.core.data.MetaUpdate(
                accountUserId = "user-a",
                item = com.velvet.core.model.MetaItem(
                    id = "tt9000001",
                    type = "movie",
                    name = "Orbital Horizon",
                    originalLanguage = null,
                    countryLanguage = null,
                    countryMetadataPresent = true,
                ),
            ),
        )
        runCurrent()
        assertEquals(
            listOf(
                com.velvet.feature.api.OriginalLanguage.Inferred("ja"),
                com.velvet.feature.api.OriginalLanguage.Unknown,
            ),
            observedCoProd,
        )
        assertEquals(com.velvet.feature.api.OriginalLanguage.Unknown, fixtureCoProd.real.data.titles.cachedOriginalLanguageState(titleId))
        obsCoProdJob.cancel()

        // Case 3: Account switch drops a late MetaUpdate queued for Account A even if Account B has an in-flight
        // or cached fetch for the same title — Account B keeps its own title details and language.
        val fixtureSwitch = adapter(backgroundScope, dispatcher)
        runCurrent()
        fixtureSwitch.account.value = Fixture.signedInAs("user-b")
        runCurrent()
        val accountBGate = CompletableDeferred<Unit>()
        fixtureSwitch.metaGate = accountBGate
        fixtureSwitch.metaVariant = " [Account B]"
        fixtureSwitch.metaTransform = { it.copy(originalLanguage = "de", countryLanguage = null, countryMetadataPresent = false) }
        val detailsBJob = async { fixtureSwitch.real.data.titles.details(titleId) }
        runCurrent()

        // Stale queued update from Account A arrives while Account B's fetch is in flight.
        fixtureSwitch.metaUpdates.emit(
            com.velvet.core.data.MetaUpdate(
                accountUserId = "user-a",
                item = com.velvet.core.model.MetaItem(
                    id = "tt9000001",
                    type = "movie",
                    name = "Account A Title",
                    originalLanguage = "fr",
                ),
            ),
        )
        runCurrent()

        accountBGate.complete(Unit)
        runCurrent()
        val detailsB = detailsBJob.await()
        assertEquals("Orbital Horizon [Account B]", detailsB?.title?.name)
        assertEquals("Account B must not inherit Account A's queued language update", "de", detailsB?.title?.originalLanguage)
        assertEquals(com.velvet.feature.api.OriginalLanguage.Explicit("de"), fixtureSwitch.real.data.titles.cachedOriginalLanguageState(titleId))

        // Another stale Account A update after Account B's cache is populated is also ignored.
        fixtureSwitch.metaUpdates.emit(
            com.velvet.core.data.MetaUpdate(
                accountUserId = "user-a",
                item = com.velvet.core.model.MetaItem(
                    id = "tt9000001",
                    type = "movie",
                    name = "Account A Title",
                    originalLanguage = "fr",
                ),
            ),
        )
        runCurrent()
        assertEquals("Orbital Horizon [Account B]", fixtureSwitch.real.data.titles.details(titleId)?.title?.name)
        assertEquals("de", fixtureSwitch.real.data.titles.details(titleId)?.title?.originalLanguage)
    }

    @Test
    fun primaryMetaRefreshDuringSeriesPlaybackSwitchesAudioLiveFromEnglishToJapanese() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fixture = adapter(backgroundScope, dispatcher)
        val seriesTitleId = "series:tt9999060"
        fixture.metaTransform = { it.copy(originalLanguage = null, countryLanguage = null, countryMetadataPresent = false) }
        fixture.mdbListRatingsProvider = { _, _ -> null }
        runCurrent()

        val enAudio = com.velvet.core.model.tracks.LiveAudioTrack(
            ref = com.velvet.core.model.tracks.TrackRef(0, 0),
            candidate = com.velvet.core.model.tracks.AudioTrackCandidate(
                ref = com.velvet.core.model.tracks.TrackRef(0, 0),
                language = "en",
                label = "English",
                isDefault = true,
                output = com.velvet.core.model.tracks.AudioOutput.DECODED,
                channelCount = 2,
                codec = "audio/mp4a-latm",
            ),
            selected = false,
        )
        val jaAudio = com.velvet.core.model.tracks.LiveAudioTrack(
            ref = com.velvet.core.model.tracks.TrackRef(1, 0),
            candidate = com.velvet.core.model.tracks.AudioTrackCandidate(
                ref = com.velvet.core.model.tracks.TrackRef(1, 0),
                language = "ja",
                label = "Japanese",
                output = com.velvet.core.model.tracks.AudioOutput.DECODED,
                channelCount = 2,
                codec = "audio/mp4a-latm",
            ),
            selected = false,
        )
        val dualTracks = com.velvet.core.model.tracks.PlayerTracks(audio = listOf(enAudio, jaAudio), text = emptyList())
        val coldItem = com.velvet.feature.api.PlaybackItem(
            title = com.velvet.feature.api.Title(seriesTitleId, "Episode Refresh Fixture", com.velvet.feature.api.TitleKind.Series, originalLanguage = null),
            episode = com.velvet.feature.api.Episode(1, 1, "Episode 1"),
            durationMs = 1_440_000L,
            startPositionMs = 0L,
            sources = listOf(com.velvet.feature.api.SourceOption("s0", "1080p", "", "AAC 2.0", 500_000_000L, "FixtureAddon")),
            audioTracks = emptyList(),
            subtitleTracks = emptyList(),
            skipSegments = emptyList(),
            videoId = "tt9999060:1:1",
            imdbId = "tt9999060",
            previewTracks = dualTracks,
        )
        val nav = object : com.velvet.feature.player.PlayerNavigator {
            override fun close(screen: com.velvet.ui.KeyTarget) = Unit
            override fun message(text: String) = Unit
            override fun playNext(titleId: String, season: Int, episode: Int, sourceIndex: Int) = Unit
            override fun notAvailable(what: String) = Unit
        }
        val baseData = fixture.real.data
        val wrappedData = com.velvet.feature.api.VelvetData(
            home = baseData.home,
            watchState = baseData.watchState,
            titles = object : com.velvet.feature.api.TitleRepository by baseData.titles {
                override suspend fun playback(titleId: String, season: Int?, episode: Int?): com.velvet.feature.api.PlaybackItem = coldItem
            },
            search = baseData.search,
            playback = baseData.playback,
            sourcePicks = baseData.sourcePicks,
            trackPreferences = baseData.trackPreferences,
            trackMemory = baseData.trackMemory,
            subtitleOffsets = baseData.subtitleOffsets,
            skipSegments = baseData.skipSegments,
        )
        val playerState = com.velvet.feature.player.PlayerState(
            titleId = seriesTitleId,
            season = 1,
            episode = 1,
            initialSourceIndex = 0,
            data = wrappedData,
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, _, loadedItem, from, _, _ ->
                com.velvet.feature.player.PreviewEngine(
                    durationMs = loadedItem.durationMs,
                    startPositionMs = from.positionMs,
                    initialTracks = dualTracks,
                    trackPreferences = wrappedData.trackPreferences.preferences.value,
                    titleTrackMemory = null,
                    originalLanguage = loadedItem.title.originalLanguage,
                    clock = { 0L },
                )
            },
        )
        runCurrent()
        assertEquals("Playback starts in English when original language is unknown", "en", playerState.engine!!.tracks.audio.first { it.selected }.candidate.language)

        // Primary series meta refresh (e.g., from episode-list refresh during playback progress) delivers explicit "ja"
        // even when RealData.metas had no cached entry yet -> RealData emits Explicit("ja") and PlayerState switches live.
        fixture.metaUpdates.emit(
            com.velvet.core.data.MetaUpdate(
                accountUserId = "user-a",
                item = com.velvet.core.model.MetaItem(
                    id = "tt9999060",
                    type = "series",
                    name = "Episode Refresh Fixture",
                    originalLanguage = "ja",
                ),
            ),
        )
        runCurrent()
        assertEquals(
            "Player must switch audio live from English to Japanese on primary refresh",
            "ja",
            playerState.engine!!.tracks.audio.first { it.selected }.candidate.language,
        )
        assertEquals(
            com.velvet.feature.api.OriginalLanguage.Explicit("ja"),
            fixture.real.data.titles.cachedOriginalLanguageState(seriesTitleId),
        )
        playerState.release()

        // Case 2: Title is ALREADY cached in RealData.metas with explicit "en"; playback starts in English,
        // and an authoritative refresh corrects explicit language from "en" -> "ja" -> PlayerState switches live.
        val cachedTitleId = "movie:tt9000001"
        val fixtureCached = adapter(backgroundScope, dispatcher)
        fixtureCached.metaTransform = { it.copy(originalLanguage = "en", countryLanguage = null, countryMetadataPresent = false) }
        fixtureCached.mdbListRatingsProvider = { _, _ -> null }
        runCurrent()
        assertEquals("en", fixtureCached.real.data.titles.details(cachedTitleId)?.title?.originalLanguage)

        val cachedItem = coldItem.copy(
            title = com.velvet.feature.api.Title(cachedTitleId, "Orbital Horizon", com.velvet.feature.api.TitleKind.Movie, originalLanguage = "en"),
        )
        val cachedBaseData = fixtureCached.real.data
        val cachedWrappedData = com.velvet.feature.api.VelvetData(
            home = cachedBaseData.home,
            watchState = cachedBaseData.watchState,
            titles = object : com.velvet.feature.api.TitleRepository by cachedBaseData.titles {
                override suspend fun playback(titleId: String, season: Int?, episode: Int?): com.velvet.feature.api.PlaybackItem = cachedItem
            },
            search = cachedBaseData.search,
            playback = cachedBaseData.playback,
            sourcePicks = cachedBaseData.sourcePicks,
            trackPreferences = cachedBaseData.trackPreferences,
            trackMemory = cachedBaseData.trackMemory,
            subtitleOffsets = cachedBaseData.subtitleOffsets,
            skipSegments = cachedBaseData.skipSegments,
        )
        val cachedPlayer = com.velvet.feature.player.PlayerState(
            titleId = cachedTitleId,
            season = null,
            episode = null,
            initialSourceIndex = 0,
            data = cachedWrappedData,
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, _, loadedItem, from, _, _ ->
                com.velvet.feature.player.PreviewEngine(
                    durationMs = loadedItem.durationMs,
                    startPositionMs = from.positionMs,
                    initialTracks = dualTracks,
                    trackPreferences = cachedWrappedData.trackPreferences.preferences.value,
                    titleTrackMemory = null,
                    originalLanguage = loadedItem.title.originalLanguage,
                    clock = { 0L },
                )
            },
        )
        runCurrent()
        assertEquals("en", cachedPlayer.engine!!.tracks.audio.first { it.selected }.candidate.language)

        fixtureCached.metaUpdates.emit(
            com.velvet.core.data.MetaUpdate(
                accountUserId = "user-a",
                item = com.velvet.core.model.MetaItem(
                    id = "tt9000001",
                    type = "movie",
                    name = "Orbital Horizon",
                    originalLanguage = "ja",
                ),
                authoritativeRefresh = true,
            ),
        )
        runCurrent()
        assertEquals(
            "Authoritative refresh correcting cached en -> ja must switch audio live to Japanese",
            "ja",
            cachedPlayer.engine!!.tracks.audio.first { it.selected }.candidate.language,
        )
        assertEquals(
            com.velvet.feature.api.OriginalLanguage.Explicit("ja"),
            fixtureCached.real.data.titles.cachedOriginalLanguageState(cachedTitleId),
        )

        // Case 3: Authoritative refresh with originalLanguage == null (both no country and mismatched country "en")
        // must NOT erase the already-known explicit "ja" or flip audio away from Japanese.
        fixtureCached.metaUpdates.emit(
            com.velvet.core.data.MetaUpdate(
                accountUserId = "user-a",
                item = com.velvet.core.model.MetaItem(
                    id = "tt9000001",
                    type = "movie",
                    name = "Orbital Horizon",
                    originalLanguage = null,
                    countryLanguage = null,
                    countryMetadataPresent = false,
                ),
                authoritativeRefresh = true,
            ),
        )
        runCurrent()
        assertEquals("ja", cachedPlayer.engine!!.tracks.audio.first { it.selected }.candidate.language)
        assertEquals(
            com.velvet.feature.api.OriginalLanguage.Explicit("ja"),
            fixtureCached.real.data.titles.cachedOriginalLanguageState(cachedTitleId),
        )

        fixtureCached.metaUpdates.emit(
            com.velvet.core.data.MetaUpdate(
                accountUserId = "user-a",
                item = com.velvet.core.model.MetaItem(
                    id = "tt9000001",
                    type = "movie",
                    name = "Orbital Horizon",
                    originalLanguage = null,
                    countryLanguage = "en",
                    countryMetadataPresent = true,
                ),
                authoritativeRefresh = true,
            ),
        )
        runCurrent()
        assertEquals("Mismatched country on language-less authoritative refresh must not flip audio from ja to en", "ja", cachedPlayer.engine!!.tracks.audio.first { it.selected }.candidate.language)
        assertEquals(
            com.velvet.feature.api.OriginalLanguage.Explicit("ja"),
            fixtureCached.real.data.titles.cachedOriginalLanguageState(cachedTitleId),
        )
        cachedPlayer.release()

        // Case 4: Authoritative refresh correcting en -> ja arrives WHILE the first meta lookup is still in flight
        // and about to return stale explicit "en". RealData must preserve authoritative "ja" and PlayerState selects "ja".
        val fixtureInFlight = adapter(backgroundScope, dispatcher)
        val firstLookupGate = CompletableDeferred<Unit>()
        fixtureInFlight.metaGate = firstLookupGate
        fixtureInFlight.metaTransform = { it.copy(originalLanguage = "en", countryLanguage = null, countryMetadataPresent = false) }
        fixtureInFlight.mdbListRatingsProvider = { _, _ -> null }
        runCurrent()

        val inFlightLookup = async { fixtureInFlight.real.data.titles.details(cachedTitleId) }
        runCurrent()

        // Authoritative refresh arrives before the first lookup finishes.
        fixtureInFlight.metaUpdates.emit(
            com.velvet.core.data.MetaUpdate(
                accountUserId = "user-a",
                item = com.velvet.core.model.MetaItem(
                    id = "tt9000001",
                    type = "movie",
                    name = "Orbital Horizon",
                    originalLanguage = "ja",
                ),
                authoritativeRefresh = true,
            ),
        )
        runCurrent()

        // Now the first lookup completes with stale explicit "en" -> authoritative "ja" must win.
        firstLookupGate.complete(Unit)
        runCurrent()
        val detailsAfterInFlight = inFlightLookup.await()
        assertEquals("Authoritative ja buffered during in-flight lookup must beat stale en", "ja", detailsAfterInFlight?.title?.originalLanguage)
        assertEquals(
            com.velvet.feature.api.OriginalLanguage.Explicit("ja"),
            fixtureInFlight.real.data.titles.cachedOriginalLanguageState(cachedTitleId),
        )
        val inFlightPlayback = fixtureInFlight.real.data.titles.playback(cachedTitleId, null, null)
        assertEquals("ja", inFlightPlayback?.title?.originalLanguage)

        val inFlightBaseData = fixtureInFlight.real.data
        val inFlightWrappedData = com.velvet.feature.api.VelvetData(
            home = inFlightBaseData.home,
            watchState = inFlightBaseData.watchState,
            titles = object : com.velvet.feature.api.TitleRepository by inFlightBaseData.titles {
                override suspend fun playback(titleId: String, season: Int?, episode: Int?): com.velvet.feature.api.PlaybackItem =
                    coldItem.copy(
                        title = com.velvet.feature.api.Title(
                            cachedTitleId,
                            "Orbital Horizon",
                            com.velvet.feature.api.TitleKind.Movie,
                            originalLanguage = inFlightBaseData.titles.cachedOriginalLanguage(cachedTitleId),
                        ),
                    )
            },
            search = inFlightBaseData.search,
            playback = inFlightBaseData.playback,
            sourcePicks = inFlightBaseData.sourcePicks,
            trackPreferences = inFlightBaseData.trackPreferences,
            trackMemory = inFlightBaseData.trackMemory,
            subtitleOffsets = inFlightBaseData.subtitleOffsets,
            skipSegments = inFlightBaseData.skipSegments,
        )
        val inFlightPlayer = com.velvet.feature.player.PlayerState(
            titleId = cachedTitleId,
            season = null,
            episode = null,
            initialSourceIndex = 0,
            data = inFlightWrappedData,
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, _, loadedItem, from, _, _ ->
                com.velvet.feature.player.PreviewEngine(
                    durationMs = loadedItem.durationMs,
                    startPositionMs = from.positionMs,
                    initialTracks = dualTracks,
                    trackPreferences = inFlightWrappedData.trackPreferences.preferences.value,
                    titleTrackMemory = null,
                    originalLanguage = loadedItem.title.originalLanguage,
                    clock = { 0L },
                )
            },
        )
        runCurrent()
        assertEquals("ja", inFlightPlayer.engine!!.tracks.audio.first { it.selected }.candidate.language)
        inFlightPlayer.release()

        // Case 5: Addon previously returned ambiguous country ("Japan, USA") in full meta.
        // An authoritative refresh correcting country to "Japan" must replace obsolete full-meta country evidence
        // in RealData (transitioning Unknown -> Inferred("ja")) and switch playback audio live from English to Japanese.
        val fixtureCountryFix = adapter(backgroundScope, dispatcher)
        fixtureCountryFix.metaTransform = {
            it.copy(originalLanguage = null, countryLanguage = null, countryMetadataPresent = true)
        }
        fixtureCountryFix.mdbListRatingsProvider = { _, _ -> null }
        runCurrent()

        val detailsBeforeCountryFix = fixtureCountryFix.real.data.titles.details(cachedTitleId)
        assertEquals(null, detailsBeforeCountryFix?.title?.originalLanguage)
        assertEquals(
            com.velvet.feature.api.OriginalLanguage.Unknown,
            fixtureCountryFix.real.data.titles.cachedOriginalLanguageState(cachedTitleId),
        )

        val countryFixBase = fixtureCountryFix.real.data
        val countryFixData = com.velvet.feature.api.VelvetData(
            home = countryFixBase.home,
            watchState = countryFixBase.watchState,
            titles = object : com.velvet.feature.api.TitleRepository by countryFixBase.titles {
                override suspend fun playback(titleId: String, season: Int?, episode: Int?): com.velvet.feature.api.PlaybackItem =
                    coldItem.copy(
                        title = com.velvet.feature.api.Title(
                            cachedTitleId,
                            "Orbital Horizon",
                            com.velvet.feature.api.TitleKind.Movie,
                            originalLanguage = countryFixBase.titles.cachedOriginalLanguage(cachedTitleId),
                        ),
                    )
            },
            search = countryFixBase.search,
            playback = countryFixBase.playback,
            sourcePicks = countryFixBase.sourcePicks,
            trackPreferences = countryFixBase.trackPreferences,
            trackMemory = countryFixBase.trackMemory,
            subtitleOffsets = countryFixBase.subtitleOffsets,
            skipSegments = countryFixBase.skipSegments,
        )
        val countryFixPlayer = com.velvet.feature.player.PlayerState(
            titleId = cachedTitleId,
            season = null,
            episode = null,
            initialSourceIndex = 0,
            data = countryFixData,
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, _, loadedItem, from, _, _ ->
                com.velvet.feature.player.PreviewEngine(
                    durationMs = loadedItem.durationMs,
                    startPositionMs = from.positionMs,
                    initialTracks = dualTracks,
                    trackPreferences = countryFixData.trackPreferences.preferences.value,
                    titleTrackMemory = null,
                    originalLanguage = loadedItem.title.originalLanguage,
                    clock = { 0L },
                )
            },
        )
        runCurrent()
        assertEquals("en", countryFixPlayer.engine!!.tracks.audio.first { it.selected }.candidate.language)

        // Addon refreshes with corrected country="Japan" (originalLanguage still null).
        fixtureCountryFix.metaUpdates.emit(
            com.velvet.core.data.MetaUpdate(
                accountUserId = "user-a",
                item = com.velvet.core.model.MetaItem(
                    id = "tt9000001",
                    type = "movie",
                    name = "Orbital Horizon",
                    originalLanguage = null,
                    countryLanguage = "ja",
                    countryMetadataPresent = true,
                ),
                authoritativeRefresh = true,
            ),
        )
        runCurrent()
        assertEquals(
            "Authoritative country correction from ambiguous to Japan must resolve to Inferred(ja)",
            com.velvet.feature.api.OriginalLanguage.Inferred("ja"),
            fixtureCountryFix.real.data.titles.cachedOriginalLanguageState(cachedTitleId),
        )
        assertEquals(
            "Authoritative country correction must switch playback audio live from English to Japanese",
            "ja",
            countryFixPlayer.engine!!.tracks.audio.first { it.selected }.candidate.language,
        )
        countryFixPlayer.release()

        // Case 6: With MDBList reporting Japan, addon first refreshes with ambiguous country ("Japan, USA")
        // (Inferred("ja") -> Unknown) and then withdraws its country field (Unknown -> Inferred("ja")).
        // The first refresh must not pollute previews[titleId] with the conflict, so playback switches ja -> en -> ja.
        val fixtureWithdraw = adapter(backgroundScope, dispatcher)
        fixtureWithdraw.metaTransform = {
            it.copy(
                originalLanguage = null,
                countryLanguage = null,
                countryMetadataPresent = false,
                mdbListRatings = com.velvet.core.model.MdbListRatings(
                    countryLanguage = "ja",
                    countryMetadataPresent = true,
                ),
            )
        }
        fixtureWithdraw.mdbListRatingsProvider = { _, _ ->
            com.velvet.core.model.MdbListRatings(
                countryLanguage = "ja",
                countryMetadataPresent = true,
            )
        }
        runCurrent()

        val detailsBeforeWithdraw = fixtureWithdraw.real.data.titles.details(cachedTitleId)
        assertEquals("ja", detailsBeforeWithdraw?.title?.originalLanguage)
        assertEquals(
            com.velvet.feature.api.OriginalLanguage.Inferred("ja"),
            fixtureWithdraw.real.data.titles.cachedOriginalLanguageState(cachedTitleId),
        )

        val withdrawBase = fixtureWithdraw.real.data
        val withdrawData = com.velvet.feature.api.VelvetData(
            home = withdrawBase.home,
            watchState = withdrawBase.watchState,
            titles = object : com.velvet.feature.api.TitleRepository by withdrawBase.titles {
                override suspend fun playback(titleId: String, season: Int?, episode: Int?): com.velvet.feature.api.PlaybackItem =
                    coldItem.copy(
                        title = com.velvet.feature.api.Title(
                            cachedTitleId,
                            "Orbital Horizon",
                            com.velvet.feature.api.TitleKind.Movie,
                            originalLanguage = withdrawBase.titles.cachedOriginalLanguage(cachedTitleId),
                            originalLanguageInferred = withdrawBase.titles.cachedOriginalLanguageState(cachedTitleId) is com.velvet.feature.api.OriginalLanguage.Inferred,
                        ),
                    )
            },
            search = withdrawBase.search,
            playback = withdrawBase.playback,
            sourcePicks = withdrawBase.sourcePicks,
            trackPreferences = withdrawBase.trackPreferences,
            trackMemory = withdrawBase.trackMemory,
            subtitleOffsets = withdrawBase.subtitleOffsets,
            skipSegments = withdrawBase.skipSegments,
        )
        val withdrawPlayer = com.velvet.feature.player.PlayerState(
            titleId = cachedTitleId,
            season = null,
            episode = null,
            initialSourceIndex = 0,
            data = withdrawData,
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, _, loadedItem, from, _, _ ->
                com.velvet.feature.player.PreviewEngine(
                    durationMs = loadedItem.durationMs,
                    startPositionMs = from.positionMs,
                    initialTracks = dualTracks,
                    trackPreferences = withdrawData.trackPreferences.preferences.value,
                    titleTrackMemory = null,
                    originalLanguage = loadedItem.title.originalLanguage,
                    clock = { 0L },
                )
            },
        )
        runCurrent()
        assertEquals("ja", withdrawPlayer.engine!!.tracks.audio.first { it.selected }.candidate.language)

        // Refresh 1: addon reports ambiguous country ("Japan, USA") -> Unknown, playback switches to en.
        fixtureWithdraw.metaUpdates.emit(
            com.velvet.core.data.MetaUpdate(
                accountUserId = "user-a",
                item = com.velvet.core.model.MetaItem(
                    id = "tt9000001",
                    type = "movie",
                    name = "Orbital Horizon",
                    originalLanguage = null,
                    countryLanguage = null,
                    countryMetadataPresent = true,
                ),
                authoritativeRefresh = true,
            ),
        )
        runCurrent()
        assertEquals(
            com.velvet.feature.api.OriginalLanguage.Unknown,
            fixtureWithdraw.real.data.titles.cachedOriginalLanguageState(cachedTitleId),
        )
        assertEquals("en", withdrawPlayer.engine!!.tracks.audio.first { it.selected }.candidate.language)

        // Refresh 2: addon withdraws its country field -> MDBList Japan takes over again -> Inferred("ja"), audio switches back to ja.
        fixtureWithdraw.metaUpdates.emit(
            com.velvet.core.data.MetaUpdate(
                accountUserId = "user-a",
                item = com.velvet.core.model.MetaItem(
                    id = "tt9000001",
                    type = "movie",
                    name = "Orbital Horizon",
                    originalLanguage = null,
                    countryLanguage = null,
                    countryMetadataPresent = false,
                ),
                authoritativeRefresh = true,
            ),
        )
        runCurrent()
        assertEquals(
            "Withdrawing addon country must restore MDBList Inferred(ja) without stale preview conflict",
            com.velvet.feature.api.OriginalLanguage.Inferred("ja"),
            fixtureWithdraw.real.data.titles.cachedOriginalLanguageState(cachedTitleId),
        )
        assertEquals(
            "Withdrawing addon country must switch playback audio back to Japanese",
            "ja",
            withdrawPlayer.engine!!.tracks.audio.first { it.selected }.candidate.language,
        )
        withdrawPlayer.release()

        // Case 7: Independent catalog preview reports Japan while full-meta addon reports conflicting "Japan, USA"
        // (Unknown, English audio), then full-meta addon withdraws its country field -> catalog's Japan must stay
        // intact in previews[titleId] so RealData transitions Unknown -> Inferred("ja") and playback switches to ja.
        val fixtureCatalogKept = adapter(backgroundScope, dispatcher)
        fixtureCatalogKept.searchAnswer = listOf(
            com.velvet.core.model.MetaPreview(
                id = "tt9000001",
                type = "movie",
                name = "Orbital Horizon",
                originalLanguage = null,
                countryLanguage = "ja",
                countryMetadataPresent = true,
            ),
        )
        fixtureCatalogKept.metaTransform = {
            it.copy(originalLanguage = null, countryLanguage = null, countryMetadataPresent = true)
        }
        fixtureCatalogKept.mdbListRatingsProvider = { _, _ -> null }
        runCurrent()

        val catSearch = async { fixtureCatalogKept.real.data.search.search("Orbital").collect { } }
        runCurrent()
        catSearch.cancel()
        assertEquals(
            com.velvet.feature.api.OriginalLanguage.Inferred("ja"),
            fixtureCatalogKept.real.data.titles.cachedOriginalLanguageState(cachedTitleId),
        )

        val detailsCatalogConflict = fixtureCatalogKept.real.data.titles.details(cachedTitleId)
        assertNull(detailsCatalogConflict?.title?.originalLanguage)
        assertEquals(
            com.velvet.feature.api.OriginalLanguage.Unknown,
            fixtureCatalogKept.real.data.titles.cachedOriginalLanguageState(cachedTitleId),
        )

        val catBase = fixtureCatalogKept.real.data
        val catData = com.velvet.feature.api.VelvetData(
            home = catBase.home,
            watchState = catBase.watchState,
            titles = object : com.velvet.feature.api.TitleRepository by catBase.titles {
                override suspend fun playback(titleId: String, season: Int?, episode: Int?): com.velvet.feature.api.PlaybackItem =
                    coldItem.copy(
                        title = com.velvet.feature.api.Title(
                            cachedTitleId,
                            "Orbital Horizon",
                            com.velvet.feature.api.TitleKind.Movie,
                            originalLanguage = catBase.titles.cachedOriginalLanguage(cachedTitleId),
                            originalLanguageInferred = catBase.titles.cachedOriginalLanguageState(cachedTitleId) is com.velvet.feature.api.OriginalLanguage.Inferred,
                        ),
                    )
            },
            search = catBase.search,
            playback = catBase.playback,
            sourcePicks = catBase.sourcePicks,
            trackPreferences = catBase.trackPreferences,
            trackMemory = catBase.trackMemory,
            subtitleOffsets = catBase.subtitleOffsets,
            skipSegments = catBase.skipSegments,
        )
        val catPlayer = com.velvet.feature.player.PlayerState(
            titleId = cachedTitleId,
            season = null,
            episode = null,
            initialSourceIndex = 0,
            data = catData,
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, _, loadedItem, from, _, _ ->
                com.velvet.feature.player.PreviewEngine(
                    durationMs = loadedItem.durationMs,
                    startPositionMs = from.positionMs,
                    initialTracks = dualTracks,
                    trackPreferences = catData.trackPreferences.preferences.value,
                    titleTrackMemory = null,
                    originalLanguage = loadedItem.title.originalLanguage,
                    clock = { 0L },
                )
            },
        )
        runCurrent()
        assertEquals("en", catPlayer.engine!!.tracks.audio.first { it.selected }.candidate.language)

        // Full-meta addon withdraws its conflicting country field -> independent catalog Japan takes over.
        fixtureCatalogKept.metaUpdates.emit(
            com.velvet.core.data.MetaUpdate(
                accountUserId = "user-a",
                item = com.velvet.core.model.MetaItem(
                    id = "tt9000001",
                    type = "movie",
                    name = "Orbital Horizon",
                    originalLanguage = null,
                    countryLanguage = null,
                    countryMetadataPresent = false,
                ),
                authoritativeRefresh = true,
            ),
        )
        runCurrent()
        assertEquals(
            "Withdrawing full-meta country must preserve independent catalog Japan fallback",
            com.velvet.feature.api.OriginalLanguage.Inferred("ja"),
            fixtureCatalogKept.real.data.titles.cachedOriginalLanguageState(cachedTitleId),
        )
        assertEquals(
            "Withdrawing full-meta country must switch playback audio live to catalog Japan",
            "ja",
            catPlayer.engine!!.tracks.audio.first { it.selected }.candidate.language,
        )
        catPlayer.release()
    }

    @Test
    fun directPlayFromHomeSelectsJapaneseTrackWithFreshestCachedOrRefreshedRating() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dualTracks = com.velvet.core.model.tracks.PlayerTracks(
            audio = listOf(
                com.velvet.core.model.tracks.LiveAudioTrack(
                    ref = com.velvet.core.model.tracks.TrackRef(0, 0),
                    candidate = com.velvet.core.model.tracks.AudioTrackCandidate(
                        ref = com.velvet.core.model.tracks.TrackRef(0, 0),
                        language = "en",
                        label = "English",
                        output = com.velvet.core.model.tracks.AudioOutput.DECODED,
                        codec = "audio/mp4a-latm",
                        channelCount = 2,
                        isDefault = true,
                    ),
                    selected = true,
                ),
                com.velvet.core.model.tracks.LiveAudioTrack(
                    ref = com.velvet.core.model.tracks.TrackRef(1, 0),
                    candidate = com.velvet.core.model.tracks.AudioTrackCandidate(
                        ref = com.velvet.core.model.tracks.TrackRef(1, 0),
                        language = "ja",
                        label = "Japanese",
                        output = com.velvet.core.model.tracks.AudioOutput.DECODED,
                        codec = "audio/mp4a-latm",
                        channelCount = 2,
                        isDefault = false,
                    ),
                    selected = false,
                ),
            ),
            text = emptyList(),
        )
        val nav = object : com.velvet.feature.player.PlayerNavigator {
            override fun close(screen: com.velvet.ui.KeyTarget) = Unit
            override fun message(text: String) = Unit
            override fun playNext(titleId: String, season: Int, episode: Int, sourceIndex: Int) = Unit
            override fun notAvailable(what: String) = Unit
        }

        // Case 1: Direct play (Home Play action) where getMeta surfaces the freshest alias cached
        // MDBList "ja" rating with MDBList offline/unconfigured -> Japanese track wins at start.
        val fixtureAlias = adapter(backgroundScope, dispatcher)
        var mdbCalls1 = 0
        fixtureAlias.metaTransform = {
            it.copy(
                originalLanguage = null,
                countryLanguage = null,
                countryMetadataPresent = true,
                mdbListRatings = MdbListRatings(originalLanguage = "ja"),
            )
        }
        fixtureAlias.mdbListRatingsProvider = { _, _ ->
            mdbCalls1++
            null
        }
        runCurrent()
        val playerAlias = com.velvet.feature.player.PlayerState(
            titleId = "movie:tt9000001",
            season = null,
            episode = null,
            initialSourceIndex = null,
            data = fixtureAlias.real.data,
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, _, loadedItem, from, _, _ ->
                com.velvet.feature.player.PreviewEngine(
                    durationMs = loadedItem.durationMs,
                    startPositionMs = from.positionMs,
                    initialTracks = dualTracks,
                    trackPreferences = com.velvet.core.model.tracks.TrackPreferences(audioLanguages = listOf("en")),
                    titleTrackMemory = null,
                    originalLanguage = loadedItem.title.originalLanguage,
                    clock = { 0L },
                )
            },
        )
        runCurrent()
        assertEquals(
            "Direct play must select Japanese track from freshest cached alias rating",
            "ja",
            playerAlias.engine!!.tracks.audio.first { it.selected }.candidate.language,
        )
        assertEquals("Background revalidation queries client.meta without overwriting cached ja when offline", 1, mdbCalls1)
        playerAlias.release()

        // Case 2: Two direct plays using the SAME RealData instance when cached MDBList rating expires
        // in-session (Play 1 primes explicit "en", then client.meta TTL expires and returns "ja" on Play 2).
        val fixtureSameSession = adapter(backgroundScope, dispatcher)
        var currentMdb: MdbListRatings? = MdbListRatings(originalLanguage = "en")
        var sameSessionMdbCalls = 0
        fixtureSameSession.metaTransform = {
            it.copy(
                originalLanguage = null,
                countryLanguage = null,
                countryMetadataPresent = false,
                mdbListRatings = null,
            )
        }
        fixtureSameSession.mdbListRatingsProvider = { _, _ ->
            sameSessionMdbCalls++
            currentMdb
        }
        runCurrent()

        val play1 = com.velvet.feature.player.PlayerState(
            titleId = "movie:tt9000001",
            season = null,
            episode = null,
            initialSourceIndex = null,
            data = fixtureSameSession.real.data,
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, _, loadedItem, from, _, _ ->
                com.velvet.feature.player.PreviewEngine(
                    durationMs = loadedItem.durationMs,
                    startPositionMs = from.positionMs,
                    initialTracks = dualTracks,
                    trackPreferences = com.velvet.core.model.tracks.TrackPreferences(audioLanguages = listOf("en")),
                    titleTrackMemory = null,
                    originalLanguage = loadedItem.title.originalLanguage,
                    clock = { 0L },
                )
            },
        )
        runCurrent()
        assertEquals("Play 1 starts and stays on primed English rating", "en", play1.engine!!.tracks.audio.first { it.selected }.candidate.language)
        assertEquals(1, sameSessionMdbCalls)
        play1.release()

        // Simulate 24h ratings TTL expiry in client.meta: MDBList now reports explicit "ja".
        currentMdb = MdbListRatings(originalLanguage = "ja")
        val play2 = com.velvet.feature.player.PlayerState(
            titleId = "movie:tt9000001",
            season = null,
            episode = null,
            initialSourceIndex = null,
            data = fixtureSameSession.real.data,
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, _, loadedItem, from, _, _ ->
                com.velvet.feature.player.PreviewEngine(
                    durationMs = loadedItem.durationMs,
                    startPositionMs = from.positionMs,
                    initialTracks = dualTracks,
                    trackPreferences = com.velvet.core.model.tracks.TrackPreferences(audioLanguages = listOf("en")),
                    titleTrackMemory = null,
                    originalLanguage = loadedItem.title.originalLanguage,
                    clock = { 0L },
                )
            },
        )
        runCurrent()
        assertEquals("Play 2 on same RealData instance must revalidate ratings", 2, sameSessionMdbCalls)
        assertEquals(
            "Play 2 on same RealData instance must switch audio live to refreshed Japanese rating",
            "ja",
            play2.engine!!.tracks.audio.first { it.selected }.candidate.language,
        )
        play2.release()

        // Play 3 on same RealData instance: cached explicit "ja" is replaced by a successful refresh with
        // ambiguous country metadata (repository resolves to Unknown) -> active playback switches live back
        // to preferred English when the viewer made no manual pick.
        val play3Gate = CompletableDeferred<MdbListRatings?>()
        fixtureSameSession.mdbListRatingsProvider = { _, _ ->
            sameSessionMdbCalls++
            play3Gate.await()
        }
        val play3 = com.velvet.feature.player.PlayerState(
            titleId = "movie:tt9000001",
            season = null,
            episode = null,
            initialSourceIndex = null,
            data = fixtureSameSession.real.data,
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, _, loadedItem, from, _, _ ->
                com.velvet.feature.player.PreviewEngine(
                    durationMs = loadedItem.durationMs,
                    startPositionMs = from.positionMs,
                    initialTracks = dualTracks,
                    trackPreferences = com.velvet.core.model.tracks.TrackPreferences(audioLanguages = listOf("en")),
                    titleTrackMemory = null,
                    originalLanguage = loadedItem.title.originalLanguage,
                    clock = { 0L },
                )
            },
        )
        runCurrent()
        assertEquals("Play 3 starts on cached explicit ja", "ja", play3.engine!!.tracks.audio.first { it.selected }.candidate.language)
        play3Gate.complete(MdbListRatings(originalLanguage = null, countryLanguage = null, countryMetadataPresent = true))
        runCurrent()
        assertEquals(
            "Repository must report Unknown after ambiguous country refresh replaces explicit ja",
            com.velvet.feature.api.OriginalLanguage.Unknown,
            fixtureSameSession.real.data.titles.cachedOriginalLanguageState("movie:tt9000001"),
        )
        assertEquals(
            "Active playback must switch back to preferred English when refreshed repository state becomes Unknown",
            "en",
            play3.engine!!.tracks.audio.first { it.selected }.candidate.language,
        )
        play3.release()

        // Play 4 on same RealData instance: prime explicit "ja" again, viewer manually picks "ja" before
        // an Unknown refresh arrives -> manual audio pick must stay preserved.
        fixtureSameSession.mdbListRatingsProvider = { _, _ -> MdbListRatings(originalLanguage = "ja") }
        fixtureSameSession.real.data.titles.ratings("movie:tt9000001")
        runCurrent()
        val play4Gate = CompletableDeferred<MdbListRatings?>()
        fixtureSameSession.mdbListRatingsProvider = { _, _ -> play4Gate.await() }
        val play4 = com.velvet.feature.player.PlayerState(
            titleId = "movie:tt9000001",
            season = null,
            episode = null,
            initialSourceIndex = null,
            data = fixtureSameSession.real.data,
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, _, loadedItem, from, _, _ ->
                com.velvet.feature.player.PreviewEngine(
                    durationMs = loadedItem.durationMs,
                    startPositionMs = from.positionMs,
                    initialTracks = dualTracks,
                    trackPreferences = com.velvet.core.model.tracks.TrackPreferences(audioLanguages = listOf("en")),
                    titleTrackMemory = null,
                    originalLanguage = loadedItem.title.originalLanguage,
                    clock = { 0L },
                )
            },
        )
        runCurrent()
        // Viewer opens Audio menu and manually picks Japanese (track index 1).
        play4.onRemoteKey(com.velvet.ui.RemoteKey.Up)
        play4.onRemoteKey(com.velvet.ui.RemoteKey.Enter)
        play4.onRemoteKey(com.velvet.ui.RemoteKey.Down)
        play4.onRemoteKey(com.velvet.ui.RemoteKey.Enter)
        runCurrent()
        play4Gate.complete(MdbListRatings(originalLanguage = null, countryLanguage = null, countryMetadataPresent = true))
        runCurrent()
        assertEquals(
            "Manual viewer pick must stay preserved even when refreshed repository state becomes Unknown",
            "ja",
            play4.engine!!.tracks.audio.first { it.selected }.candidate.language,
        )
        play4.release()

        // Case 3: Direct play where expired MDBList rating was cleared on getMeta ->
        // PlayerState fetches fresh "ja" from ratings() and switches audio live to Japanese.
        val fixtureExpired = adapter(backgroundScope, dispatcher)
        val mdbGate = CompletableDeferred<MdbListRatings?>()
        fixtureExpired.metaTransform = {
            it.copy(
                originalLanguage = null,
                countryLanguage = null,
                countryMetadataPresent = true,
                mdbListRatings = null,
            )
        }
        fixtureExpired.mdbListRatingsProvider = { _, _ -> mdbGate.await() }
        runCurrent()
        val playerExpired = com.velvet.feature.player.PlayerState(
            titleId = "movie:tt9000001",
            season = null,
            episode = null,
            initialSourceIndex = null,
            data = fixtureExpired.real.data,
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, _, loadedItem, from, _, _ ->
                com.velvet.feature.player.PreviewEngine(
                    durationMs = loadedItem.durationMs,
                    startPositionMs = from.positionMs,
                    initialTracks = dualTracks,
                    trackPreferences = com.velvet.core.model.tracks.TrackPreferences(audioLanguages = listOf("en")),
                    titleTrackMemory = null,
                    originalLanguage = loadedItem.title.originalLanguage,
                    clock = { 0L },
                )
            },
        )
        runCurrent()
        assertEquals("en", playerExpired.engine!!.tracks.audio.first { it.selected }.candidate.language)
        mdbGate.complete(MdbListRatings(originalLanguage = "ja"))
        runCurrent()
        assertEquals(
            "Direct play after expired rating refresh must switch audio live to Japanese",
            "ja",
            playerExpired.engine!!.tracks.audio.first { it.selected }.candidate.language,
        )
        playerExpired.release()
    }
}
