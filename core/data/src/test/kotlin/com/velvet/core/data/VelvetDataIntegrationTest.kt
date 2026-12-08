package com.velvet.core.data

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.data.fake.FakeVelvetDataClient
import com.velvet.core.model.AddonDescriptor
import com.velvet.core.model.AddonManifest
import com.velvet.core.model.CatalogRef
import com.velvet.core.model.LibraryItemState
import com.velvet.core.model.ManifestCatalog
import com.velvet.core.model.ManifestResource
import com.velvet.core.model.MetaPreview
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.StremioLibraryItem
import com.velvet.core.model.StremioUser
import com.velvet.core.model.StremioWatchedBitfield
import com.velvet.core.model.TraktClientCredentials
import com.velvet.core.model.TraktMediaIds
import com.velvet.core.model.TraktMediaType
import com.velvet.core.model.TraktScrobbleAction
import com.velvet.core.model.TraktScrobbleRequest
import com.velvet.core.model.TraktToken
import com.velvet.core.storage.data.InstalledAddonEntity
import com.velvet.core.storage.data.LibraryItemEntity
import com.velvet.core.storage.data.OfflineMutationEntity
import com.velvet.core.storage.data.OfflineMutationTypes
import com.velvet.core.storage.data.SecretCipher
import com.velvet.core.storage.data.SecureCredentialsStore
import com.velvet.core.storage.data.VelvetDataDatabase
import com.velvet.core.stremio.StremioAccountClient
import com.velvet.core.stremio.StremioAddonClient
import com.velvet.core.stremio.TraktApiException
import com.velvet.core.stremio.TraktClient
import com.velvet.core.stremio.TraktDevicePollResult
import java.security.SecureRandom
import java.time.Instant
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

private class IntegrationTestCipher : SecretCipher {
    private val key = SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "AES")

    override fun encrypt(plaintext: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val enc = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(byteArrayOf(iv.size.toByte()) + iv + enc, Base64.NO_WRAP)
    }

    override fun decrypt(ciphertext: String): String? = runCatching {
        val all = Base64.decode(ciphertext, Base64.NO_WRAP)
        val ivLen = all[0].toInt() and 0xFF
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, all.copyOfRange(1, 1 + ivLen)))
        String(cipher.doFinal(all.copyOfRange(1 + ivLen, all.size)), Charsets.UTF_8)
    }.getOrNull()
}

@RunWith(RobolectricTestRunner::class)
class VelvetDataIntegrationTest {

