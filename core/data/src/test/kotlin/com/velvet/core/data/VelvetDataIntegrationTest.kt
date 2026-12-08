package com.velvet.core.data

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.data.fake.FakeVelvetDataClient
import com.velvet.core.model.CatalogRef
import com.velvet.core.model.MetaPreview
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.StremioUser
import com.velvet.core.model.StremioWatchedBitfield
import com.velvet.core.model.TraktClientCredentials
import com.velvet.core.model.TraktMediaIds
import com.velvet.core.model.TraktMediaType
import com.velvet.core.model.TraktScrobbleAction
import com.velvet.core.model.TraktScrobbleRequest
import com.velvet.core.model.TraktToken
import com.velvet.core.model.WatchlistSource
import com.velvet.core.storage.data.SecretCipher
import com.velvet.core.storage.data.SecureCredentialsStore
import com.velvet.core.storage.data.VelvetDataDatabase
import com.velvet.core.stremio.StremioAccountClient
import com.velvet.core.stremio.StremioAddonClient
import com.velvet.core.stremio.TraktClient
import com.velvet.core.stremio.TraktDevicePollResult
import java.security.SecureRandom
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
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
        client = DefaultVelvetDataClient(
            database = db,
            credentialsStore = credsStore,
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
    }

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
    fun offlineReplay_reconcilesAgainstRemoteMtimeAndDropsLosingWritesAndChecksAck() = runTest {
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
                    "/api/datastoreGet" -> {
                        val arr = JsonArray(remoteDatastore.values.toList())
                        MockResponse().setBody("""{"result":$arr}""")
                    }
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

        // Initial sync pulls all three items AND refreshes `traktLinked` from getUser.
        client.library.syncWithRemote()
        assertTrue(client.account.observeAccountState().first().stremioTraktLinked)

        // Go offline: make local edits at t=20s on tt_remote_wins_del and tt_local_wins_rewind.
        failNetwork = true
        clock.set(1_760_000_020_000L)
        client.library.recordPlaybackProgress(MetaPreview("tt_remote_wins_del", "movie", "Del Test"), 500_000L, 7_200_000L)
        client.library.recordPlaybackProgress(MetaPreview("tt_local_wins_rewind", "movie", "Rewind Test"), 600_000L, 7_200_000L)
        assertEquals(2, db.offlineMutationDao().getPendingCount())

        // While offline, another device DELETES tt_remote_wins_del at t=30s (newer than our t=20s edit!)
        // and COMPLETES tt_diverge_remote_comp at t=30s (newer than our local t=1s!).
        remoteDatastore["tt_remote_wins_del"] = wireLibraryItem("tt_remote_wins_del", "Del Test", removed = true, mtimeMs = 1_760_000_030_000L)
        remoteDatastore["tt_diverge_remote_comp"] = wireLibraryItem("tt_diverge_remote_comp", "Complete Test", removed = false, mtimeMs = 1_760_000_030_000L, timeOffsetMs = 0L, timesWatched = 1)

        // Come back online with unacknowledged datastorePut first -> winner stays in queue!
        failNetwork = false
        acknowledgePut = false
        val unackFlush = client.account.flushOfflineQueue()
        assertEquals(1, unackFlush.droppedAsStale) // tt_remote_wins_del dropped because remote tombstone was newer!
        assertEquals(1, unackFlush.failed) // tt_local_wins_rewind not acked -> stays queued!
        assertEquals(1, db.offlineMutationDao().getPendingCount())
        assertTrue(client.library.observeItem("tt_remote_wins_del").first()!!.removed)

        // Now acknowledge datastorePut -> tt_local_wins_rewind pushes and clears queue; tt_remote_wins_del NEVER pushed!
        acknowledgePut = true
        val ackFlush = client.account.flushOfflineQueue()
        assertEquals(1, ackFlush.succeeded)
        assertEquals(0, db.offlineMutationDao().getPendingCount())
        assertEquals(listOf("tt_local_wins_rewind"), putItemIds)
        assertEquals(600_000L, remoteDatastore["tt_local_wins_rewind"]!!["state"]!!.jsonObject["timeOffset"]!!.jsonPrimitive.content.toLong())
        assertTrue(remoteDatastore["tt_remote_wins_del"]!!["removed"]!!.jsonPrimitive.content.toBoolean())

        // Direct LWW sync on independently diverged tt_diverge_remote_comp -> remote completion wins (reversing LWW fails!).
        client.library.syncWithRemote()
        val comp = client.library.observeItem("tt_diverge_remote_comp").first()!!
        assertEquals(1, comp.state.timesWatched)
        assertEquals(0L, comp.state.timeOffsetMs)
    }

    @Test
    fun accountSwitching_clearsDataAndPreventsOfflineQueueLeakFromAccountAToB() = runTest {
        val writesByAuthKey = mutableMapOf<String, MutableList<String>>()
        var failNetwork = false
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (failNetwork) return MockResponse().setResponseCode(503)
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/login" -> {
                        val email = json.parseToJsonElement(body).jsonObject["email"]!!.jsonPrimitive.content
                        val uid = if (email.startsWith("a")) "user_a" else "user_b"
                        MockResponse().setBody("""{"result":{"authKey":"key_$uid","user":{"_id":"$uid","email":"$email"}}}""")
                    }
                    "/api/addonCollectionGet" -> MockResponse().setBody("""{"result":{"addons":[]}}""")
                    "/api/getUser" -> {
                        val auth = json.parseToJsonElement(body).jsonObject["authKey"]!!.jsonPrimitive.content
                        val uid = auth.removePrefix("key_")
                        MockResponse().setBody("""{"result":{"_id":"$uid"}}""")
                    }
                    "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                    "/api/datastorePut" -> {
                        val obj = json.parseToJsonElement(body).jsonObject
                        val auth = obj["authKey"]!!.jsonPrimitive.content
                        val ids = obj["changes"]!!.jsonArray.map { it.jsonObject["_id"]!!.jsonPrimitive.content }
                        writesByAuthKey.getOrPut(auth) { mutableListOf() }.addAll(ids)
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                    "/api/logout" -> MockResponse().setBody("""{"result":{"success":true}}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        // Account A signs in, goes offline, writes a private item, and signs out while still offline.
        client.account.signInStremioWithPassword("a@example.invalid", "pw")
        failNetwork = true
        client.library.recordPlaybackProgress(MetaPreview("tt_secret_a", "movie", "Account A Item"), 300_000L, 5_000_000L)
        assertEquals(1, db.offlineMutationDao().getPendingCount())
        client.account.signOutStremio()

        // Local library & Stremio queue must be cleared immediately on sign-out.
        assertEquals(0, db.offlineMutationDao().getPendingCount())
        assertTrue(client.library.observeLibrary().first().isEmpty())

        // Account B comes online, signs in, flushes queue & syncs -> NOTHING of A reaches B!
        failNetwork = false
        client.account.signInStremioWithPassword("b@example.invalid", "pw")
        client.account.flushOfflineQueue()
        client.library.syncWithRemote()

        assertTrue(writesByAuthKey["key_user_b"].orEmpty().isEmpty())
        assertEquals(null, client.library.observeItem("tt_secret_a").first())
    }

    @Test
    fun traktScrobble_producesExactlyOneHistoryEntryForLinkedUnlinkedAmbiguousRetryAnd409() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktToken(TraktToken("acc", "ref", 7_776_000L, 1_760_000_000L))

        val stopPostsByImdb = mutableMapOf<String, AtomicInteger>()
        val historyEntries = mutableListOf<String>()
        var failAfterRecordingForImdb: String? = null
        var return409ForImdb: String? = null
        var forceOffline = false

        traktApiServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (forceOffline) return MockResponse().setResponseCode(503)
                val body = request.body.readUtf8()
                return when {
                    request.path == "/scrobble/start" -> MockResponse().setBody("""{"action":"start","progress":5.0}""")
                    request.path == "/scrobble/pause" -> MockResponse().setBody("""{"action":"pause","progress":40.0}""")
                    request.path == "/scrobble/stop" -> {
                        val imdb = json.parseToJsonElement(body).jsonObject["movie"]!!.jsonObject["ids"]!!.jsonObject["imdb"]!!.jsonPrimitive.content
                        if (imdb == return409ForImdb) {
                            return MockResponse().setResponseCode(409).setBody("{}")
                        }
                        stopPostsByImdb.getOrPut(imdb) { AtomicInteger(0) }.incrementAndGet()
                        val iso = Instant.ofEpochMilli(clock.get()).toString()
                        historyEntries.add("""{"id":${historyEntries.size + 1},"watched_at":"$iso","type":"movie","movie":{"ids":{"imdb":"$imdb"}}}""")
                        if (imdb == failAfterRecordingForImdb) {
                            // Simulates server recording history followed by lost response / 502!
                            failAfterRecordingForImdb = null
                            return MockResponse().setResponseCode(502)
                        }
                        MockResponse().setBody("""{"action":"scrobble","progress":95.0}""")
                    }
                    request.path!!.startsWith("/sync/history") -> {
                        MockResponse().setBody("[${historyEntries.joinToString(",")}]")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        // 1. Stremio-linked Trakt account -> STILL produces EXACTLY 1 history entry for Velvet play!
        credsStore.saveStremioUser(StremioUser(id = "u_linked", traktLinked = true))
        val linkedStop = TraktScrobbleRequest(
            action = TraktScrobbleAction.STOP,
            mediaType = TraktMediaType.MOVIE,
            ids = TraktMediaIds(imdb = "tt7770001"),
            progressPercent = 95.0,
            sessionId = "s-linked",
            occurredAtEpochMs = clock.get(),
        )
        val linkedRes = client.scrobble.scrobble(linkedStop)
        assertTrue(linkedRes is ScrobbleExecutionResult.Sent)
        assertEquals(1, stopPostsByImdb["tt7770001"]?.get())

        // 2. Unlinked Stremio account + ambiguous STOP (server wrote history, response lost) -> retry reconciles via GET /sync/history -> EXACTLY 1 entry!
        credsStore.saveStremioUser(StremioUser(id = "u_unlinked", traktLinked = false))
        failAfterRecordingForImdb = "tt7770002"
        val ambiguousStop = TraktScrobbleRequest(
            action = TraktScrobbleAction.STOP,
            mediaType = TraktMediaType.MOVIE,
            ids = TraktMediaIds(imdb = "tt7770002"),
            progressPercent = 94.0,
            sessionId = "s-ambiguous",
            occurredAtEpochMs = clock.get(),
        )
        val firstAttempt = client.scrobble.scrobble(ambiguousStop)
        assertTrue(firstAttempt is ScrobbleExecutionResult.QueuedOffline)
        assertEquals(1, stopPostsByImdb["tt7770002"]?.get())

        val flushAmbiguous = client.account.flushOfflineQueue()
        assertEquals(1, flushAmbiguous.skippedByGuard) // Reconciled against /sync/history -> NO 2nd POST!
        assertEquals(1, stopPostsByImdb["tt7770002"]?.get())
        assertEquals(0, db.offlineMutationDao().getPendingCount())

        // 3. HTTP 409 treated as already recorded -> not queued, deduped cleanly.
        return409ForImdb = "tt7770003"
        val conflictRes = client.scrobble.scrobble(
            ambiguousStop.copy(ids = TraktMediaIds(imdb = "tt7770003"), sessionId = "s-409"),
        )
        assertTrue(conflictRes is ScrobbleExecutionResult.Sent && conflictRes.result.alreadyRecorded)
        assertEquals(0, db.offlineMutationDao().getPendingCount())

        // 4. Stale START/PAUSE while offline must NOT be queued for later replay.
        forceOffline = true
        val startOffline = client.scrobble.scrobble(
            ambiguousStop.copy(action = TraktScrobbleAction.START, progressPercent = 5.0, sessionId = "s-start-off"),
        )
        assertTrue(startOffline is ScrobbleExecutionResult.Skipped)
        assertEquals(0, db.offlineMutationDao().getPendingCount())
    }

    @Test
    fun traktTokenRefresh_serializesConcurrentRefreshOnAuthHost() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        // Expired token (createdAt + expiresIn < now).
        credsStore.saveTraktToken(TraktToken("old_acc", "single_use_ref_1", 10L, 1_700_000_000L))

        val refreshCount = AtomicInteger(0)
        traktAuthServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/oauth/token") {
                    val n = refreshCount.incrementAndGet()
                    Thread.sleep(60)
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
                val auth = request.getHeader("authorization")
                if (auth != "Bearer fresh_acc") return MockResponse().setResponseCode(401)
                return MockResponse().setBody("""{"action":"start","progress":10.0}""")
            }
        }

        val results = (1..5).map { idx ->
            async {
                client.scrobble.scrobble(
                    TraktScrobbleRequest(
                        action = TraktScrobbleAction.START,
                        mediaType = TraktMediaType.MOVIE,
                        ids = TraktMediaIds(imdb = "tt888000$idx"),
                        progressPercent = 10.0,
                        sessionId = "s-$idx",
                        occurredAtEpochMs = clock.get(),
                    ),
                )
            }
        }.awaitAll()

        assertEquals(1, refreshCount.get())
        assertTrue(results.all { it is ScrobbleExecutionResult.Sent })
    }

    @Test
    fun traktWatchlist_handlesPaginationPartialFailureLiveStremioCheckUnmappedAndNotFound() = runTest {
        credsStore.saveStremioAuthKey("auth_live")
        credsStore.saveStremioUser(StremioUser(id = "u1", traktLinked = false))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktToken(TraktToken("acc", "ref", 7_776_000L, 1_760_000_000L))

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

        var failPage2 = false
        var page1Json = """[{"listed_at":"2026-12-08T10:00:00.000Z","type":"movie","movie":{"title":"P1","year":2025,"ids":{"imdb":"tt_p1","trakt":1}}}]"""
        var page2Json = """[{"listed_at":"2026-12-08T10:01:00.000Z","type":"movie","movie":{"title":"P2","year":2025,"ids":{"imdb":"tt_p2","trakt":2}}}]"""
        var returnNotFound = false
        var traktPostCount = 0

        traktApiServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/sync/last_activities" -> MockResponse().setBody("""{"movies":{"watchlisted_at":"2026-12-08T10:00:00.000Z"},"shows":{"watchlisted_at":"2026-12-08T10:00:00.000Z"},"lists":{"updated_at":"2026-12-08T10:00:00.000Z"}}""")
                request.method == "POST" && request.path == "/sync/watchlist" -> {
                    traktPostCount++
                    if (returnNotFound) {
                        MockResponse().setBody("""{"added":{"movies":0,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[{"ids":{"imdb":"tt_ghost"}}],"shows":[]}}""")
                    } else {
                        MockResponse().setBody("""{"added":{"movies":1,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                    }
                }
                request.method == "GET" && request.path!!.startsWith("/sync/watchlist") -> {
                    if (request.path!!.contains("page=1")) {
                        MockResponse().addHeader("X-Pagination-Page-Count", "2").setBody(page1Json)
                    } else if (failPage2) {
                        MockResponse().setResponseCode(500)
                    } else {
                        MockResponse().addHeader("X-Pagination-Page-Count", "2").setBody(page2Json)
                    }
                }
                request.path!!.startsWith("/users/me/lists") -> MockResponse().addHeader("X-Pagination-Page-Count", "1").setBody("[]")
                else -> MockResponse().setResponseCode(404)
            }
        }

        // 1. Unmapped ID never sends `{"ids":{}}` to Trakt.
        val unmappedResult = client.watchlist.toggleWatchlist(MetaPreview("kitsu:9999", "series", "Anime"), add = true)
        assertTrue(unmappedResult is WatchlistToggleResult.UnmappedForTrakt)
        assertEquals(0, traktPostCount)

        // 2. Unmatched Trakt `not_found` surfaces UnmatchedOnTrakt and rolls back local watchlist cache.
        returnNotFound = true
        val unmatchedRes = client.watchlist.toggleWatchlist(MetaPreview("tt_ghost", "movie", "Ghost"), add = true)
        assertTrue(unmatchedRes is WatchlistToggleResult.UnmatchedOnTrakt)
        assertFalse(client.watchlist.observeIsOnWatchlist("tt_ghost").first())
        returnNotFound = false

        // 3. Add mirrors for tt_p2 (on page 2) and tt_remote_watched (watched on another Stremio device before sync).
        assertEquals(WatchlistToggleResult.Synced, client.watchlist.toggleWatchlist(MetaPreview("tt_p2", "movie", "P2"), add = true))
        assertEquals(WatchlistToggleResult.Synced, client.watchlist.toggleWatchlist(MetaPreview("tt_remote_watched", "movie", "Watched Elsewhere"), add = true))

        // Another Stremio device watches tt_remote_watched (timesWatched = 1) while Trakt auto-removes it.
        stremioRemote["tt_remote_watched"] = wireLibraryItem("tt_remote_watched", "Watched Elsewhere", removed = false, mtimeMs = clock.addAndGet(50_000L), timesWatched = 1)

        // Multi-page sync: page 2 item tt_p2 is NOT falsely deleted, and tt_remote_watched is NOT deleted because live Stremio check sees timesWatched=1!
        val outcome = client.watchlist.syncWatchlistAndLists(forceRefresh = true)
        assertEquals(2, outcome.itemCount)
        assertEquals(0, outcome.stremioMirrorsRemoved)
        assertFalse(client.library.observeItem("tt_p2").first()!!.removed)
        assertFalse(stremioRemote["tt_remote_watched"]!!["removed"]!!.jsonPrimitive.content.toBoolean())

        // 4. Partial page-2 failure preserves previous 2-item Room snapshot intact.
        failPage2 = true
        val syncErr = runCatching { client.watchlist.syncWatchlistAndLists(forceRefresh = true) }.exceptionOrNull()
        assertTrue(syncErr != null)
        assertEquals(2, client.watchlist.observeWatchlist().first().size)

        // 5. Trakt disconnect clears watchlist + pending Trakt mutations.
        client.account.disconnectTrakt()
        assertEquals(0, db.offlineMutationDao().getPendingCount())
        assertTrue(client.watchlist.observeWatchlist().first().all { it.source == WatchlistSource.STREMIO_LIBRARY_FALLBACK })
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

            val pageA = client.catalogs.loadCatalogPage(refA)
            val pageB = client.catalogs.loadCatalogPage(refB)

            assertEquals(listOf("tt_a"), pageA.items.map { it.id })
            assertEquals(listOf("tt_b"), pageB.items.map { it.id })
        } finally {
            serverA.shutdown()
            serverB.shutdown()
        }
    }

    @Test
    fun fakeVelvetDataClient_supportsSeparateDevicePollTransitionsEpisodeBitfieldAndRemoteServerConfig() = runTest {
        val fake = FakeVelvetDataClient(initialTraktConnected = false)

        // Device poll transitions cleanly: Pending (still disconnected) -> Authorized (connected).
        val code = fake.account.startTraktDeviceAuth()
        assertEquals(TraktDevicePollResult.Pending, fake.account.pollTraktDeviceAuth(code.deviceCode))
        assertFalse(fake.account.observeAccountState().first().traktConnected)

        val second = fake.account.pollTraktDeviceAuth(code.deviceCode)
        assertTrue(second is TraktDevicePollResult.Authorized)
        assertTrue(fake.account.observeAccountState().first().traktConnected)

        // Remote server setter/getter works.
        val cfg = RemoteServerConfig.parse("https://server.example.invalid:11470").getOrThrow()
        fake.account.setRemoteServerConfig(cfg)
        assertEquals(cfg, fake.account.getRemoteServerConfig())
        assertTrue(fake.account.observeAccountState().first().remoteServerConfigured)

        // Per-episode watched API updates Stremio watched bitfield.
        val series = MetaPreview("tt9000101", "series", "Signal North")
        val episodes = listOf("tt9000101:1:1", "tt9000101:1:2")
        fake.library.markEpisodeWatched(series, "tt9000101:1:2", episodes, watched = true)
        val item = fake.library.observeItem("tt9000101").first()!!
        val bf = StremioWatchedBitfield.constructAndResize(item.state.watchedBitfield, episodes)
        assertFalse(bf.getVideo("tt9000101:1:1"))
        assertTrue(bf.getVideo("tt9000101:1:2"))
    }
}
