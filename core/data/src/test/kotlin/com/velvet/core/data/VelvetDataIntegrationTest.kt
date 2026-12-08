package com.velvet.core.data

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.data.fake.FakeVelvetDataClient
import com.velvet.core.model.AddonDescriptor
import com.velvet.core.model.AddonManifest
import com.velvet.core.model.CatalogRef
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
import com.velvet.core.model.WatchlistSource
import com.velvet.core.storage.data.InstalledAddonEntity
import com.velvet.core.storage.data.OfflineMutationEntity
import com.velvet.core.storage.data.OfflineMutationTypes
import com.velvet.core.storage.data.SecretCipher
import com.velvet.core.storage.data.SecureCredentialsStore
import com.velvet.core.storage.data.VelvetDataDatabase
import com.velvet.core.stremio.StremioAccountClient
import com.velvet.core.stremio.StremioAddonClient
import com.velvet.core.stremio.TraktClient
import com.velvet.core.stremio.TraktDevicePollResult
import java.security.SecureRandom
import java.time.Instant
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
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

private class IntegrationTestCipher : SecretCipher {
    private val key = SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "AES")
    private val random = SecureRandom()

    override fun encrypt(plaintext: String): String {
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val enc = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val out = ByteArray(1 + iv.size + enc.size)
        out[0] = iv.size.toByte()
        System.arraycopy(iv, 0, out, 1, iv.size)
        System.arraycopy(enc, 0, out, 1 + iv.size, enc.size)
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    override fun decrypt(ciphertext: String): String? = runCatching {
        val combined = Base64.decode(ciphertext, Base64.NO_WRAP)
        val ivLen = combined[0].toInt() and 0xFF
        val iv = combined.copyOfRange(1, 1 + ivLen)
        val enc = combined.copyOfRange(1 + ivLen, combined.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        String(cipher.doFinal(enc), Charsets.UTF_8)
    }.getOrNull()
}

@RunWith(RobolectricTestRunner::class)
class VelvetDataIntegrationTest {
    private lateinit var context: Context
    private lateinit var db: VelvetDataDatabase
    private lateinit var credsStore: SecureCredentialsStore
    private lateinit var stremioServer: MockWebServer
    private lateinit var traktApiServer: MockWebServer
    private lateinit var traktAuthServer: MockWebServer
    private lateinit var client: DefaultVelvetDataClient
    private val clock = AtomicLong(1_760_000_000_000L)
    private val json = Json { ignoreUnknownKeys = true }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = VelvetDataDatabase.createInMemory(context)
        val prefsName = "velvet_integration_${System.nanoTime()}"
        credsStore = SecureCredentialsStore(context, IntegrationTestCipher(), prefsName = prefsName)
        stremioServer = MockWebServer().apply { start() }
        traktApiServer = MockWebServer().apply { start() }
        traktAuthServer = MockWebServer().apply { start() }
        client = buildClient(credsStore)
    }

    private fun buildClient(store: SecureCredentialsStore): DefaultVelvetDataClient = DefaultVelvetDataClient(
        database = db,
        credentialsStore = store,
        addonClient = StremioAddonClient(),
        accountClient = StremioAccountClient(
            apiBaseUrl = stremioServer.url("/api").toString(),
            linkApiBaseUrl = stremioServer.url("/link").toString(),
        ),
        traktClient = TraktClient(
            apiBaseUrl = traktApiServer.url("").toString().trimEnd('/'),
            authBaseUrl = traktAuthServer.url("").toString().trimEnd('/'),
        ),
        clockMs = { clock.get() },
    )

    @After
    fun tearDown() {
        db.close()
        stremioServer.shutdown()
        traktApiServer.shutdown()
        traktAuthServer.shutdown()
    }

    private fun wireLibraryItem(
        id: String,
        name: String,
        removed: Boolean,
        mtimeMs: Long,
        timeOffsetMs: Long = 0L,
        durationMs: Long = 7_200_000L,
        timesWatched: Int = 0,
        type: String = "movie",
    ): JsonObject {
        val iso = Instant.ofEpochMilli(mtimeMs).toString()
        val raw = """
            {
              "_id": "$id",
              "name": "$name",
              "type": "$type",
              "poster": null,
              "posterShape": "poster",
              "removed": $removed,
              "temp": false,
              "_ctime": "$iso",
              "_mtime": "$iso",
              "state": {
                "lastWatched": "$iso",
                "timeWatched": 0,
                "timeOffset": $timeOffsetMs,
                "overallTimeWatched": 0,
                "timesWatched": $timesWatched,
                "flaggedWatched": ${if (timesWatched > 0) 1 else 0},
                "duration": $durationMs,
                "video_id": "$id",
                "watched": null,
                "noNotif": false
              }
            }
        """.trimIndent()
        return json.parseToJsonElement(raw).jsonObject
    }

    @Test
    fun offlineReplay_reconcilesAgainstRemoteMtimeChecksAckAndEnforcesQueueScope() = runTest {
        credsStore.saveStremioAuthKey("auth_live")
        credsStore.saveStremioUser(StremioUser(id = "u1", traktLinked = false))

        val remoteDatastore = LinkedHashMap<String, JsonObject>()
        var failNetwork = false
        var acknowledgePut = true
        val putItemIds = mutableListOf<String>()

        remoteDatastore["tt_remote_wins_del"] = wireLibraryItem("tt_remote_wins_del", "Del Test", removed = false, mtimeMs = 1_760_000_001_000L, timeOffsetMs = 100_000L)
        remoteDatastore["tt_local_wins_rewind"] = wireLibraryItem("tt_local_wins_rewind", "Rewind Test", removed = false, mtimeMs = 1_760_000_001_000L, timeOffsetMs = 3_600_000L)
        remoteDatastore["tt_diverge_remote_comp"] = wireLibraryItem("tt_diverge_remote_comp", "Complete Test", removed = false, mtimeMs = 1_760_000_001_000L, timeOffsetMs = 1_200_000L)

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (failNetwork) return MockResponse().setResponseCode(503).setBody("offline")
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/getUser" -> MockResponse().setBody("""{"result":{"_id":"u1","trakt":{"access_token":"tok","created_at":1,"expires_in":999999999}}}""")
                    "/api/datastoreGet" -> MockResponse().setBody("""{"result":${JsonArray(remoteDatastore.values.toList())}}""")
                    "/api/datastorePut" -> {
                        val changes = json.parseToJsonElement(body).jsonObject["changes"]!!.jsonArray
                        if (acknowledgePut) {
                            for (c in changes) {
                                val obj = c.jsonObject
                                val id = obj["_id"]!!.jsonPrimitive.content
                                putItemIds.add(id)
                                remoteDatastore[id] = obj
                            }
                            MockResponse().setBody("""{"result":{"success":true}}""")
                        } else {
                            MockResponse().setBody("""{"result":{"success":false}}""")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        client.library.syncWithRemote()
        assertTrue(client.account.observeAccountState().first().stremioTraktLinked)

        // Go offline: make local edits + inject a foreign accountScope row to directly test the queue scope filter!
        failNetwork = true
        clock.set(1_760_000_020_000L)
        client.library.recordPlaybackProgress(MetaPreview("tt_remote_wins_del", "movie", "Del Test"), 500_000L, 7_200_000L, isSeek = true)
        client.library.recordPlaybackProgress(MetaPreview("tt_local_wins_rewind", "movie", "Rewind Test"), 600_000L, 7_200_000L, isSeek = true)
        db.offlineMutationDao().insert(
            OfflineMutationEntity(
                accountScope = "stremio:foreign_user",
                mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                dedupeKey = "tt_foreign",
                payloadJson = json.encodeToString(
                    StremioLibraryItem.serializer(),
                    StremioLibraryItem(id = "tt_foreign", name = "Foreign", type = "movie", mtimeEpochMs = 1_760_000_099_000L),
                ),
                createdAtMs = 1_760_000_020_000L,
            ),
        )
        assertEquals(3, db.offlineMutationDao().getPendingCount())

        // While offline, another device deletes tt_remote_wins_del and completes tt_diverge_remote_comp.
        remoteDatastore["tt_remote_wins_del"] = wireLibraryItem("tt_remote_wins_del", "Del Test", removed = true, mtimeMs = 1_760_000_030_000L)
        remoteDatastore["tt_diverge_remote_comp"] = wireLibraryItem("tt_diverge_remote_comp", "Complete Test", removed = false, mtimeMs = 1_760_000_030_000L, timeOffsetMs = 0L, timesWatched = 1)

        failNetwork = false
        acknowledgePut = false
        val unackFlush = client.account.flushOfflineQueue()
        assertEquals(2, unackFlush.droppedAsStale) // foreign account row + losing tt_remote_wins_del!
        assertEquals(1, unackFlush.failed) // tt_local_wins_rewind unacked -> stays queued!
        assertEquals(1, db.offlineMutationDao().getPendingCount())
        assertTrue(client.library.observeItem("tt_remote_wins_del").first()!!.removed)

        acknowledgePut = true
        val ackFlush = client.account.flushOfflineQueue()
        assertEquals(1, ackFlush.succeeded)
        assertEquals(0, db.offlineMutationDao().getPendingCount())
        assertEquals(listOf("tt_local_wins_rewind"), putItemIds)
        assertFalse(putItemIds.contains("tt_foreign"))

        client.library.syncWithRemote()
        val comp = client.library.observeItem("tt_diverge_remote_comp").first()!!
        assertEquals(1, comp.state.timesWatched)
        assertEquals(0L, comp.state.timeOffsetMs)
    }

    @Test
    fun progressThrottling_batchesDatastorePutsAndFlushesOnFinish() = runTest {
        credsStore.saveStremioAuthKey("auth_live")
        credsStore.saveStremioUser(StremioUser(id = "u1", traktLinked = false))

        val putCount = AtomicInteger(0)
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/api/datastorePut") {
                    putCount.incrementAndGet()
                    return MockResponse().setBody("""{"result":{"success":true}}""")
                }
                return MockResponse().setResponseCode(404)
            }
        }

        val movie = MetaPreview("tt_throttle", "movie", "Throttle Movie")
        // Tick 1 at t=0 -> pushes (first push). Ticks 2..5 at t=5s, 10s, 15s, 20s -> throttled locally!
        for (i in 0..4) {
            clock.set(1_760_000_000_000L + i * 5_000L)
            client.library.recordPlaybackProgress(movie, i * 5_000L, 1_000_000L)
        }
        assertEquals(1, putCount.get())
        assertEquals(20_000L, client.library.observeItem("tt_throttle").first()!!.state.timeOffsetMs)

        // Tick at t=35s (>= 30s interval) -> pushes!
        clock.set(1_760_000_035_000L)
        client.library.recordPlaybackProgress(movie, 35_000L, 1_000_000L)
        assertEquals(2, putCount.get())

        // finishPlaybackSession -> flushes immediately!
        clock.set(1_760_000_040_000L)
        client.library.finishPlaybackSession(movie, 40_000L, 1_000_000L)
        assertEquals(3, putCount.get())
    }

    @Test
    fun ackOfWriteADoesNotDeleteNewerConcurrentWriteB() = runTest {
        credsStore.saveStremioAuthKey("auth_live")
        credsStore.saveStremioUser(StremioUser(id = "u1", traktLinked = false))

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

        // While Write A is in flight at the server, Write B updates the same item locally and will fail network push.
        failWriteBNetwork.set(true)
        clock.addAndGet(5_000L)
        val jobB = launch(Dispatchers.IO) {
            client.library.recordPlaybackProgress(item, 250_000L, 1_000_000L, isSeek = true)
        }
        // Give Write B a moment to persist its newer row to Room before releasing Write A.
        Thread.sleep(150)
        allowWriteAToFinish.countDown()
        jobA.join()
        jobB.join()

        // Write A's positive ack MUST NOT have deleted Write B's newer queued row!
        val pending = db.offlineMutationDao().getAllPending()
        assertEquals(1, pending.size)
        val decoded = json.decodeFromString(StremioLibraryItem.serializer(), pending.single().payloadJson)
        assertEquals(250_000L, decoded.state.timeOffsetMs)
    }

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
        var delayNextMeta = false

        metaServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (delayNextMeta) {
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

            // 1. Account A fetches & caches metadata -> sign out -> getMeta() must NOT return A's cached title!
            val loaded = client.meta.getMeta("movie", "tt_private_a")
            assertEquals("Private Fixture A", loaded?.name)
            client.account.signOutStremio()
            assertNull(client.meta.getMeta("movie", "tt_private_a"))

            // 2. Re-add addon, start an in-flight getMeta(), sign out while in flight -> cache stays empty!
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
            delayNextMeta = true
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
    fun markEpisodeWatched_preservesExistingBitfieldWhenMetadataUnavailableAndFetchesWhenAvailable() = runTest {
        val metaServer = MockWebServer().apply { start() }
        var metaOnline = false
        metaServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (!metaOnline) return MockResponse().setResponseCode(503)
                return MockResponse().setBody(
                    """
                    {
                      "meta": {
                        "id": "tt_series_1",
                        "type": "series",
                        "name": "Series One",
                        "videos": [
                          {"id":"tt_series_1:1:1","season":1,"episode":1,"title":"Ep 1"},
                          {"id":"tt_series_1:1:2","season":1,"episode":2,"title":"Ep 2"},
                          {"id":"tt_series_1:1:3","season":1,"episode":3,"title":"Ep 3"}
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

            val series = MetaPreview("tt_series_1", "series", "Series One")
            val fullOrder = listOf("tt_series_1:1:1", "tt_series_1:1:2", "tt_series_1:1:3")

            // Seed episode 1 watched with full order.
            client.library.markEpisodeWatched(series, "tt_series_1:1:1", fullOrder, watched = true)
            val afterEp1 = client.library.observeItem("tt_series_1").first()!!
            assertTrue(StremioWatchedBitfield.constructAndResize(afterEp1.state.watchedBitfield, fullOrder).getVideo("tt_series_1:1:1"))

            // Reviewer probe: mark episode 2 watched with empty metadata cache AND offline addon -> ep1's bit MUST NOT be erased!
            db.metaCacheDao().deleteAll()
            metaOnline = false
            client.library.markEpisodeWatched(series, "tt_series_1:1:2", emptyList(), watched = true)
            val offlineAfterEp2 = client.library.observeItem("tt_series_1").first()!!
            val bfOffline = StremioWatchedBitfield.constructAndResize(offlineAfterEp2.state.watchedBitfield, fullOrder)
            assertTrue(bfOffline.getVideo("tt_series_1:1:1"))

            // When metadata addon comes online, markEpisodeWatched fetches full episode order and sets ep2 while preserving ep1!
            metaOnline = true
            client.library.markEpisodeWatched(series, "tt_series_1:1:2", emptyList(), watched = true)
            val onlineAfterEp2 = client.library.observeItem("tt_series_1").first()!!
            val bfOnline = StremioWatchedBitfield.constructAndResize(onlineAfterEp2.state.watchedBitfield, fullOrder)
            assertTrue(bfOnline.getVideo("tt_series_1:1:1"))
            assertTrue(bfOnline.getVideo("tt_series_1:1:2"))
            assertFalse(bfOnline.getVideo("tt_series_1:1:3"))
        } finally {
            metaServer.shutdown()
        }
    }

    @Test
    fun traktAccountSwitch_clearsPreviousAccountQueueAndRejectsStalePoll() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktToken(TraktToken("token_a", "ref_a", 7_776_000L, 1_760_000_000L))
        credsStore.saveTraktAccountId("trakt_user_a")

        val tokensSeenOnScrobble = mutableListOf<String>()
        var failScrobble = true
        val pollStarted = CountDownLatch(1)
        val allowPollToReturn = CountDownLatch(1)
        var delayNextPoll = false

        traktAuthServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/oauth/device/token") {
                    if (delayNextPoll) {
                        pollStarted.countDown()
                        allowPollToReturn.await(5, TimeUnit.SECONDS)
                    }
                    return MockResponse().setBody(
                        """{"access_token":"token_b","refresh_token":"ref_b","expires_in":7776000,"created_at":1760000000}""",
                    )
                }
                return MockResponse().setResponseCode(404)
            }
        }
        traktApiServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/users/settings" -> MockResponse().setBody("""{"user":{"username":"user_b","ids":{"slug":"trakt_user_b"}}}""")
                    "/scrobble/stop" -> {
                        if (failScrobble) return MockResponse().setResponseCode(503)
                        tokensSeenOnScrobble.add(request.getHeader("authorization").orEmpty())
                        MockResponse().setBody("""{"action":"scrobble","progress":95.0}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        // Account A queues a STOP scrobble while offline.
        val stopA = TraktScrobbleRequest(
            action = TraktScrobbleAction.STOP,
            mediaType = TraktMediaType.MOVIE,
            ids = TraktMediaIds(imdb = "tt_account_a"),
            progressPercent = 95.0,
            sessionId = "s-a",
            occurredAtEpochMs = clock.get(),
        )
        assertTrue(client.scrobble.scrobble(stopA) is ScrobbleExecutionResult.QueuedOffline)
        assertEquals(1, db.offlineMutationDao().getPendingCount())

        // Account B authorizes via device auth while A was connected -> A's queue MUST be wiped!
        val authRes = client.account.pollTraktDeviceAuth("dev_code_b")
        assertTrue(authRes is TraktDevicePollResult.Authorized)
        assertEquals(0, db.offlineMutationDao().getPendingCount())

        // Flushing offline queue sends ZERO requests with B's bearer token!
        failScrobble = false
        client.account.flushOfflineQueue()
        assertTrue(tokensSeenOnScrobble.isEmpty())

        // Stale poll result rejected if disconnectTrakt() happens while poll is in flight.
        delayNextPoll = true
        val stalePollDeferred = async(Dispatchers.IO) { client.account.pollTraktDeviceAuth("dev_stale") }
        assertTrue(pollStarted.await(5, TimeUnit.SECONDS))
        client.account.disconnectTrakt()
        allowPollToReturn.countDown()
        assertEquals(TraktDevicePollResult.Expired, stalePollDeferred.await())
        assertFalse(client.account.observeAccountState().first().traktConnected)
    }

    @Test
    fun traktScrobble_directRetryReconcilesTargetedHistoryAnd409AndNoDuplicateStop() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktToken(TraktToken("acc", "ref", 7_776_000L, 1_760_000_000L))
        credsStore.saveTraktAccountId("trakt_u1")

        val stopPostsByImdb = mutableMapOf<String, AtomicInteger>()
        val historyEntries = mutableListOf<String>()
        var failAfterRecordingForImdb: String? = null
        var return409ForImdb: String? = null
        val historyPaths = mutableListOf<String>()

        traktApiServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when {
                    request.path == "/scrobble/stop" -> {
                        val imdb = json.parseToJsonElement(body).jsonObject["movie"]!!.jsonObject["ids"]!!.jsonObject["imdb"]!!.jsonPrimitive.content
                        if (imdb == return409ForImdb) return MockResponse().setResponseCode(409).setBody("{}")
                        stopPostsByImdb.getOrPut(imdb) { AtomicInteger(0) }.incrementAndGet()
                        val iso = Instant.ofEpochMilli(clock.get()).toString()
                        historyEntries.add("""{"id":${historyEntries.size + 1},"watched_at":"$iso","type":"movie","movie":{"ids":{"imdb":"$imdb"}}}""")
                        if (imdb == failAfterRecordingForImdb) {
                            failAfterRecordingForImdb = null
                            return MockResponse().setResponseCode(502)
                        }
                        MockResponse().setBody("""{"action":"scrobble","progress":95.0}""")
                    }
                    request.path!!.startsWith("/sync/history/") -> {
                        historyPaths.add(request.path!!)
                        MockResponse()
                            .addHeader("X-Pagination-Page-Count", "1")
                            .setBody("[${historyEntries.joinToString(",")}]")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        // Reviewer probe: direct public scrobble() -> server writes history & returns 502 ->
        // direct public scrobble() retry MUST reconcile via targeted /sync/history/movies?start_at=... and NOT post twice!
        failAfterRecordingForImdb = "tt7770002"
        val stopReq = TraktScrobbleRequest(
            action = TraktScrobbleAction.STOP,
            mediaType = TraktMediaType.MOVIE,
            ids = TraktMediaIds(imdb = "tt7770002"),
            progressPercent = 94.0,
            sessionId = "play-direct-retry",
            occurredAtEpochMs = clock.get(),
        )
        assertTrue(client.scrobble.scrobble(stopReq) is ScrobbleExecutionResult.QueuedOffline)
        assertEquals(1, stopPostsByImdb["tt7770002"]?.get())

        val directRetry = client.scrobble.scrobble(stopReq)
        assertTrue(directRetry is ScrobbleExecutionResult.Skipped)
        assertEquals(1, stopPostsByImdb["tt7770002"]?.get())
        assertTrue(historyPaths.any { it.contains("/sync/history/movies") && it.contains("start_at=") && it.contains("end_at=") })

        // HTTP 409 treated as already recorded.
        return409ForImdb = "tt7770003"
        val res409 = client.scrobble.scrobble(stopReq.copy(ids = TraktMediaIds(imdb = "tt7770003"), sessionId = "play-409"))
        assertTrue(res409 is ScrobbleExecutionResult.Sent && res409.result.alreadyRecorded)
    }

    @Test
    fun twoClientsSharingOneCredentialStore_serializeSingleUseTraktRefresh() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktToken(TraktToken("old_acc", "single_use_ref_1", 10L, 1_700_000_000L))
        credsStore.saveTraktAccountId("trakt_shared")

        val refreshCount = AtomicInteger(0)
        traktAuthServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/oauth/token") {
                    val n = refreshCount.incrementAndGet()
                    Thread.sleep(80)
                    return if (n == 1) {
                        MockResponse().setBody("""{"access_token":"fresh_acc","refresh_token":"single_use_ref_2","expires_in":7776000,"created_at":1760000000}""")
                    } else {
                        MockResponse().setResponseCode(400).setBody("""{"error":"invalid_grant"}""")
                    }
                }
                return MockResponse().setResponseCode(404)
            }
        }
        traktApiServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.getHeader("authorization") != "Bearer fresh_acc") return MockResponse().setResponseCode(401)
                return MockResponse().setBody("""{"action":"start","progress":10.0}""")
            }
        }

        // Reviewer probe: TWO separate DefaultVelvetDataClient instances sharing ONE SecureCredentialsStore!
        val client2 = buildClient(credsStore)
        val req1 = TraktScrobbleRequest(TraktScrobbleAction.START, TraktMediaType.MOVIE, TraktMediaIds(imdb = "tt1"), progressPercent = 10.0, sessionId = "s1", occurredAtEpochMs = clock.get())
        val req2 = TraktScrobbleRequest(TraktScrobbleAction.START, TraktMediaType.MOVIE, TraktMediaIds(imdb = "tt2"), progressPercent = 10.0, sessionId = "s2", occurredAtEpochMs = clock.get())

        val results = listOf(
            async(Dispatchers.IO) { client.scrobble.scrobble(req1) },
            async(Dispatchers.IO) { client2.scrobble.scrobble(req2) },
        ).awaitAll()

        assertEquals(1, refreshCount.get())
        assertTrue(results.all { it is ScrobbleExecutionResult.Sent })
    }

    @Test
    fun watchlistSync_aliasMatchingPendingAddProtectionNotFoundCleanupPersonalListsAndOfflineReplay() = runTest {
        credsStore.saveStremioAuthKey("auth_live")
        credsStore.saveStremioUser(StremioUser(id = "u1", traktLinked = false))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktToken(TraktToken("acc", "ref", 7_776_000L, 1_760_000_000L))
        credsStore.saveTraktAccountId("trakt_u1")

        val stremioRemote = LinkedHashMap<String, JsonObject>()
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/datastorePut" -> {
                        for (c in json.parseToJsonElement(body).jsonObject["changes"]!!.jsonArray) {
                            val obj = c.jsonObject
                            stremioRemote[obj["_id"]!!.jsonPrimitive.content] = obj
                        }
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                    "/api/datastoreGet" -> MockResponse().setBody("""{"result":${JsonArray(stremioRemote.values.toList())}}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        var postMode = "OK" // "OK" | "FAIL_503" | "NOT_FOUND"
        val traktAddPosts = AtomicInteger(0)
        var watchlistJson = """[{"listed_at":"2026-12-08T10:00:00.000Z","type":"movie","movie":{"title":"Alias Match","year":1999,"ids":{"imdb":"tt0137523","tmdb":550,"trakt":1}}}]"""

        traktApiServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/sync/last_activities" -> MockResponse().setBody(
                    """{"movies":{"watchlisted_at":"2026-12-08T10:00:00.000Z"},"shows":{"watchlisted_at":"2026-12-08T10:00:00.000Z"},"lists":{"updated_at":"2026-12-08T10:00:00.000Z"}}""",
                )
                request.method == "POST" && request.path == "/sync/watchlist" -> {
                    traktAddPosts.incrementAndGet()
                    when (postMode) {
                        "FAIL_503" -> MockResponse().setResponseCode(503)
                        "NOT_FOUND" -> MockResponse().setBody("""{"added":{"movies":0,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[{"ids":{"imdb":"tt_nf"}}],"shows":[]}}""")
                        else -> MockResponse().setBody("""{"added":{"movies":1,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                    }
                }
                request.method == "GET" && request.path!!.startsWith("/sync/watchlist") ->
                    MockResponse().addHeader("X-Pagination-Page-Count", "1").setBody(watchlistJson)
                request.path!!.startsWith("/users/me/lists/901/items") ->
                    MockResponse().addHeader("X-Pagination-Page-Count", "1").setBody(
                        """[{"rank":1,"listed_at":"2026-12-08T10:00:00.000Z","type":"movie","movie":{"title":"List Film","year":2025,"ids":{"imdb":"tt8001","trakt":81}}}]""",
                    )
                request.path!!.startsWith("/users/me/lists") ->
                    MockResponse().addHeader("X-Pagination-Page-Count", "1").setBody(
                        """[{"name":"Sci-Fi 4K","description":"Personal list","item_count":1,"updated_at":"2026-12-08T10:00:00.000Z","ids":{"trakt":901,"slug":"sci-fi-4k"}}]""",
                    )
                else -> MockResponse().setResponseCode(404)
            }
        }

        // Probe 7a: TMDB-keyed mirror (`tmdb:550`) matched against Trakt item carrying both IMDb + TMDB ids -> NOT deleted!
        assertEquals(WatchlistToggleResult.Synced, client.watchlist.toggleWatchlist(MetaPreview("tmdb:550", "movie", "Alias Match"), add = true))

        // Probe 7b: Pending Trakt add whose POST returns 503 while GET /sync/watchlist succeeds -> NOT tombstoned!
        postMode = "FAIL_503"
        assertEquals(WatchlistToggleResult.QueuedOffline, client.watchlist.toggleWatchlist(MetaPreview("tt_pending_503", "movie", "Pending Add"), add = true))

        val syncWithPending = client.watchlist.syncWatchlistAndLists(forceRefresh = true)
        assertEquals(0, syncWithPending.stremioMirrorsRemoved)
        assertFalse(client.library.observeItem("tmdb:550").first()!!.removed)
        assertFalse(client.library.observeItem("tt_pending_503").first()!!.removed)
        assertTrue(client.watchlist.observeIsOnWatchlist("tt_pending_503").first())

        // Probe 7c: Offline add that later receives `not_found` during syncWatchlistAndLists clears mirror flag,
        // so the user's Stremio item is NEVER tombstoned on subsequent sync!
        postMode = "FAIL_503"
        assertEquals(WatchlistToggleResult.QueuedOffline, client.watchlist.toggleWatchlist(MetaPreview("tt_nf", "movie", "Unmatched Offline"), add = true))
        postMode = "NOT_FOUND"
        val syncNotFound = client.watchlist.syncWatchlistAndLists(forceRefresh = true)
        assertEquals(0, syncNotFound.stremioMirrorsRemoved)
        assertFalse(client.library.observeItem("tt_nf").first()!!.removed)
        assertFalse(db.libraryItemDao().getById("tt_nf")!!.velvetAddedMirror)

        // Probe 9: Restored coverage for nonempty personal lists, home selection persisting across sync, and offline watchlist replay!
        client.watchlist.setPersonalListEnabledOnHome("901", true)
        postMode = "OK"
        val syncLists = client.watchlist.syncWatchlistAndLists(forceRefresh = true)
        assertEquals(1, syncLists.personalListsCount)
        assertEquals(listOf("901"), client.watchlist.observeHomePersonalLists().first().map { it.id })
        assertEquals(listOf("tt8001"), client.watchlist.observePersonalListItems("901").first().map { it.id })

        // Offline watchlist replay via flushOfflineQueue succeeds once back online.
        val beforeReplay = traktAddPosts.get()
        postMode = "FAIL_503"
        assertEquals(WatchlistToggleResult.QueuedOffline, client.watchlist.toggleWatchlist(MetaPreview("tt_replay_ok", "movie", "Replay WL"), add = true))
        postMode = "OK"
        val flush = client.account.flushOfflineQueue()
        assertTrue(flush.succeeded >= 1)
        assertTrue(traktAddPosts.get() > beforeReplay)
    }

    @Test
    fun catalogCacheIsolatesTwoInstancesOfSameAddonManifestId() = runTest {
        val serverA = MockWebServer().apply { start() }
        val serverB = MockWebServer().apply { start() }
        try {
            serverA.enqueue(MockResponse().setBody("""{"metas":[{"id":"tt_a","type":"movie","name":"Instance A"}]}"""))
            serverB.enqueue(MockResponse().setBody("""{"metas":[{"id":"tt_b","type":"movie","name":"Instance B"}]}"""))

            val refA = CatalogRef("shared.addon.id", "Shared", serverA.url("/cfgA/manifest.json").toString(), "movie", "top", "Top A")
            val refB = CatalogRef("shared.addon.id", "Shared", serverB.url("/cfgB/manifest.json").toString(), "movie", "top", "Top B")

            assertEquals(listOf("tt_a"), client.catalogs.loadCatalogPage(refA).items.map { it.id })
            assertEquals(listOf("tt_b"), client.catalogs.loadCatalogPage(refB).items.map { it.id })
        } finally {
            serverA.shutdown()
            serverB.shutdown()
        }
    }

    @Test
    fun fakeVelvetDataClient_supportsSeparateDevicePollTransitionsEpisodeBitfieldAndRemoteServerConfig() = runTest {
        val fake = FakeVelvetDataClient(initialTraktConnected = false)

        val code = fake.account.startTraktDeviceAuth()
        assertEquals(TraktDevicePollResult.Pending, fake.account.pollTraktDeviceAuth(code.deviceCode))
        assertFalse(fake.account.observeAccountState().first().traktConnected)

        val second = fake.account.pollTraktDeviceAuth(code.deviceCode)
        assertTrue(second is TraktDevicePollResult.Authorized)
        assertTrue(fake.account.observeAccountState().first().traktConnected)

        val cfg = RemoteServerConfig.parse("https://server.example.invalid:11470").getOrThrow()
        fake.account.setRemoteServerConfig(cfg)
        assertEquals(cfg, fake.account.getRemoteServerConfig())
        assertTrue(fake.account.observeAccountState().first().remoteServerConfigured)

        val series = MetaPreview("tt9000101", "series", "Signal North")
        val episodes = listOf("tt9000101:1:1", "tt9000101:1:2")
        fake.library.markEpisodeWatched(series, "tt9000101:1:2", episodes, watched = true)
        val item = fake.library.observeItem("tt9000101").first()!!
        val bf = StremioWatchedBitfield.constructAndResize(item.state.watchedBitfield, episodes)
        assertFalse(bf.getVideo("tt9000101:1:1"))
        assertTrue(bf.getVideo("tt9000101:1:2"))
    }
}