    private lateinit var context: Context
    private lateinit var db: VelvetDataDatabase
    private lateinit var credsStore: SecureCredentialsStore
    private lateinit var stremioServer: MockWebServer
    private lateinit var traktServer: MockWebServer
    private lateinit var client: DefaultVelvetDataClient
    private val clock = AtomicLong(1_760_000_000_000L)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = VelvetDataDatabase.createInMemory(context)
        val prefsName = "velvet_integration_creds_${System.nanoTime()}"
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit().clear().commit()
        credsStore = SecureCredentialsStore(context, cipher = IntegrationTestCipher(), prefsName = prefsName)
        stremioServer = MockWebServer().apply { start() }
        traktServer = MockWebServer().apply { start() }
        client = DefaultVelvetDataClient(
            database = db,
            credentialsStore = credsStore,
            addonClient = StremioAddonClient(),
            accountClient = StremioAccountClient(
                apiBaseUrl = stremioServer.url("/api").toString().trimEnd('/'),
                linkApiBaseUrl = stremioServer.url("/link").toString().trimEnd('/'),
            ),
            traktClient = TraktClient(
                apiBaseUrl = traktServer.url("/").toString().trimEnd('/'),
                authBaseUrl = traktServer.url("/").toString().trimEnd('/'),
            ),
            clockMs = { clock.get() },
            progressSyncIntervalMs = 30_000L,
        )
    }

    @After
    fun tearDown() {
        client.closeActor()
        DefaultVelvetDataClient.clearInstancesForTesting()
        db.close()
        stremioServer.shutdown()
        traktServer.shutdown()
    }

    // --- Part A: One owner per credential store ---

    @Test
    fun createSingleton_returnsSameInstancePerCredentialStore() {
        DefaultVelvetDataClient.clearInstancesForTesting()
        val first = DefaultVelvetDataClient.create(context, prefsName = "velvet_singleton_a")
        val second = DefaultVelvetDataClient.create(context, prefsName = "velvet_singleton_a")
        val other = DefaultVelvetDataClient.create(context, prefsName = "velvet_singleton_b")
        assertSame(first, second)
        assertNotSame(first, other)
    }

    // --- Round 3 Probe #1: Concurrent flush + Trakt account switch ---

    @Test
    fun concurrentFlushAndTraktAccountSwitch_neverSendsAccountAStopWithAccountBToken() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktAccountId("account_a")
        credsStore.saveTraktToken(TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val stopInFlight = CountDownLatch(1)
        val releaseStopA = CountDownLatch(1)
        val scrobbleAuthHeaders = CopyOnWriteArrayList<String>()

        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val auth = request.getHeader("Authorization").orEmpty()
                return when {
                    request.path == "/scrobble/stop" -> {
                        scrobbleAuthHeaders.add(auth)
                        if (auth == "Bearer tok_a") {
                            stopInFlight.countDown()
                            releaseStopA.await(5, TimeUnit.SECONDS)
                            return MockResponse().setResponseCode(502)
                        }
                        MockResponse().setBody("""{"id":999,"action":"scrobble","progress":95.0}""")
                    }
                    request.path == "/oauth/device/token" -> {
                        MockResponse().setBody("""{"access_token":"tok_b","refresh_token":"ref_b","expires_in":7776000,"created_at":1760000010}""")
                    }
                    request.path == "/users/settings" -> {
                        MockResponse().setBody("""{"user":{"ids":{"slug":"account_b"}}}""")
                    }
                    request.path?.startsWith("/sync/history") == true -> {
                        MockResponse().setBody("[]")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val reqA = TraktScrobbleRequest(
            action = TraktScrobbleAction.STOP,
            mediaType = TraktMediaType.MOVIE,
            ids = TraktMediaIds(imdb = "tt3330001"),
            progressPercent = 95.0,
            sessionId = "play-a-1",
            occurredAtEpochMs = clock.get(),
        )

        // 1. Account A starts STOP; server holds it in flight.
        val directStopJob = launch(Dispatchers.IO) { client.scrobble.scrobble(reqA) }
        assertTrue(stopInFlight.await(5, TimeUnit.SECONDS))

        // 2. Concurrent flushOfflineQueue() enters and waits on the per-play gate for Account A's STOP.
        val flushJob = launch(Dispatchers.IO) { client.account.flushOfflineQueue() }
        Thread.sleep(100)

        // 3. Account switches to Account B while A's STOP is in flight and flush is waiting!
        val switchResult = client.account.pollTraktDeviceAuth("dev_b")
        assertTrue(switchResult is TraktDevicePollResult.Authorized)
        assertEquals("account_b", credsStore.getTraktAccountId())

        // 4. Release Account A's HTTP call and let both jobs finish.
        releaseStopA.countDown()
        directStopJob.join()
        flushJob.join()

        // Account A's queued STOP MUST NEVER have been sent with Bearer tok_b!
        assertFalse(
            "Account A STOP must never be sent with Account B token: $scrobbleAuthHeaders",
            scrobbleAuthHeaders.contains("Bearer tok_b"),
        )
        assertEquals(0, db.offlineMutationDao().getPendingCount())
    }

    // --- Round 3 Probe #2 & #3: Stremio write in flight during sign-out + B sign-in & unowned data drop ---

    @Test
    fun stremioWriteInFlightDuringSignOutAndNewSignIn_neverReachesAccountBAndSignInDropsUnownedData() = runTest {
        val metaServer = MockWebServer().apply { start() }
        val metaInFlight = CountDownLatch(1)
        val releaseMeta = CountDownLatch(1)
        val putBodiesByAuth = CopyOnWriteArrayList<Pair<String, String>>()

        metaServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                metaInFlight.countDown()
                releaseMeta.await(5, TimeUnit.SECONDS)
                return MockResponse().setBody(
                    """
                    {
                      "meta": {
                        "id": "tt_series_a",
                        "type": "series",
                        "name": "Series A",
                        "videos": [
                          {"id":"tt_series_a:1:1","season":1,"episode":1},
                          {"id":"tt_series_a:1:2","season":1,"episode":2}
                        ]
                      }
                    }
                    """.trimIndent(),
                )
            }
        }

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/logout" -> MockResponse().setBody("""{"result":{"success":true}}""")
                    "/api/login" -> MockResponse().setBody(
                        """{"result":{"authKey":"auth_b","user":{"_id":"user_b","email":"b@example.invalid"}}}""",
                    )
                    "/api/addonCollectionGet" -> MockResponse().setBody("""{"result":{"addons":[]}}""")
                    "/api/datastorePut" -> {
                        val key = Regex(""""authKey"\s*:\s*"([^"]+)"""").find(body)?.groupValues?.get(1).orEmpty()
                        putBodiesByAuth.add(key to body)
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        try {
            // Seed Account A + addon + an anonymous/A local library item.
            credsStore.saveStremioAuthKey("auth_a")
            credsStore.saveStremioUser(StremioUser(id = "user_a"))
            val addon = AddonDescriptor(
                transportUrl = metaServer.url("/manifest.json").toString(),
                manifest = AddonManifest(
                    id = "meta.addon",
                    version = "1.0.0",
                    name = "Meta",
                    types = listOf("series"),
                    resources = listOf(ManifestResource("meta")),
                ),
            )
            db.installedAddonDao().insertAll(
                listOf(
                    InstalledAddonEntity(
                        transportUrl = addon.transportUrl,
                        addonId = addon.manifest.id,
                        orderIndex = 0,
                        descriptorJson = json.encodeToString(AddonDescriptor.serializer(), addon),
                        updatedAtMs = clock.get(),
                    ),
                ),
            )
            db.libraryItemDao().upsert(
                LibraryItemEntity(
                    id = "tt_unowned_local",
                    type = "movie",
                    name = "Unowned Local Movie",
                    poster = null,
                    removed = false,
                    temp = false,
                    mtimeEpochMs = clock.get(),
                    lastWatchedEpochMs = null,
                    timeOffsetMs = 10_000L,
                    durationMs = 100_000L,
                    timesWatched = 0,
                    velvetAddedMirror = false,
                    itemJson = json.encodeToString(
                        StremioLibraryItem.serializer(),
                        StremioLibraryItem("tt_unowned_local", "Unowned Local Movie", "movie", mtimeEpochMs = clock.get()),
                    ),
                ),
            )

            // Account A starts markEpisodeWatched (pauses in live getMeta).
            val seriesA = MetaPreview("tt_series_a", "series", "Series A")
            val writeAJob = launch(Dispatchers.IO) {
                client.library.markEpisodeWatched(seriesA, videoId = "tt_series_a:1:2", watched = true)
            }
            assertTrue(metaInFlight.await(5, TimeUnit.SECONDS))

            // Account A signs out, then Account B signs in!
            client.account.signOutStremio()
            // Also seed an anonymous offline item before B signs in to verify sign-in drops unowned local data.
            client.library.recordPlaybackProgress(MetaPreview("tt_anon", "movie", "Anon Movie"), 5_000L, 60_000L)
            assertNotNull(client.library.observeItem("tt_anon").first())

            val userB = client.account.signInStremioWithPassword("b@example.invalid", "pw")
            assertEquals("user_b", userB.id)
            // Sign-in MUST have dropped unowned anonymous local data!
            assertNull(client.library.observeItem("tt_anon").first())
            assertNull(client.library.observeItem("tt_unowned_local").first())

            // Release Account A's slow getMeta().
            releaseMeta.countDown()
            writeAJob.join()

            // Account A's series MUST NOT exist in Account B's DB and MUST NEVER reach Account B's datastorePut!
            assertNull(client.library.observeItem("tt_series_a").first())
            assertTrue(
                "Account A item must never be sent with Account B authKey: $putBodiesByAuth",
                putBodiesByAuth.none { (auth, body) -> auth == "auth_b" && body.contains("tt_series_a") },
            )
        } finally {
            metaServer.shutdown()
        }
    }

    // --- Round 3 Probe #4: Watchlist add during sync never tombstoned ---

    @Test
    fun watchlistAddDuringSync_isNeverTombstonedWhetherPostSucceedsOrFailsOffline() = runTest {
        credsStore.saveStremioAuthKey("auth_live")
        credsStore.saveStremioUser(StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktAccountId("alice")
        credsStore.saveTraktToken(TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val syncEnteredGetWatchlist = CountDownLatch(1)
        val releaseSyncGetWatchlist = CountDownLatch(1)
        val failNextPost = AtomicBoolean(false)

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setBody("""{"result":{"success":true}}""")
        }

        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/sync/last_activities" -> MockResponse().setBody(
                    """{"movies":{"watchlisted_at":"2026-01-01T00:00:00.000Z"},"shows":{"watchlisted_at":"2026-01-01T00:00:00.000Z"},"lists":{"updated_at":"2026-01-01T00:00:00.000Z"}}""",
                )
                request.path?.startsWith("/sync/watchlist") == true && request.method == "GET" -> {
                    syncEnteredGetWatchlist.countDown()
                    releaseSyncGetWatchlist.await(5, TimeUnit.SECONDS)
                    // Server returns empty watchlist (snapshot taken before concurrent toggles!).
                    MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                }
                request.path == "/sync/watchlist" && request.method == "POST" -> {
                    if (failNextPost.get()) {
                        MockResponse().setResponseCode(503)
                    } else {
                        MockResponse().setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                    }
                }
                request.path?.startsWith("/users/me/lists") == true -> {
                    MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        val syncJob = launch(Dispatchers.IO) {
            client.watchlist.syncWatchlistAndLists(forceRefresh = true)
        }
        assertTrue(syncEnteredGetWatchlist.await(5, TimeUnit.SECONDS))

        // Toggle #1 succeeds on Trakt while sync GET is in flight.
        failNextPost.set(false)
        val addedOnline = MetaPreview("tt4440001", "movie", "Added Online During Sync")
        assertEquals(WatchlistToggleResult.Synced, client.watchlist.toggleWatchlist(addedOnline, add = true))

        // Toggle #2 fails offline while sync GET is in flight.
        failNextPost.set(true)
        val addedOffline = MetaPreview("tt4440002", "movie", "Added Offline During Sync")
        assertEquals(WatchlistToggleResult.QueuedOffline, client.watchlist.toggleWatchlist(addedOffline, add = true))

        releaseSyncGetWatchlist.countDown()
        syncJob.join()

        // NEITHER item may be tombstoned in Stremio Library or dropped from Watchlist!
        val libOnline = client.library.observeItem("tt4440001").first()!!
        val libOffline = client.library.observeItem("tt4440002").first()!!
        assertFalse("Online add during sync must not be tombstoned", libOnline.removed)
        assertFalse("Offline add during sync must not be tombstoned", libOffline.removed)

        val wlIds = client.watchlist.observeWatchlist().first().map { it.id }.toSet()
        assertTrue(wlIds.contains("tt4440001"))
        assertTrue(wlIds.contains("tt4440002"))
    }

    // --- Round 3 Probe #5: Toggle + Sync concurrent stress (zero deadlock) ---

    @Test
    fun concurrentWatchlistToggleAndSync_neverDeadlocks(): Unit = runBlocking {
        credsStore.saveStremioAuthKey("auth_live")
        credsStore.saveStremioUser(StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktAccountId("alice")
        credsStore.saveTraktToken(TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setBody("""{"result":{"success":true}}""")
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/sync/last_activities" -> MockResponse().setBody(
                    """{"movies":{"watchlisted_at":"2026-01-01T00:00:00.000Z"},"shows":{"watchlisted_at":"2026-01-01T00:00:00.000Z"},"lists":{"updated_at":"2026-01-01T00:00:00.000Z"}}""",
                )
                request.path?.startsWith("/sync/watchlist") == true && request.method == "GET" -> {
                    MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                }
                request.path == "/sync/watchlist" && request.method == "POST" -> {
                    MockResponse().setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                }
                request.path == "/sync/watchlist/remove" && request.method == "POST" -> {
                    MockResponse().setBody("""{"deleted":{"movies":1,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                }
                request.path?.startsWith("/users/me/lists") == true -> {
                    MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        withTimeout(10_000L) {
            val jobs = (1..10).map { idx ->
                async(Dispatchers.IO) {
                    if (idx % 2 == 0) {
                        client.watchlist.syncWatchlistAndLists(forceRefresh = true)
                    } else {
                        client.watchlist.toggleWatchlist(
                            MetaPreview("tt555000$idx", "movie", "Movie $idx"),
                            add = true,
                        )
                    }
                }
            }
            jobs.awaitAll()
        }
    }

    // --- Round 3 Probe #6 + Round 2 Write A/B probe: Delayed bulk replay vs acknowledged seek ---

    @Test
    fun delayedBulkReplayVsAcknowledgedSeek_preservesNewerSeekOrdering() = runTest {
        credsStore.saveStremioAuthKey("auth_live")
        credsStore.saveStremioUser(StremioUser(id = "u1"))

        val bulkGetEntered = CountDownLatch(1)
        val releaseBulkGet = CountDownLatch(1)
        val bulkPutEntered = CountDownLatch(1)
        val releaseBulkPut = CountDownLatch(1)
        val putOffsetsReceived = CopyOnWriteArrayList<Long>()
        val holdBulkGet = AtomicBoolean(false)
        val holdBulkPut = AtomicBoolean(false)

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/datastoreGet" -> {
                        if (holdBulkGet.get()) {
                            bulkGetEntered.countDown()
                            releaseBulkGet.await(5, TimeUnit.SECONDS)
                        }
                        MockResponse().setBody("""{"result":[]}""")
                    }
                    "/api/datastorePut" -> {
                        val offset = Regex(""""timeOffset"\s*:\s*(\d+)""").find(body)?.groupValues?.get(1)?.toLong() ?: -1L
                        if (holdBulkPut.get() && offset == 10_000L) {
                            bulkPutEntered.countDown()
                            releaseBulkPut.await(5, TimeUnit.SECONDS)
                        }
                        putOffsetsReceived.add(offset)
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        // Case A: Bulk replay PUT for 10_000ms is delayed in flight while user seeks to 250_000ms.
        // Per-item push serialization guarantees 10_000ms completes BEFORE 250_000ms is sent, so server ends at 250_000ms!
        val item = MetaPreview("tt6660001", "movie", "Ordering Movie")
        val initialStale = StremioLibraryItem(
            id = item.id,
            name = item.name,
            type = item.type,
            removed = false,
            temp = false,
            mtimeEpochMs = clock.get(),
            state = LibraryItemState(timeOffsetMs = 10_000L, durationMs = 1_000_000L, videoId = item.id),
        )
        db.libraryItemDao().upsert(
            LibraryItemEntity(
                id = initialStale.id,
                type = initialStale.type,
                name = initialStale.name,
                poster = null,
                removed = false,
                temp = false,
                mtimeEpochMs = initialStale.mtimeEpochMs,
                lastWatchedEpochMs = null,
                timeOffsetMs = 10_000L,
                durationMs = 1_000_000L,
                timesWatched = 0,
                velvetAddedMirror = false,
                itemJson = json.encodeToString(StremioLibraryItem.serializer(), initialStale),
            ),
        )
        db.offlineMutationDao().enqueueReplacingDedupe(
            OfflineMutationEntity(
                accountScope = "stremio:u1",
                mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                dedupeKey = item.id,
                payloadJson = json.encodeToString(StremioLibraryItem.serializer(), initialStale),
                createdAtMs = clock.get(),
            ),
        )

        holdBulkPut.set(true)
        val bulkJob = launch(Dispatchers.IO) { client.account.flushOfflineQueue() }
        assertTrue(bulkPutEntered.await(5, TimeUnit.SECONDS))

        clock.addAndGet(5_000L)
        val seekJob = launch(Dispatchers.IO) {
            client.library.recordPlaybackProgress(item, 250_000L, 1_000_000L, isSeek = true)
        }
        Thread.sleep(100)
        releaseBulkPut.countDown()
        bulkJob.join()
        seekJob.join()

        assertEquals(listOf(10_000L, 250_000L), putOffsetsReceived)
        assertEquals(0, db.offlineMutationDao().getPendingCount())

        // Case B: Bulk replay paused in datastoreGet while newer seek (500_000ms) runs & gets ACKed ->
        // bulk replay must NOT re-send stale payload after waking!
        putOffsetsReceived.clear()
        holdBulkPut.set(false)
        val stale2 = initialStale.copy(
            mtimeEpochMs = clock.addAndGet(1_000L),
            state = initialStale.state.copy(timeOffsetMs = 300_000L),
        )
        db.offlineMutationDao().enqueueReplacingDedupe(
            OfflineMutationEntity(
                accountScope = "stremio:u1",
                mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                dedupeKey = item.id,
                payloadJson = json.encodeToString(StremioLibraryItem.serializer(), stale2),
                createdAtMs = clock.get(),
            ),
        )
        holdBulkGet.set(true)
        val bulkJob2 = launch(Dispatchers.IO) { client.account.flushOfflineQueue() }
        assertTrue(bulkGetEntered.await(5, TimeUnit.SECONDS))

        clock.addAndGet(5_000L)
        client.library.recordPlaybackProgress(item, 500_000L, 1_000_000L, isSeek = true)
        releaseBulkGet.countDown()
        bulkJob2.join()

        assertEquals(listOf(500_000L), putOffsetsReceived)
    }

    @Test
    fun ackOfWriteADoesNotDeleteNewerConcurrentWriteB() = runTest {
        credsStore.saveStremioAuthKey("auth_live")
        credsStore.saveStremioUser(StremioUser(id = "u1"))

        val writeAEnteredServer = CountDownLatch(1)
        val allowWriteAToFinish = CountDownLatch(1)
        val failWriteBNetwork = AtomicBoolean(false)

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/api/datastorePut") {
                    val body = request.body.readUtf8()
                    if (body.contains("\"timeOffset\":100000")) {
                        writeAEnteredServer.countDown()
                        allowWriteAToFinish.await(5, TimeUnit.SECONDS)
                        return MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                    return if (failWriteBNetwork.get()) {
                        MockResponse().setResponseCode(503)
                    } else {
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                }
                return MockResponse().setResponseCode(404)
            }
        }

        val item = MetaPreview("tt_race", "movie", "Race Movie")
        val jobA = launch(Dispatchers.IO) {
            client.library.recordPlaybackProgress(item, 100_000L, 1_000_000L, isSeek = true)
        }
        assertTrue(writeAEnteredServer.await(5, TimeUnit.SECONDS))

        failWriteBNetwork.set(true)
        clock.addAndGet(5_000L)
        val jobB = launch(Dispatchers.IO) {
            client.library.recordPlaybackProgress(item, 250_000L, 1_000_000L, isSeek = true)
        }
        Thread.sleep(150)
        allowWriteAToFinish.countDown()
        jobA.join()
        jobB.join()

        val pending = db.offlineMutationDao().getAllPending()
        assertEquals(1, pending.size)
        val decoded = json.decodeFromString(StremioLibraryItem.serializer(), pending.single().payloadJson)
        assertEquals(250_000L, decoded.state.timeOffsetMs)
    }

    // --- Round 3 Probe #7: Trakt token refresh during account switch never overwrites B ---

    @Test
    fun traktTokenRefreshDuringAccountSwitch_neverOverwritesAccountBToken() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktAccountId("account_a")
        // Expired token for Account A.
        credsStore.saveTraktToken(TraktToken("old_tok_a", "ref_a", expiresInSec = 10L, createdAtEpochSec = 1_000L))

        val refreshEntered = CountDownLatch(1)
        val releaseRefresh = CountDownLatch(1)
        val refreshCount = AtomicInteger(0)

        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/oauth/token" -> {
                    refreshCount.incrementAndGet()
                    refreshEntered.countDown()
                    releaseRefresh.await(5, TimeUnit.SECONDS)
                    MockResponse().setBody("""{"access_token":"refreshed_a","refresh_token":"ref_a2","expires_in":7776000,"created_at":1760000000}""")
                }
                "/oauth/device/token" -> {
                    MockResponse().setBody("""{"access_token":"tok_b","refresh_token":"ref_b","expires_in":7776000,"created_at":1760000000}""")
                }
                "/users/settings" -> {
                    MockResponse().setBody("""{"user":{"ids":{"slug":"account_b"}}}""")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        // Two concurrent calls for Account A trigger ONE refresh, paused in flight.
        val job1 = launch(Dispatchers.IO) { client.watchlist.syncWatchlistAndLists(forceRefresh = true) }
        val job2 = launch(Dispatchers.IO) { client.watchlist.syncWatchlistAndLists(forceRefresh = true) }
        assertTrue(refreshEntered.await(5, TimeUnit.SECONDS))

        // Switch to Account B while A's refresh is in flight!
        val switchRes = client.account.pollTraktDeviceAuth("dev_b")
        assertTrue(switchRes is TraktDevicePollResult.Authorized)
        assertEquals("tok_b", credsStore.getTraktToken()?.accessToken)

        // Release A's refresh; it MUST discard "refreshed_a" and NEVER overwrite "tok_b"!
        releaseRefresh.countDown()
        job1.join()
        job2.join()

        assertEquals(1, refreshCount.get())
        assertEquals("account_b", credsStore.getTraktAccountId())
        assertEquals("tok_b", credsStore.getTraktToken()?.accessToken)
    }

    // --- Round 3 Probe #8: HTTP 503 on /users/settings keeps prior session & pending STOP ---

    @Test
    fun traktReauthSettings503_preservesPriorSessionAndPendingStop() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktAccountId("alice")
        credsStore.saveTraktToken(TraktToken("tok_a_old", "ref_a_old", 7_776_000L, clock.get() / 1000L))

        val settingsOnline = AtomicBoolean(false)
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/scrobble/stop" -> MockResponse().setResponseCode(503)
                "/oauth/device/token" -> {
                    MockResponse().setBody("""{"access_token":"tok_a_new","refresh_token":"ref_a_new","expires_in":7776000,"created_at":1760000010}""")
                }
                "/users/settings" -> {
                    if (!settingsOnline.get()) {
                        MockResponse().setResponseCode(503)
                    } else {
                        MockResponse().setBody("""{"user":{"ids":{"slug":"alice"}}}""")
                    }
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        // Queue a pending STOP for Alice.
        val stopReq = TraktScrobbleRequest(
            action = TraktScrobbleAction.STOP,
            mediaType = TraktMediaType.MOVIE,
            ids = TraktMediaIds(imdb = "tt8880001"),
            progressPercent = 94.0,
            sessionId = "alice-play-1",
            occurredAtEpochMs = clock.get(),
        )
        assertTrue(client.scrobble.scrobble(stopReq) is ScrobbleExecutionResult.QueuedOffline)
        assertEquals(1, db.offlineMutationDao().getPendingCount())

        // Reauth while /users/settings returns 503 -> MUST fail without wiping Alice's token or pending STOP!
        try {
            client.account.pollTraktDeviceAuth("dev_alice_reauth")
            fail("Expected TraktApiException on /users/settings 503")
        } catch (e: TraktApiException) {
            assertEquals(503, e.httpStatus)
        }
        assertEquals("alice", credsStore.getTraktAccountId())
        assertEquals("tok_a_old", credsStore.getTraktToken()?.accessToken)
        assertEquals(1, db.offlineMutationDao().getPendingCount())

        // Once /users/settings recovers and confirms "alice", new token is saved AND Alice's pending STOP is STILL preserved!
        settingsOnline.set(true)
        val ok = client.account.pollTraktDeviceAuth("dev_alice_reauth")
        assertTrue(ok is TraktDevicePollResult.Authorized)
        assertEquals("tok_a_new", credsStore.getTraktToken()?.accessToken)
        assertEquals(1, db.offlineMutationDao().getPendingCount())
    }

    // --- Round 3 Probe #9: STOP reconciliation with later retry timestamp + two plays a day apart ---

    @Test
    fun traktScrobbleReconciliation_usesOriginalTimestampAndConsumesHistoryIdAcrossTwoPlaysADayApart() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktAccountId("alice")
        credsStore.saveTraktToken(TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val day1Ms = clock.get()
        val day2Ms = day1Ms + 24L * 60L * 60L * 1000L
        val stopPosts = AtomicInteger(0)
        val historyEntries = Collections.synchronizedList(mutableListOf<String>())
        val failPosts = AtomicBoolean(true)

        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/scrobble/stop" -> {
                    stopPosts.incrementAndGet()
                    if (failPosts.get()) {
                        MockResponse().setResponseCode(502)
                    } else {
                        MockResponse().setBody("""{"id":9002,"action":"scrobble","progress":95.0}""")
                    }
                }
                request.path?.startsWith("/sync/history") == true -> {
                    // Deliberately return ALL history entries (ignoring start_at/end_at) to prove
                    // client-side timestamp window + consumed historyId tracking prevent cross-play consumption!
                    MockResponse()
                        .setHeader("X-Pagination-Page-Count", "1")
                        .setBody("[${historyEntries.joinToString(",")}]")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        // Play 1 on Day 1: attempt 1 gets 502 (but server actually recorded history id=9001 at day1Ms).
        val play1 = TraktScrobbleRequest(
            action = TraktScrobbleAction.STOP,
            mediaType = TraktMediaType.MOVIE,
            ids = TraktMediaIds(imdb = "tt9990001"),
            progressPercent = 95.0,
            sessionId = "play-day-1",
            occurredAtEpochMs = day1Ms,
        )
        assertTrue(client.scrobble.scrobble(play1) is ScrobbleExecutionResult.QueuedOffline)
        assertEquals(1, stopPosts.get())

        // Server actually recorded historyId 9001 at day1Ms.
        historyEntries.add("""{"id":9001,"watched_at":"${Instant.ofEpochMilli(day1Ms)}","type":"movie","movie":{"ids":{"imdb":"tt9990001"}}}""")

        // Direct retry of Play 1 TWO HOURS LATER with a later occurredAtEpochMs:
        // Must STILL reconcile against originalAttemptEpochMs (day1Ms), consume 9001, and NOT re-POST!
        val play1LaterRetry = play1.copy(occurredAtEpochMs = day1Ms + 2L * 60L * 60L * 1000L)
        val res1 = client.scrobble.scrobble(play1LaterRetry)
        assertTrue(res1 is ScrobbleExecutionResult.Sent)
        assertTrue((res1 as ScrobbleExecutionResult.Sent).result.alreadyRecorded)
        assertEquals(1, stopPosts.get())

        // Play 2 on Day 2 (same movie, different sessionId): first attempt gets 502, then replay runs.
        // Even though /sync/history still returns historyId=9001 (from Day 1), Play 2 MUST NOT be consumed by 9001!
        val play2 = play1.copy(sessionId = "play-day-2", occurredAtEpochMs = day2Ms)
        assertTrue(client.scrobble.scrobble(play2) is ScrobbleExecutionResult.QueuedOffline)
        assertEquals(2, stopPosts.get())

        failPosts.set(false)
        val flush = client.account.flushOfflineQueue()
        assertEquals(1, flush.succeeded)
        assertEquals(3, stopPosts.get())
        assertEquals(0, db.offlineMutationDao().getPendingCount())
    }

    // --- Round 3 Probe #10: Mirror of A vs B's empty watchlist + 45s progress survives sync ---

    @Test
    fun traktMirrorOwnershipAndProgressRecheck_accountBEmptyWatchlistKeepsAccountAMirrorAnd45sProgressSurvivesSync() = runTest {
        credsStore.saveStremioAuthKey("auth_live")
        credsStore.saveStremioUser(StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktAccountId("account_a")
        credsStore.saveTraktToken(TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val syncPausedInGet = CountDownLatch(1)
        val releaseSyncGet = CountDownLatch(1)
        val pauseNextWatchlistGet = AtomicBoolean(false)

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setBody("""{"result":{"success":true}}""")
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/sync/watchlist" && request.method == "POST" -> {
                    MockResponse().setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                }
                request.path == "/sync/last_activities" -> MockResponse().setBody(
                    """{"movies":{"watchlisted_at":"2026-02-01T00:00:00.000Z"},"shows":{"watchlisted_at":"2026-02-01T00:00:00.000Z"},"lists":{"updated_at":"2026-02-01T00:00:00.000Z"}}""",
                )
                request.path?.startsWith("/sync/watchlist") == true && request.method == "GET" -> {
                    if (pauseNextWatchlistGet.get()) {
                        syncPausedInGet.countDown()
                        releaseSyncGet.await(5, TimeUnit.SECONDS)
                    }
                    MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                }
                request.path?.startsWith("/users/me/lists") == true -> {
                    MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                }
                request.path == "/oauth/device/token" -> {
                    MockResponse().setBody("""{"access_token":"tok_b","refresh_token":"ref_b","expires_in":7776000,"created_at":1760000010}""")
                }
                request.path == "/users/settings" -> {
                    MockResponse().setBody("""{"user":{"ids":{"slug":"account_b"}}}""")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        // 1. Account A adds Movie M1 (creates mirror owned by trakt:account_a) and Movie M2.
        val m1 = MetaPreview("tt7770001", "movie", "Account A Mirror")
        val m2 = MetaPreview("tt7770002", "movie", "Watched Mid-Sync Mirror")
        assertEquals(WatchlistToggleResult.Synced, client.watchlist.toggleWatchlist(m1, add = true))
        assertEquals(WatchlistToggleResult.Synced, client.watchlist.toggleWatchlist(m2, add = true))

        // 2. While Account A's sync is paused in GET /sync/watchlist (returning empty), user watches 45,000ms of M2!
        pauseNextWatchlistGet.set(true)
        val syncAJob = launch(Dispatchers.IO) { client.watchlist.syncWatchlistAndLists(forceRefresh = true) }
        assertTrue(syncPausedInGet.await(5, TimeUnit.SECONDS))

        clock.addAndGet(5_000L)
        client.library.recordPlaybackProgress(m2, 45_000L, 1_000_000L)

        releaseSyncGet.countDown()
        syncAJob.join()

        // M2 MUST keep its 45,000ms progress and MUST NOT be tombstoned!
        val m2AfterSync = client.library.observeItem(m2.id).first()!!
        assertFalse(m2AfterSync.removed)
        assertEquals(45_000L, m2AfterSync.state.timeOffsetMs)

        // 3. Re-add M1 under Account A, then switch Trakt to Account B and sync B's empty watchlist.
        pauseNextWatchlistGet.set(false)
        assertEquals(WatchlistToggleResult.Synced, client.watchlist.toggleWatchlist(m1, add = true))
        assertFalse(client.library.observeItem(m1.id).first()!!.removed)

        assertTrue(client.account.pollTraktDeviceAuth("dev_b") is TraktDevicePollResult.Authorized)
        val syncB = client.watchlist.syncWatchlistAndLists(forceRefresh = true)
        assertEquals(0, syncB.stremioMirrorsRemoved)

        // Account B's empty watchlist MUST NOT delete Account A's mirror!
        assertFalse("Account B empty watchlist must not delete Account A mirror", client.library.observeItem(m1.id).first()!!.removed)
    }

    // --- Round 3 Probe #11: Progress unload semantics (75% keeps 75_000, >90% & explicit mark clear) ---

    @Test
    fun progressUnloadSemantics_75PercentKeepsResumeOffsetWhile90PercentAndExplicitMarkClearIt() = runTest {
        val movie75 = MetaPreview("tt1110075", "movie", "Movie 75")
        val dur = 100_000L
        client.library.recordPlaybackProgress(movie75, 0L, dur, isNewPlaySession = true)
        client.library.recordPlaybackProgress(movie75, 40_000L, dur)
        client.library.recordPlaybackProgress(movie75, 75_000L, dur)
        val at75 = client.library.observeItem(movie75.id).first()!!
        assertEquals(1, at75.state.timesWatched)
        assertEquals(75_000L, at75.state.timeOffsetMs)

        // Unloading at 75% (automatic 70% completion, below 90%) MUST keep resume offset 75_000L!
        client.library.finishPlaybackSession(movie75, 75_000L, dur)
        assertEquals(75_000L, client.library.observeItem(movie75.id).first()!!.state.timeOffsetMs)

        // Unloading past 90% clears resume offset to 0L.
        client.library.finishPlaybackSession(movie75, 92_000L, dur)
        assertEquals(0L, client.library.observeItem(movie75.id).first()!!.state.timeOffsetMs)

        // Explicitly marking the playing video watched during play clears resume offset on unload even at 50%.
        val movieExplicit = MetaPreview("tt1110050", "movie", "Movie Explicit")
        client.library.recordPlaybackProgress(movieExplicit, 0L, dur, isNewPlaySession = true)
        client.library.recordPlaybackProgress(movieExplicit, 50_000L, dur)
        client.library.markWatched(movieExplicit, watched = true)
        client.library.finishPlaybackSession(movieExplicit, 50_000L, dur)
        assertEquals(0L, client.library.observeItem(movieExplicit.id).first()!!.state.timeOffsetMs)
    }

    // --- Round 3 Probe #12: Offline episode toggle persists intent & applies when metadata arrives ---

    @Test
    fun offlineEpisodeToggleWithoutMetadata_persistsIntentWithoutCorruptingBitfieldAndAppliesWhenMetaArrives() = runTest {
        credsStore.saveStremioAuthKey("auth_live")
        credsStore.saveStremioUser(StremioUser(id = "u1"))
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                "/api/datastorePut" -> MockResponse().setBody("""{"result":{"success":true}}""")
                else -> MockResponse().setResponseCode(404)
            }
        }

        val metaServer = MockWebServer().apply { start() }
        val metaOnline = AtomicBoolean(false)
        metaServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (!metaOnline.get()) return MockResponse().setResponseCode(503)
                return MockResponse().setBody(
                    """
                    {
                      "meta": {
                        "id": "tt_series_1",
                        "type": "series",
                        "name": "Series One",
                        "videos": [
                          {"id":"tt_series_1:1:1","season":1,"episode":1},
                          {"id":"tt_series_1:1:2","season":1,"episode":2},
                          {"id":"tt_series_1:1:3","season":1,"episode":3}
                        ]
                      }
                    }
                    """.trimIndent(),
                )
            }
        }

        try {
            val addon = AddonDescriptor(
                transportUrl = metaServer.url("/manifest.json").toString(),
                manifest = AddonManifest(
                    id = "meta.addon",
                    version = "1.0.0",
                    name = "Meta",
                    types = listOf("series"),
                    resources = listOf(ManifestResource("meta")),
                ),
            )
            db.installedAddonDao().insertAll(
                listOf(
                    InstalledAddonEntity(
                        transportUrl = addon.transportUrl,
                        addonId = addon.manifest.id,
                        orderIndex = 0,
                        descriptorJson = json.encodeToString(AddonDescriptor.serializer(), addon),
                        updatedAtMs = clock.get(),
                    ),
                ),
            )

            val allEpisodes = listOf("tt_series_1:1:1", "tt_series_1:1:2", "tt_series_1:1:3")
            val seedBf = StremioWatchedBitfield.constructEmpty(allEpisodes).apply {
                setVideo("tt_series_1:1:1", true)
            }.serialize()!!
            val series = MetaPreview("tt_series_1", "series", "Series One")
            val seeded = StremioLibraryItem(
                id = series.id,
                name = series.name,
                type = "series",
                mtimeEpochMs = clock.get(),
                state = LibraryItemState(timesWatched = 1, watchedBitfield = seedBf),
            )
            db.libraryItemDao().upsert(
                LibraryItemEntity(
                    id = seeded.id,
                    type = seeded.type,
                    name = seeded.name,
                    poster = null,
                    removed = false,
                    temp = false,
                    mtimeEpochMs = seeded.mtimeEpochMs,
                    lastWatchedEpochMs = null,
                    timeOffsetMs = 0L,
                    durationMs = 0L,
                    timesWatched = 1,
                    velvetAddedMirror = false,
                    itemJson = json.encodeToString(StremioLibraryItem.serializer(), seeded),
                ),
            )

            // 1. Offline toggle of S1E2 when meta cache is empty and meta server returns 503:
            // Must NOT corrupt seedBf AND must persist durable intent in Room!
            client.library.markEpisodeWatched(series, videoId = "tt_series_1:1:2", watched = true)
            val afterOffline = client.library.observeItem(series.id).first()!!
            assertEquals(seedBf, afterOffline.state.watchedBitfield)
            assertEquals(1, db.pendingEpisodeWatchIntentDao().getAll().size)

            // 2. Meta server comes back online; flushOfflineQueue resolves pending episode intent automatically!
            metaOnline.set(true)
            client.account.flushOfflineQueue()

            val afterOnline = client.library.observeItem(series.id).first()!!
            val decoded = StremioWatchedBitfield.constructAndResize(afterOnline.state.watchedBitfield, allEpisodes)
            assertTrue(decoded.getVideo("tt_series_1:1:1"))
            assertTrue(decoded.getVideo("tt_series_1:1:2"))
            assertFalse(decoded.getVideo("tt_series_1:1:3"))
            assertEquals(0, db.pendingEpisodeWatchIntentDao().getAll().size)
        } finally {
            metaServer.shutdown()
        }
    }

    // --- Round 3 Probe #13: 503 outage progress throttling (throttle on last attempt, not last success) ---

    @Test
    fun progressThrottleDuring503Outage_throttlesOnLastAttemptNotLastSuccess() = runTest {
        credsStore.saveStremioAuthKey("auth_live")
        credsStore.saveStremioUser(StremioUser(id = "u1"))

        val putCount = AtomicInteger(0)
        val serverOnline = AtomicBoolean(false)
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/api/datastorePut") {
                    putCount.incrementAndGet()
                    return if (serverOnline.get()) {
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    } else {
                        MockResponse().setResponseCode(503)
                    }
                }
                return MockResponse().setResponseCode(404)
            }
        }

        val movie = MetaPreview("tt_throttle_503", "movie", "Throttle 503 Movie")
        // During a 503 outage: Tick 1 at t=0s attempts once (503). Ticks 2..5 at t=5s..20s MUST be throttled (0 HTTP calls)!
        for (i in 0..4) {
            clock.set(1_760_000_000_000L + i * 5_000L)
            client.library.recordPlaybackProgress(movie, i * 5_000L, 1_000_000L)
        }
        assertEquals(1, putCount.get())
        assertEquals(20_000L, client.library.observeItem(movie.id).first()!!.state.timeOffsetMs)

        // At t=35s (>= 30s since last attempt), allows 1 retry attempt.
        clock.set(1_760_000_035_000L)
        client.library.recordPlaybackProgress(movie, 35_000L, 1_000_000L)
        assertEquals(2, putCount.get())

        // Server comes back; finishPlaybackSession flushes immediately.
        serverOnline.set(true)
        clock.set(1_760_000_040_000L)
        client.library.finishPlaybackSession(movie, 40_000L, 1_000_000L)
        assertEquals(3, putCount.get())
        assertEquals(0, db.offlineMutationDao().getPendingCount())
    }

    // --- Restored Test #1: Linked & Unlinked Stremio-Trakt direct STOP replay (1 entry per play + 409) ---

    @Test
    fun traktScrobble_linkedAndUnlinkedAccountsBothRecordExactlyOneHistoryEntryOnReplay() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktAccountId("alice")
        credsStore.saveTraktToken(TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val stopPosts = AtomicInteger(0)
        val failStop = AtomicBoolean(true)
        val return409 = AtomicBoolean(false)

        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/scrobble/stop" -> {
                    stopPosts.incrementAndGet()
                    when {
                        return409.get() -> MockResponse().setResponseCode(409)
                        failStop.get() -> MockResponse().setResponseCode(503)
                        else -> MockResponse().setBody("""{"id":5001,"action":"scrobble","progress":93.0}""")
                    }
                }
                request.path?.startsWith("/sync/history") == true -> {
                    MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        // Mode 1: Stremio account has traktLinked = true -> Velvet STILL scrobbles Velvet plays directly!
        credsStore.saveStremioUser(StremioUser(id = "u_linked", traktLinked = true))
        val linkedStop = TraktScrobbleRequest(
            action = TraktScrobbleAction.STOP,
            mediaType = TraktMediaType.MOVIE,
            ids = TraktMediaIds(imdb = "tt1010101"),
            progressPercent = 93.0,
            sessionId = "linked-session-1",
            occurredAtEpochMs = clock.get(),
        )
        assertTrue(client.scrobble.scrobble(linkedStop) is ScrobbleExecutionResult.QueuedOffline)
        failStop.set(false)
        assertEquals(1, client.account.flushOfflineQueue().succeeded)
        // Duplicate replay skipped.
        assertTrue(client.scrobble.scrobble(linkedStop) is ScrobbleExecutionResult.Skipped)

        // Mode 2: Unlinked Stremio account + HTTP 409 conflict counts as already recorded (no retry loop).
        credsStore.saveStremioUser(StremioUser(id = "u_unlinked", traktLinked = false))
        return409.set(true)
        val unlinkedStop = linkedStop.copy(sessionId = "unlinked-session-1", ids = TraktMediaIds(imdb = "tt1010102"))
        val res409 = client.scrobble.scrobble(unlinkedStop)
        assertTrue(res409 is ScrobbleExecutionResult.Sent)
        assertTrue((res409 as ScrobbleExecutionResult.Sent).result.alreadyRecorded)
        assertEquals(0, db.offlineMutationDao().getPendingCount())
    }

    // --- Restored Test #2 + Round 2: Paginated watchlist recovery, alias matching, not_found cleanup, personal lists, offline replay ---

    @Test
    fun watchlistSync_paginatedWatchlistRecoveryAliasMatchingPersonalListsAndOfflineReplay() = runTest {
        credsStore.saveStremioAuthKey("auth_live")
        credsStore.saveStremioUser(StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktAccountId("alice")
        credsStore.saveTraktToken(TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val watchlistPostOnline = AtomicBoolean(true)
        val postedWatchlistBodies = CopyOnWriteArrayList<String>()

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setBody("""{"result":{"success":true}}""")
        }

        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val body = request.body.readUtf8()
                return when {
                    path == "/sync/watchlist" && request.method == "POST" -> {
                        postedWatchlistBodies.add(body)
                        if (!watchlistPostOnline.get()) {
                            MockResponse().setResponseCode(503)
                        } else if (body.contains("tt_missing_trakt")) {
                            MockResponse().setBody("""{"added":{"movies":0,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[{"ids":{"imdb":"tt_missing_trakt"}}],"shows":[]}}""")
                        } else {
                            MockResponse().setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                        }
                    }
                    path == "/sync/last_activities" -> MockResponse().setBody(
                        """{"movies":{"watchlisted_at":"2026-03-01T00:00:00.000Z"},"shows":{"watchlisted_at":"2026-03-01T00:00:00.000Z"},"lists":{"updated_at":"2026-03-01T00:00:00.000Z"}}""",
                    )
                    path.startsWith("/sync/watchlist") && request.method == "GET" -> {
                        if (path.contains("page=2")) {
                            // Page 2 returns tmdb:550 under its IMDb alias tt0137523!
                            MockResponse().setHeader("X-Pagination-Page-Count", "2").setBody(
                                """[{"listed_at":"2026-01-02T00:00:00.000Z","type":"movie","movie":{"title":"Alias Movie","year":1999,"ids":{"imdb":"tt0137523","tmdb":550,"trakt":100}}}]""",
                            )
                        } else {
                            MockResponse().setHeader("X-Pagination-Page-Count", "2").setBody(
                                """[{"listed_at":"2026-01-01T00:00:00.000Z","type":"movie","movie":{"title":"Page 1 Movie","year":2024,"ids":{"imdb":"tt2000001","trakt":201}}}]""",
                            )
                        }
                    }
                    path.startsWith("/users/me/lists?") -> {
                        MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody(
                            """[{"name":"4K Reference","description":"Curated","item_count":1,"updated_at":"2026-01-01T00:00:00.000Z","ids":{"trakt":42,"slug":"4k-ref"}}]""",
                        )
                    }
                    path.startsWith("/users/me/lists/42/items") -> {
                        MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody(
                            """[{"rank":1,"listed_at":"2026-01-01T00:00:00.000Z","type":"movie","movie":{"title":"Ref Film","year":2025,"ids":{"imdb":"tt3000001","trakt":301}}}]""",
                        )
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        // 1. Add by tmdb:550 (alias match on Page 2) + not_found item (clears velvetAddedMirror!) + offline item.
        assertEquals(WatchlistToggleResult.Synced, client.watchlist.toggleWatchlist(MetaPreview("tmdb:550", "movie", "Alias Movie"), add = true))
        assertEquals(
            WatchlistToggleResult.UnmatchedOnTrakt("tt_missing_trakt"),
            client.watchlist.toggleWatchlist(MetaPreview("tt_missing_trakt", "movie", "Missing"), add = true),
        )
        assertFalse(db.libraryItemDao().getById("tt_missing_trakt")!!.velvetAddedMirror)

        watchlistPostOnline.set(false)
        assertEquals(
            WatchlistToggleResult.QueuedOffline,
            client.watchlist.toggleWatchlist(MetaPreview("tt_offline_wl", "movie", "Offline WL"), add = true),
        )

        // 2. Sync recovers BOTH pages (2 items from pages 1+2 plus protected offline add), loads personal list, and keeps alias + not_found items intact!
        val sync1 = client.watchlist.syncWatchlistAndLists(forceRefresh = true)
        assertEquals(3, sync1.itemCount)
        assertEquals(1, sync1.personalListsCount)
        assertEquals(0, sync1.stremioMirrorsRemoved)
        assertFalse(client.library.observeItem("tmdb:550").first()!!.removed)
        assertFalse(client.library.observeItem("tt_missing_trakt").first()!!.removed)
        assertEquals("Ref Film", client.watchlist.observePersonalListItems("42").first().single().title)

        // 3. Personal list enabledOnHome survives subsequent sync.
        client.watchlist.setPersonalListEnabledOnHome("42", true)
        assertEquals(listOf("42"), client.watchlist.observeHomePersonalLists().first().map { it.id })
        client.watchlist.syncWatchlistAndLists(forceRefresh = true)
        assertEquals(listOf("42"), client.watchlist.observeHomePersonalLists().first().map { it.id })

        // 4. Offline watchlist replay succeeds when Trakt comes back online.
        watchlistPostOnline.set(true)
        val flush = client.account.flushOfflineQueue()
        assertEquals(1, flush.succeeded)
        assertEquals(0, db.offlineMutationDao().getPendingCount())
    }

    // --- Round 2 Probes: Sign-out meta cache & in-flight repopulation, queue scope, catalog cache isolation, Trakt stale poll ---

    @Test
    fun stremioSignOutClearsMetaCacheAndPreventsInFlightRepopulation() = runTest {
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/logout" -> MockResponse().setBody("""{"result":{"success":true}}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
        val metaServer = MockWebServer().apply { start() }
        val metaInFlight = CountDownLatch(1)
        val releaseMeta = CountDownLatch(1)
        val delayNextMeta = AtomicBoolean(false)

        metaServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (delayNextMeta.get()) {
                    metaInFlight.countDown()
                    releaseMeta.await(5, TimeUnit.SECONDS)
                }
                return MockResponse().setBody(
                    """{"meta":{"id":"tt_private_a","type":"movie","name":"Private Fixture A","videos":[]}}""",
                )
            }
        }

        try {
            credsStore.saveStremioAuthKey("auth_a")
            credsStore.saveStremioUser(StremioUser(id = "user_a"))
            val addon = AddonDescriptor(
                transportUrl = metaServer.url("/manifest.json").toString(),
                manifest = AddonManifest(
                    id = "meta.addon",
                    version = "1.0.0",
                    name = "Meta",
                    types = listOf("movie"),
                    resources = listOf(ManifestResource("meta")),
                ),
            )
            db.installedAddonDao().insertAll(
                listOf(
                    InstalledAddonEntity(
                        transportUrl = addon.transportUrl,
                        addonId = addon.manifest.id,
                        orderIndex = 0,
                        descriptorJson = json.encodeToString(AddonDescriptor.serializer(), addon),
                        updatedAtMs = clock.get(),
                    ),
                ),
            )

            assertEquals("Private Fixture A", client.meta.getMeta("movie", "tt_private_a")?.name)
            client.account.signOutStremio()
            assertNull(client.meta.getMeta("movie", "tt_private_a"))

            db.installedAddonDao().insertAll(
                listOf(
                    InstalledAddonEntity(
                        transportUrl = addon.transportUrl,
                        addonId = addon.manifest.id,
                        orderIndex = 0,
                        descriptorJson = json.encodeToString(AddonDescriptor.serializer(), addon),
                        updatedAtMs = clock.get(),
                    ),
                ),
            )
            delayNextMeta.set(true)
            val inFlightJob = launch(Dispatchers.IO) {
                client.meta.getMeta("movie", "tt_private_a", forceRefresh = true)
            }
            assertTrue(metaInFlight.await(5, TimeUnit.SECONDS))
            client.account.signOutStremio()
            releaseMeta.countDown()
            inFlightJob.join()

            assertNull(db.metaCacheDao().get("movie|tt_private_a"))
        } finally {
            metaServer.shutdown()
        }
    }

    @Test
    fun offlineReplay_reconcilesAgainstRemoteMtimeChecksAckAndEnforcesQueueScope() = runTest {
        credsStore.saveStremioAuthKey("auth_u1")
        credsStore.saveStremioUser(StremioUser(id = "u1"))

        val acknowledgePut = AtomicBoolean(false)
        val putItemIds = CopyOnWriteArrayList<String>()

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/datastoreGet" -> MockResponse().setBody(
                        """
                        {
                          "result": [
                            {
                              "_id": "tt_remote_wins",
                              "name": "Remote Newer",
                              "type": "movie",
                              "removed": false,
                              "temp": false,
                              "_mtime": "2026-01-02T00:00:00.000Z",
                              "state": {"timeOffset": 0, "duration": 100000, "timesWatched": 1, "flaggedWatched": 1}
                            },
                            {
                              "_id": "tt_local_wins",
                              "name": "Local Newer",
                              "type": "movie",
                              "removed": false,
                              "temp": false,
                              "_mtime": "2025-10-01T00:00:00.000Z",
                              "state": {"timeOffset": 50000, "duration": 100000, "timesWatched": 0}
                            }
                          ]
                        }
                        """.trimIndent(),
                    )
                    "/api/datastorePut" -> {
                        Regex(""""_id"\s*:\s*"([^"]+)"""").findAll(body).forEach { putItemIds.add(it.groupValues[1]) }
                        if (acknowledgePut.get()) {
                            MockResponse().setBody("""{"result":{"success":true}}""")
                        } else {
                            MockResponse().setBody("""{"result":{"success":false}}""")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val remoteWinsLocal = StremioLibraryItem(
            id = "tt_remote_wins",
            name = "Stale Local",
            type = "movie",
            mtimeEpochMs = Instant.parse("2025-10-01T00:00:00.000Z").toEpochMilli(),
            state = LibraryItemState(timeOffsetMs = 40_000L, durationMs = 100_000L),
        )
        val localWins = StremioLibraryItem(
            id = "tt_local_wins",
            name = "Local Newer",
            type = "movie",
            mtimeEpochMs = Instant.parse("2026-02-01T00:00:00.000Z").toEpochMilli(),
            state = LibraryItemState(timeOffsetMs = 10_000L, durationMs = 100_000L),
        )
        val foreignItem = localWins.copy(id = "tt_foreign")

        db.offlineMutationDao().enqueueReplacingDedupe(
            OfflineMutationEntity(
                accountScope = "stremio:u1",
                mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                dedupeKey = remoteWinsLocal.id,
                payloadJson = json.encodeToString(StremioLibraryItem.serializer(), remoteWinsLocal),
                createdAtMs = 100L,
            ),
        )
        db.offlineMutationDao().enqueueReplacingDedupe(
            OfflineMutationEntity(
                accountScope = "stremio:u1",
                mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                dedupeKey = localWins.id,
                payloadJson = json.encodeToString(StremioLibraryItem.serializer(), localWins),
                createdAtMs = 200L,
            ),
        )
        db.offlineMutationDao().enqueueReplacingDedupe(
            OfflineMutationEntity(
                accountScope = "stremio:foreign_user",
                mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                dedupeKey = foreignItem.id,
                payloadJson = json.encodeToString(StremioLibraryItem.serializer(), foreignItem),
                createdAtMs = 300L,
            ),
        )

        // First flush: remote wins tt_remote_wins (dropped), foreign dropped, tt_local_wins gets success:false -> stays queued!
        val unack = client.account.flushOfflineQueue()
        assertEquals(2, unack.droppedAsStale)
        assertEquals(1, unack.failed)
        assertEquals(1, db.offlineMutationDao().getPendingCount())

        // Second flush with positive ack succeeds for tt_local_wins only; tt_foreign never sent!
        putItemIds.clear()
        acknowledgePut.set(true)
        val ack = client.account.flushOfflineQueue()
        assertEquals(1, ack.succeeded)
        assertEquals(0, db.offlineMutationDao().getPendingCount())
        assertEquals(listOf("tt_local_wins"), putItemIds)
        assertFalse(putItemIds.contains("tt_foreign"))
        assertEquals(1, client.library.observeItem("tt_remote_wins").first()!!.state.timesWatched)
    }

    @Test
    fun catalogCacheIsolatesTwoInstancesOfSameAddonManifestId() = runTest {
        val serverA = MockWebServer().apply { start() }
        val serverB = MockWebServer().apply { start() }
        serverA.enqueue(MockResponse().setBody("""{"metas":[{"id":"tt_a1","type":"movie","name":"Instance A Movie"}]}"""))
        serverB.enqueue(MockResponse().setBody("""{"metas":[{"id":"tt_b1","type":"movie","name":"Instance B Movie"}]}"""))

        try {
            val refA = CatalogRef("shared.addon", "Shared", serverA.url("/manifest.json").toString(), "movie", "top", "Top")
            val refB = CatalogRef("shared.addon", "Shared", serverB.url("/manifest.json").toString(), "movie", "top", "Top")
            assertEquals("tt_a1", client.catalogs.loadCatalogPage(refA).items.single().id)
            assertEquals("tt_b1", client.catalogs.loadCatalogPage(refB).items.single().id)
            assertTrue(client.catalogs.loadCatalogPage(refA).fromCache)
            assertEquals("tt_a1", client.catalogs.loadCatalogPage(refA).items.single().id)
        } finally {
            serverA.shutdown()
            serverB.shutdown()
        }
    }

    @Test
    fun traktAccountSwitch_clearsPreviousAccountQueueAndRejectsStalePoll() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktAccountId("alice")
        credsStore.saveTraktToken(TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val stalePollEntered = CountDownLatch(1)
        val releaseStalePoll = CountDownLatch(1)

        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/oauth/device/token" -> {
                    val body = request.body.readUtf8()
                    if (body.contains("stale_dev")) {
                        stalePollEntered.countDown()
                        releaseStalePoll.await(5, TimeUnit.SECONDS)
                        MockResponse().setBody("""{"access_token":"tok_stale","refresh_token":"ref_s","expires_in":7776000,"created_at":1760000000}""")
                    } else {
                        MockResponse().setBody("""{"access_token":"tok_b","refresh_token":"ref_b","expires_in":7776000,"created_at":1760000000}""")
                    }
                }
                "/users/settings" -> {
                    val auth = request.getHeader("Authorization").orEmpty()
                    val slug = if (auth == "Bearer tok_stale") "alice" else "bob"
                    MockResponse().setBody("""{"user":{"ids":{"slug":"$slug"}}}""")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        // Seed pending STOP for Alice.
        db.offlineMutationDao().enqueueReplacingDedupe(
            OfflineMutationEntity(
                accountScope = "trakt:alice",
                mutationType = OfflineMutationTypes.TRAKT_SCROBBLE,
                dedupeKey = "STOP:MOVIE:tt1:s1",
                payloadJson = "{}",
                createdAtMs = clock.get(),
            ),
        )

        // Start a stale poll; disconnect before it returns -> stale poll MUST be rejected as Expired!
        val staleJob = async(Dispatchers.IO) { client.account.pollTraktDeviceAuth("stale_dev") }
        assertTrue(stalePollEntered.await(5, TimeUnit.SECONDS))
        client.account.disconnectTrakt()
        releaseStalePoll.countDown()
        assertEquals(TraktDevicePollResult.Expired, staleJob.await())
        assertNull(credsStore.getTraktToken())
        assertEquals(0, db.offlineMutationDao().getPendingCount())

        // Authorize Bob cleanly.
        assertTrue(client.account.pollTraktDeviceAuth("dev_bob") is TraktDevicePollResult.Authorized)
        assertEquals("bob", credsStore.getTraktAccountId())
        assertEquals("tok_b", credsStore.getTraktToken()?.accessToken)
    }

    @Test
    fun fakeVelvetDataClient_supportsSeparateDevicePollTransitionsEpisodeBitfieldAndRemoteServerConfig() = runTest {
        val fake = FakeVelvetDataClient(initialTraktConnected = false, initialStremioSignedIn = true)
        assertFalse(fake.account.observeAccountState().first().traktConnected)

        val code = fake.account.startTraktDeviceAuth()
        assertEquals(TraktDevicePollResult.Pending, fake.account.pollTraktDeviceAuth(code.deviceCode))
        assertFalse(fake.account.observeAccountState().first().traktConnected)

        val authorized = fake.account.pollTraktDeviceAuth(code.deviceCode)
        assertTrue(authorized is TraktDevicePollResult.Authorized)
        assertTrue(fake.account.observeAccountState().first().traktConnected)

        val series = MetaPreview("tt9000101", "series", "Signal North")
        fake.library.markEpisodeWatched(series, videoId = "tt9000101:1:1", watched = true)
        assertNotNull(fake.library.observeItem("tt9000101").first()?.state?.watchedBitfield)

        val cfg = RemoteServerConfig.parse("https://server.example.invalid:11470").getOrThrow()
        fake.account.setRemoteServerConfig(cfg)
        assertEquals("https://server.example.invalid:11470", fake.account.getRemoteServerConfig()?.baseUrl)
    }
}
