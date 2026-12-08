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
import com.velvet.core.storage.data.SyncMetadataEntity
import com.velvet.core.storage.data.VelvetDataDatabase
import com.velvet.core.stremio.StremioAccountClient
import com.velvet.core.stremio.StremioAccountException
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
import kotlinx.coroutines.cancelAndJoin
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
        client = DefaultVelvetDataClient.createForTesting(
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

    // --- Part A & Round-4 Blocker #8: One process-wide owner per database + internal constructor ---

    @Test
    fun createSingleton_returnsSameInstancePerProcessDatabaseAndHasNoPublicConstructor() {
        DefaultVelvetDataClient.clearInstancesForTesting()
        val first = DefaultVelvetDataClient.create(context)
        val second = DefaultVelvetDataClient.create(context)
        assertSame(first, second)
        assertTrue(DefaultVelvetDataClient::class.java.constructors.none { !it.isSynthetic })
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
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                "/api/datastorePut" -> {
                    val body = request.body.readUtf8()
                    if (body.contains("\"timeOffset\":100000")) {
                        writeAEnteredServer.countDown()
                        allowWriteAToFinish.await(5, TimeUnit.SECONDS)
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    } else if (failWriteBNetwork.get()) {
                        MockResponse().setResponseCode(503)
                    } else {
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                }
                else -> MockResponse().setResponseCode(404)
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

    // --- Round 3 Probe #9 + Round 4 Blocker #7: Original timestamp + consumed history ID within SAME window & across days ---

    @Test
    fun traktScrobbleReconciliation_usesOriginalTimestampAndConsumesHistoryIdWithinSameWindowAndAcrossDays() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val baseMs = clock.get()
        val sameWindowMs = baseMs + 2L * 60L * 1000L // 2 minutes later: INSIDE the same 10-minute window!
        val day2Ms = baseMs + 24L * 60L * 60L * 1000L
        val stopPosts = AtomicInteger(0)
        val nextHistoryId = AtomicLong(9002L)
        val historyEntries = Collections.synchronizedList(mutableListOf<String>())
        val failPosts = AtomicBoolean(true)

        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/scrobble/stop" -> {
                    stopPosts.incrementAndGet()
                    if (failPosts.get()) {
                        MockResponse().setResponseCode(502)
                    } else {
                        val hid = nextHistoryId.getAndIncrement()
                        MockResponse().setBody("""{"id":$hid,"action":"scrobble","progress":95.0}""")
                    }
                }
                request.path?.startsWith("/sync/history") == true -> {
                    MockResponse()
                        .setHeader("X-Pagination-Page-Count", "1")
                        .setBody("[${historyEntries.joinToString(",")}]")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        // Play 1 at T0 and Play 2 at T0 + 2m (BOTH within the SAME 10-minute window!) fail attempt 1 (502).
        val play1 = TraktScrobbleRequest(
            action = TraktScrobbleAction.STOP,
            mediaType = TraktMediaType.MOVIE,
            ids = TraktMediaIds(imdb = "tt9990001"),
            progressPercent = 95.0,
            sessionId = "play-window-1",
            occurredAtEpochMs = baseMs,
        )
        val play2SameWindow = play1.copy(sessionId = "play-window-2", occurredAtEpochMs = sameWindowMs)
        assertTrue(client.scrobble.scrobble(play1) is ScrobbleExecutionResult.QueuedOffline)
        assertTrue(client.scrobble.scrobble(play2SameWindow) is ScrobbleExecutionResult.QueuedOffline)
        assertEquals(2, stopPosts.get())

        // Server has ONLY ONE existing history entry (9001) at T0 + 1m (inside BOTH Play 1 and Play 2's windows!).
        historyEntries.add(
            """{"id":9001,"watched_at":"${Instant.ofEpochMilli(baseMs + 60_000L)}","type":"movie","movie":{"ids":{"imdb":"tt9990001"}}}""",
        )

        // Retry Play 1 TWO HOURS LATER with a later occurredAtEpochMs -> reconciles against original timestamp, consumes 9001, NO extra POST!
        val res1 = client.scrobble.scrobble(play1.copy(occurredAtEpochMs = baseMs + 2L * 60L * 60L * 1000L))
        assertTrue(res1 is ScrobbleExecutionResult.Sent)
        assertEquals(9001L, (res1 as ScrobbleExecutionResult.Sent).result.historyId)
        assertEquals(2, stopPosts.get())

        // Now flush Play 2 (which is ONLY 2 MINUTES after Play 1 — 9001 IS inside Play 2's 10-minute window!).
        // Because 9001 is already consumed by Play 1, Play 2 MUST NOT match 9001 and MUST re-POST to /scrobble/stop!
        failPosts.set(false)
        val flushSameWindow = client.account.flushOfflineQueue()
        assertEquals(1, flushSameWindow.succeeded)
        assertEquals(3, stopPosts.get())
        assertTrue(db.consumedTraktHistoryDao().exists("trakt:alice:9001"))
        assertTrue(db.consumedTraktHistoryDao().exists("trakt:alice:9002"))

        // Play 3 a day later also gets its own distinct POST and history ID (9003).
        failPosts.set(true)
        val play3Day2 = play1.copy(sessionId = "play-day-2", occurredAtEpochMs = day2Ms)
        assertTrue(client.scrobble.scrobble(play3Day2) is ScrobbleExecutionResult.QueuedOffline)
        failPosts.set(false)
        assertEquals(1, client.account.flushOfflineQueue().succeeded)
        assertTrue(db.consumedTraktHistoryDao().exists("trakt:alice:9003"))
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
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                "/api/datastorePut" -> {
                    putCount.incrementAndGet()
                    if (serverOnline.get()) {
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    } else {
                        MockResponse().setResponseCode(503)
                    }
                }
                else -> MockResponse().setResponseCode(404)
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
                        return409.get() -> MockResponse()
                            .setResponseCode(409)
                            .setBody("""{"watched_at":"${Instant.ofEpochMilli(clock.get())}","expires_at":"${Instant.ofEpochMilli(clock.get() + 3_600_000L)}"}""")
                        failStop.get() -> MockResponse().setResponseCode(503)
                        else -> MockResponse().setBody("""{"id":5001,"action":"scrobble","progress":93.0}""")
                    }
                }
                request.path?.startsWith("/sync/history") == true -> {
                    val body = if (return409.get()) {
                        """[{"id":5002,"watched_at":"${Instant.ofEpochMilli(clock.get())}","type":"movie","movie":{"ids":{"imdb":"tt1010102"}}}]"""
                    } else {
                        "[]"
                    }
                    MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody(body)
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
        // Trigger startup validation first so this test specifically exercises flushOfflineQueue()'s own queue-scope drop.
        assertTrue(client.account.observeAccountState().first().stremioSignedIn)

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

    // --- Round 4 Blocker #1: Caller cancellation never strands STOP, push, or refresh waiters ---

    @Test
    fun cancellationDuringStopPushAndRefresh_neverStrandsWaiters(): Unit = runBlocking {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val stopEntered = CountDownLatch(1)
        val releaseStop = CountDownLatch(1)
        val putEntered = CountDownLatch(1)
        val releasePut = CountDownLatch(1)
        val refreshEntered = CountDownLatch(1)
        val releaseRefresh = CountDownLatch(1)
        val stopAttempts = AtomicInteger(0)
        val putAttempts = AtomicInteger(0)
        val refreshAttempts = AtomicInteger(0)

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                "/api/datastorePut" -> {
                    if (putAttempts.incrementAndGet() == 1) {
                        putEntered.countDown()
                        releasePut.await(5, TimeUnit.SECONDS)
                    }
                    MockResponse().setBody("""{"result":{"success":true}}""")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/scrobble/stop" -> {
                    if (stopAttempts.incrementAndGet() == 1) {
                        stopEntered.countDown()
                        releaseStop.await(5, TimeUnit.SECONDS)
                        MockResponse().setResponseCode(503)
                    } else {
                        MockResponse().setBody("""{"id":6101,"action":"scrobble","progress":95.0}""")
                    }
                }
                request.path?.startsWith("/sync/history") == true -> {
                    MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                }
                request.path == "/oauth/token" -> {
                    if (refreshAttempts.incrementAndGet() == 1) {
                        refreshEntered.countDown()
                        releaseRefresh.await(5, TimeUnit.SECONDS)
                        MockResponse().setBody("""{"access_token":"tok_ref1","refresh_token":"ref_2","expires_in":7776000,"created_at":1760000000}""")
                    } else {
                        MockResponse().setBody("""{"access_token":"tok_ref2","refresh_token":"ref_3","expires_in":7776000,"created_at":1760000000}""")
                    }
                }
                request.path == "/sync/last_activities" -> MockResponse().setBody("""{}""")
                request.path?.startsWith("/sync/watchlist") == true -> MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                request.path?.startsWith("/users/me/lists") == true -> MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                else -> MockResponse().setResponseCode(404)
            }
        }

        withTimeout(10_000L) {
            // 1a. Cancel STOP caller mid-flight -> gate releases -> subsequent flush completes without hanging!
            val stopReq = TraktScrobbleRequest(
                action = TraktScrobbleAction.STOP,
                mediaType = TraktMediaType.MOVIE,
                ids = TraktMediaIds(imdb = "tt6100001"),
                progressPercent = 95.0,
                sessionId = "cancel-stop-1",
                occurredAtEpochMs = clock.get(),
            )
            val stopJob = launch(Dispatchers.IO) { client.scrobble.scrobble(stopReq) }
            assertTrue(stopEntered.await(5, TimeUnit.SECONDS))
            releaseStop.countDown()
            stopJob.cancelAndJoin()
            val flushRes = client.account.flushOfflineQueue()
            assertEquals(1, flushRes.succeeded)

            // 1b. Cancel library push holder mid-PUT -> gate releases -> next recordPlaybackProgress succeeds promptly!
            val movie = MetaPreview("tt6100002", "movie", "Cancel Push Movie")
            val pushJob = launch(Dispatchers.IO) {
                client.library.recordPlaybackProgress(movie, 10_000L, 100_000L, isSeek = true)
            }
            assertTrue(putEntered.await(5, TimeUnit.SECONDS))
            releasePut.countDown()
            pushJob.cancelAndJoin()
            client.library.recordPlaybackProgress(movie, 25_000L, 100_000L, isSeek = true)
            assertEquals(25_000L, client.library.observeItem(movie.id).first()!!.state.timeOffsetMs)

            // 1c. Cancel Trakt refresh leader mid-POST -> waiter wakes up & completes cleanly!
            credsStore.saveTraktSession("alice", TraktToken("expired_tok", "ref_old", expiresInSec = 10L, createdAtEpochSec = 1_000L))
            val leaderJob = launch(Dispatchers.IO) { client.watchlist.syncWatchlistAndLists(forceRefresh = true) }
            assertTrue(refreshEntered.await(5, TimeUnit.SECONDS))
            val waiterJob = async(Dispatchers.IO) { client.watchlist.syncWatchlistAndLists(forceRefresh = true) }
            Thread.sleep(80)
            releaseRefresh.countDown()
            leaderJob.cancelAndJoin()
            waiterJob.await()
            assertTrue(credsStore.getTraktToken()!!.accessToken.startsWith("tok_ref"))
        }
    }

    // --- Round 4 Blocker #2: Stale Trakt watchlist replay never overtakes newer REMOVE ---

    @Test
    fun traktWatchlistReplayVsRemove_preservesOrderingAndNeverReplaysStaleAddAfterRemove(): Unit = runBlocking {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val firstAddEntered = CountDownLatch(1)
        val releaseFirstAdd = CountDownLatch(1)
        val holdAddForX = AtomicBoolean(false)
        val failPosts = AtomicBoolean(true)
        val traktOps = CopyOnWriteArrayList<String>()

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setBody("""{"result":{"success":true}}""")
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/sync/watchlist" -> {
                        if (failPosts.get()) return MockResponse().setResponseCode(503)
                        val id = Regex(""""imdb"\s*:\s*"([^"]+)"""").find(body)?.groupValues?.get(1).orEmpty()
                        if (holdAddForX.get() && id == "tt6200001") {
                            firstAddEntered.countDown()
                            releaseFirstAdd.await(5, TimeUnit.SECONDS)
                        }
                        traktOps.add("ADD:$id")
                        MockResponse().setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                    }
                    "/sync/watchlist/remove" -> {
                        val id = Regex(""""imdb"\s*:\s*"([^"]+)"""").find(body)?.groupValues?.get(1).orEmpty()
                        traktOps.add("REMOVE:$id")
                        MockResponse().setBody("""{"deleted":{"movies":1,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        // Queue ADD X while offline.
        val movieX = MetaPreview("tt6200001", "movie", "Movie X")
        assertEquals(WatchlistToggleResult.QueuedOffline, client.watchlist.toggleWatchlist(movieX, add = true))

        // Start flushOfflineQueue() while Trakt comes back; hold ADD X in flight while user removes X!
        failPosts.set(false)
        holdAddForX.set(true)
        val flushJob = launch(Dispatchers.IO) { client.account.flushOfflineQueue() }
        assertTrue(firstAddEntered.await(5, TimeUnit.SECONDS))

        val removeJob = launch(Dispatchers.IO) { client.watchlist.toggleWatchlist(movieX, add = false) }
        Thread.sleep(100)
        releaseFirstAdd.countDown()
        flushJob.join()
        removeJob.join()

        // Server MUST see [ADD:tt6200001, REMOVE:tt6200001] in exact order (NEVER a trailing stale ADD)!
        assertEquals(listOf("ADD:tt6200001", "REMOVE:tt6200001"), traktOps)
        assertFalse(client.watchlist.observeIsOnWatchlist(movieX.id).first())
        assertEquals(0, db.offlineMutationDao().getPendingCount())
    }

    // --- Round 4 Blocker #3: Playback before first library sync preserves remote Stremio bookmark ---

    @Test
    fun playbackBeforeFirstLibrarySync_preservesRemoteBookmarkOnlineAndDefersOfflineMerge() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))

        val serverOnline = AtomicBoolean(true)
        val putPayloads = CopyOnWriteArrayList<String>()

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/datastoreGet" -> {
                        if (!serverOnline.get()) return MockResponse().setResponseCode(503)
                        when {
                            body.contains("tt6300001") -> MockResponse().setBody(
                                """{"result":[{"_id":"tt6300001","name":"Bookmarked Online","type":"movie","removed":false,"temp":false,"_mtime":"2026-01-01T00:00:00.000Z","state":{"timesWatched":3,"timeOffset":0,"duration":100000,"overallTimeWatched":300000}}]}""",
                            )
                            body.contains("tt6300002") -> MockResponse().setBody(
                                """{"result":[{"_id":"tt6300002","name":"Bookmarked Offline","type":"movie","removed":false,"temp":false,"_mtime":"2026-01-01T00:00:00.000Z","state":{"timesWatched":4,"timeOffset":0,"duration":100000,"overallTimeWatched":400000}}]}""",
                            )
                            else -> MockResponse().setBody("""{"result":[]}""")
                        }
                    }
                    "/api/datastorePut" -> {
                        putPayloads.add(body)
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        // Case A (online cache miss): local Room is empty right after sign-in -> playback fetches remote bookmark first!
        val onlineMovie = MetaPreview("tt6300001", "movie", "Bookmarked Online")
        client.library.recordPlaybackProgress(onlineMovie, 25_000L, 100_000L, isNewPlaySession = true)
        val onlineStored = client.library.observeItem(onlineMovie.id).first()!!
        assertFalse("Remote bookmark must stay removed=false", onlineStored.removed)
        assertFalse("Remote bookmark must stay temp=false", onlineStored.temp)
        assertEquals(3, onlineStored.state.timesWatched)
        assertEquals(25_000L, onlineStored.state.timeOffsetMs)
        assertTrue(putPayloads.last().contains(""""removed":false"""))
        assertTrue(putPayloads.last().contains(""""timesWatched":3"""))

        // Case B (offline cache miss): server is 503 -> playback stays MERGE_PENDING (ZERO blind removed=true PUT sent!).
        putPayloads.clear()
        serverOnline.set(false)
        val offlineMovie = MetaPreview("tt6300002", "movie", "Bookmarked Offline")
        client.library.recordPlaybackProgress(offlineMovie, 30_000L, 100_000L, isNewPlaySession = true)
        assertTrue("Offline cache miss must not send blind datastorePut", putPayloads.isEmpty())
        assertEquals(
            OfflineMutationTypes.STREMIO_LIBRARY_MERGE_PENDING,
            db.offlineMutationDao().getAllPending().single().mutationType,
        )

        // Server comes back -> flushOfflineQueue merges pending playback onto remote bookmark preserving removed=false & timesWatched=4!
        serverOnline.set(true)
        assertEquals(1, client.account.flushOfflineQueue().succeeded)
        val offlineMerged = client.library.observeItem(offlineMovie.id).first()!!
        assertFalse(offlineMerged.removed)
        assertEquals(4, offlineMerged.state.timesWatched)
        assertEquals(30_000L, offlineMerged.state.timeOffsetMs)
        assertTrue(putPayloads.single().contains(""""removed":false"""))
        assertTrue(putPayloads.single().contains(""""timesWatched":4"""))
    }

    // --- Round 4 Blocker #4: Delayed STOP retry with lost response reconciles ALL attempt windows ---

    @Test
    fun traktScrobbleDelayedRetryWithLostResponse_reconcilesAllAttemptWindowsWithoutDuplicatePost() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val t0 = clock.get()
        val t1 = t0 + 2L * 60L * 60L * 1000L // +2 hours (outside T0's 10-minute window!)
        val t2 = t1 + 30L * 60L * 1000L
        val stopPosts = AtomicInteger(0)
        val serverHistory = Collections.synchronizedList(mutableListOf<String>())

        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/scrobble/stop" -> {
                    val n = stopPosts.incrementAndGet()
                    if (n == 1) {
                        // Attempt 1 at T0: server 503 (never recorded).
                        MockResponse().setResponseCode(503)
                    } else if (n == 2) {
                        // Attempt 2 at T1: server DOES record history id=7101 at T1, but response is lost (502)!
                        serverHistory.add(
                            """{"id":7101,"watched_at":"${Instant.ofEpochMilli(t1)}","type":"movie","movie":{"ids":{"imdb":"tt6400001"}}}""",
                        )
                        MockResponse().setResponseCode(502)
                    } else {
                        MockResponse().setBody("""{"id":7199,"action":"scrobble","progress":95.0}""")
                    }
                }
                request.path?.startsWith("/sync/history") == true -> {
                    MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[${serverHistory.joinToString(",")}]")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        val req = TraktScrobbleRequest(
            action = TraktScrobbleAction.STOP,
            mediaType = TraktMediaType.MOVIE,
            ids = TraktMediaIds(imdb = "tt6400001"),
            progressPercent = 95.0,
            sessionId = "delayed-retry-play",
            occurredAtEpochMs = t0,
        )
        // Attempt 1 at T0 -> 503
        assertTrue(client.scrobble.scrobble(req) is ScrobbleExecutionResult.QueuedOffline)
        // Attempt 2 at T1 (+2h) -> recorded on server at T1, response lost (502)
        clock.set(t1)
        assertEquals(1, client.account.flushOfflineQueue().failed)
        assertEquals(2, stopPosts.get())

        // Attempt 3 at T2 (+2h30m) -> reconciles ALL prior attempt windows (including T1!), finds 7101, NO 3rd POST!
        clock.set(t2)
        val flush3 = client.account.flushOfflineQueue()
        assertEquals(1, flush3.succeeded)
        assertEquals(2, stopPosts.get())
        assertTrue(db.consumedTraktHistoryDao().exists("trakt:alice:7101"))
        assertEquals(0, db.offlineMutationDao().getPendingCount())
    }

    // --- Round 4 Blocker #5: HTTP 409 owned by an earlier play keeps distinct second play pending ---

    @Test
    fun traktScrobble409Conflict_ownedByEarlierPlayKeepsSecondPlayPending() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val t0 = clock.get()
        val return409ForPlay2 = AtomicBoolean(true)
        val postNum = AtomicInteger(0)

        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/scrobble/stop" -> {
                    when (postNum.incrementAndGet()) {
                        1 -> MockResponse().setBody("""{"id":8101,"action":"scrobble","progress":95.0}""")
                        2 -> if (return409ForPlay2.get()) {
                            MockResponse()
                                .setResponseCode(409)
                                .setBody("""{"watched_at":"${Instant.ofEpochMilli(t0)}","expires_at":"${Instant.ofEpochMilli(t0 + 3_600_000L)}"}""")
                        } else {
                            MockResponse().setBody("""{"id":8102,"action":"scrobble","progress":95.0}""")
                        }
                        else -> MockResponse().setBody("""{"id":8102,"action":"scrobble","progress":95.0}""")
                    }
                }
                request.path?.startsWith("/sync/history") == true -> {
                    // Only Play 1's entry (8101) exists on the server!
                    MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody(
                        """[{"id":8101,"watched_at":"${Instant.ofEpochMilli(t0)}","type":"movie","movie":{"ids":{"imdb":"tt6500001"}}}]""",
                    )
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        val play1 = TraktScrobbleRequest(
            action = TraktScrobbleAction.STOP,
            mediaType = TraktMediaType.MOVIE,
            ids = TraktMediaIds(imdb = "tt6500001"),
            progressPercent = 95.0,
            sessionId = "play-one",
            occurredAtEpochMs = t0,
        )
        val res1 = client.scrobble.scrobble(play1)
        assertTrue(res1 is ScrobbleExecutionResult.Sent)
        assertTrue(db.consumedTraktHistoryDao().exists("trakt:alice:8101"))

        // Distinct Play 2 gets 409 pointing to Play 1's watched_at (8101, already owned by Play 1):
        // Play 2 MUST stay pending (QueuedOffline), NOT falsely completed!
        val play2 = play1.copy(sessionId = "play-two", occurredAtEpochMs = t0 + 120_000L)
        val res2 = client.scrobble.scrobble(play2)
        assertTrue("409 owned by Play 1 must keep Play 2 pending", res2 is ScrobbleExecutionResult.QueuedOffline)
        assertEquals(1, db.offlineMutationDao().getPendingCount())

        // After conflict expires, Play 2 retries and records its own distinct history entry (8102).
        return409ForPlay2.set(false)
        clock.addAndGet(3_700_000L)
        assertEquals(1, client.account.flushOfflineQueue().succeeded)
        assertTrue(db.consumedTraktHistoryDao().exists("trakt:alice:8102"))
        assertEquals(0, db.offlineMutationDao().getPendingCount())
    }

    // --- Round 4 Blocker #6: Partial episode metadata preserves unapplied pending intents ---

    @Test
    fun partialEpisodeMetadataToggle_preservesUnappliedPendingIntentsUntilFullMetadataArrives() = runTest {
        val metaServer = MockWebServer().apply { start() }
        val metaOnline = AtomicBoolean(false)
        metaServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (!metaOnline.get()) return MockResponse().setResponseCode(503)
                return MockResponse().setBody(
                    """
                    {
                      "meta": {
                        "id": "tt6600001",
                        "type": "series",
                        "name": "Partial Meta Series",
                        "videos": [
                          {"id":"tt6600001:1:1","season":1,"episode":1},
                          {"id":"tt6600001:1:2","season":1,"episode":2},
                          {"id":"tt6600001:1:3","season":1,"episode":3}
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

            val series = MetaPreview("tt6600001", "series", "Partial Meta Series")
            // 1. Offline mark of Episode A (s1e1) -> persisted as pending intent.
            client.library.markEpisodeWatched(series, videoId = "tt6600001:1:1", watched = true)
            assertEquals(1, db.pendingEpisodeWatchIntentDao().getAll().size)

            // 2. Toggle Episode B (s1e2) with PARTIAL episode list [s1e2, s1e3] (missing s1e1!):
            // Must apply s1e2 AND KEEP s1e1's pending intent intact!
            client.library.markEpisodeWatched(
                item = series,
                videoId = "tt6600001:1:2",
                orderedVideoIds = listOf("tt6600001:1:2", "tt6600001:1:3"),
                watched = true,
            )
            val remainingIntents = db.pendingEpisodeWatchIntentDao().getAll()
            assertEquals(listOf("tt6600001:1:1"), remainingIntents.map { it.videoId })

            // 3. Full metadata [s1e1, s1e2, s1e3] arrives -> s1e1's intent applies AND s1e2's bit stays set!
            metaOnline.set(true)
            assertNotNull(client.meta.getMeta("series", series.id))
            assertEquals(0, db.pendingEpisodeWatchIntentDao().getAll().size)

            val allEpisodes = listOf("tt6600001:1:1", "tt6600001:1:2", "tt6600001:1:3")
            val bf = StremioWatchedBitfield.constructAndResize(
                client.library.observeItem(series.id).first()!!.state.watchedBitfield,
                allEpisodes,
            )
            assertTrue(bf.getVideo("tt6600001:1:1"))
            assertTrue(bf.getVideo("tt6600001:1:2"))
            assertFalse(bf.getVideo("tt6600001:1:3"))
        } finally {
            metaServer.shutdown()
        }
    }

    // --- Round 4 Blocker #9: Atomic credential pairs & startup Room/credential validation across restart ---

    @Test
    fun startupValidationAcrossRestart_cleansTornCredentialsAndMismatchedRoomOwnership() = runTest {
        // Case A: Torn Stremio credentials (key without user) + torn Trakt credentials (token without accountId) across restart.
        val tornPrefs = "velvet_torn_prefs_${System.nanoTime()}"
        val tornStore = SecureCredentialsStore(context, cipher = IntegrationTestCipher(), prefsName = tornPrefs)
        val tornDb = VelvetDataDatabase.createInMemory(context)
        try {
            tornStore.saveStremioAuthKey("dangling_key_without_user")
            tornStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
            tornStore.saveTraktToken(TraktToken("dangling_tok_without_slug", "ref", 7_776_000L, clock.get() / 1000L))
            tornDb.syncMetadataDao().upsert(SyncMetadataEntity("stremio_data_owner", "user_a", clock.get()))
            tornDb.libraryItemDao().upsert(
                LibraryItemEntity(
                    id = "tt_stale_a",
                    type = "movie",
                    name = "Stale A",
                    poster = null,
                    removed = false,
                    temp = false,
                    mtimeEpochMs = clock.get(),
                    lastWatchedEpochMs = null,
                    timeOffsetMs = 0L,
                    durationMs = 0L,
                    timesWatched = 0,
                    velvetAddedMirror = false,
                    itemJson = json.encodeToString(
                        StremioLibraryItem.serializer(),
                        StremioLibraryItem("tt_stale_a", "Stale A", "movie", mtimeEpochMs = clock.get()),
                    ),
                ),
            )
            tornDb.offlineMutationDao().enqueueReplacingDedupe(
                OfflineMutationEntity(
                    accountScope = "trakt:alice",
                    mutationType = OfflineMutationTypes.TRAKT_SCROBBLE,
                    dedupeKey = "k1",
                    payloadJson = "{}",
                    createdAtMs = clock.get(),
                ),
            )

            val restarted = DefaultVelvetDataClient.createForTesting(database = tornDb, credentialsStore = tornStore)
            try {
                // Before exposing data or replaying, startup validation MUST clear torn credentials and stale Room rows!
                assertTrue(restarted.library.observeLibrary().first().isEmpty())
                val state = restarted.account.observeAccountState().first()
                assertFalse(state.stremioSignedIn)
                assertFalse(state.traktConnected)
                assertNull(tornStore.getStremioAuthKey())
                assertNull(tornStore.getTraktToken())
                assertEquals(0, tornDb.offlineMutationDao().getPendingCount())
            } finally {
                restarted.closeActor()
            }

            // Case B: Mismatched Room owner ("user_a") vs valid atomic credentials ("user_b") across restart.
            tornStore.saveStremioSession("auth_b", StremioUser(id = "user_b"))
            tornDb.syncMetadataDao().upsert(SyncMetadataEntity("stremio_data_owner", "user_a", clock.get()))
            tornDb.libraryItemDao().upsert(
                LibraryItemEntity(
                    id = "tt_user_a_only",
                    type = "movie",
                    name = "User A Only",
                    poster = null,
                    removed = false,
                    temp = false,
                    mtimeEpochMs = clock.get(),
                    lastWatchedEpochMs = null,
                    timeOffsetMs = 0L,
                    durationMs = 0L,
                    timesWatched = 0,
                    velvetAddedMirror = false,
                    itemJson = json.encodeToString(
                        StremioLibraryItem.serializer(),
                        StremioLibraryItem("tt_user_a_only", "User A Only", "movie", mtimeEpochMs = clock.get()),
                    ),
                ),
            )
            val restartedB = DefaultVelvetDataClient.createForTesting(database = tornDb, credentialsStore = tornStore)
            try {
                assertTrue(restartedB.library.observeLibrary().first().isEmpty())
                assertEquals("user_b", restartedB.account.observeAccountState().first().stremioUser?.id)
            } finally {
                restartedB.closeActor()
            }
        } finally {
            tornDb.close()
        }
    }

    // --- Round 4 Blocker #10: Stale password login rejected when session changes in flight ---

    @Test
    fun stalePasswordLogin_isRejectedWhenSessionChangesInFlight() = runTest {
        val loginAEntered = CountDownLatch(1)
        val releaseLoginA = CountDownLatch(1)

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/login" -> {
                        if (body.contains("a@example.invalid")) {
                            loginAEntered.countDown()
                            releaseLoginA.await(5, TimeUnit.SECONDS)
                            MockResponse().setBody(
                                """{"result":{"authKey":"auth_a","user":{"_id":"user_a","email":"a@example.invalid"}}}""",
                            )
                        } else {
                            MockResponse().setBody(
                                """{"result":{"authKey":"auth_b","user":{"_id":"user_b","email":"b@example.invalid"}}}""",
                            )
                        }
                    }
                    "/api/addonCollectionGet" -> MockResponse().setBody("""{"result":{"addons":[]}}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val loginAJob = async(Dispatchers.IO) {
            runCatching { client.account.signInStremioWithPassword("a@example.invalid", "pw") }
        }
        assertTrue(loginAEntered.await(5, TimeUnit.SECONDS))

        // While Login A is in flight, User B completes sign-in!
        val userB = client.account.signInStremioWithPassword("b@example.invalid", "pw")
        assertEquals("user_b", userB.id)

        // Release Login A -> MUST fail with stale_login_rejected and MUST NOT overwrite User B!
        releaseLoginA.countDown()
        val loginAResult = loginAJob.await()
        assertTrue(loginAResult.isFailure)
        val ex = loginAResult.exceptionOrNull() as StremioAccountException
        assertEquals("stale_login_rejected", ex.errorCode)
        assertEquals("user_b", credsStore.getStremioUser()?.id)
        assertEquals("auth_b", credsStore.getStremioAuthKey())
    }

    // --- Round 4 Blocker #11: Stale account-scoped results never returned after sign-out ---

    @Test
    fun staleAccountScopedCalls_neverReturnPreviousAccountAddonsMetaOrCatalog() = runTest {
        val addonServer = MockWebServer().apply { start() }
        val addonsInFlight = CountDownLatch(1)
        val releaseAddons = CountDownLatch(1)
        val metaInFlight = CountDownLatch(1)
        val releaseMeta = CountDownLatch(1)
        val catalogInFlight = CountDownLatch(1)
        val releaseCatalog = CountDownLatch(1)

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/addonCollectionGet" -> {
                    addonsInFlight.countDown()
                    releaseAddons.await(5, TimeUnit.SECONDS)
                    MockResponse().setBody(
                        """{"result":{"addons":[{"transportUrl":"https://private.addon.invalid/secret-token/manifest.json","manifest":{"id":"priv.addon","version":"1.0.0","name":"Private Addon"}}]}}""",
                    )
                }
                "/api/logout" -> MockResponse().setBody("""{"result":{"success":true}}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
        addonServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path?.contains("/meta/") == true -> {
                    metaInFlight.countDown()
                    releaseMeta.await(5, TimeUnit.SECONDS)
                    MockResponse().setBody("""{"meta":{"id":"tt_secret_1","type":"movie","name":"Private Meta"}}""")
                }
                request.path?.contains("/catalog/") == true -> {
                    catalogInFlight.countDown()
                    releaseCatalog.await(5, TimeUnit.SECONDS)
                    MockResponse().setBody("""{"metas":[{"id":"tt_secret_2","type":"movie","name":"Private Catalog Item"}]}""")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        try {
            credsStore.saveStremioSession("auth_a", StremioUser(id = "user_a"))
            val addon = AddonDescriptor(
                transportUrl = addonServer.url("/manifest.json").toString(),
                manifest = AddonManifest(
                    id = "priv.addon",
                    version = "1.0.0",
                    name = "Private",
                    types = listOf("movie"),
                    resources = listOf(ManifestResource("meta"), ManifestResource("catalog")),
                    catalogs = listOf(ManifestCatalog("movie", "top")),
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

            val addonsJob = async(Dispatchers.IO) { client.account.refreshAddons() }
            val metaJob = async(Dispatchers.IO) { client.meta.getMeta("movie", "tt_secret_1", forceRefresh = true) }
            val catalogJob = async(Dispatchers.IO) {
                client.catalogs.loadCatalogPage(
                    CatalogRef("priv.addon", "Private", addon.transportUrl, "movie", "top", "Top"),
                    forceRefresh = true,
                )
            }

            assertTrue(addonsInFlight.await(5, TimeUnit.SECONDS))
            assertTrue(metaInFlight.await(5, TimeUnit.SECONDS))
            assertTrue(catalogInFlight.await(5, TimeUnit.SECONDS))

            // Sign out while all three account-scoped network calls are in flight!
            client.account.signOutStremio()
            releaseAddons.countDown()
            releaseMeta.countDown()
            releaseCatalog.countDown()

            // NONE of the three may return Account A's descriptors, metadata, or catalog items!
            assertTrue(addonsJob.await().isEmpty())
            assertNull(metaJob.await())
            assertTrue(catalogJob.await().items.isEmpty())
        } finally {
            addonServer.shutdown()
        }
    }
}
