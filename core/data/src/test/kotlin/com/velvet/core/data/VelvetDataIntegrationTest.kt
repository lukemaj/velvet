package com.velvet.core.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.data.fake.FakeVelvetDataClient
import com.velvet.core.model.LibraryItemState
import com.velvet.core.model.MetaPreview
import com.velvet.core.model.StremioLibraryItem
import com.velvet.core.model.StremioUser
import com.velvet.core.model.TraktClientCredentials
import com.velvet.core.model.TraktMediaIds
import com.velvet.core.model.TraktMediaType
import com.velvet.core.model.TraktScrobbleAction
import com.velvet.core.model.TraktScrobbleRequest
import com.velvet.core.model.TraktToken
import com.velvet.core.model.WatchlistSource
import com.velvet.core.storage.data.SecureCredentialsStore
import com.velvet.core.storage.data.SoftwareAesGcmSecretCipher
import com.velvet.core.storage.data.VelvetDataDatabase
import com.velvet.core.stremio.StremioAccountClient
import com.velvet.core.stremio.StremioAddonClient
import com.velvet.core.stremio.TraktClient
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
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

@RunWith(RobolectricTestRunner::class)
class VelvetDataIntegrationTest {
    private lateinit var context: Context
    private lateinit var db: VelvetDataDatabase
    private lateinit var credsStore: SecureCredentialsStore
    private lateinit var stremioServer: MockWebServer
    private lateinit var traktServer: MockWebServer
    private lateinit var client: DefaultVelvetDataClient
    private val clock = AtomicLong(1_760_000_000_000L)
    private val json = Json { ignoreUnknownKeys = true }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = VelvetDataDatabase.createInMemory(context)
        val prefsName = "velvet_integration_${System.nanoTime()}"
        credsStore = SecureCredentialsStore(context, SoftwareAesGcmSecretCipher(), prefsName = prefsName)
        stremioServer = MockWebServer().apply { start() }
        traktServer = MockWebServer().apply { start() }
        client = DefaultVelvetDataClient(
            database = db,
            credentialsStore = credsStore,
            addonClient = StremioAddonClient(),
            accountClient = StremioAccountClient(
                apiBaseUrl = stremioServer.url("/api").toString(),
                linkApiBaseUrl = stremioServer.url("/link").toString(),
            ),
            traktClient = TraktClient(
                apiBaseUrl = traktServer.url("").toString().trimEnd('/'),
            ),
            clockMs = { clock.get() },
        )
    }

    @After
    fun tearDown() {
        db.close()
        stremioServer.shutdown()
        traktServer.shutdown()
    }

    @Test
    fun librarySync_handlesCompletionRewindDeletionTombstoneAndOfflineQueueReplay() = runTest {
        credsStore.saveStremioAuthKey("auth_live")
        credsStore.saveStremioUser(StremioUser(id = "u1", traktLinked = false))

        val remoteDatastore = LinkedHashMap<String, JsonObject>()
        var failNetwork = false

        // Seed remote with independent literal Stremio wire JSON:
        // - tt_complete: device B completed at t=1_760_000_050_000
        // - tt_rewind: device B at 3600s at t=1_760_000_010_000 (will be rewound locally to 600s at t=1_760_000_020_000)
        // - tt_delete: active remotely at t=1_760_000_005_000 (will be deleted locally offline)
        fun seedRemoteWireJson(
            id: String,
            name: String,
            removed: Boolean,
            mtimeMs: Long,
            timeOffsetMs: Long = 0L,
            durationMs: Long = 7_200_000L,
            timesWatched: Int = 0,
        ) {
            val iso = java.time.Instant.ofEpochMilli(mtimeMs).toString()
            val raw = """
                {
                  "_id": "$id",
                  "name": "$name",
                  "type": "movie",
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
            remoteDatastore[id] = json.parseToJsonElement(raw).jsonObject
        }
        seedRemoteWireJson(
            id = "tt_complete",
            name = "Completed On Other Device",
            removed = false,
            mtimeMs = 1_760_000_050_000L,
            timeOffsetMs = 0L,
            timesWatched = 1,
        )
        seedRemoteWireJson(
            id = "tt_rewind",
            name = "Rewind Test",
            removed = false,
            mtimeMs = 1_760_000_010_000L,
            timeOffsetMs = 3_600_000L,
        )
        seedRemoteWireJson(
            id = "tt_delete",
            name = "Delete Test",
            removed = false,
            mtimeMs = 1_760_000_005_000L,
        )

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (failNetwork) return MockResponse().setResponseCode(503).setBody("offline")
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/datastoreGet" -> {
                        val arr = JsonArray(remoteDatastore.values.toList())
                        MockResponse().setBody("""{"result":$arr}""")
                    }
                    "/api/datastorePut" -> {
                        val parsed = json.parseToJsonElement(body).jsonObject
                        val changes = parsed["changes"]!!.jsonArray
                        for (c in changes) {
                            val obj = c.jsonObject
                            val id = obj["_id"]!!.jsonPrimitive.content
                            remoteDatastore[id] = obj
                        }
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        // Initial sync pulls all three items.
        val firstSync = client.library.syncWithRemote()
        assertEquals(3, firstSync.syncedRemoteCount)

        // Go offline: rewind tt_rewind to 600s and delete tt_delete.
        failNetwork = true
        clock.set(1_760_000_020_000L)
        client.library.recordPlaybackProgress(
            item = MetaPreview(id = "tt_rewind", type = "movie", name = "Rewind Test"),
            positionMs = 600_000L,
            durationMs = 7_200_000L,
        )
        clock.set(1_760_000_025_000L)
        client.library.removeFromLibrary("tt_delete")

        // Verify offline mutations queued in Room.
        assertEquals(2, db.offlineMutationDao().getPendingCount())

        // Come back online, flush offline queue & sync.
        failNetwork = false
        val flush = client.account.flushOfflineQueue()
        assertEquals(2, flush.succeeded)
        assertEquals(0, db.offlineMutationDao().getPendingCount())

        val secondSync = client.library.syncWithRemote()
        assertFalse(secondSync.queuedOffline)

        // Verify:
        // 1. tt_complete stays completed and not in Continue Watching.
        val completed = client.library.observeItem("tt_complete").first()!!
        assertEquals(1, completed.state.timesWatched)
        assertFalse(completed.isInContinueWatching)

        // 2. tt_rewind kept the rewound 600s position both locally and remotely.
        val rewound = client.library.observeItem("tt_rewind").first()!!
        assertEquals(600_000L, rewound.state.timeOffsetMs)
        assertEquals(600_000L, remoteDatastore["tt_rewind"]!!["state"]!!.jsonObject["timeOffset"]!!.jsonPrimitive.content.toLong())

        // 3. tt_delete stays removed (tombstone, zero resurrection) both locally and remotely.
        val deleted = client.library.observeItem("tt_delete").first()!!
        assertTrue(deleted.removed)
        assertTrue(remoteDatastore["tt_delete"]!!["removed"]!!.jsonPrimitive.content.toBoolean())
        assertFalse(client.library.observeLibrary().first().any { it.id == "tt_delete" })
    }

    @Test
    fun traktScrobble_producesExactlyOneHistoryEntryForLinkedUnlinkedAndOfflineReplay() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktToken(TraktToken("acc", "ref", 7_776_000L, 1_760_000_000L))

        val traktHistoryWrites = AtomicInteger(0)
        var traktOffline = false
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (traktOffline) return MockResponse().setResponseCode(503)
                return when (request.path) {
                    "/scrobble/start" -> MockResponse().setBody("""{"action":"start","progress":5.0}""")
                    "/scrobble/pause" -> MockResponse().setBody("""{"action":"pause","progress":40.0}""")
                    "/scrobble/stop" -> {
                        traktHistoryWrites.incrementAndGet()
                        MockResponse().setBody("""{"action":"scrobble","progress":95.0}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val stopReq = TraktScrobbleRequest(
            action = TraktScrobbleAction.STOP,
            mediaType = TraktMediaType.MOVIE,
            ids = TraktMediaIds(imdb = "tt7770001"),
            progressPercent = 95.0,
            sessionId = "play-session-1",
            occurredAtEpochMs = clock.get(),
        )

        // Case 1: Stremio account has Trakt linked -> direct scrobble disabled by default (0 direct POSTs).
        credsStore.saveStremioUser(StremioUser(id = "u_linked", traktLinked = true))
        val linkedResult = client.scrobble.scrobble(stopReq)
        assertTrue(linkedResult is ScrobbleExecutionResult.Skipped)
        assertEquals(0, traktHistoryWrites.get())

        // Case 2: Unlinked Stremio account -> start/pause/stop offline -> replay twice -> EXACTLY 1 history entry.
        credsStore.saveStremioUser(StremioUser(id = "u_unlinked", traktLinked = false))
        client.scrobble.scrobble(stopReq.copy(action = TraktScrobbleAction.START, progressPercent = 5.0))
        client.scrobble.scrobble(stopReq.copy(action = TraktScrobbleAction.PAUSE, progressPercent = 40.0))

        traktOffline = true
        val queued = client.scrobble.scrobble(stopReq)
        assertTrue(queued is ScrobbleExecutionResult.QueuedOffline)
        assertEquals(0, traktHistoryWrites.get())

        traktOffline = false
        val flush1 = client.account.flushOfflineQueue()
        assertEquals(1, flush1.succeeded)
        assertEquals(1, traktHistoryWrites.get())

        // Replaying the same completion request a second time is skipped by CompletedScrobbleDao -> still 1!
        val duplicateReplay = client.scrobble.scrobble(stopReq)
        assertTrue(duplicateReplay is ScrobbleExecutionResult.Skipped)
        assertEquals(1, traktHistoryWrites.get())
    }

    @Test
    fun traktWatchlistAndPersonalLists_dualWriteConflictSafetyOfflineQueueAndFallback() = runTest {
        credsStore.saveStremioAuthKey("auth_live")
        credsStore.saveStremioUser(StremioUser(id = "u1", traktLinked = false))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktToken(TraktToken("acc", "ref", 7_776_000L, 1_760_000_000L))

        val stremioPutIds = mutableListOf<Pair<String, Boolean>>()
        val stremioRemote = LinkedHashMap<String, JsonObject>()
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/datastorePut" -> {
                        val changes = json.parseToJsonElement(body).jsonObject["changes"]!!.jsonArray
                        for (c in changes) {
                            val obj = c.jsonObject
                            val id = obj["_id"]!!.jsonPrimitive.content
                            val removed = obj["removed"]!!.jsonPrimitive.content.toBoolean()
                            stremioPutIds.add(id to removed)
                            stremioRemote[id] = obj
                        }
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                    "/api/datastoreGet" -> {
                        val arr = JsonArray(stremioRemote.values.toList())
                        MockResponse().setBody("""{"result":$arr}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val traktWatchlistAddCount = AtomicInteger(0)
        val traktWatchlistRemoveCount = AtomicInteger(0)
        val traktWatchlistGetCount = AtomicInteger(0)
        var traktWatchlistJson = "[]"
        var traktActivitiesWatchlistedAt = "2026-12-08T10:00:00.000Z"
        var traktOffline = false

        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (traktOffline) return MockResponse().setResponseCode(503)
                return when (request.path) {
                    "/sync/last_activities" -> MockResponse().setBody(
                        """{"movies":{"watchlisted_at":"$traktActivitiesWatchlistedAt"},"shows":{"watchlisted_at":"$traktActivitiesWatchlistedAt"},"lists":{"updated_at":"2026-12-08T10:00:00.000Z"}}""",
                    )
                    "/sync/watchlist" -> {
                        if (request.method == "POST") {
                            traktWatchlistAddCount.incrementAndGet()
                            MockResponse().setBody("""{"added":{"movies":1,"shows":0}}""")
                        } else {
                            traktWatchlistGetCount.incrementAndGet()
                            MockResponse().setBody(traktWatchlistJson)
                        }
                    }
                    "/sync/watchlist/remove" -> {
                        traktWatchlistRemoveCount.incrementAndGet()
                        MockResponse().setBody("""{"deleted":{"movies":1,"shows":0}}""")
                    }
                    "/users/me/lists" -> MockResponse().setBody(
                        """[{"name":"Sci-Fi 4K","description":"Personal list","item_count":1,"updated_at":"2026-12-08T10:00:00.000Z","ids":{"trakt":901,"slug":"sci-fi-4k"}}]""",
                    )
                    "/users/me/lists/901/items" -> MockResponse().setBody(
                        """[{"rank":1,"listed_at":"2026-12-08T10:00:00.000Z","type":"movie","movie":{"title":"Orbital","year":2025,"ids":{"imdb":"tt8001","trakt":1}}}]""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        // 1. Velvet toggle add dual-writes to Trakt Watchlist AND Stremio Library.
        val unwatchedItem = MetaPreview(id = "tt_unwatched", type = "movie", name = "Unwatched Mirror")
        val watchedItem = MetaPreview(id = "tt_watched", type = "movie", name = "Watched Item")
        client.watchlist.toggleWatchlist(unwatchedItem, add = true)
        client.watchlist.toggleWatchlist(watchedItem, add = true)

        assertEquals(2, traktWatchlistAddCount.get())
        assertTrue(stremioPutIds.contains("tt_unwatched" to false))
        assertTrue(stremioPutIds.contains("tt_watched" to false))
        assertTrue(client.watchlist.observeIsOnWatchlist("tt_unwatched").first())

        // Mark tt_watched as watched in Stremio Library so it has watch history.
        clock.addAndGet(10_000L)
        client.library.markWatched(watchedItem, watched = true)

        // 2. External Trakt sync: both tt_unwatched and tt_watched were removed externally on Trakt,
        //    while tt_ext_trakt was added externally on Trakt.
        traktWatchlistJson = """[{"listed_at":"2026-12-08T10:05:00.000Z","type":"movie","movie":{"title":"External Trakt Pick","year":2026,"ids":{"imdb":"tt_ext_trakt","trakt":77}}}]"""
        val sync1 = client.watchlist.syncWatchlistAndLists(forceRefresh = true)
        assertEquals(1, sync1.itemCount)
        assertEquals(1, sync1.personalListsCount)
        assertEquals(1, sync1.stremioMirrorsRemoved) // ONLY tt_unwatched removed; tt_watched history preserved!

        // Watchlist now matches Trakt authoritatively.
        val watchlistNow = client.watchlist.observeWatchlist().first()
        assertEquals(listOf("tt_ext_trakt"), watchlistNow.map { it.id })
        // Stremio unwatched mirror removed, watched item history preserved!
        assertTrue(client.library.observeItem("tt_unwatched").first()!!.removed)
        assertFalse(client.library.observeItem("tt_watched").first()!!.removed)
        assertEquals(1, client.library.observeItem("tt_watched").first()!!.state.timesWatched)

        // 3. Second sync with identical /sync/last_activities skips redundant GET /sync/watchlist.
        val getCountBefore = traktWatchlistGetCount.get()
        val sync2 = client.watchlist.syncWatchlistAndLists(forceRefresh = false)
        assertTrue(sync2.skippedUnchangedByLastActivities)
        assertEquals(getCountBefore, traktWatchlistGetCount.get())

        // 4. Personal list toggle enabledOnHome persists across forced sync.
        client.watchlist.setPersonalListEnabledOnHome("901", true)
        traktActivitiesWatchlistedAt = "2026-12-08T11:00:00.000Z"
        client.watchlist.syncWatchlistAndLists(forceRefresh = true)
        val homeLists = client.watchlist.observeHomePersonalLists().first()
        assertEquals(1, homeLists.size)
        assertEquals("901", homeLists.single().id)
        val listItems = client.watchlist.observePersonalListItems("901").first()
        assertEquals(listOf("tt8001"), listItems.map { it.id })

        // 5. External Stremio Library add/watch syncs via LWW WITHOUT importing/resurrecting onto Trakt Watchlist.
        val addCountBeforeStremioSync = traktWatchlistAddCount.get()
        val stremioOnlyIso = java.time.Instant.ofEpochMilli(clock.addAndGet(20_000L)).toString()
        stremioRemote["tt_stremio_only"] = json.parseToJsonElement(
            """
            {
              "_id": "tt_stremio_only",
              "name": "Watched In Stremio",
              "type": "movie",
              "removed": false,
              "temp": false,
              "_mtime": "$stremioOnlyIso",
              "state": { "timesWatched": 2, "flaggedWatched": 1, "timeOffset": 0, "duration": 5000000 }
            }
            """.trimIndent(),
        ).jsonObject
        client.library.syncWithRemote()
        assertEquals(addCountBeforeStremioSync, traktWatchlistAddCount.get())
        assertFalse(client.watchlist.observeIsOnWatchlist("tt_stremio_only").first())

        // 6. Offline watchlist toggle queues and replays cleanly on reconnect.
        traktOffline = true
        client.watchlist.toggleWatchlist(MetaPreview("tt_offline_wl", "movie", "Offline WL"), add = true)
        assertTrue(db.offlineMutationDao().getPendingCount() >= 1)
        traktOffline = false
        val flush = client.account.flushOfflineQueue()
        assertTrue(flush.succeeded >= 1)
        assertEquals(addCountBeforeStremioSync + 1, traktWatchlistAddCount.get())

        // 7. Disconnecting Trakt falls back to Stremio Library for Watchlist.
        client.account.disconnectTrakt()
        val fallbackList = client.watchlist.observeWatchlist().first()
        assertTrue(fallbackList.all { it.source == WatchlistSource.STREMIO_LIBRARY_FALLBACK })
        assertTrue(fallbackList.any { it.id == "tt_stremio_only" })
    }

    @Test
    fun fakeVelvetDataClient_supportsAllMilestone3Interfaces() = runTest {
        val fake = FakeVelvetDataClient()
        val homeCatalogs = fake.catalogs.observeHomeCatalogs().first()
        assertTrue(homeCatalogs.isNotEmpty())

        val page = fake.catalogs.loadCatalogPage(homeCatalogs.first())
        assertTrue(page.items.isNotEmpty())

        val meta = fake.meta.getMeta("movie", page.items.first().id)
        assertTrue(meta != null && meta.cast.isNotEmpty())

        val streams = fake.streams.getStreams("movie", meta!!.id)
        assertTrue(streams.items.isNotEmpty())

        val subs = fake.subtitles.getSubtitles("movie", meta.id)
        assertTrue(subs.items.isNotEmpty())

        val cw = fake.library.observeContinueWatching().first()
        assertTrue(cw.isNotEmpty())

        fake.watchlist.toggleWatchlist(meta.toPreview(), add = true)
        assertTrue(fake.watchlist.observeIsOnWatchlist(meta.id).first())

        val search = fake.search.search("Orbital")
        assertEquals(1, search.items.size)

        val account = fake.account.observeAccountState().first()
        assertTrue(account.stremioSignedIn && account.traktConnected)
    }
}
