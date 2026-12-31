package com.velvet.core.data

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.AddonDescriptor
import com.velvet.core.model.AddonManifest
import com.velvet.core.model.CatalogRef
import com.velvet.core.model.ManifestCatalog
import com.velvet.core.model.ManifestCatalogExtra
import com.velvet.core.model.ManifestResource
import com.velvet.core.model.MetaItem
import com.velvet.core.model.MetaPreview
import com.velvet.core.model.TraktClientCredentials
import com.velvet.core.storage.data.InstalledAddonEntity
import com.velvet.core.storage.data.SecretCipher
import com.velvet.core.storage.data.SecureCredentialsStore
import com.velvet.core.storage.data.VelvetDataDatabase
import com.velvet.core.stremio.MdbListClient
import com.velvet.core.stremio.StremioAccountClient
import com.velvet.core.stremio.StremioAddonClient
import com.velvet.core.stremio.TraktClient
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RatingsCacheTest {
    private lateinit var addonServer: MockWebServer
    private lateinit var traktServer: MockWebServer
    private lateinit var mdbServer: MockWebServer
    private lateinit var db: VelvetDataDatabase
    private lateinit var creds: SecureCredentialsStore
    private val clock = AtomicLong(1_760_000_000_000L)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val testCipher = object : SecretCipher {
        override fun encrypt(plaintext: String): String =
            Base64.encodeToString(plaintext.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

        override fun decrypt(ciphertext: String): String =
            String(Base64.decode(ciphertext, Base64.NO_WRAP), Charsets.UTF_8)
    }

    private fun buildClient(
        defaultTraktClientId: String = "",
        mdbListApiKey: String = "",
        accountClient: StremioAccountClient = StremioAccountClient(),
    ): DefaultVelvetDataClient = DefaultVelvetDataClient.createForTesting(
        database = db,
        credentialsStore = creds,
        addonClient = StremioAddonClient(),
        accountClient = accountClient,
        traktClient = TraktClient(
            apiBaseUrl = traktServer.url("/").toString().trimEnd('/'),
            authBaseUrl = traktServer.url("/").toString().trimEnd('/'),
        ),
        mdbListClient = MdbListClient(
            apiBaseUrl = mdbServer.url("/").toString().trimEnd('/'),
            minRequestIntervalMs = 0L,
        ),
        defaultTraktClientId = defaultTraktClientId,
        mdbListApiKey = mdbListApiKey,
        clockMs = { clock.get() },
    )

    @Before
    fun setUp() {
        addonServer = MockWebServer().apply { start() }
        traktServer = MockWebServer().apply { start() }
        mdbServer = MockWebServer().apply { start() }
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = VelvetDataDatabase.createInMemory(context)
        val prefsName = "ratings_cache_test_${System.nanoTime()}"
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit().clear().commit()
        creds = SecureCredentialsStore(context, cipher = testCipher, prefsName = prefsName)
    }

    @After
    fun tearDown() {
        db.close()
        addonServer.shutdown()
        traktServer.shutdown()
        mdbServer.shutdown()
    }

    private suspend fun installMetaAddon(resource: String = "meta") {
        val descriptor = AddonDescriptor(
            transportUrl = addonServer.url("/manifest.json").toString(),
            manifest = AddonManifest(
                id = "cinemeta.test",
                version = "1.0.0",
                name = "Cinemeta Test",
                types = listOf("movie", "series"),
                resources = listOf(ManifestResource(resource)),
            ),
        )
        db.installedAddonDao().replaceAll(
            listOf(
                InstalledAddonEntity(
                    transportUrl = descriptor.transportUrl,
                    addonId = descriptor.manifest.id,
                    orderIndex = 0,
                    descriptorJson = json.encodeToString(AddonDescriptor.serializer(), descriptor),
                    updatedAtMs = clock.get(),
                ),
            ),
        )
    }

    @Test
    fun traktAndMdbListMakeZeroRequestsWhenKeysAreNotConfigured() = runTest {
        installMetaAddon()
        val client = buildClient(defaultTraktClientId = "", mdbListApiKey = "")
        addonServer.enqueue(
            MockResponse().setBody(
                """{"meta":{"id":"tt1234567","type":"movie","name":"Orbit","imdbRating":"9.3"}}""",
            ),
        )

        val meta = client.meta.getMeta("movie", "tt1234567")
        assertEquals("9.3", meta?.imdbRating)
        assertNull(meta?.traktRating)
        assertNull(meta?.mdbListRatings)

        assertNull(client.meta.getTraktRating("movie", "tt1234567"))
        assertNull(client.meta.getMdbListRatings("movie", "tt1234567"))
        assertEquals("no Trakt HTTP request when unconfigured", 0, traktServer.requestCount)
        assertEquals("no MDBList HTTP request when unconfigured", 0, mdbServer.requestCount)
    }

    @Test
    fun buildTimeKeysFetchOnceCache24HoursInRoomAndSurvive6HourMetaRefresh() = runTest {
        installMetaAddon()
        val client = buildClient(defaultTraktClientId = "build-trakt-id", mdbListApiKey = "build-mdb-key")

        addonServer.enqueue(
            MockResponse().setBody(
                """{"meta":{"id":"tt1234567","type":"movie","name":"Orbit","imdbRating":"9.3"}}""",
            ),
        )
        traktServer.enqueue(MockResponse().setBody("""{"rating":8.74,"votes":12345}"""))
        mdbServer.enqueue(
            MockResponse().setBody(
                """{"ratings":[{"source":"trakt","value":85,"votes":40000},{"source":"tomatoes","value":94,"votes":210},{"source":"tomatoesaudience","value":91,"votes":50000},{"source":"imdb","value":9.2,"votes":300000},{"source":"metacritic","value":84,"votes":45}]}""",
            ),
        )

        val initialMeta = client.meta.getMeta("movie", "tt1234567")
        assertEquals("9.3", initialMeta?.imdbRating)

        val trakt = client.meta.getTraktRating("movie", "tt1234567")
        val mdb = client.meta.getMdbListRatings("movie", "tt1234567")
        assertNotNull(trakt)
        assertNotNull(mdb)
        assertEquals(8.74, trakt!!.rating, 0.0001)
        assertEquals(8.5, mdb!!.trakt!!, 0.001)
        assertEquals(40000, mdb.traktVotes)
        assertEquals(94, mdb.rtCritics)
        assertEquals(91, mdb.rtAudience)
        assertEquals(9.2, mdb.imdb!!, 0.001)
        assertEquals(84, mdb.metacritic)
        assertEquals(1, traktServer.requestCount)
        assertEquals(1, mdbServer.requestCount)

        // Advance 12 hours (past 6h meta TTL, still inside 24h ratings TTL) on a fresh client reading the same DB.
        clock.addAndGet(12L * 60L * 60L * 1000L)
        addonServer.enqueue(
            MockResponse().setBody(
                """{"meta":{"id":"tt1234567","type":"movie","name":"Orbit","imdbRating":"9.3"}}""",
            ),
        )
        val secondClient = buildClient(defaultTraktClientId = "build-trakt-id", mdbListApiKey = "build-mdb-key")
        val refreshedMeta = secondClient.meta.getMeta("movie", "tt1234567")
        assertEquals("refreshed meta preserves cached Trakt rating", 8.74, refreshedMeta?.traktRating ?: 0.0, 0.0001)
        assertEquals("refreshed meta preserves cached MDBList ratings", 94, refreshedMeta?.mdbListRatings?.rtCritics)

        val secondTrakt = secondClient.meta.getTraktRating("movie", "tt1234567")
        val secondMdb = secondClient.meta.getMdbListRatings("movie", "tt1234567")
        assertEquals(trakt, secondTrakt)
        assertEquals(mdb, secondMdb)
        assertEquals("cached Trakt retains original fetch timestamp", 1_760_000_000_000L, secondTrakt?.fetchedAtMs)
        assertEquals("cached MDBList retains original fetch timestamp", 1_760_000_000_000L, secondMdb?.fetchedAtMs)
        assertEquals("no Trakt refetch inside 24h cache window", 1, traktServer.requestCount)
        assertEquals("no MDBList refetch inside 24h cache window", 1, mdbServer.requestCount)

        // Advance another 13 hours (25h total, past 24h ratings TTL) -> fetches fresh ratings.
        clock.addAndGet(13L * 60L * 60L * 1000L)
        traktServer.enqueue(MockResponse().setBody("""{"rating":8.81,"votes":13000}"""))
        mdbServer.enqueue(MockResponse().setBody("""{"ratings":[{"source":"tomatoes","value":95,"votes":220}]}"""))

        val updatedTrakt = secondClient.meta.getTraktRating("movie", "tt1234567")
        val updatedMdb = secondClient.meta.getMdbListRatings("movie", "tt1234567")
        assertEquals(8.81, updatedTrakt!!.rating, 0.0001)
        assertEquals(95, updatedMdb!!.rtCritics)
        assertEquals(clock.get(), updatedTrakt.fetchedAtMs)
        assertEquals(clock.get(), updatedMdb.fetchedAtMs)
        assertEquals(2, traktServer.requestCount)
        assertEquals(2, mdbServer.requestCount)
    }

    @Test
    fun userConfiguredTraktCredentialsWorkEvenWithoutBuildTimeClientId() = runTest {
        installMetaAddon()
        val client = buildClient(defaultTraktClientId = "", mdbListApiKey = "")
        client.account.configureTraktCredentials(TraktClientCredentials(clientId = "user-trakt-id", clientSecret = "user-secret"))
        traktServer.enqueue(MockResponse().setBody("""{"rating":8.5,"votes":500}"""))

        val rating = client.meta.getTraktRating("movie", "tt1234567")
        assertEquals(8.5, rating!!.rating, 0.0001)
        assertEquals("user-trakt-id", traktServer.takeRequest().getHeader("trakt-api-key"))
    }

    @Test
    fun overlappingMetaLookupsPreserveExplicitLanguageInRoomAcrossRestart() = runBlocking {
        installMetaAddon()
        val client = buildClient(defaultTraktClientId = "", mdbListApiKey = "")

        // Two overlapping uncached meta lookups for the same title: both miss Room before either writes,
        // first finishes with explicit French, second finishes later with only country="Japan".
        // Room must retain explicit "fr" after restart.
        val bothInFlight = java.util.concurrent.CountDownLatch(2)
        val allowSecond = java.util.concurrent.CountDownLatch(1)
        val callCount = java.util.concurrent.atomic.AtomicInteger(0)
        addonServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                val n = callCount.incrementAndGet()
                bothInFlight.countDown()
                check(bothInFlight.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    "Expected both overlapping meta requests in flight"
                }
                return if (n == 1) {
                    MockResponse().setBody("""{"meta":{"id":"tt9999051","type":"movie","name":"Overlap Fixture","language":"French"}}""")
                } else {
                    check(allowSecond.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
                        "Timed out waiting to release second meta response"
                    }
                    MockResponse().setBody("""{"meta":{"id":"tt9999051","type":"movie","name":"Overlap Fixture","country":"Japan"}}""")
                }
            }
        }

        val firstDone = CompletableDeferred<MetaItem?>()
        val secondDone = CompletableDeferred<MetaItem?>()
        val firstJob = async(Dispatchers.IO) {
            val res = client.meta.getMeta("movie", "tt9999051")
            if (!firstDone.complete(res)) secondDone.complete(res)
            res
        }
        val secondJob = async(Dispatchers.IO) {
            val res = client.meta.getMeta("movie", "tt9999051")
            if (!firstDone.complete(res)) secondDone.complete(res)
            res
        }

        val first = firstDone.await()
        assertEquals("fr", first?.originalLanguage)
        allowSecond.countDown()
        val second = secondDone.await()
        firstJob.await()
        secondJob.await()
        assertEquals("overlapping lookup must merge with fresh Room row and preserve fr", "fr", second?.originalLanguage)
        assertEquals("both overlapping HTTP lookups ran", 2, callCount.get())

        // Fresh client reading the same Room DB (no more network calls) must read "fr", not "ja".
        val restarted = buildClient(defaultTraktClientId = "", mdbListApiKey = "")
        val fromRoom = restarted.meta.getMeta("movie", "tt9999051")
        assertEquals("Room row must retain explicit fr after restart", "fr", fromRoom?.originalLanguage)
        assertEquals("restarted client served from fresh Room cache without extra HTTP call", 2, callCount.get())
    }

    @Test
    fun delayedLowerPriorityMetaAddonUpdatesRoomAndEmitsMetaUpdate() = runBlocking {
        val secondaryServer = MockWebServer().apply { start() }
        val allowSecondary = java.util.concurrent.CountDownLatch(1)
        val secondaryRequested = java.util.concurrent.CountDownLatch(1)
        try {
            val primaryDescriptor = AddonDescriptor(
                transportUrl = addonServer.url("/manifest.json").toString(),
                manifest = AddonManifest(
                    id = "meta.primary",
                    version = "1.0.0",
                    name = "Primary Meta",
                    types = listOf("movie"),
                    resources = listOf(ManifestResource("meta")),
                ),
            )
            val secondaryDescriptor = AddonDescriptor(
                transportUrl = secondaryServer.url("/manifest.json").toString(),
                manifest = AddonManifest(
                    id = "meta.secondary",
                    version = "1.0.0",
                    name = "Secondary Meta",
                    types = listOf("movie"),
                    resources = listOf(ManifestResource("meta")),
                ),
            )
            db.installedAddonDao().replaceAll(
                listOf(
                    InstalledAddonEntity(
                        transportUrl = primaryDescriptor.transportUrl,
                        addonId = primaryDescriptor.manifest.id,
                        orderIndex = 0,
                        descriptorJson = json.encodeToString(AddonDescriptor.serializer(), primaryDescriptor),
                        updatedAtMs = clock.get(),
                    ),
                    InstalledAddonEntity(
                        transportUrl = secondaryDescriptor.transportUrl,
                        addonId = secondaryDescriptor.manifest.id,
                        orderIndex = 1,
                        descriptorJson = json.encodeToString(AddonDescriptor.serializer(), secondaryDescriptor),
                        updatedAtMs = clock.get(),
                    ),
                ),
            )

            addonServer.enqueue(
                MockResponse().setBody("""{"meta":{"id":"tt9999052","type":"movie","name":"Primary Display","country":"Japan"}}"""),
            )
            secondaryServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    secondaryRequested.countDown()
                    allowSecondary.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    return MockResponse().setBody("""{"meta":{"id":"tt9999052","type":"movie","name":"Secondary Display","language":"French"}}""")
                }
            }

            val client = buildClient(defaultTraktClientId = "", mdbListApiKey = "")
            val lateEmission = CompletableDeferred<MetaUpdate>()
            val collector = launch(Dispatchers.IO) {
                client.meta.observeMetaUpdates().collect {
                    if (it.item.originalLanguage != null) lateEmission.complete(it)
                }
            }
            try {
                // Primary returns promptly with country fallback while secondary is still blocked.
                val initial = client.meta.getMeta("movie", "tt9999052")
                assertEquals("Primary Display", initial?.name)
                assertNull(initial?.originalLanguage)
                assertEquals("ja", initial?.countryLanguage)
                assertEquals("secondary addon request started in parallel", true, secondaryRequested.await(3, java.util.concurrent.TimeUnit.SECONDS))

                // Release slower lower-priority addon -> updates Room and emits live meta update.
                allowSecondary.countDown()
                val emitted = withTimeout(5_000L) { lateEmission.await() }
                assertEquals("Primary Display", emitted.item.name)
                assertEquals("fr", emitted.item.originalLanguage)

                // Fresh client reading Room sees explicit "fr" without extra HTTP requests.
                val restarted = buildClient(defaultTraktClientId = "", mdbListApiKey = "")
                val fromRoom = restarted.meta.getMeta("movie", "tt9999052")
                assertEquals("fr", fromRoom?.originalLanguage)
                assertEquals(1, addonServer.requestCount)
                assertEquals(1, secondaryServer.requestCount)
            } finally {
                collector.cancel()
                client.closeActor()
            }
        } finally {
            allowSecondary.countDown()
            secondaryServer.shutdown()
        }
    }

    @Test
    fun restartDuringIncompleteLowerPriorityLookupRetriesAddonAndResolvesLanguage() = runBlocking {
        val secondaryServer = MockWebServer().apply { start() }
        val blockFirstRunSecondary = java.util.concurrent.CountDownLatch(1)
        val firstRunSecondaryHit = java.util.concurrent.CountDownLatch(1)
        val secondaryCalls = java.util.concurrent.atomic.AtomicInteger(0)
        try {
            val primaryDescriptor = AddonDescriptor(
                transportUrl = addonServer.url("/manifest.json").toString(),
                manifest = AddonManifest(
                    id = "meta.primary",
                    version = "1.0.0",
                    name = "Primary Meta",
                    types = listOf("movie"),
                    resources = listOf(ManifestResource("meta")),
                ),
            )
            val secondaryDescriptor = AddonDescriptor(
                transportUrl = secondaryServer.url("/manifest.json").toString(),
                manifest = AddonManifest(
                    id = "meta.secondary",
                    version = "1.0.0",
                    name = "Secondary Meta",
                    types = listOf("movie"),
                    resources = listOf(ManifestResource("meta")),
                ),
            )
            db.installedAddonDao().replaceAll(
                listOf(
                    InstalledAddonEntity(
                        transportUrl = primaryDescriptor.transportUrl,
                        addonId = primaryDescriptor.manifest.id,
                        orderIndex = 0,
                        descriptorJson = json.encodeToString(AddonDescriptor.serializer(), primaryDescriptor),
                        updatedAtMs = clock.get(),
                    ),
                    InstalledAddonEntity(
                        transportUrl = secondaryDescriptor.transportUrl,
                        addonId = secondaryDescriptor.manifest.id,
                        orderIndex = 1,
                        descriptorJson = json.encodeToString(AddonDescriptor.serializer(), secondaryDescriptor),
                        updatedAtMs = clock.get(),
                    ),
                ),
            )

            addonServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse =
                    MockResponse().setBody("""{"meta":{"id":"tt9999053","type":"movie","name":"Restart Fixture","country":"Japan"}}""")
            }
            secondaryServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    val call = secondaryCalls.incrementAndGet()
                    if (call == 1) {
                        firstRunSecondaryHit.countDown()
                        blockFirstRunSecondary.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    return MockResponse().setBody("""{"meta":{"id":"tt9999053","type":"movie","name":"Restart Secondary","language":"French"}}""")
                }
            }

            // First run: primary responds fast with country="Japan", app exits before secondary answers.
            val firstClient = buildClient(defaultTraktClientId = "", mdbListApiKey = "")
            val initial = firstClient.meta.getMeta("movie", "tt9999053")
            assertNull(initial?.originalLanguage)
            assertEquals("ja", initial?.countryLanguage)
            assertEquals(true, firstRunSecondaryHit.await(3, java.util.concurrent.TimeUnit.SECONDS))
            firstClient.closeActor()
            blockFirstRunSecondary.countDown()

            // Second run (restarted within 6h TTL): incomplete Room row must NOT suppress retrying secondary addon.
            val secondClient = buildClient(defaultTraktClientId = "", mdbListApiKey = "")
            val lateAfterRestart = CompletableDeferred<MetaUpdate>()
            val collector = launch(Dispatchers.IO) {
                secondClient.meta.observeMetaUpdates().collect {
                    if (it.item.originalLanguage != null) lateAfterRestart.complete(it)
                }
            }
            try {
                val afterRestart = secondClient.meta.getMeta("movie", "tt9999053")
                val resolvedLang = afterRestart?.originalLanguage
                    ?: withTimeout(5_000L) { lateAfterRestart.await() }.item.originalLanguage
                assertEquals("Restart after interrupted lookup must resolve explicit fr from secondary addon", "fr", resolvedLang)
            } finally {
                collector.cancel()
                secondClient.closeActor()
            }

            // Third run (now complete in Room): served directly from cache with no extra HTTP requests.
            val primaryCountBeforeThird = addonServer.requestCount
            val secondaryCountBeforeThird = secondaryServer.requestCount
            val thirdClient = buildClient(defaultTraktClientId = "", mdbListApiKey = "")
            try {
                val cached = thirdClient.meta.getMeta("movie", "tt9999053")
                assertEquals("fr", cached?.originalLanguage)
                assertEquals(primaryCountBeforeThird, addonServer.requestCount)
                assertEquals(secondaryCountBeforeThird, secondaryServer.requestCount)
            } finally {
                thirdClient.closeActor()
            }
        } finally {
            blockFirstRunSecondary.countDown()
            secondaryServer.shutdown()
        }
    }

    @Test
    fun legacyRoomRowRefetchesCountryOnUpgradeAndOverlappingLateCompletionPreservesPendingFlag() = runBlocking {
        // 1. Pre-0.6.2 Room row (missing countryMetadataPresent key) must refetch once on upgrade instead of
        // serving missing country metadata for 6 hours — even if a Trakt ratings write re-encodes the row first.
        installMetaAddon()
        val legacyJson = """{"id":"tt9999054","type":"movie","name":"Legacy Cached Movie"}"""
        db.metaCacheDao().upsert(
            com.velvet.core.storage.data.MetaCacheEntity(
                cacheKey = "movie|tt9999054",
                type = "movie",
                id = "tt9999054",
                metaJson = legacyJson,
                fetchedAtMs = clock.get(),
            ),
        )
        traktServer.enqueue(MockResponse().setBody("""{"rating":8.6,"votes":1200}"""))
        addonServer.enqueue(
            MockResponse().setBody("""{"meta":{"id":"tt9999054","type":"movie","name":"Legacy Cached Movie","country":"Japan"}}"""),
        )
        val upgradeClient = buildClient(defaultTraktClientId = "trakt-test-key", mdbListApiKey = "")
        try {
            // Ratings write hits legacy row BEFORE getMeta -> must keep the row eligible for upgrade refetch.
            val ratingBeforeMeta = upgradeClient.meta.getTraktRating("movie", "tt9999054")
            assertEquals(8.6, ratingBeforeMeta!!.rating, 0.0001)

            // The rewritten row awaits its language: it is shown at once, and the refetch arrives as an update.
            val refreshed = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { upgradeClient.meta.observeMetaUpdates().first { it.item.id == "tt9999054" } }
            assertEquals("Legacy Cached Movie", upgradeClient.meta.getMeta("movie", "tt9999054")?.name)
            val upgraded = withTimeout(5_000L) { refreshed.await() }.item
            assertEquals("Upgraded read after ratings write must refetch and recover ja country fallback", "ja", upgraded.countryLanguage)
            assertEquals("Upgraded read preserves Trakt rating", 8.6, upgraded.traktRating ?: 0.0, 0.0001)
            assertEquals(1, addonServer.requestCount)

            // Subsequent read on a fresh client serves upgraded row from Room with zero extra HTTP calls.
            val afterUpgrade = buildClient(defaultTraktClientId = "trakt-test-key", mdbListApiKey = "")
            try {
                val cached = afterUpgrade.meta.getMeta("movie", "tt9999054")
                assertEquals("ja", cached?.countryLanguage)
                assertEquals(1, addonServer.requestCount)
            } finally {
                afterUpgrade.closeActor()
            }

            // 1b. Legacy pre-0.6.2 row containing stale originalLanguage="en" must be replaced by fresh addon
            // explicit "ja" on upgrade instead of preserving the legacy "en".
            val legacyWrongLangJson = """{"id":"tt9999057","type":"movie","name":"Legacy Wrong Lang","originalLanguage":"en"}"""
            db.metaCacheDao().upsert(
                com.velvet.core.storage.data.MetaCacheEntity(
                    cacheKey = "movie|tt9999057",
                    type = "movie",
                    id = "tt9999057",
                    metaJson = legacyWrongLangJson,
                    fetchedAtMs = clock.get(),
                ),
            )
            addonServer.enqueue(
                MockResponse().setBody("""{"meta":{"id":"tt9999057","type":"movie","name":"Legacy Wrong Lang","language":"Japanese"}}"""),
            )
            val correction = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { upgradeClient.meta.observeMetaUpdates().first { it.item.id == "tt9999057" } }
            upgradeClient.meta.getMeta("movie", "tt9999057")
            val corrected = withTimeout(5_000L) { correction.await() }.item
            assertEquals("Upgrade refetch must adopt corrected addon language ja over legacy en", "ja", corrected.originalLanguage)
            val verifyCorrected = buildClient(defaultTraktClientId = "trakt-test-key", mdbListApiKey = "")
            try {
                assertEquals("ja", verifyCorrected.meta.getMeta("movie", "tt9999057")?.originalLanguage)
            } finally {
                verifyCorrected.closeActor()
            }
        } finally {
            upgradeClient.closeActor()
        }

        // 2. Overlapping lookups: lookup 1's secondary returns 404 while lookup 2's secondary is still blocked.
        // Lookup 1's onLateComplete must NOT clear languageLookupPending while lookup 2 is still active, so
        // an app exit before lookup 2 completes still retries secondary on restart.
        val secondaryServer = MockWebServer().apply { start() }
        val bothPrimaryInFlight = java.util.concurrent.CountDownLatch(2)
        val bothSecondaryHit = java.util.concurrent.CountDownLatch(2)
        val allowFirstSecondary = java.util.concurrent.CountDownLatch(1)
        val firstSecondaryReleased = java.util.concurrent.CountDownLatch(1)
        val blockSecondSecondary = java.util.concurrent.CountDownLatch(1)
        val secondaryCall = java.util.concurrent.atomic.AtomicInteger(0)
        try {
            val primaryDescriptor = AddonDescriptor(
                transportUrl = addonServer.url("/manifest.json").toString(),
                manifest = AddonManifest(
                    id = "meta.primary.ov",
                    version = "1.0.0",
                    name = "Primary Meta",
                    types = listOf("movie"),
                    resources = listOf(ManifestResource("meta")),
                ),
            )
            val secondaryDescriptor = AddonDescriptor(
                transportUrl = secondaryServer.url("/manifest.json").toString(),
                manifest = AddonManifest(
                    id = "meta.secondary.ov",
                    version = "1.0.0",
                    name = "Secondary Meta",
                    types = listOf("movie"),
                    resources = listOf(ManifestResource("meta")),
                ),
            )
            db.installedAddonDao().replaceAll(
                listOf(
                    InstalledAddonEntity(
                        transportUrl = primaryDescriptor.transportUrl,
                        addonId = primaryDescriptor.manifest.id,
                        orderIndex = 0,
                        descriptorJson = json.encodeToString(AddonDescriptor.serializer(), primaryDescriptor),
                        updatedAtMs = clock.get(),
                    ),
                    InstalledAddonEntity(
                        transportUrl = secondaryDescriptor.transportUrl,
                        addonId = secondaryDescriptor.manifest.id,
                        orderIndex = 1,
                        descriptorJson = json.encodeToString(AddonDescriptor.serializer(), secondaryDescriptor),
                        updatedAtMs = clock.get(),
                    ),
                ),
            )

            addonServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    if (request.path?.contains("tt9999055") == true) {
                        bothPrimaryInFlight.countDown()
                        bothPrimaryInFlight.await(3, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    return MockResponse().setBody("""{"meta":{"id":"tt9999055","type":"movie","name":"Overlap Pending","country":"Japan"}}""")
                }
            }
            secondaryServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    if (request.path?.contains("tt9999056") == true) {
                        return MockResponse().setResponseCode(404)
                    }
                    return when (secondaryCall.incrementAndGet()) {
                        1 -> {
                            bothSecondaryHit.countDown()
                            allowFirstSecondary.await(5, java.util.concurrent.TimeUnit.SECONDS)
                            firstSecondaryReleased.countDown()
                            MockResponse().setResponseCode(404)
                        }
                        2 -> {
                            bothSecondaryHit.countDown()
                            blockSecondSecondary.await(5, java.util.concurrent.TimeUnit.SECONDS)
                            MockResponse().setResponseCode(404)
                        }
                        else -> MockResponse().setBody("""{"meta":{"id":"tt9999055","type":"movie","name":"Overlap Secondary","language":"French"}}""")
                    }
                }
            }

            val overlapClient = buildClient(defaultTraktClientId = "", mdbListApiKey = "")
            val j1 = async(Dispatchers.IO) { overlapClient.meta.getMeta("movie", "tt9999055") }
            val j2 = async(Dispatchers.IO) { overlapClient.meta.getMeta("movie", "tt9999055") }
            j1.await()
            j2.await()
            assertEquals(true, bothSecondaryHit.await(3, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(2, overlapClient.pendingLateMetaCountForTesting("movie|tt9999055"))
            allowFirstSecondary.countDown()
            assertEquals(true, firstSecondaryReleased.await(3, java.util.concurrent.TimeUnit.SECONDS))
            // Wait deterministically until lookup 1's onLateComplete has decremented the refcount from 2 to 1.
            withTimeout(3_000L) {
                while (overlapClient.pendingLateMetaCountForTesting("movie|tt9999055") > 1) {
                    kotlinx.coroutines.delay(15L)
                }
            }
            assertEquals(1, overlapClient.pendingLateMetaCountForTesting("movie|tt9999055"))
            val rowMidOverlap = db.metaCacheDao().get("movie|tt9999055")
            val parsedMidOverlap = json.decodeFromString(MetaItem.serializer(), rowMidOverlap!!.metaJson)
            assertEquals("languageLookupPending must remain true while second overlapping lookup is active", true, parsedMidOverlap.languageLookupPending)
            overlapClient.closeActor()
            blockSecondSecondary.countDown()

            // Restart recovers explicit "fr" from the secondary addon.
            val restarted = buildClient(defaultTraktClientId = "", mdbListApiKey = "")
            val lateRecovered = CompletableDeferred<MetaUpdate>()
            val collector = launch(Dispatchers.IO) {
                restarted.meta.observeMetaUpdates().collect {
                    if (it.item.originalLanguage != null) lateRecovered.complete(it)
                }
            }
            try {
                val afterRestart = restarted.meta.getMeta("movie", "tt9999055")
                val resolved = afterRestart?.originalLanguage
                    ?: withTimeout(5_000L) { lateRecovered.await() }.item.originalLanguage
                assertEquals("fr", resolved)
            } finally {
                collector.cancel()
                restarted.closeActor()
            }

            // 3. When a lower-priority addon finishes cleanly without an explicit language (404),
            // onLateComplete clears languageLookupPending so the next restart serves from Room with zero extra HTTP calls.
            addonServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse =
                    MockResponse().setBody("""{"meta":{"id":"tt9999056","type":"movie","name":"No Lang Secondary","country":"Japan"}}""")
            }
            val cleanClient = buildClient(defaultTraktClientId = "", mdbListApiKey = "")
            try {
                val initial = cleanClient.meta.getMeta("movie", "tt9999056")
                assertEquals("ja", initial?.countryLanguage)
                // Wait for onLateComplete to clear languageLookupPending in Room.
                withTimeout(3_000L) {
                    while (true) {
                        val r = db.metaCacheDao().get("movie|tt9999056")
                        val p = r?.let { json.decodeFromString(MetaItem.serializer(), it.metaJson) }
                        if (p != null && !p.languageLookupPending) break
                        kotlinx.coroutines.delay(25L)
                    }
                }
            } finally {
                cleanClient.closeActor()
            }
            val primaryBeforeCached = addonServer.requestCount
            val secondaryBeforeCached = secondaryServer.requestCount
            val cachedClient = buildClient(defaultTraktClientId = "", mdbListApiKey = "")
            try {
                val cached = cachedClient.meta.getMeta("movie", "tt9999056")
                assertEquals("ja", cached?.countryLanguage)
                assertEquals(primaryBeforeCached, addonServer.requestCount)
                assertEquals(secondaryBeforeCached, secondaryServer.requestCount)
            } finally {
                cachedClient.closeActor()
            }

            // 3b. Unlike 404, a secondary addon timeout is transient and must keep languageLookupPending=true
            // in Room so that restarting after the secondary addon recovers retrieves explicit "ja".
            addonServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse =
                    MockResponse().setBody("""{"meta":{"id":"tt9999081","type":"movie","name":"Timeout Retry Fixture"}}""")
            }
            val secondaryTimeoutAttempt = java.util.concurrent.atomic.AtomicInteger(0)
            secondaryServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse =
                    if (secondaryTimeoutAttempt.incrementAndGet() == 1) {
                        MockResponse()
                            .setHeadersDelay(800L, java.util.concurrent.TimeUnit.MILLISECONDS)
                            .setBody("""{"meta":{"id":"tt9999081","type":"movie","name":"Slow Secondary","language":"Japanese"}}""")
                    } else {
                        MockResponse()
                            .setBody("""{"meta":{"id":"tt9999081","type":"movie","name":"Recovered Secondary","language":"Japanese"}}""")
                    }
            }
            val timeoutClient = DefaultVelvetDataClient.createForTesting(
                database = db,
                credentialsStore = creds,
                addonClient = StremioAddonClient(defaultTimeoutMs = 250L),
                accountClient = StremioAccountClient(),
                traktClient = TraktClient(
                    apiBaseUrl = traktServer.url("/").toString().trimEnd('/'),
                    authBaseUrl = traktServer.url("/").toString().trimEnd('/'),
                ),
                mdbListClient = MdbListClient(
                    apiBaseUrl = mdbServer.url("/").toString().trimEnd('/'),
                    minRequestIntervalMs = 0L,
                ),
                defaultTraktClientId = "",
                mdbListApiKey = "",
                clockMs = { clock.get() },
            )
            try {
                val initialTimeout = timeoutClient.meta.getMeta("movie", "tt9999081")
                assertNull(initialTimeout?.originalLanguage)
                // Wait for the timed-out secondary watcher to finish and invoke onLateComplete(false).
                withTimeout(3_000L) {
                    while (timeoutClient.pendingLateMetaCountForTesting("movie|tt9999081") > 0) {
                        kotlinx.coroutines.delay(20L)
                    }
                }
                val rowAfterTimeout = db.metaCacheDao().get("movie|tt9999081")!!
                val parsedAfterTimeout = json.decodeFromString(MetaItem.serializer(), rowAfterTimeout.metaJson)
                assertEquals(
                    "Transient secondary timeout must keep languageLookupPending=true for retry after restart",
                    true,
                    parsedAfterTimeout.languageLookupPending,
                )
            } finally {
                timeoutClient.closeActor()
            }

            // Restart after the secondary addon recovers -> must retry and retrieve explicit "ja".
            val recoveredTimeoutClient = buildClient(defaultTraktClientId = "", mdbListApiKey = "")
            val lateRecoveredJa = CompletableDeferred<MetaUpdate>()
            val timeoutRecoveryCollector = launch(Dispatchers.IO) {
                recoveredTimeoutClient.meta.observeMetaUpdates().collect {
                    if (it.item.id == "tt9999081" && it.item.originalLanguage != null) lateRecoveredJa.complete(it)
                }
            }
            try {
                val afterTimeoutRestart = recoveredTimeoutClient.meta.getMeta("movie", "tt9999081")
                val resolvedAfterTimeout = afterTimeoutRestart?.originalLanguage
                    ?: withTimeout(5_000L) { lateRecoveredJa.await() }.item.originalLanguage
                assertEquals(
                    "Restart after secondary timeout must recover explicit ja",
                    "ja",
                    resolvedAfterTimeout,
                )
            } finally {
                timeoutRecoveryCollector.cancel()
                recoveredTimeoutClient.closeActor()
            }

            // 4. Overlapping lookups where lookup 1 receives explicit "fr" whose Room write fails, and lookup 2's
            // secondary finishes with 404 -> lookup 2's onLateComplete(true) must NOT clear languageLookupPending,
            // so restarting recovers explicit "fr".
            val failTriggerSql =
                "CREATE TRIGGER fail_late_fr_write BEFORE INSERT ON meta_cache " +
                    "WHEN NEW.id = 'tt9999058' AND NEW.metaJson LIKE '%\"originalLanguage\":\"fr\"%' " +
                    "BEGIN SELECT RAISE(ABORT, 'simulated Room write failure'); END;"
            db.openHelper.writableDatabase.execSQL(failTriggerSql)
            val bothFailPrimary = java.util.concurrent.CountDownLatch(2)
            addonServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    if (bothFailPrimary.count > 0) {
                        bothFailPrimary.countDown()
                        bothFailPrimary.await(3, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    return MockResponse().setBody("""{"meta":{"id":"tt9999058","type":"movie","name":"Write Fail Fixture","country":"Japan"}}""")
                }
            }
            val bothFailSecondaryHit = java.util.concurrent.CountDownLatch(2)
            val allowFirstFailSecondary = java.util.concurrent.CountDownLatch(1)
            val allowSecond404Secondary = java.util.concurrent.CountDownLatch(1)
            val failSecondaryCalls = java.util.concurrent.atomic.AtomicInteger(0)
            secondaryServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    return when (failSecondaryCalls.incrementAndGet()) {
                        1 -> {
                            bothFailSecondaryHit.countDown()
                            allowFirstFailSecondary.await(5, java.util.concurrent.TimeUnit.SECONDS)
                            MockResponse().setBody("""{"meta":{"id":"tt9999058","type":"movie","name":"Write Fail Secondary","language":"French"}}""")
                        }
                        2 -> {
                            bothFailSecondaryHit.countDown()
                            allowSecond404Secondary.await(5, java.util.concurrent.TimeUnit.SECONDS)
                            MockResponse().setResponseCode(404)
                        }
                        else -> MockResponse().setBody("""{"meta":{"id":"tt9999058","type":"movie","name":"Write Fail Secondary","language":"French"}}""")
                    }
                }
            }
            val writeFailClient = buildClient(defaultTraktClientId = "", mdbListApiKey = "")
            try {
                val f1 = async(Dispatchers.IO) { writeFailClient.meta.getMeta("movie", "tt9999058") }
                val f2 = async(Dispatchers.IO) { writeFailClient.meta.getMeta("movie", "tt9999058") }
                assertEquals("ja", f1.await()?.countryLanguage)
                assertEquals("ja", f2.await()?.countryLanguage)
                assertEquals(true, bothFailSecondaryHit.await(3, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals(2, writeFailClient.pendingLateMetaCountForTesting("movie|tt9999058"))

                // Lookup 1 gets "fr" (Room write aborted by trigger) -> refcount drops 2 -> 1.
                allowFirstFailSecondary.countDown()
                withTimeout(3_000L) {
                    while (writeFailClient.pendingLateMetaCountForTesting("movie|tt9999058") > 1) {
                        kotlinx.coroutines.delay(15L)
                    }
                }
                // Lookup 2 gets 404 (allPersisted = true) -> refcount drops 1 -> 0, but prior persist failure
                // must keep languageLookupPending = true in Room!
                allowSecond404Secondary.countDown()
                withTimeout(3_000L) {
                    while (writeFailClient.pendingLateMetaCountForTesting("movie|tt9999058") > 0) {
                        kotlinx.coroutines.delay(15L)
                    }
                }
                val rowAfterWriteFail = db.metaCacheDao().get("movie|tt9999058")
                val parsedAfterWriteFail = json.decodeFromString(MetaItem.serializer(), rowAfterWriteFail!!.metaJson)
                assertNull(parsedAfterWriteFail.originalLanguage)
                assertEquals(
                    "languageLookupPending must remain true when an earlier overlapping persist failed",
                    true,
                    parsedAfterWriteFail.languageLookupPending,
                )
            } finally {
                allowFirstFailSecondary.countDown()
                allowSecond404Secondary.countDown()
                writeFailClient.closeActor()
                db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_late_fr_write")
            }

            // Restart after the transient Room failure recovers explicit "fr".
            val recoveredClient = buildClient(defaultTraktClientId = "", mdbListApiKey = "")
            val lateRecoveredAfterFail = CompletableDeferred<MetaUpdate>()
            val failRecoveryCollector = launch(Dispatchers.IO) {
                recoveredClient.meta.observeMetaUpdates().collect {
                    if (it.item.originalLanguage != null) lateRecoveredAfterFail.complete(it)
                }
            }
            try {
                val afterRestart = recoveredClient.meta.getMeta("movie", "tt9999058")
                val resolved = afterRestart?.originalLanguage
                    ?: withTimeout(5_000L) { lateRecoveredAfterFail.await() }.item.originalLanguage
                assertEquals("Restart after failed late Room write must recover explicit fr", "fr", resolved)
            } finally {
                failRecoveryCollector.cancel()
                recoveredClient.closeActor()
            }

            // 5. Lookup B reads A's pending Room row while A's late addon is in flight; A's late addon saves
            // explicit "fr", then B's primary returns only country="Japan" and B's secondary returns 404.
            // B must merge A's late-written "fr" instead of overwriting Room with null/ja.
            val bPrimaryHit = java.util.concurrent.CountDownLatch(1)
            val allowBPrimary = java.util.concurrent.CountDownLatch(1)
            val primaryCall5 = java.util.concurrent.atomic.AtomicInteger(0)
            addonServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    val call = primaryCall5.incrementAndGet()
                    if (call == 2) {
                        bPrimaryHit.countDown()
                        allowBPrimary.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    return MockResponse().setBody("""{"meta":{"id":"tt9999059","type":"movie","name":"Late Write Overlap","country":"Japan"}}""")
                }
            }
            val aSecondaryHit = java.util.concurrent.CountDownLatch(1)
            val allowASecondary = java.util.concurrent.CountDownLatch(1)
            val secondaryCall5 = java.util.concurrent.atomic.AtomicInteger(0)
            secondaryServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    return if (secondaryCall5.incrementAndGet() == 1) {
                        aSecondaryHit.countDown()
                        allowASecondary.await(5, java.util.concurrent.TimeUnit.SECONDS)
                        MockResponse().setBody("""{"meta":{"id":"tt9999059","type":"movie","name":"Late Write Secondary","language":"French"}}""")
                    } else {
                        MockResponse().setResponseCode(404)
                    }
                }
            }
            val lateOverlapClient = buildClient(defaultTraktClientId = "", mdbListApiKey = "")
            val aLateWritten = CompletableDeferred<MetaUpdate>()
            val bRefreshed = CompletableDeferred<MetaUpdate>()
            val aLateCollector = launch(Dispatchers.IO) {
                lateOverlapClient.meta.observeMetaUpdates().collect {
                    if (it.item.id == "tt9999059" && it.item.originalLanguage != null && !aLateWritten.complete(it)) bRefreshed.complete(it)
                }
            }
            try {
                // Lookup A returns primary Japan immediately with languageLookupPending=true while A's secondary is blocked.
                val resA = lateOverlapClient.meta.getMeta("movie", "tt9999059")
                assertEquals("ja", resA?.countryLanguage)
                assertEquals(true, aSecondaryHit.await(3, java.util.concurrent.TimeUnit.SECONDS))

                // Lookup B starts, is shown A's pending Room row, and its background refresh reaches the primary addon.
                assertEquals("ja", lateOverlapClient.meta.getMeta("movie", "tt9999059")?.countryLanguage)
                assertEquals(true, bPrimaryHit.await(3, java.util.concurrent.TimeUnit.SECONDS))

                // A's late secondary finishes and persists explicit "fr" to Room BEFORE B commits.
                allowASecondary.countDown()
                assertEquals("fr", withTimeout(3_000L) { aLateWritten.await() }.item.originalLanguage)

                // Now B's primary returns country="Japan" and B's secondary returns 404.
                allowBPrimary.countDown()
                val resB = withTimeout(3_000L) { bRefreshed.await() }.item
                assertEquals("Overlapping lookup B must merge A's late-written explicit fr", "fr", resB.originalLanguage)

                // Fresh client after restart reads explicit "fr" from Room with zero extra HTTP calls.
                val primaryBeforeRestart5 = addonServer.requestCount
                val secondaryBeforeRestart5 = secondaryServer.requestCount
                val restarted5 = buildClient(defaultTraktClientId = "", mdbListApiKey = "")
                try {
                    val afterRestart5 = restarted5.meta.getMeta("movie", "tt9999059")
                    assertEquals("Room must retain explicit fr after restart", "fr", afterRestart5?.originalLanguage)
                    assertEquals(primaryBeforeRestart5, addonServer.requestCount)
                    assertEquals(secondaryBeforeRestart5, secondaryServer.requestCount)
                } finally {
                    restarted5.closeActor()
                }
            } finally {
                allowASecondary.countDown()
                allowBPrimary.countDown()
                aLateCollector.cancel()
                lateOverlapClient.closeActor()
            }
        } finally {
            allowFirstSecondary.countDown()
            blockSecondSecondary.countDown()
            secondaryServer.shutdown()
        }
    }

    @Test
    fun seriesProgressRefreshEmitsMetaUpdateWhenEpisodeListRefetchAddsOriginalLanguage() = runBlocking {
        val stremioServer = MockWebServer().apply { start() }
        try {
            stremioServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse = when (request.path) {
                    "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                    "/api/datastorePut" -> MockResponse().setBody("""{"result":{"success":true}}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
            installMetaAddon()
            creds.saveStremioSession("auth_ep_refresh", com.velvet.core.model.StremioUser(id = "user-ep"))

            // Cached series meta has no episode list and stale explicit "en" (playback started in English).
            val cachedSeries = MetaItem(
                id = "tt9999060",
                type = "series",
                name = "Episode Refresh Fixture",
                videos = emptyList(),
                originalLanguage = "en",
                countryLanguage = null,
                countryMetadataPresent = false,
            )
            db.metaCacheDao().upsert(
                com.velvet.core.storage.data.MetaCacheEntity(
                    cacheKey = "series|tt9999060",
                    type = "series",
                    id = "tt9999060",
                    metaJson = json.encodeToString(MetaItem.serializer(), cachedSeries),
                    fetchedAtMs = clock.get(),
                ),
            )
            // Primary addon refresh returns episode list AND corrected explicit Japanese original language.
            addonServer.enqueue(
                MockResponse().setBody(
                    """{"meta":{"id":"tt9999060","type":"series","name":"Episode Refresh Fixture","language":"Japanese","videos":[{"id":"tt9999060:1:1","season":1,"episode":1},{"id":"tt9999060:1:2","season":1,"episode":2}]}}""",
                ),
            )

            val client = buildClient(
                accountClient = StremioAccountClient(
                    apiBaseUrl = stremioServer.url("/api").toString().trimEnd('/'),
                    linkApiBaseUrl = stremioServer.url("/link").toString().trimEnd('/'),
                ),
            )
            val emittedUpdate = CompletableDeferred<MetaUpdate>()
            val collector = launch(Dispatchers.IO) {
                client.meta.observeMetaUpdates().collect {
                    if (it.item.id == "tt9999060") emittedUpdate.complete(it)
                }
            }
            try {
                val preview = cachedSeries.toPreview()
                val handle = client.library.openPlaySession(preview, "tt9999060:1:1", isNewPlay = true)
                // Advance progress across watched threshold so fetchEpisodeOrderIfNeeded runs EpisodeOrderNeed.REFRESH.
                client.library.recordPlaybackProgress(handle, positionMs = 0L, durationMs = 1_000_000L, isSeek = false)
                client.library.recordPlaybackProgress(handle, positionMs = 900_000L, durationMs = 1_000_000L, isSeek = false)

                val update = withTimeout(5_000L) { emittedUpdate.await() }
                assertEquals("user-ep", update.accountUserId)
                assertEquals("Episode-list primary refresh must emit corrected explicit ja to observers", "ja", update.item.originalLanguage)
                assertEquals("Episode-list primary refresh must be marked authoritativeRefresh", true, update.authoritativeRefresh)

                // Case 2: Series row already has explicit "ja" in Room; an episode-list refresh omits
                // language/originalLanguage (and even reports country="USA") -> Room must preserve explicit "ja"
                // across restart while adopting the refreshed episode list.
                val cachedSeriesWithJa = MetaItem(
                    id = "tt9999061",
                    type = "series",
                    name = "Preserve Lang Refresh Fixture",
                    videos = emptyList(),
                    originalLanguage = "ja",
                    countryLanguage = null,
                    countryMetadataPresent = false,
                )
                db.metaCacheDao().upsert(
                    com.velvet.core.storage.data.MetaCacheEntity(
                        cacheKey = "series|tt9999061",
                        type = "series",
                        id = "tt9999061",
                        metaJson = json.encodeToString(MetaItem.serializer(), cachedSeriesWithJa),
                        fetchedAtMs = clock.get(),
                    ),
                )
                addonServer.enqueue(
                    MockResponse().setBody(
                        """{"meta":{"id":"tt9999061","type":"series","name":"Preserve Lang Refresh Fixture","country":"USA","videos":[{"id":"tt9999061:1:1","season":1,"episode":1},{"id":"tt9999061:1:2","season":1,"episode":2}]}}""",
                    ),
                )
                val requestsBeforePreserve = addonServer.requestCount
                val handle2 = client.library.openPlaySession(cachedSeriesWithJa.toPreview(), "tt9999061:1:1", isNewPlay = true)
                client.library.recordPlaybackProgress(handle2, positionMs = 0L, durationMs = 1_000_000L, isSeek = false)
                client.library.recordPlaybackProgress(handle2, positionMs = 900_000L, durationMs = 1_000_000L, isSeek = false)
                assertEquals("Episode-list refresh must have fetched from addon", requestsBeforePreserve + 1, addonServer.requestCount)

                // Fresh client reading the same Room DB after restart must keep explicit "ja" and refreshed videos
                // with zero extra HTTP requests.
                val restarted = buildClient(
                    accountClient = StremioAccountClient(
                        apiBaseUrl = stremioServer.url("/api").toString().trimEnd('/'),
                        linkApiBaseUrl = stremioServer.url("/link").toString().trimEnd('/'),
                    ),
                )
                try {
                    val afterRestart = restarted.meta.getMeta("series", "tt9999061")
                    assertEquals("Language-less refresh must preserve stored explicit ja in Room across restart", "ja", afterRestart?.originalLanguage)
                    assertEquals("Refreshed episode list must be persisted in Room", 2, afterRestart?.videos?.size)
                    assertEquals(requestsBeforePreserve + 1, addonServer.requestCount)
                } finally {
                    restarted.closeActor()
                }
            } finally {
                collector.cancel()
                client.closeActor()
            }
        } finally {
            stremioServer.shutdown()
        }
    }

    @Test
    fun refreshWithCachedEnResolvesSecondaryJaInEitherTimingAndPreservesEnOn404() = runBlocking {
        val secondaryServer = MockWebServer().apply { start() }
        val fastSecondaryServed = java.util.concurrent.CountDownLatch(1)
        val lateSecondaryStarted = java.util.concurrent.CountDownLatch(1)
        val releaseLateSecondary = java.util.concurrent.CountDownLatch(1)
        val notFoundSecondaryStarted = java.util.concurrent.CountDownLatch(1)
        val releaseNotFoundSecondary = java.util.concurrent.CountDownLatch(1)
        try {
            val primaryDescriptor = AddonDescriptor(
                transportUrl = addonServer.url("/manifest.json").toString(),
                manifest = AddonManifest(
                    id = "meta.primary",
                    version = "1.0.0",
                    name = "Primary Meta",
                    types = listOf("movie"),
                    resources = listOf(ManifestResource("meta")),
                ),
            )
            val secondaryDescriptor = AddonDescriptor(
                transportUrl = secondaryServer.url("/manifest.json").toString(),
                manifest = AddonManifest(
                    id = "meta.secondary",
                    version = "1.0.0",
                    name = "Secondary Meta",
                    types = listOf("movie"),
                    resources = listOf(ManifestResource("meta")),
                ),
            )
            db.installedAddonDao().replaceAll(
                listOf(
                    InstalledAddonEntity(
                        transportUrl = primaryDescriptor.transportUrl,
                        addonId = primaryDescriptor.manifest.id,
                        orderIndex = 0,
                        descriptorJson = json.encodeToString(AddonDescriptor.serializer(), primaryDescriptor),
                        updatedAtMs = clock.get(),
                    ),
                    InstalledAddonEntity(
                        transportUrl = secondaryDescriptor.transportUrl,
                        addonId = secondaryDescriptor.manifest.id,
                        orderIndex = 1,
                        descriptorJson = json.encodeToString(AddonDescriptor.serializer(), secondaryDescriptor),
                        updatedAtMs = clock.get(),
                    ),
                ),
            )

            addonServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.contains("tt9999062") -> {
                            // Ensure secondary finishes responding and parsing before primary returns in Case A.
                            fastSecondaryServed.await(5, java.util.concurrent.TimeUnit.SECONDS)
                            MockResponse()
                                .setHeadersDelay(150, java.util.concurrent.TimeUnit.MILLISECONDS)
                                .setBody("""{"meta":{"id":"tt9999062","type":"movie","name":"Fast Secondary Refresh"}}""")
                        }
                        path.contains("tt9999063") ->
                            MockResponse().setBody("""{"meta":{"id":"tt9999063","type":"movie","name":"Late Secondary Refresh"}}""")
                        path.contains("tt9999064") ->
                            MockResponse().setBody("""{"meta":{"id":"tt9999064","type":"movie","name":"404 Secondary Refresh"}}""")
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            secondaryServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.contains("tt9999062") -> {
                            fastSecondaryServed.countDown()
                            MockResponse().setBody("""{"meta":{"id":"tt9999062","type":"movie","name":"Fast Secondary","language":"Japanese"}}""")
                        }
                        path.contains("tt9999063") -> {
                            lateSecondaryStarted.countDown()
                            releaseLateSecondary.await(5, java.util.concurrent.TimeUnit.SECONDS)
                            MockResponse().setBody("""{"meta":{"id":"tt9999063","type":"movie","name":"Late Secondary","language":"Japanese"}}""")
                        }
                        path.contains("tt9999064") -> {
                            notFoundSecondaryStarted.countDown()
                            releaseNotFoundSecondary.await(5, java.util.concurrent.TimeUnit.SECONDS)
                            MockResponse().setResponseCode(404)
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }

            suspend fun seedCachedEn(id: String) {
                val item = MetaItem(
                    id = id,
                    type = "movie",
                    name = "Cached En $id",
                    originalLanguage = "en",
                    countryLanguage = null,
                    countryMetadataPresent = false,
                )
                db.metaCacheDao().upsert(
                    com.velvet.core.storage.data.MetaCacheEntity(
                        cacheKey = "movie|$id",
                        type = "movie",
                        id = id,
                        metaJson = json.encodeToString(MetaItem.serializer(), item),
                        fetchedAtMs = clock.get(),
                    ),
                )
            }
            seedCachedEn("tt9999062")
            seedCachedEn("tt9999063")
            seedCachedEn("tt9999064")

            val client = buildClient(defaultTraktClientId = "", mdbListApiKey = "")
            val fastUpdate = CompletableDeferred<MetaUpdate>()
            val lateUpdate = CompletableDeferred<MetaUpdate>()
            val collector = launch(Dispatchers.IO) {
                client.meta.observeMetaUpdates().collect { update ->
                    if (update.item.id == "tt9999062" && update.item.originalLanguage == "ja") fastUpdate.complete(update)
                    if (update.item.id == "tt9999063" && update.item.originalLanguage == "ja") lateUpdate.complete(update)
                }
            }
            try {
                // Case A: secondary responds before primary -> stores ja and emits authoritative update.
                val fastResult = client.meta.getMeta("movie", "tt9999062", forceRefresh = true)
                assertEquals("ja", fastResult?.originalLanguage)
                assertEquals(false, fastResult?.languageLookupPending)
                val fastEmitted = withTimeout(5_000L) { fastUpdate.await() }
                assertEquals(true, fastEmitted.authoritativeRefresh)

                // Case B: secondary responds AFTER primary -> primary carries forward en while pending,
                // then late secondary replaces carried-forward en with fresh ja and emits authoritative update.
                val lateInitial = client.meta.getMeta("movie", "tt9999063", forceRefresh = true)
                assertEquals("en", lateInitial?.originalLanguage)
                assertEquals(true, lateInitial?.languageLookupPending)
                assertEquals(true, lateSecondaryStarted.await(3, java.util.concurrent.TimeUnit.SECONDS))

                releaseLateSecondary.countDown()
                val lateEmitted = withTimeout(5_000L) { lateUpdate.await() }
                assertEquals("ja", lateEmitted.item.originalLanguage)
                assertEquals(false, lateEmitted.item.languageLookupPending)
                assertEquals("Late secondary replacement of carried-forward en must be authoritativeRefresh", true, lateEmitted.authoritativeRefresh)

                // Case C: secondary responds AFTER primary with 404 -> preserves carried-forward en and clears pending.
                val notFoundInitial = client.meta.getMeta("movie", "tt9999064", forceRefresh = true)
                assertEquals("en", notFoundInitial?.originalLanguage)
                assertEquals(true, notFoundInitial?.languageLookupPending)
                assertEquals(true, notFoundSecondaryStarted.await(3, java.util.concurrent.TimeUnit.SECONDS))
                releaseNotFoundSecondary.countDown()
                withTimeout(5_000L) {
                    while (client.pendingLateMetaCountForTesting("movie|tt9999064") > 0) kotlinx.coroutines.delay(10L)
                }
                withTimeout(5_000L) {
                    while (true) {
                        val row = db.metaCacheDao().get("movie|tt9999064")
                        val parsed = row?.let { json.decodeFromString(MetaItem.serializer(), it.metaJson) }
                        if (parsed != null && !parsed.languageLookupPending) break
                        kotlinx.coroutines.delay(10L)
                    }
                }

                // Fresh restarted client reads Room directly with zero extra HTTP requests.
                val primaryCountBeforeRestart = addonServer.requestCount
                val secondaryCountBeforeRestart = secondaryServer.requestCount
                val restarted = buildClient(defaultTraktClientId = "", mdbListApiKey = "")
                try {
                    assertEquals("ja", restarted.meta.getMeta("movie", "tt9999062")?.originalLanguage)
                    assertEquals("ja", restarted.meta.getMeta("movie", "tt9999063")?.originalLanguage)
                    assertEquals("en", restarted.meta.getMeta("movie", "tt9999064")?.originalLanguage)
                    assertEquals(primaryCountBeforeRestart, addonServer.requestCount)
                    assertEquals(secondaryCountBeforeRestart, secondaryServer.requestCount)
                } finally {
                    restarted.closeActor()
                }
            } finally {
                collector.cancel()
                client.closeActor()
            }
        } finally {
            fastSecondaryServed.countDown()
            releaseLateSecondary.countDown()
            releaseNotFoundSecondary.countDown()
            secondaryServer.shutdown()
        }
    }

    @Test
    fun refreshCorrectingAmbiguousCountryToSingleCountryEmitsAuthoritativeUpdate() = runBlocking {
        installMetaAddon()
        val cachedAmbiguous = MetaItem(
            id = "tt9999065",
            type = "movie",
            name = "Country Correction Fixture",
            originalLanguage = null,
            countryLanguage = null,
            countryMetadataPresent = true,
        )
        db.metaCacheDao().upsert(
            com.velvet.core.storage.data.MetaCacheEntity(
                cacheKey = "movie|tt9999065",
                type = "movie",
                id = "tt9999065",
                metaJson = json.encodeToString(MetaItem.serializer(), cachedAmbiguous),
                fetchedAtMs = clock.get(),
            ),
        )
        addonServer.enqueue(
            MockResponse().setBody(
                """{"meta":{"id":"tt9999065","type":"movie","name":"Country Correction Fixture","country":"Japan"}}""",
            ),
        )
        val client = buildClient(defaultTraktClientId = "", mdbListApiKey = "")
        val emitted = CompletableDeferred<MetaUpdate>()
        val collector = launch(Dispatchers.IO) {
            client.meta.observeMetaUpdates().collect { update ->
                if (update.item.id == "tt9999065") emitted.complete(update)
            }
        }
        try {
            val refreshed = client.meta.getMeta("movie", "tt9999065", forceRefresh = true)
            assertNull(refreshed?.originalLanguage)
            assertEquals("ja", refreshed?.countryLanguage)
            assertEquals(true, refreshed?.countryMetadataPresent)
            val update = withTimeout(5_000L) { emitted.await() }
            assertEquals("ja", update.item.countryLanguage)
            assertEquals(true, update.item.countryMetadataPresent)
            assertEquals("Country correction refresh must emit authoritativeRefresh=true", true, update.authoritativeRefresh)
        } finally {
            collector.cancel()
            client.closeActor()
        }
    }

    @Test
    fun incrementalSearchPreservesPerSourceTimestampsAcrossBatchEmissions() = runBlocking {
        val betaServer = MockWebServer().apply { start() }
        val betaRequested = java.util.concurrent.CountDownLatch(1)
        val releaseBeta = java.util.concurrent.CountDownLatch(1)
        val alphaCalls = java.util.concurrent.atomic.AtomicInteger(0)
        try {
            val alphaDescriptor = AddonDescriptor(
                transportUrl = addonServer.url("/manifest.json").toString(),
                manifest = AddonManifest(
                    id = "catalog.alpha",
                    version = "1.0.0",
                    name = "Alpha",
                    types = listOf("movie"),
                    resources = listOf(ManifestResource("catalog")),
                    catalogs = listOf(
                        ManifestCatalog(
                            type = "movie",
                            id = "search",
                            name = "Alpha Search",
                            extra = listOf(ManifestCatalogExtra(name = "search")),
                        ),
                    ),
                ),
            )
            val betaDescriptor = AddonDescriptor(
                transportUrl = betaServer.url("/manifest.json").toString(),
                manifest = AddonManifest(
                    id = "catalog.beta",
                    version = "1.0.0",
                    name = "Beta",
                    types = listOf("movie"),
                    resources = listOf(ManifestResource("catalog")),
                    catalogs = listOf(
                        ManifestCatalog(
                            type = "movie",
                            id = "other",
                            name = "Beta Search",
                            extra = listOf(ManifestCatalogExtra(name = "search")),
                        ),
                    ),
                ),
            )
            db.installedAddonDao().replaceAll(
                listOf(
                    InstalledAddonEntity(
                        transportUrl = alphaDescriptor.transportUrl,
                        addonId = alphaDescriptor.manifest.id,
                        orderIndex = 0,
                        descriptorJson = json.encodeToString(AddonDescriptor.serializer(), alphaDescriptor),
                        updatedAtMs = clock.get(),
                    ),
                    InstalledAddonEntity(
                        transportUrl = betaDescriptor.transportUrl,
                        addonId = betaDescriptor.manifest.id,
                        orderIndex = 1,
                        descriptorJson = json.encodeToString(AddonDescriptor.serializer(), betaDescriptor),
                        updatedAtMs = clock.get(),
                    ),
                ),
            )

            addonServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    val n = alphaCalls.incrementAndGet()
                    return if (n == 1) {
                        MockResponse().setBody("""{"metas":[{"id":"tt9999067","type":"movie","name":"Two Catalog Fixture","country":"Japan, USA"}]}""")
                    } else {
                        MockResponse().setBody("""{"metas":[{"id":"tt9999067","type":"movie","name":"Two Catalog Fixture","country":"Japan"}]}""")
                    }
                }
            }
            betaServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    betaRequested.countDown()
                    releaseBeta.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    return MockResponse().setBody("""{"metas":[{"id":"tt9999068","type":"movie","name":"Unrelated Beta Title","country":"France"}]}""")
                }
            }

            clock.set(1_000L)
            val client = buildClient(defaultTraktClientId = "", mdbListApiKey = "")
            val batch1 = CompletableDeferred<List<MetaPreview>>()
            val batch2 = CompletableDeferred<List<MetaPreview>>()
            val searchJob = launch(Dispatchers.IO) {
                var count = 0
                client.search.observeSearch("Two").collect { snapshot ->
                    count += 1
                    if (count == 1) batch1.complete(snapshot)
                    else if (count == 2) batch2.complete(snapshot)
                }
            }
            try {
                // 1. Alpha answers first at t=1000 with "Japan, USA" while Beta is still blocked.
                val firstSnapshot = withTimeout(5_000L) { batch1.await() }
                val firstAlpha = firstSnapshot.single { it.id == "tt9999067" }
                val alphaKey = MetaPreview.catalogSourceKey("catalog.alpha", alphaDescriptor.transportUrl, "movie", "search")
                assertNull(firstAlpha.countryLanguage)
                assertEquals(1_000L, firstAlpha.languageSources[alphaKey]?.fetchedAtMs)
                assertEquals(true, betaRequested.await(3, java.util.concurrent.TimeUnit.SECONDS))

                // 2. At t=2000, a newer fresh fetch of Alpha corrects the title to "Japan".
                clock.set(2_000L)
                val alphaRef = CatalogRef("catalog.alpha", "Alpha", alphaDescriptor.transportUrl, "movie", "search", "Alpha Search")
                val correctedAlpha = client.catalogs.loadCatalogPage(alphaRef, forceRefresh = true).items.single { it.id == "tt9999067" }
                assertEquals("ja", correctedAlpha.countryLanguage)
                assertEquals(2_000L, correctedAlpha.languageSources[alphaKey]?.fetchedAtMs)
                val stateAfterCorrection = firstAlpha.mergeLanguageMetadata(correctedAlpha)
                assertEquals("ja", stateAfterCorrection.countryLanguage)

                // 3. At t=3000, unrelated catalog Beta finishes Search 1 -> Batch 2 re-emits Alpha's older t=1000 entry.
                clock.set(3_000L)
                releaseBeta.countDown()
                val secondSnapshot = withTimeout(5_000L) { batch2.await() }
                val reemittedAlpha = secondSnapshot.single { it.id == "tt9999067" }
                val emittedBeta = secondSnapshot.single { it.id == "tt9999068" }
                val betaKey = MetaPreview.catalogSourceKey("catalog.beta", betaDescriptor.transportUrl, "movie", "other")
                assertEquals(
                    "Re-emitted Alpha entry in Batch 2 must retain its original t=1000 fetch timestamp",
                    1_000L,
                    reemittedAlpha.languageSources[alphaKey]?.fetchedAtMs,
                )
                assertEquals(3_000L, emittedBeta.languageSources[betaKey]?.fetchedAtMs)

                // Merging Batch 2's re-emitted Alpha entry into the t=2000 correction must keep "ja".
                val afterBatch2 = stateAfterCorrection.mergeLanguageMetadata(reemittedAlpha)
                assertEquals("Older re-emitted incremental search entry must not erase newer ja correction", "ja", afterBatch2.countryLanguage)

                // Case 2: Same-millisecond tie — Alpha 1 ("Japan, USA"), Alpha 2 ("Japan"), and Beta all occur
                // at clock=5000. Batch 2 re-emitting Alpha 1 must not erase Alpha 2's "ja" thanks to fetchSeq.
                val sameMsBatch1 = CompletableDeferred<List<MetaPreview>>()
                val sameMsBatch2 = CompletableDeferred<List<MetaPreview>>()
                val sameMsBetaRequested = java.util.concurrent.CountDownLatch(1)
                val sameMsReleaseBeta = java.util.concurrent.CountDownLatch(1)
                val sameMsAlphaCalls = java.util.concurrent.atomic.AtomicInteger(0)
                addonServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                    override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                        val n = sameMsAlphaCalls.incrementAndGet()
                        return if (n == 1) {
                            MockResponse().setBody("""{"metas":[{"id":"tt9999067","type":"movie","name":"Same Ms Fixture","country":"Japan, USA"}]}""")
                        } else {
                            MockResponse().setBody("""{"metas":[{"id":"tt9999067","type":"movie","name":"Same Ms Fixture","country":"Japan"}]}""")
                        }
                    }
                }
                betaServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                    override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                        sameMsBetaRequested.countDown()
                        sameMsReleaseBeta.await(5, java.util.concurrent.TimeUnit.SECONDS)
                        return MockResponse().setBody("""{"metas":[{"id":"tt9999068","type":"movie","name":"Unrelated Same Ms","country":"France"}]}""")
                    }
                }
                clock.set(5_000L)
                val sameMsSearchJob = launch(Dispatchers.IO) {
                    var count = 0
                    client.search.observeSearch("Same").collect { snapshot ->
                        count += 1
                        if (count == 1) sameMsBatch1.complete(snapshot)
                        else if (count == 2) sameMsBatch2.complete(snapshot)
                    }
                }
                try {
                    val s1 = withTimeout(5_000L) { sameMsBatch1.await() }.single { it.id == "tt9999067" }
                    assertEquals(true, sameMsBetaRequested.await(3, java.util.concurrent.TimeUnit.SECONDS))
                    val correctedSameMs = client.catalogs.loadCatalogPage(alphaRef, forceRefresh = true).items.single { it.id == "tt9999067" }
                    assertEquals("ja", correctedSameMs.countryLanguage)
                    val mergedSameMs = s1.mergeLanguageMetadata(correctedSameMs)
                    assertEquals("ja", mergedSameMs.countryLanguage)

                    sameMsReleaseBeta.countDown()
                    val s2 = withTimeout(5_000L) { sameMsBatch2.await() }.single { it.id == "tt9999067" }
                    val afterSameMsBatch2 = mergedSameMs.mergeLanguageMetadata(s2)
                    assertEquals(
                        "Re-emitted older Alpha response in same millisecond must not erase newer ja correction",
                        "ja",
                        afterSameMsBatch2.countryLanguage,
                    )
                } finally {
                    sameMsReleaseBeta.countDown()
                    sameMsSearchJob.cancel()
                }

                // Case 3: Overlapping loadCatalogPage where clock advances after fetchCatalog returns
                // (Home fetched at 10_000, Search fetched corrected ja at 20_000, clock is 30_000 when
                // loadCatalogPage resumes): loadCatalogPage must keep fetchCatalog's 10_000 timestamp.
                val clockReads = java.util.concurrent.atomic.AtomicInteger(0)
                val overlappingClock = AtomicLong(10_000L)
                val overlapClient = DefaultVelvetDataClient.createForTesting(
                    database = db,
                    credentialsStore = creds,
                    addonClient = StremioAddonClient(),
                    clockMs = {
                        // loadCatalogPage calls clockMs() once at entry (10_000), fetchCatalog calls it once on HTTP finish (10_000),
                        // then any later read sees 30_000.
                        if (clockReads.incrementAndGet() <= 2) overlappingClock.get() else 30_000L
                    },
                )
                try {
                    addonServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                        override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse =
                            MockResponse().setBody("""{"metas":[{"id":"tt9999067","type":"movie","name":"Overlap Home","country":"Japan, USA"}]}""")
                    }
                    val homePage = overlapClient.catalogs.loadCatalogPage(alphaRef, forceRefresh = true)
                    val homeItem = homePage.items.single { it.id == "tt9999067" }
                    assertEquals(10_000L, homePage.fetchedAtEpochMs)
                    assertEquals(
                        "loadCatalogPage must retain fetchCatalog's original 10_000 timestamp rather than overwriting with 30_000",
                        10_000L,
                        homeItem.languageSources[alphaKey]?.fetchedAtMs,
                    )
                    val searchAt20k = correctedAlpha.withCatalogFreshness(fetchedAtMs = 20_000L, fromCache = false)
                    assertEquals(
                        "Merging older resumed Home page (10_000) into newer Search (20_000) must keep ja",
                        "ja",
                        searchAt20k.mergeLanguageMetadata(homeItem).countryLanguage,
                    )

                    // Case 4: An older empty catalog response fetched at 10_000 and resumed at 30_000 must NOT
                    // overwrite a newer 20_000 page in Room.
                    clock.set(20_000L)
                    addonServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                        override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse =
                            MockResponse().setBody("""{"metas":[{"id":"tt9999067","type":"movie","name":"Fresh At 20k","country":"Japan"}]}""")
                    }
                    val page20k = client.catalogs.loadCatalogPage(alphaRef, forceRefresh = true)
                    assertEquals(1, page20k.items.size)
                    assertEquals("ja", page20k.items.single().countryLanguage)

                    val emptyClockReads = java.util.concurrent.atomic.AtomicInteger(0)
                    val emptyOverlapClient = DefaultVelvetDataClient.createForTesting(
                        database = db,
                        credentialsStore = creds,
                        addonClient = StremioAddonClient(),
                        clockMs = { if (emptyClockReads.incrementAndGet() <= 2) 10_000L else 30_000L },
                    )
                    try {
                        addonServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse =
                                MockResponse().setBody("""{"metas":[]}""")
                        }
                        val emptyPage = emptyOverlapClient.catalogs.loadCatalogPage(alphaRef, forceRefresh = true)
                        assertEquals(0, emptyPage.items.size)
                        assertEquals(10_000L, emptyPage.fetchedAtEpochMs)

                        // Cache read must still return the 20_000 page with "ja", NOT the older empty response.
                        val cachedAfterEmpty = client.catalogs.loadCatalogPage(alphaRef, forceRefresh = false)
                        assertEquals(true, cachedAfterEmpty.fromCache)
                        assertEquals("Older empty response must not overwrite newer 20_000 Room page", 1, cachedAfterEmpty.items.size)
                        assertEquals("ja", cachedAfterEmpty.items.single().countryLanguage)
                    } finally {
                        emptyOverlapClient.closeActor()
                    }

                    // Case 5: Same-millisecond Room write guard — newer fetchSeq writes first, older fetchSeq writes second:
                    // Room must keep the newer fetchSeq ("ja").
                    val sameMsRoomTime = 40_000L
                    clock.set(sameMsRoomTime)
                    val olderSeqItem = MetaPreview(
                        id = "tt9999067",
                        type = "movie",
                        name = "Older Seq",
                        countryLanguage = null,
                        countryMetadataPresent = true,
                        languageSources = mapOf(
                            alphaKey to com.velvet.core.model.CatalogLanguageEvidence(
                                countryMetadataPresent = true,
                                countryLanguage = null,
                                fetchedAtMs = sameMsRoomTime,
                                fromCache = false,
                                fetchSeq = com.velvet.core.model.CatalogLanguageEvidence.nextFetchSeq(),
                                fetchEpoch = com.velvet.core.model.CatalogLanguageEvidence.currentProcessEpoch(),
                            ),
                        ),
                    )
                    val newerSeqItem = MetaPreview(
                        id = "tt9999067",
                        type = "movie",
                        name = "Newer Seq",
                        countryLanguage = "ja",
                        countryMetadataPresent = true,
                        languageSources = mapOf(
                            alphaKey to com.velvet.core.model.CatalogLanguageEvidence(
                                countryMetadataPresent = true,
                                countryLanguage = "ja",
                                fetchedAtMs = sameMsRoomTime,
                                fromCache = false,
                                fetchSeq = com.velvet.core.model.CatalogLanguageEvidence.nextFetchSeq(),
                                fetchEpoch = com.velvet.core.model.CatalogLanguageEvidence.currentProcessEpoch(),
                            ),
                        ),
                    )
                    // Case 6: Cached newer fetchSeq beats older live fetchSeq in BOTH merge orders.
                    val cachedNewerSeq = newerSeqItem.withCatalogFreshness(sameMsRoomTime, fromCache = true)
                    assertEquals(
                        "Cached newer seq must beat older live seq (cached.merge(live))",
                        "ja",
                        cachedNewerSeq.mergeLanguageMetadata(olderSeqItem).countryLanguage,
                    )
                    assertEquals(
                        "Cached newer seq must beat older live seq (live.merge(cached))",
                        "ja",
                        olderSeqItem.mergeLanguageMetadata(cachedNewerSeq).countryLanguage,
                    )

                    // Seed Room with a higher fetchSeq at sameMsRoomTime, then run a real loadCatalogPage whose fetchSeq
                    // is smaller than the seeded same-millisecond row (simulating out-of-order actor commits).
                    val futureSeq = com.velvet.core.model.CatalogLanguageEvidence.nextFetchSeq() + 100L
                    val newerRowItem = newerSeqItem.copy(
                        languageSources = mapOf(
                            alphaKey to com.velvet.core.model.CatalogLanguageEvidence(
                                countryMetadataPresent = true,
                                countryLanguage = "ja",
                                fetchedAtMs = sameMsRoomTime,
                                fromCache = false,
                                fetchSeq = futureSeq,
                                fetchEpoch = com.velvet.core.model.CatalogLanguageEvidence.currentProcessEpoch(),
                            ),
                        ),
                    )
                    val encodedNewer = json.encodeToString(kotlinx.serialization.builtins.ListSerializer(MetaPreview.serializer()), listOf(newerRowItem))
                    val urlHash = java.security.MessageDigest.getInstance("SHA-256")
                        .digest(alphaRef.transportUrl.trim().toByteArray(Charsets.UTF_8))
                        .joinToString("") { "%02x".format(it) }
                    val alphaCacheKey = "$urlHash|${alphaRef.addonId}|${alphaRef.type}|${alphaRef.catalogId}|"
                    val existingAlphaRow = db.catalogCacheDao().get(alphaCacheKey)!!
                    val olderWriterClient = buildClient(defaultTraktClientId = "", mdbListApiKey = "")
                    try {
                        // Prime olderWriterClient's local lastCatalogWriteStamp at sameMsRoomTime with an earlier seq,
                        // then have a second client (DB upsert) write a higher seq ("ja") at the same timestamp, and verify
                        // olderWriterClient rejects its own delayed smaller seq by taking maxOf(localSeq, decodedSeq).
                        addonServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse =
                                MockResponse().setBody("""{"metas":[{"id":"tt9999067","type":"movie","name":"Client A First","country":"France"}]}""")
                        }
                        olderWriterClient.catalogs.loadCatalogPage(alphaRef, forceRefresh = true)
                        assertEquals("fr", olderWriterClient.catalogs.loadCatalogPage(alphaRef, forceRefresh = false).items.single().countryLanguage)

                        // Now client B writes a higher same-epoch seq ("ja") to Room at the exact same timestamp.
                        db.catalogCacheDao().upsert(existingAlphaRow.copy(itemsJson = encodedNewer, fetchedAtMs = sameMsRoomTime))

                        // Client A fetches a delayed response whose seq is higher than its own local seq (1)
                        // but lower than client B's Room seq (futureSeq) -> Room must keep client B's "ja".
                        addonServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse =
                                MockResponse().setBody("""{"metas":[{"id":"tt9999067","type":"movie","name":"Older Seq Writer","country":"Japan, USA"}]}""")
                        }
                        olderWriterClient.catalogs.loadCatalogPage(alphaRef, forceRefresh = true)
                        val cachedSameMs = olderWriterClient.catalogs.loadCatalogPage(alphaRef, forceRefresh = false)
                        assertEquals(true, cachedSameMs.fromCache)
                        assertEquals(
                            "Older same-millisecond fetchSeq must not overwrite newer cross-client fetchSeq in Room",
                            "ja",
                            cachedSameMs.items.single().countryLanguage,
                        )
                    } finally {
                        olderWriterClient.closeActor()
                    }
                } finally {
                    overlapClient.closeActor()
                }
            } finally {
                searchJob.cancel()
                client.closeActor()
            }
        } finally {
            releaseBeta.countDown()
            betaServer.shutdown()
        }
    }

    @Test
    fun mismatchedLegacyRoomRowIsIgnoredForCacheHitMergeAndOfflineFallback() = runBlocking {
        installMetaAddon()
        // 1. Legacy pre-0.6.2 Room row stored under movie|tt9999069 containing another title (tt9999070, explicit "en").
        db.metaCacheDao().upsert(
            com.velvet.core.storage.data.MetaCacheEntity(
                cacheKey = "movie|tt9999069",
                type = "movie",
                id = "tt9999069",
                metaJson = """{"id":"tt9999070","type":"movie","name":"Other Title","originalLanguage":"en"}""",
                fetchedAtMs = clock.get(),
            ),
        )
        // 2. Fresh-schema mismatched row stored under movie|tt9999071 containing a series with explicit "en".
        db.metaCacheDao().upsert(
            com.velvet.core.storage.data.MetaCacheEntity(
                cacheKey = "movie|tt9999071",
                type = "movie",
                id = "tt9999071",
                metaJson = json.encodeToString(
                    MetaItem.serializer(),
                    MetaItem(
                        id = "tt9999071",
                        type = "series",
                        name = "Wrong Type Variant",
                        originalLanguage = "en",
                        countryMetadataPresent = true,
                    ),
                ),
                fetchedAtMs = clock.get(),
            ),
        )
        // 3. Valid fresh-schema alias row ("show" stored under "series|tt9999072") must still be accepted as a cache hit.
        db.metaCacheDao().upsert(
            com.velvet.core.storage.data.MetaCacheEntity(
                cacheKey = "series|tt9999072",
                type = "series",
                id = "tt9999072",
                metaJson = json.encodeToString(
                    MetaItem.serializer(),
                    MetaItem(
                        id = "tt9999072",
                        type = "show",
                        name = "Alias Show Fixture",
                        countryLanguage = "ja",
                        countryMetadataPresent = true,
                    ),
                ),
                fetchedAtMs = clock.get(),
            ),
        )

        val failFirstFor069 = java.util.concurrent.atomic.AtomicInteger(0)
        addonServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse = when {
                request.path?.contains("tt9999069") == true -> {
                    if (failFirstFor069.incrementAndGet() == 1) {
                        MockResponse().setResponseCode(500)
                    } else {
                        MockResponse().setBody("""{"meta":{"id":"tt9999069","type":"movie","name":"Fixture Movie","country":"Japan"}}""")
                    }
                }
                request.path?.contains("tt9999071") == true ->
                    MockResponse().setBody("""{"meta":{"id":"tt9999071","type":"movie","name":"Movie Variant","country":"Japan"}}""")
                else -> MockResponse().setResponseCode(404)
            }
        }

        val client = buildClient(defaultTraktClientId = "", mdbListApiKey = "")
        try {
            // (a) Offline fallback must not return tt9999070's row when requesting tt9999069.
            assertNull(
                "Offline fallback must ignore mismatched Room row",
                client.meta.getMeta("movie", "tt9999069"),
            )

            // (b) Upgrade refetch for tt9999069 must not copy tt9999070's explicit "en" into tt9999069.
            val upgraded = client.meta.getMeta("movie", "tt9999069")
            assertEquals("tt9999069", upgraded?.id)
            assertNull("Must not copy explicit en from mismatched legacy row", upgraded?.originalLanguage)
            assertEquals("ja", upgraded?.countryLanguage)

            // Restarting reads the repaired tt9999069 row with zero extra addon requests.
            val requestsBeforeRestart = addonServer.requestCount
            val restarted = buildClient(defaultTraktClientId = "", mdbListApiKey = "")
            try {
                val cached = restarted.meta.getMeta("movie", "tt9999069")
                assertEquals("tt9999069", cached?.id)
                assertNull(cached?.originalLanguage)
                assertEquals("ja", cached?.countryLanguage)
                assertEquals(requestsBeforeRestart, addonServer.requestCount)
            } finally {
                restarted.closeActor()
            }

            // (c) Fresh-schema row whose type is "series" under "movie|tt9999071" must not serve as a cache hit.
            val refetchedMovie = client.meta.getMeta("movie", "tt9999071")
            assertEquals("movie", refetchedMovie?.type)
            assertNull("Must not copy explicit en from mismatched type row", refetchedMovie?.originalLanguage)
            assertEquals("ja", refetchedMovie?.countryLanguage)

            // (d) Valid show/series alias row still serves as a cache hit with zero extra requests.
            val requestsBeforeAlias = addonServer.requestCount
            val aliasHit = client.meta.getMeta("series", "tt9999072")
            assertEquals("ja", aliasHit?.countryLanguage)
            assertEquals(requestsBeforeAlias, addonServer.requestCount)
        } finally {
            client.closeActor()
        }

        // (e) Two-row alias case: mismatched legacy show|id row must not hide valid series|id row
        // during offline ratings read OR online ratings write.
        db.metaCacheDao().upsert(
            com.velvet.core.storage.data.MetaCacheEntity(
                cacheKey = "show|tt9999073",
                type = "show",
                id = "tt9999073",
                metaJson = """{"id":"tt9999074","type":"show","name":"Mismatched Show","originalLanguage":"en"}""",
                fetchedAtMs = clock.get(),
            ),
        )
        db.metaCacheDao().upsert(
            com.velvet.core.storage.data.MetaCacheEntity(
                cacheKey = "series|tt9999073",
                type = "series",
                id = "tt9999073",
                metaJson = json.encodeToString(
                    MetaItem.serializer(),
                    MetaItem(
                        id = "tt9999073",
                        type = "series",
                        name = "Valid Series With Ratings",
                        countryMetadataPresent = true,
                        mdbListRatings = com.velvet.core.model.MdbListRatings(originalLanguage = "ja"),
                        mdbListFetchedAtMs = clock.get(),
                    ),
                ),
                fetchedAtMs = clock.get(),
            ),
        )
        val offlineRatingsClient = buildClient(defaultTraktClientId = "", mdbListApiKey = "")
        try {
            val cachedRating = offlineRatingsClient.meta.getMdbListRatings("show", "tt9999073")
            assertEquals(
                "Offline ratings read for show|id must fall through mismatched show row to valid series|id row",
                "ja",
                cachedRating?.originalLanguage,
            )
        } finally {
            offlineRatingsClient.closeActor()
        }

        db.metaCacheDao().upsert(
            com.velvet.core.storage.data.MetaCacheEntity(
                cacheKey = "show|tt9999075",
                type = "show",
                id = "tt9999075",
                metaJson = """{"id":"tt9999076","type":"show","name":"Mismatched Show 2","originalLanguage":"en"}""",
                fetchedAtMs = clock.get(),
            ),
        )
        db.metaCacheDao().upsert(
            com.velvet.core.storage.data.MetaCacheEntity(
                cacheKey = "series|tt9999075",
                type = "series",
                id = "tt9999075",
                metaJson = json.encodeToString(
                    MetaItem.serializer(),
                    MetaItem(
                        id = "tt9999075",
                        type = "series",
                        name = "Valid Series Without Ratings",
                        countryMetadataPresent = true,
                    ),
                ),
                fetchedAtMs = clock.get(),
            ),
        )
        mdbServer.enqueue(
            MockResponse().setBody("""{"title":"Fixture","spoken_language":"ja","ratings":[{"source":"imdb","value":8.4,"votes":1200}]}"""),
        )
        val onlineRatingsClient = buildClient(defaultTraktClientId = "", mdbListApiKey = "mdb-test-key")
        try {
            val fetched = onlineRatingsClient.meta.getMdbListRatings("show", "tt9999075")
            assertEquals("ja", fetched?.originalLanguage)

            // Verify MDBList ratings persisted onto valid series|tt9999075 (not dropped because of mismatched show|tt9999075).
            val persistedSeries = db.metaCacheDao().get("series|tt9999075")!!
            val parsedSeries = json.decodeFromString(MetaItem.serializer(), persistedSeries.metaJson)
            assertEquals(
                "Online ratings write for show|id must persist into valid series|id row",
                "ja",
                parsedSeries.mdbListRatings?.originalLanguage,
            )
            // Mismatched show|tt9999075 row must remain untouched without mdbListRatings merged into it.
            val untouchedShow = db.metaCacheDao().get("show|tt9999075")!!
            assertNull(json.decodeFromString(MetaItem.serializer(), untouchedShow.metaJson).mdbListRatings)
        } finally {
            onlineRatingsClient.closeActor()
        }

        // (f) Valid show|id with missing or expired MDBList ratings must not shadow fresh MDBList ratings on series|id.
        val nowMs = clock.get()
        val expiredMs = nowMs - (8L * 24L * 60L * 60L * 1000L) // > 7 day ratings TTL
        db.metaCacheDao().upsert(
            com.velvet.core.storage.data.MetaCacheEntity(
                cacheKey = "show|tt9999077",
                type = "show",
                id = "tt9999077",
                metaJson = json.encodeToString(
                    MetaItem.serializer(),
                    MetaItem(id = "tt9999077", type = "show", name = "Valid Show Missing Ratings", countryMetadataPresent = true),
                ),
                fetchedAtMs = nowMs,
            ),
        )
        db.metaCacheDao().upsert(
            com.velvet.core.storage.data.MetaCacheEntity(
                cacheKey = "series|tt9999077",
                type = "series",
                id = "tt9999077",
                metaJson = json.encodeToString(
                    MetaItem.serializer(),
                    MetaItem(
                        id = "tt9999077",
                        type = "series",
                        name = "Valid Series Fresh Ratings",
                        countryMetadataPresent = true,
                        mdbListRatings = com.velvet.core.model.MdbListRatings(originalLanguage = "ja"),
                        mdbListFetchedAtMs = nowMs,
                    ),
                ),
                fetchedAtMs = nowMs,
            ),
        )
        db.metaCacheDao().upsert(
            com.velvet.core.storage.data.MetaCacheEntity(
                cacheKey = "show|tt9999078",
                type = "show",
                id = "tt9999078",
                metaJson = json.encodeToString(
                    MetaItem.serializer(),
                    MetaItem(
                        id = "tt9999078",
                        type = "show",
                        name = "Valid Show Expired Ratings",
                        countryMetadataPresent = true,
                        mdbListRatings = com.velvet.core.model.MdbListRatings(originalLanguage = "en"),
                        mdbListFetchedAtMs = expiredMs,
                    ),
                ),
                fetchedAtMs = expiredMs,
            ),
        )
        db.metaCacheDao().upsert(
            com.velvet.core.storage.data.MetaCacheEntity(
                cacheKey = "series|tt9999078",
                type = "series",
                id = "tt9999078",
                metaJson = json.encodeToString(
                    MetaItem.serializer(),
                    MetaItem(
                        id = "tt9999078",
                        type = "series",
                        name = "Valid Series Fresh Ja",
                        countryMetadataPresent = true,
                        mdbListRatings = com.velvet.core.model.MdbListRatings(originalLanguage = "ja"),
                        mdbListFetchedAtMs = nowMs,
                    ),
                ),
                fetchedAtMs = nowMs,
            ),
        )
        val offlineAliasClient = buildClient(defaultTraktClientId = "", mdbListApiKey = "")
        try {
            assertEquals(
                "Valid show|id without ratings must fall through to fresh series|id ratings when offline",
                "ja",
                offlineAliasClient.meta.getMdbListRatings("show", "tt9999077")?.originalLanguage,
            )
            assertEquals(
                "Valid show|id with expired ratings must fall through to fresh series|id ratings when offline",
                "ja",
                offlineAliasClient.meta.getMdbListRatings("show", "tt9999078")?.originalLanguage,
            )
        } finally {
            offlineAliasClient.closeActor()
        }

        // (g) Direct-play meta read honors freshest alias cached rating:
        // older fresh "en" on show|id vs newer fresh "ja" on series|id -> getMeta("show", id) returns "ja",
        // and TrackSelectionEngine selects Japanese over English preference with zero viewer pick.
        db.metaCacheDao().upsert(
            com.velvet.core.storage.data.MetaCacheEntity(
                cacheKey = "show|tt9999079",
                type = "show",
                id = "tt9999079",
                metaJson = json.encodeToString(
                    MetaItem.serializer(),
                    MetaItem(
                        id = "tt9999079",
                        type = "show",
                        name = "Alias Show Direct Play",
                        countryMetadataPresent = true,
                        mdbListRatings = com.velvet.core.model.MdbListRatings(originalLanguage = "en"),
                        mdbListFetchedAtMs = nowMs - (2L * 60L * 60L * 1000L),
                    ),
                ),
                fetchedAtMs = nowMs - (1L * 60L * 60L * 1000L),
            ),
        )
        db.metaCacheDao().upsert(
            com.velvet.core.storage.data.MetaCacheEntity(
                cacheKey = "series|tt9999079",
                type = "series",
                id = "tt9999079",
                metaJson = json.encodeToString(
                    MetaItem.serializer(),
                    MetaItem(
                        id = "tt9999079",
                        type = "series",
                        name = "Alias Show Direct Play",
                        countryMetadataPresent = true,
                        mdbListRatings = com.velvet.core.model.MdbListRatings(originalLanguage = "ja"),
                        mdbListFetchedAtMs = nowMs,
                    ),
                ),
                fetchedAtMs = nowMs,
            ),
        )
        // Expired "en" rating (25h old) on a fresh show|id meta row (1h old) must be cleared on getMeta
        // so direct play does not skip fetching fresh MDBList ratings.
        db.metaCacheDao().upsert(
            com.velvet.core.storage.data.MetaCacheEntity(
                cacheKey = "show|tt9999080",
                type = "show",
                id = "tt9999080",
                metaJson = json.encodeToString(
                    MetaItem.serializer(),
                    MetaItem(
                        id = "tt9999080",
                        type = "show",
                        name = "Expired Rating Show",
                        countryMetadataPresent = true,
                        mdbListRatings = com.velvet.core.model.MdbListRatings(originalLanguage = "en"),
                        mdbListFetchedAtMs = nowMs - (25L * 60L * 60L * 1000L),
                    ),
                ),
                fetchedAtMs = nowMs - (1L * 60L * 60L * 1000L),
            ),
        )
        mdbServer.enqueue(
            MockResponse().setBody("""{"title":"Expired Rating Show","spoken_language":"ja"}"""),
        )
        val directPlayClient = buildClient(defaultTraktClientId = "", mdbListApiKey = "mdb-test-key")
        try {
            val loadedShow = directPlayClient.meta.getMeta("show", "tt9999079")
            assertEquals(
                "getMeta(show, id) must surface newer series|id ja rating over older show|id en rating",
                "ja",
                loadedShow?.mdbListRatings?.originalLanguage,
            )
            val dualAudio = listOf(
                com.velvet.core.model.tracks.AudioTrackCandidate(
                    ref = com.velvet.core.model.tracks.TrackRef(1, 0),
                    language = "en",
                    label = "English",
                    codec = "mp4a.40.2",
                    channelCount = 2,
                    isDefault = true,
                ),
                com.velvet.core.model.tracks.AudioTrackCandidate(
                    ref = com.velvet.core.model.tracks.TrackRef(2, 0),
                    language = "ja",
                    label = "Japanese",
                    codec = "mp4a.40.2",
                    channelCount = 2,
                    isDefault = false,
                ),
            )
            val selection = com.velvet.core.model.tracks.TrackSelectionEngine.select(
                audio = dualAudio,
                text = emptyList(),
                preferences = com.velvet.core.model.tracks.TrackPreferences(audioLanguages = listOf("en")),
                memory = null,
                originalLanguage = loadedShow?.mdbListRatings?.originalLanguage,
            )
            assertEquals(
                "Direct play must select Japanese track when newer alias rating is ja",
                com.velvet.core.model.tracks.AudioChoice.Track(com.velvet.core.model.tracks.TrackRef(2, 0)),
                selection.audio,
            )

            val expiredShow = directPlayClient.meta.getMeta("show", "tt9999080")
            assertNull(
                "Expired show|id MDBList rating must be cleared on getMeta so playback refreshes ratings",
                expiredShow?.mdbListRatings,
            )
            val refreshed = directPlayClient.meta.getMdbListRatings("show", "tt9999080")
            assertEquals("ja", refreshed?.originalLanguage)
        } finally {
            directPlayClient.closeActor()
        }
    }

    @Test
    fun anExpiredTitleIsReturnedAtOnceAndItsRefreshArrivesAsAnUpdate() = runBlocking {
        installMetaAddon()
        db.metaCacheDao().upsert(
            com.velvet.core.storage.data.MetaCacheEntity(
                cacheKey = "movie|tt9999301",
                type = "movie",
                id = "tt9999301",
                metaJson = """{"id":"tt9999301","type":"movie","name":"Old Name","originalLanguage":"en","countryMetadataPresent":false}""",
                fetchedAtMs = clock.get() - 7L * 60L * 60L * 1000L,
            ),
        )
        val addonAnswers = java.util.concurrent.CountDownLatch(1)
        addonServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                addonAnswers.await(5, java.util.concurrent.TimeUnit.SECONDS)
                return MockResponse().setBody("""{"meta":{"id":"tt9999301","type":"movie","name":"New Name","language":"English"}}""")
            }
        }
        val client = buildClient()
        try {
            val update = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { client.meta.observeMetaUpdates().first() }
            // The addon has not answered, yet both reads return what Room holds, and share one refresh.
            repeat(2) { assertEquals("Old Name", withTimeout(3_000L) { client.meta.getMeta("movie", "tt9999301") }?.name) }

            addonAnswers.countDown()
            val refreshed = withTimeout(5_000L) { update.await() }
            assertEquals("New Name", refreshed.item.name)
            assertEquals("the screen must take the new content, not only its language", true, refreshed.authoritativeRefresh)
            assertEquals("New Name", client.meta.getMeta("movie", "tt9999301")?.name)
            assertEquals(1, addonServer.requestCount)
        } finally {
            addonAnswers.countDown()
            client.closeActor()
        }
    }

    @Test
    fun aTitleCachedBeforeCountryMetadataIsReturnedAtOnceWhileTheAddonHangs() = runBlocking {
        installMetaAddon()
        db.metaCacheDao().upsert(
            com.velvet.core.storage.data.MetaCacheEntity(
                cacheKey = "movie|tt9999304",
                type = "movie",
                id = "tt9999304",
                metaJson = """{"id":"tt9999304","type":"movie","name":"Legacy","originalLanguage":"en"}""",
                fetchedAtMs = clock.get(),
            ),
        )
        val asked = java.util.concurrent.CountDownLatch(1)
        val addonAnswers = java.util.concurrent.CountDownLatch(1)
        addonServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                asked.countDown()
                addonAnswers.await(5, java.util.concurrent.TimeUnit.SECONDS)
                return MockResponse().setBody("""{"meta":{"id":"tt9999304","type":"movie","name":"Current","language":"Japanese"}}""")
            }
        }
        val client = buildClient()
        try {
            val update = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { client.meta.observeMetaUpdates().first() }
            val shown = withTimeout(3_000L) { client.meta.getMeta("movie", "tt9999304") }
            assertEquals("Legacy", shown?.name)
            assertEquals("its language is not settled yet", true, shown?.languageLookupPending)
            assertEquals("a refresh is under way although the row is recent", true, asked.await(3, java.util.concurrent.TimeUnit.SECONDS))

            addonAnswers.countDown()
            val refreshed = withTimeout(5_000L) { update.await() }.item
            assertEquals("Current" to "ja", refreshed.name to refreshed.originalLanguage)
            assertEquals("Current", client.meta.getMeta("movie", "tt9999304")?.name)
            assertEquals(1, addonServer.requestCount)
        } finally {
            addonAnswers.countDown()
            client.closeActor()
        }
    }

    @Test
    fun aSlowPreferredAddonReplacesTheFastAddonsTitleOnScreenAndInRoom() = runBlocking {
        installMetaAddon()
        installSecondAddon("meta")
        val preferredAnswers = java.util.concurrent.CountDownLatch(1)
        addonServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                preferredAnswers.await(5, java.util.concurrent.TimeUnit.SECONDS)
                return MockResponse().setBody("""{"meta":{"id":"tt9999302","type":"movie","name":"Preferred","language":"English"}}""")
            }
        }
        traktServer.enqueue(MockResponse().setBody("""{"meta":{"id":"tt9999302","type":"movie","name":"Fast","language":"English"}}"""))
        val client = buildClient()
        try {
            val update = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { client.meta.observeMetaUpdates().first { it.item.name == "Preferred" } }
            assertEquals("Fast", withTimeout(4_000L) { client.meta.getMeta("movie", "tt9999302") }?.name)
            preferredAnswers.countDown()
            assertEquals(true, withTimeout(5_000L) { update.await() }.authoritativeRefresh)
            assertEquals("Preferred", client.meta.getMeta("movie", "tt9999302")?.name)
        } finally {
            preferredAnswers.countDown()
            client.closeActor()
        }
    }

    @Test
    fun observedStreamsArriveBeforeASlowAddonAnswersAndEndComplete() = runBlocking {
        installMetaAddon("stream")
        installSecondAddon("stream")
        val slowAnswers = java.util.concurrent.CountDownLatch(1)
        addonServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                slowAnswers.await(5, java.util.concurrent.TimeUnit.SECONDS)
                return MockResponse().setBody("""{"streams":[{"name":"Slow","url":"https://slow.invalid/a.mkv"}]}""")
            }
        }
        traktServer.enqueue(MockResponse().setBody("""{"streams":[{"name":"Fast","url":"https://fast.invalid/a.mkv"}]}"""))
        val client = buildClient()
        try {
            val seen = mutableListOf<Pair<List<String?>, Boolean>>()
            withTimeout(8_000L) {
                client.streams.observeStreams("movie", "tt9999303").collect {
                    seen += it.result.items.map { s -> s.name } to it.complete
                    slowAnswers.countDown()
                }
            }
            assertEquals(listOf(listOf("Fast") to false, listOf("Slow", "Fast") to true), seen)
        } finally {
            slowAnswers.countDown()
            client.closeActor()
        }
    }

    /** A second addon, after the one of [installMetaAddon], answered by the server Trakt does not use in these tests. */
    private suspend fun installSecondAddon(resource: String) {
        val descriptor = AddonDescriptor(
            transportUrl = traktServer.url("/manifest.json").toString(),
            manifest = AddonManifest(
                id = "second.test", version = "1.0.0", name = "Second Test",
                types = listOf("movie", "series"), resources = listOf(ManifestResource(resource)),
            ),
        )
        db.installedAddonDao().replaceAll(
            db.installedAddonDao().getAll() + InstalledAddonEntity(
                transportUrl = descriptor.transportUrl,
                addonId = descriptor.manifest.id,
                orderIndex = 1,
                descriptorJson = json.encodeToString(AddonDescriptor.serializer(), descriptor),
                updatedAtMs = clock.get(),
            ),
        )
    }

    @Test
    fun ratingsMemoryCachesEvictLeastRecentlyUsedEntries() = runTest {
        val client = DefaultVelvetDataClient.createForTesting(
            database = db,
            credentialsStore = creds,
            addonClient = StremioAddonClient(),
            accountClient = StremioAccountClient(),
            traktClient = TraktClient(
                apiBaseUrl = traktServer.url("/").toString().trimEnd('/'),
                authBaseUrl = traktServer.url("/").toString().trimEnd('/'),
            ),
            mdbListClient = MdbListClient(
                apiBaseUrl = mdbServer.url("/").toString().trimEnd('/'),
                minRequestIntervalMs = 0L,
            ),
            defaultTraktClientId = "build-trakt-id",
            mdbListApiKey = "build-mdb-key",
            clockMs = { clock.get() },
            ratingsMemoryCacheMax = 2,
        )
        try {
            traktServer.enqueue(MockResponse().setBody("""{"rating":8.1,"votes":100}"""))
            traktServer.enqueue(MockResponse().setBody("""{"rating":8.2,"votes":200}"""))
            mdbServer.enqueue(MockResponse().setBody("""{"ratings":[{"source":"tomatoes","value":81,"votes":100}]}"""))
            mdbServer.enqueue(MockResponse().setBody("""{"ratings":[{"source":"tomatoes","value":82,"votes":200}]}"""))

            assertEquals(8.1, client.meta.getTraktRating("movie", "tt0000001")!!.rating, 0.0001)
            assertEquals(8.2, client.meta.getTraktRating("movie", "tt0000002")!!.rating, 0.0001)
            assertEquals(81, client.meta.getMdbListRatings("movie", "tt0000001")!!.rtCritics)
            assertEquals(82, client.meta.getMdbListRatings("movie", "tt0000002")!!.rtCritics)
            assertEquals(2, traktServer.requestCount)
            assertEquals(2, mdbServer.requestCount)

            // Touch tt0000001 so it becomes MRU; inserting tt0000003 evicts LRU tt0000002.
            assertEquals(8.1, client.meta.getTraktRating("movie", "tt0000001")!!.rating, 0.0001)
            assertEquals(81, client.meta.getMdbListRatings("movie", "tt0000001")!!.rtCritics)
            assertEquals(2, traktServer.requestCount)
            assertEquals(2, mdbServer.requestCount)

            traktServer.enqueue(MockResponse().setBody("""{"rating":8.3,"votes":300}"""))
            mdbServer.enqueue(MockResponse().setBody("""{"ratings":[{"source":"tomatoes","value":83,"votes":300}]}"""))
            assertEquals(8.3, client.meta.getTraktRating("movie", "tt0000003")!!.rating, 0.0001)
            assertEquals(83, client.meta.getMdbListRatings("movie", "tt0000003")!!.rtCritics)
            assertEquals(3, traktServer.requestCount)
            assertEquals(3, mdbServer.requestCount)

            // MRU tt0000001 stays cached; LRU tt0000002 refetches.
            assertEquals(8.1, client.meta.getTraktRating("movie", "tt0000001")!!.rating, 0.0001)
            assertEquals(81, client.meta.getMdbListRatings("movie", "tt0000001")!!.rtCritics)
            assertEquals(3, traktServer.requestCount)
            assertEquals(3, mdbServer.requestCount)

            traktServer.enqueue(MockResponse().setBody("""{"rating":9.2,"votes":220}"""))
            mdbServer.enqueue(MockResponse().setBody("""{"ratings":[{"source":"tomatoes","value":92,"votes":220}]}"""))
            assertEquals(9.2, client.meta.getTraktRating("movie", "tt0000002")!!.rating, 0.0001)
            assertEquals(92, client.meta.getMdbListRatings("movie", "tt0000002")!!.rtCritics)
            assertEquals(4, traktServer.requestCount)
            assertEquals(4, mdbServer.requestCount)
        } finally {
            client.closeActor()
        }
    }
}
