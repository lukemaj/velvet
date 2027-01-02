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
import com.velvet.core.model.ManifestCatalogExtra
import com.velvet.core.model.ManifestResource
import com.velvet.core.model.MetaItem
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
import com.velvet.core.model.TraktWatchlistMutation
import com.velvet.core.model.VideoEpisode
import com.velvet.core.model.WatchlistItem
import com.velvet.core.model.WatchlistKey
import com.velvet.core.model.WatchlistSource
import com.velvet.core.storage.data.InstalledAddonEntity
import com.velvet.core.storage.data.LibraryItemEntity
import com.velvet.core.storage.data.MetaCacheEntity
import com.velvet.core.storage.data.OfflineMutationEntity
import com.velvet.core.storage.data.OfflineMutationTypes
import com.velvet.core.storage.data.SecretCipher
import com.velvet.core.storage.data.SecureCredentialsStore
import com.velvet.core.storage.data.SyncMetadataEntity
import com.velvet.core.storage.data.VelvetDataDatabase
import com.velvet.core.storage.data.WatchlistItemEntity
import com.velvet.core.stremio.StremioAccountClient
import com.velvet.core.stremio.StremioAccountException
import com.velvet.core.stremio.StremioAddonClient
import com.velvet.core.stremio.TraktApiException
import com.velvet.core.stremio.TraktClient
import com.velvet.core.stremio.TraktDevicePollResult
import com.velvet.core.stremio.TraktRequestSession
import com.velvet.core.stremio.TraktSessionContext
import com.velvet.core.stremio.TraktSessionInterceptor
import com.velvet.core.stremio.TraktSessionInvalidatedException
import java.security.SecureRandom
import java.time.Instant
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
    val failDecrypt = AtomicBoolean(false)
    @Volatile var onDecrypt: ((String) -> Unit)? = null

    override fun encrypt(plaintext: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val enc = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(byteArrayOf(iv.size.toByte()) + iv + enc, Base64.NO_WRAP)
    }

    override fun decrypt(ciphertext: String): String? {
        if (failDecrypt.get()) return null
        val plain = runCatching {
            val all = Base64.decode(ciphertext, Base64.NO_WRAP)
            val ivLen = all[0].toInt() and 0xFF
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, all.copyOfRange(1, 1 + ivLen)))
            String(cipher.doFinal(all.copyOfRange(1 + ivLen, all.size)), Charsets.UTF_8)
        }.getOrNull() ?: return null
        onDecrypt?.invoke(plain)
        return plain
    }
}

/**
 * Test-side player shim: maps the pre-handle call shape used by the older scenarios onto
 * [PlaySessionHandle]s the way a player drives them (one handle per play of one video). It opens a
 * new handle on `isNewPlaySession`, on a video switch, when none is open, and after a committed
 * finish; otherwise it reuses the open handle. Handle-specific and cross-account behavior is
 * tested with explicit handles instead.
 */
private class ShimPlay(val handle: PlaySessionHandle, var finished: Boolean = false)

private val shimPlays = Collections.synchronizedMap(mutableMapOf<Pair<LibraryRepository, String>, ShimPlay>())

private suspend fun LibraryRepository.shimHandle(
    item: MetaPreview,
    videoId: String?,
    isNewPlaySession: Boolean,
): PlaySessionHandle {
    val key = this to item.id
    val current = shimPlays[key]
    val needNew = isNewPlaySession ||
        current == null ||
        current.finished ||
        (videoId != null && current.handle.videoId != videoId)
    if (!needNew) return current!!.handle
    // D-4: a play names its video; the older scenarios omit it only for movies.
    val handle = openPlaySession(item = item, videoId = videoId ?: item.id, isNewPlay = isNewPlaySession)
    shimPlays[key] = ShimPlay(handle)
    return handle
}

private suspend fun LibraryRepository.recordPlaybackProgress(
    item: MetaPreview,
    positionMs: Long,
    durationMs: Long,
    videoId: String? = null,
    isSeek: Boolean = false,
    isNewPlaySession: Boolean = false,
): LibraryWriteResult = recordPlaybackProgress(
    handle = shimHandle(item, videoId, isNewPlaySession),
    positionMs = positionMs,
    durationMs = durationMs,
    isSeek = isSeek,
)

private suspend fun LibraryRepository.finishPlaybackSession(
    item: MetaPreview,
    positionMs: Long,
    durationMs: Long,
    videoId: String? = null,
): LibraryWriteResult {
    val current = shimPlays[this to item.id]
    val handle = if (current == null || (videoId != null && current.handle.videoId != videoId)) {
        shimHandle(item, videoId, isNewPlaySession = false)
    } else {
        current.handle
    }
    val result = finishPlaybackSession(handle = handle, positionMs = positionMs, durationMs = durationMs)
    if (result is LibraryWriteResult.Saved || result is LibraryWriteResult.SavedWithoutEpisodeBitfield) {
        shimPlays[this to item.id]?.takeIf { it.handle === handle }?.finished = true
    }
    return result
}

/**
 * [android.content.SharedPreferences] modeling Android's `commit()`: an edit reaches memory first,
 * then disk; while [failDiskWrites] is set the disk write fails and `commit()` returns `false`.
 * [restart] reloads memory from disk, which is what the next process start reads.
 */
private class DiskBackedTestPrefs : android.content.SharedPreferences {
    private val memory = LinkedHashMap<String, Any?>()
    private val disk = LinkedHashMap<String, Any?>()
    val failDiskWrites = AtomicBoolean(false)
    @Volatile var onAfterMemoryCommit: ((Set<String>) -> Unit)? = null

    @Synchronized fun restart() {
        memory.clear()
        memory.putAll(disk)
    }

    @Synchronized override fun getAll(): MutableMap<String, *> = LinkedHashMap(memory)
    @Synchronized override fun getString(key: String?, defValue: String?): String? = memory[key] as? String ?: defValue
    @Suppress("UNCHECKED_CAST")
    @Synchronized override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
        memory[key] as? MutableSet<String> ?: defValues
    @Synchronized override fun getInt(key: String?, defValue: Int): Int = memory[key] as? Int ?: defValue
    @Synchronized override fun getLong(key: String?, defValue: Long): Long = memory[key] as? Long ?: defValue
    @Synchronized override fun getFloat(key: String?, defValue: Float): Float = memory[key] as? Float ?: defValue
    @Synchronized override fun getBoolean(key: String?, defValue: Boolean): Boolean = memory[key] as? Boolean ?: defValue
    @Synchronized override fun contains(key: String?): Boolean = memory.containsKey(key)
    override fun registerOnSharedPreferenceChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

    override fun edit(): android.content.SharedPreferences.Editor = object : android.content.SharedPreferences.Editor {
        private val puts = LinkedHashMap<String, Any?>()
        private val removes = LinkedHashSet<String>()
        private var clearAll = false
        private fun put(key: String?, value: Any?) = apply { puts[key!!] = value; removes.remove(key) }
        override fun putString(key: String?, value: String?) = put(key, value)
        override fun putStringSet(key: String?, values: MutableSet<String>?) = put(key, values)
        override fun putInt(key: String?, value: Int) = put(key, value)
        override fun putLong(key: String?, value: Long) = put(key, value)
        override fun putFloat(key: String?, value: Float) = put(key, value)
        override fun putBoolean(key: String?, value: Boolean) = put(key, value)
        override fun remove(key: String?) = apply { removes.add(key!!); puts.remove(key) }
        override fun clear() = apply { clearAll = true }
        override fun commit(): Boolean {
            val removedKeys = synchronized(this@DiskBackedTestPrefs) {
                fun applyTo(target: MutableMap<String, Any?>) {
                    if (clearAll) target.clear()
                    removes.forEach { target.remove(it) }
                    puts.forEach { (k, v) -> if (v == null) target.remove(k) else target[k] = v }
                }
                applyTo(memory)
                removes.toSet()
            }
            onAfterMemoryCommit?.invoke(removedKeys)
            return synchronized(this@DiskBackedTestPrefs) {
                if (failDiskWrites.get()) return@synchronized false
                if (clearAll) disk.clear()
                removes.forEach { disk.remove(it) }
                puts.forEach { (k, v) -> if (v == null) disk.remove(k) else disk[k] = v }
                true
            }
        }
        override fun apply() {
            commit()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
class VelvetDataIntegrationTest {

    private lateinit var context: Context
    private lateinit var db: VelvetDataDatabase
    private lateinit var cipher: IntegrationTestCipher
    private lateinit var credsStore: SecureCredentialsStore
    private lateinit var stremioServer: MockWebServer
    private lateinit var traktServer: MockWebServer
    private lateinit var client: DefaultVelvetDataClient
    private val clock = AtomicLong(1_760_000_000_000L)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Before
    fun setUp() {
        shimPlays.clear()
        context = ApplicationProvider.getApplicationContext()
        db = VelvetDataDatabase.createInMemory(context)
        cipher = IntegrationTestCipher()
        val prefsName = "velvet_integration_creds_${System.nanoTime()}"
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit().clear().commit()
        credsStore = SecureCredentialsStore(context, cipher = cipher, prefsName = prefsName)
        stremioServer = MockWebServer().apply { start() }
        traktServer = MockWebServer().apply { start() }
        client = createClient()
    }

    private fun createClient() = DefaultVelvetDataClient.createForTesting(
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

    @After
    fun tearDown() {
        client.closeActor()
        DefaultVelvetDataClient.clearInstancesForTesting()
        db.close()
        stremioServer.shutdown()
        traktServer.shutdown()
    }

    // --- Singleton owner, private constructor, TTL documentation, OkHttp callTimeout, closeActor ---

    @Test
    fun createSingleton_returnsSameInstanceIgnoresLaterTtlsHasNoPublicConstructorAndSetsCallTimeouts(): Unit = runBlocking {
        DefaultVelvetDataClient.clearInstancesForTesting()
        val first = DefaultVelvetDataClient.create(context, catalogCacheTtlMs = 60_000L, metaCacheTtlMs = 120_000L)
        val second = DefaultVelvetDataClient.create(context, catalogCacheTtlMs = 999_000L, metaCacheTtlMs = 888_000L)
        assertSame(first, second)
        assertEquals(60_000L, second.catalogCacheTtlMs)
        assertEquals(120_000L, second.metaCacheTtlMs)
        assertTrue(DefaultVelvetDataClient::class.java.constructors.none { !it.isSynthetic })
        assertTrue(StremioAccountClient.defaultHttpClient().callTimeoutMillis > 0)
        assertTrue(TraktClient.defaultHttpClient().callTimeoutMillis > 0)
        assertTrue(StremioAddonClient.defaultHttpClient().callTimeoutMillis > 0)

        // closeActor() in flight completes queued callers with CancellationException rather than hanging.
        credsStore.saveRemoteServerConfig(RemoteServerConfig.parse("http://198.51.100.10:11470").getOrThrow())
        val inActorEntered = CountDownLatch(1)
        val releaseActor = CountDownLatch(1)
        val armed = AtomicBoolean(true)
        cipher.onDecrypt = { plain ->
            if (plain.contains("198.51.100.10") && armed.compareAndSet(true, false)) {
                inActorEntered.countDown()
                releaseActor.await(5, TimeUnit.SECONDS)
            }
        }
        val holder = launch(Dispatchers.IO) { runCatching { client.account.getRemoteServerConfig() } }
        assertTrue(inActorEntered.await(5, TimeUnit.SECONDS))
        val queuedCaller = async(Dispatchers.IO) {
            runCatching { client.account.getRemoteServerConfig() }
        }
        Thread.sleep(60)
        client.closeActor()
        releaseActor.countDown()
        holder.join()
        cipher.onDecrypt = null
        val queuedRes = withTimeout(5_000L) { queuedCaller.await() }
        assertTrue("Queued caller during in-flight closeActor must fail with CancellationException", queuedRes.exceptionOrNull() is CancellationException)
        val postCloseRes = withTimeout(5_000L) { runCatching { client.account.getRemoteServerConfig() } }
        assertTrue("Post-close caller must fail with CancellationException", postCloseRes.exceptionOrNull() is CancellationException)
    }

    // --- Round 5 Coordinator Decision: Table-driven online-only Stremio library writes & offline failure ---

    @Test
    fun onlineLibraryOperations_tableDrivenPreserveExistingRemoteBitfieldTimesWatchedAndBookmark() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val episodes = listOf("tt_tbl:1:1", "tt_tbl:1:2", "tt_tbl:1:3")
        val initialBf = StremioWatchedBitfield.constructEmpty(episodes).apply {
            setVideo("tt_tbl:1:1", true)
        }.serialize()!!
        // Seed authoritative full series metadata for tt_tbl_ep so Blocker #3 complete-order check passes!
        db.metaCacheDao().upsert(
            MetaCacheEntity(
                cacheKey = "series|tt_tbl_ep",
                type = "series",
                id = "tt_tbl_ep",
                metaJson = json.encodeToString(
                    MetaItem.serializer(),
                    MetaItem(
                        id = "tt_tbl_ep",
                        type = "series",
                        name = "Remote Title",
                        videos = listOf(
                            VideoEpisode("tt_tbl:1:1", season = 1, episode = 1),
                            VideoEpisode("tt_tbl:1:2", season = 1, episode = 2),
                            VideoEpisode("tt_tbl:1:3", season = 1, episode = 3),
                        ),
                    ),
                ),
                fetchedAtMs = clock.get(),
            ),
        )

        val remoteStore = Collections.synchronizedMap(mutableMapOf<String, String>())
        val lastPutBodies = CopyOnWriteArrayList<String>()

        fun seedRemoteRow(id: String, type: String = "series", removed: Boolean = false, timesWatched: Int = 3, watchedBf: String? = initialBf) {
            val bfJson = if (watchedBf != null) "\"$watchedBf\"" else "null"
            remoteStore[id] = """{"_id":"$id","name":"Remote Title","type":"$type","removed":$removed,"temp":false,"_ctime":"2025-01-01T00:00:00.000Z","_mtime":"2026-01-01T00:00:00.000Z","state":{"timesWatched":$timesWatched,"flaggedWatched":0,"timeOffset":0,"duration":100000,"overallTimeWatched":300000,"watched":$bfJson},"behaviorHints":{"featuredVideoId":"tt_tbl:1:1"}}"""
        }

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/datastoreGet" -> {
                        val matched = synchronized(remoteStore) { remoteStore.entries.filter { (k, _) -> body.contains("\"$k\"") }.map { it.value } }
                        MockResponse().setBody("""{"result":[${matched.joinToString(",")}]}""")
                    }
                    "/api/datastorePut" -> {
                        lastPutBodies.add(body)
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        data class OperationCase(
            val id: String,
            val type: String,
            val action: suspend () -> LibraryWriteResult,
            val verify: (StremioLibraryItem, String) -> Unit,
        )

        val cases = listOf(
            OperationCase(
                id = "tt_tbl_prog",
                type = "series",
                action = {
                    client.library.recordPlaybackProgress(
                        MetaPreview("tt_tbl_prog", "series", "Remote Title"),
                        positionMs = 42_000L,
                        durationMs = 100_000L,
                        videoId = "tt_tbl:1:2",
                        isNewPlaySession = true,
                    )
                },
                verify = { saved, putBody ->
                    assertFalse("Progress must preserve remote bookmark removed=false", saved.removed)
                    assertEquals(3, saved.state.timesWatched)
                    assertEquals(42_000L, saved.state.timeOffsetMs)
                    assertEquals(initialBf, saved.state.watchedBitfield)
                    assertTrue(saved.rawWireJson.orEmpty().contains("featuredVideoId"))
                    // S-A: Assert outgoing PUT payload directly!
                    assertTrue(putBody.contains("\"removed\":false"))
                    assertTrue(putBody.contains("\"timesWatched\":3"))
                    assertTrue(putBody.contains("\"timeOffset\":42000"))
                    assertTrue(putBody.contains(initialBf))
                    assertTrue(putBody.contains("featuredVideoId"))
                },
            ),
            OperationCase(
                id = "tt_tbl_watch",
                type = "movie",
                action = { client.library.markWatched(MetaPreview("tt_tbl_watch", "movie", "Remote Title"), watched = true) },
                verify = { saved, putBody ->
                    assertFalse(saved.removed)
                    assertEquals(4, saved.state.timesWatched)
                    assertEquals(1, saved.state.flaggedWatched)
                    assertEquals(0L, saved.state.timeOffsetMs)
                    assertTrue(putBody.contains("\"removed\":false"))
                    assertTrue(putBody.contains("\"timesWatched\":4"))
                    assertTrue(putBody.contains("\"flaggedWatched\":1"))
                    assertTrue(putBody.contains("\"timeOffset\":0"))
                },
            ),
            OperationCase(
                id = "tt_tbl_unwatch",
                type = "movie",
                action = { client.library.markWatched(MetaPreview("tt_tbl_unwatch", "movie", "Remote Title"), watched = false) },
                verify = { saved, putBody ->
                    assertFalse(saved.removed)
                    assertEquals(0, saved.state.timesWatched)
                    assertEquals(0, saved.state.flaggedWatched)
                    assertTrue(putBody.contains("\"removed\":false"))
                    assertTrue(putBody.contains("\"timesWatched\":0"))
                    assertTrue(putBody.contains("\"flaggedWatched\":0"))
                },
            ),
            OperationCase(
                id = "tt_tbl_ep",
                type = "series",
                action = {
                    client.library.markEpisodeWatched(
                        item = MetaPreview("tt_tbl_ep", "series", "Remote Title"),
                        videoId = "tt_tbl:1:2",
                        orderedVideoIds = episodes,
                        watched = true,
                    )
                },
                verify = { saved, putBody ->
                    assertFalse(saved.removed)
                    assertEquals(4, saved.state.timesWatched)
                    val bf = StremioWatchedBitfield.constructAndResize(saved.state.watchedBitfield, episodes)
                    assertTrue("Existing episode 1 bit must be preserved", bf.getVideo("tt_tbl:1:1"))
                    assertTrue("New episode 2 bit must be merged", bf.getVideo("tt_tbl:1:2"))
                    assertFalse(bf.getVideo("tt_tbl:1:3"))
                    assertTrue(putBody.contains("\"removed\":false"))
                    assertTrue(putBody.contains("\"timesWatched\":4"))
                    assertTrue(putBody.contains(saved.state.watchedBitfield!!))
                },
            ),
            OperationCase(
                id = "tt_tbl_remove",
                type = "movie",
                action = { client.library.removeFromLibrary("movie", "tt_tbl_remove") },
                verify = { saved, putBody ->
                    assertTrue(saved.removed)
                    assertFalse(saved.temp)
                    assertEquals(3, saved.state.timesWatched)
                    assertTrue(putBody.contains("\"removed\":true"))
                    assertTrue(putBody.contains("\"temp\":false"))
                    assertTrue(putBody.contains("\"timesWatched\":3"))
                },
            ),
        )

        for (tc in cases) {
            seedRemoteRow(tc.id, type = tc.type, watchedBf = if (tc.type == "series") initialBf else null)
            val beforePuts = lastPutBodies.size
            val result = tc.action()
            assertEquals("Expected Saved for ${tc.id}", LibraryWriteResult.Saved, result)
            assertEquals("Expected 1 outgoing PUT for ${tc.id}", beforePuts + 1, lastPutBodies.size)
            val stored = client.library.observeItem(tc.id).first()!!
            tc.verify(stored, lastPutBodies.last())
        }

        // S-A on CACHE HIT: cached Room says removed=false, while another device removed the title remotely (removed=true).
        // Progress write MUST fetch remote first even on cache hit and NOT resurrect removed=false!
        val staleLocal = StremioLibraryItem(
            id = "tt_cache_hit_rem",
            name = "Stale Cached",
            type = "movie",
            removed = false,
            temp = false,
            mtimeEpochMs = clock.get() - 10_000L,
            state = LibraryItemState(timesWatched = 1, timeOffsetMs = 5_000L, durationMs = 100_000L),
        )
        db.libraryItemDao().upsert(
            LibraryItemEntity(
                id = staleLocal.id, type = staleLocal.type, name = staleLocal.name, poster = null,
                removed = false, temp = false, mtimeEpochMs = staleLocal.mtimeEpochMs, lastWatchedEpochMs = null,
                timeOffsetMs = 5_000L, durationMs = 100_000L, timesWatched = 1, velvetAddedMirror = false,
                itemJson = json.encodeToString(StremioLibraryItem.serializer(), staleLocal),
            ),
        )
        seedRemoteRow("tt_cache_hit_rem", type = "movie", removed = true, timesWatched = 5, watchedBf = null)
        val beforeCacheHitPuts = lastPutBodies.size
        assertEquals(
            LibraryWriteResult.Saved,
            client.library.recordPlaybackProgress(MetaPreview("tt_cache_hit_rem", "movie", "Stale Cached"), 25_000L, 100_000L, isSeek = true),
        )
        assertEquals(beforeCacheHitPuts + 1, lastPutBodies.size)
        val cacheHitPut = lastPutBodies.last()
        assertTrue("Cache-hit progress must preserve remote removed=true (no resurrection)", cacheHitPut.contains("\"removed\":true"))
        assertTrue("Cache-hit progress must preserve remote timesWatched=5", cacheHitPut.contains("\"timesWatched\":5"))
        assertTrue(client.library.observeItem("tt_cache_hit_rem").first()!!.removed)

        // Also test bookmark toggle preserving remote state (timesWatched + bitfield).
        seedRemoteRow("tt_tbl_bm", type = "series", removed = true, timesWatched = 3, watchedBf = initialBf)
        assertEquals(
            WatchlistToggleResult.Synced,
            client.watchlist.toggleWatchlist(MetaPreview("tt_tbl_bm", "series", "Remote Title"), add = true),
        )
        val bmPut = lastPutBodies.last()
        assertTrue(bmPut.contains("\"removed\":false"))
        assertTrue(bmPut.contains("\"timesWatched\":3"))
        assertTrue(bmPut.contains(initialBf))
        val bmSaved = client.library.observeItem("tt_tbl_bm").first()!!
        assertFalse(bmSaved.removed)
        assertEquals(3, bmSaved.state.timesWatched)
        assertEquals(initialBf, bmSaved.state.watchedBitfield)
        assertEquals(0, db.offlineMutationDao().getPendingCount())
    }

    @Test
    fun onlineOnlyLibraryWrites_offlineReturnsOfflineWithoutMutatingLocalState() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setResponseCode(503)
        }

        // Seed one cached item so we test BOTH cache miss (datastoreGet 503) AND cache hit (datastorePut 503).
        val cachedSeed = StremioLibraryItem(
            id = "tt_cached_off",
            name = "Cached Offline",
            type = "movie",
            removed = false,
            temp = false,
            mtimeEpochMs = clock.get(),
            state = LibraryItemState(timesWatched = 2, timeOffsetMs = 15_000L, durationMs = 100_000L),
        )
        db.libraryItemDao().upsert(
            LibraryItemEntity(
                id = cachedSeed.id,
                type = cachedSeed.type,
                name = cachedSeed.name,
                poster = null,
                removed = false,
                temp = false,
                mtimeEpochMs = cachedSeed.mtimeEpochMs,
                lastWatchedEpochMs = null,
                timeOffsetMs = 15_000L,
                durationMs = 100_000L,
                timesWatched = 2,
                velvetAddedMirror = false,
                itemJson = json.encodeToString(StremioLibraryItem.serializer(), cachedSeed),
            ),
        )

        // Cache miss -> Offline, Room stays empty!
        assertEquals(
            LibraryWriteResult.Offline,
            client.library.recordPlaybackProgress(MetaPreview("tt_miss_off", "movie", "Miss"), 20_000L, 100_000L, isNewPlaySession = true),
        )
        assertNull(client.library.observeItem("tt_miss_off").first())

        // Cache hit operations -> ALL return Offline and leave cachedSeed completely unchanged!
        val cachedPreview = MetaPreview("tt_cached_off", "movie", "Cached Offline")
        assertEquals(LibraryWriteResult.Offline, client.library.recordPlaybackProgress(cachedPreview, 50_000L, 100_000L, isSeek = true))
        assertEquals(LibraryWriteResult.Offline, client.library.finishPlaybackSession(cachedPreview, 50_000L, 100_000L))
        assertEquals(LibraryWriteResult.Offline, client.library.markWatched(cachedPreview, watched = false))
        assertEquals(LibraryWriteResult.Offline, client.library.removeFromLibrary(cachedPreview.type, cachedPreview.id))
        assertEquals(
            LibraryWriteResult.Offline,
            client.library.markEpisodeWatched(
                MetaPreview("tt_cached_off", "series", "Cached Offline"),
                videoId = "tt_cached_off:1:1",
                orderedVideoIds = listOf("tt_cached_off:1:1"),
                watched = true,
            ),
        )

        val unchanged = client.library.observeItem(cachedPreview.id).first()!!
        assertFalse(unchanged.removed)
        assertEquals(2, unchanged.state.timesWatched)
        assertEquals(15_000L, unchanged.state.timeOffsetMs)
        assertEquals(0, db.offlineMutationDao().getPendingCount())
    }

    // --- Round 5 Fix #1: Strict Trakt 409 exact watched_at + ambiguity + replay + two-candidate fallback ---

    @Test
    fun traktScrobble409ExactMatchAmbiguityReplayAndTwoCandidateCloserConsumedFallback() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val t0 = clock.get()
        val mode = AtomicInteger(0) // 1=off-by-5s 409, 2=ambiguous-2-entries 409, 3=owned-by-play1 409, 4=two-candidate fallback
        val stopPosts = AtomicInteger(0)

        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/scrobble/stop" -> {
                    stopPosts.incrementAndGet()
                    when (mode.get()) {
                        1, 2, 3 -> MockResponse()
                            .setResponseCode(409)
                            .setBody("""{"watched_at":"${Instant.ofEpochMilli(t0)}","expires_at":"${Instant.ofEpochMilli(t0 + 3_600_000L)}"}""")
                        4 -> MockResponse().setResponseCode(502)
                        else -> MockResponse().setBody("""{"id":9101,"action":"scrobble","progress":95.0}""")
                    }
                }
                request.path?.startsWith("/sync/history") == true -> {
                    val body = when (mode.get()) {
                        // Case 1: entry is 5 seconds off conflict's watched_at -> must NOT claim!
                        1 -> """[{"id":9201,"watched_at":"${Instant.ofEpochMilli(t0 + 5_000L)}","type":"movie","movie":{"ids":{"imdb":"tt7100001"}}}]"""
                        // Case 2: TWO entries at exact same watched_at (ambiguous!) -> must NOT claim!
                        2 -> """[
                            {"id":9202,"watched_at":"${Instant.ofEpochMilli(t0)}","type":"movie","movie":{"ids":{"imdb":"tt7100002"}}},
                            {"id":9203,"watched_at":"${Instant.ofEpochMilli(t0)}","type":"movie","movie":{"ids":{"imdb":"tt7100002"}}}
                        ]"""
                        // Case 3: exact match id=9101 ALREADY owned by Play 1 -> must stay pending on BOTH direct & replay!
                        3 -> """[{"id":9101,"watched_at":"${Instant.ofEpochMilli(t0)}","type":"movie","movie":{"ids":{"imdb":"tt7100003"}}}]"""
                        // Case 4 (Claude S2): TWO candidates in window: closer id=9301 (+5s, ALREADY consumed) and farther id=9302 (+20s, unconsumed)!
                        4 -> """[
                            {"id":9301,"watched_at":"${Instant.ofEpochMilli(t0 + 5_000L)}","type":"movie","movie":{"ids":{"imdb":"tt7100004"}}},
                            {"id":9302,"watched_at":"${Instant.ofEpochMilli(t0 + 20_000L)}","type":"movie","movie":{"ids":{"imdb":"tt7100004"}}}
                        ]"""
                        else -> "[]"
                    }
                    MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody(body)
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        // Case 1: 409 watched_at does NOT match entry's watched_at exactly -> stays pending on direct AND replay!
        mode.set(1)
        stopPosts.set(0)
        val req1 = TraktScrobbleRequest(TraktScrobbleAction.STOP, TraktMediaType.MOVIE, TraktMediaIds(imdb = "tt7100001"), progressPercent = 95.0, sessionId = "s-off", occurredAtEpochMs = t0)
        assertTrue(client.scrobble.scrobble(req1) is ScrobbleExecutionResult.QueuedOffline)
        assertEquals(1, db.offlineMutationDao().getPendingCount())
        val replayOff = client.account.flushOfflineQueue()
        assertEquals(0, replayOff.succeeded)
        assertEquals(1, replayOff.failed)
        assertEquals("Off-by-5s 409 replay must NOT re-POST or claim 9201", 1, stopPosts.get())
        assertFalse(db.consumedTraktHistoryDao().exists("trakt:alice:9201"))
        assertEquals(1, db.offlineMutationDao().getPendingCount())
        db.offlineMutationDao().deleteAll()

        // Case 2 (Round 6 Fix #4): 409 has 2 ambiguous entries tied at exact watched_at -> stays pending on direct AND replay!
        mode.set(2)
        stopPosts.set(0)
        val req2 = req1.copy(ids = TraktMediaIds(imdb = "tt7100002"), sessionId = "s-ambig")
        assertTrue(client.scrobble.scrobble(req2) is ScrobbleExecutionResult.QueuedOffline)
        assertEquals(1, db.offlineMutationDao().getPendingCount())
        val replayTie = client.account.flushOfflineQueue()
        assertEquals("Ambiguous 409 tie must NOT claim on replay", 0, replayTie.succeeded)
        assertEquals(1, replayTie.failed)
        assertEquals("Ambiguous 409 tie must NOT re-POST on replay", 1, stopPosts.get())
        assertFalse(db.consumedTraktHistoryDao().exists("trakt:alice:9202"))
        assertFalse(db.consumedTraktHistoryDao().exists("trakt:alice:9203"))
        assertEquals(1, db.offlineMutationDao().getPendingCount())
        db.offlineMutationDao().deleteAll()

        // Case 3: Play 1 succeeds & owns 9101; Play 2 gets 409 for 9101 -> stays pending on direct AND on replay!
        mode.set(0)
        val play1 = req1.copy(ids = TraktMediaIds(imdb = "tt7100003"), sessionId = "s-owner-1")
        assertTrue(client.scrobble.scrobble(play1) is ScrobbleExecutionResult.Sent)
        assertTrue(db.consumedTraktHistoryDao().exists("trakt:alice:9101"))

        mode.set(3)
        val play2 = play1.copy(sessionId = "s-owner-2", occurredAtEpochMs = t0 + 60_000L)
        assertTrue(client.scrobble.scrobble(play2) is ScrobbleExecutionResult.QueuedOffline)
        // Replay ALSO keeps play2 pending!
        val replay409 = client.account.flushOfflineQueue()
        assertEquals(0, replay409.succeeded)
        assertEquals(1, replay409.failed)
        assertEquals(1, db.offlineMutationDao().getPendingCount())
        db.offlineMutationDao().deleteAll()

        // Case 4 (Claude S2): Two candidates in window where closer entry (9301, +5s) is already consumed ->
        // reconciliation MUST fall back to farther unconsumed candidate (9302, +20s) WITHOUT re-POSTing!
        mode.set(4)
        stopPosts.set(0)
        db.consumedTraktHistoryDao().insert(
            com.velvet.core.storage.data.ConsumedTraktHistoryEntity("trakt:alice:9301", "trakt:alice", "earlier-play", t0),
        )
        val twoCandReq = req1.copy(ids = TraktMediaIds(imdb = "tt7100004"), sessionId = "s-two-cand")
        assertTrue(client.scrobble.scrobble(twoCandReq) is ScrobbleExecutionResult.QueuedOffline)
        assertEquals(1, stopPosts.get())

        val flushTwoCand = client.account.flushOfflineQueue()
        assertEquals(1, flushTwoCand.succeeded)
        assertEquals("Must claim fallback candidate 9302 without re-POSTing", 1, stopPosts.get())
        assertTrue(db.consumedTraktHistoryDao().exists("trakt:alice:9302"))
        assertEquals(0, db.offlineMutationDao().getPendingCount())
    }

    // --- Round 6 Fix #1: Three-state unreadable credentials preserve queues, refuse writes, withhold data, and reconcile mismatched owners on recovery ---

    @Test
    fun unreadableCredentials_preserveRoomAndTraktQueuesRefuseWritesWithholdDataAndReconcileMismatchedOwnerOnRecovery() = runTest {
        val testPrefs = "velvet_unreadable_${System.nanoTime()}"
        val testCipher = IntegrationTestCipher()
        val testStore = SecureCredentialsStore(context, cipher = testCipher, prefsName = testPrefs)
        val testDb = VelvetDataDatabase.createInMemory(context)
        val stremioPuts = AtomicInteger(0)
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/api/datastorePut") stremioPuts.incrementAndGet()
                return MockResponse().setBody("""{"result":{"success":true}}""")
            }
        }
        try {
            // Encrypted store holds NEW owners (user_new / bob), while Room holds MISMATCHED old owners (user_old / alice).
            testStore.saveStremioSession("auth_new", StremioUser(id = "user_new"))
            testStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
            testStore.saveTraktSession("bob", TraktToken("tok_bob", "ref_bob", 7_776_000L, clock.get() / 1000L))

            testDb.syncMetadataDao().upsert(SyncMetadataEntity("stremio_data_owner", "user_old", clock.get()))
            testDb.syncMetadataDao().upsert(SyncMetadataEntity("trakt_data_owner", "alice", clock.get()))
            testDb.libraryItemDao().upsert(
                LibraryItemEntity(
                    id = "tt_old_owner",
                    type = "movie",
                    name = "Old Owner Movie",
                    poster = null,
                    removed = false,
                    temp = false,
                    mtimeEpochMs = clock.get(),
                    lastWatchedEpochMs = null,
                    timeOffsetMs = 10_000L,
                    durationMs = 100_000L,
                    timesWatched = 1,
                    velvetAddedMirror = false,
                    itemJson = json.encodeToString(
                        StremioLibraryItem.serializer(),
                        StremioLibraryItem("tt_old_owner", "Old Owner Movie", "movie", mtimeEpochMs = clock.get()),
                    ),
                ),
            )
            testDb.watchlistDao().upsert(
                WatchlistItemEntity(
                    id = "tt_alice_wl",
                    type = "movie",
                    title = "Alice Watchlist",
                    year = 2025,
                    poster = null,
                    listedAtEpochMs = clock.get(),
                    source = WatchlistSource.TRAKT.name,
                    itemJson = json.encodeToString(WatchlistItem.serializer(), WatchlistItem("tt_alice_wl", "movie", "Alice Watchlist")),
                ),
            )
            testDb.offlineMutationDao().enqueueReplacingDedupe(
                OfflineMutationEntity(
                    accountScope = "trakt:alice",
                    mutationType = OfflineMutationTypes.TRAKT_SCROBBLE,
                    dedupeKey = "STOP:MOVIE:tt_alice_q:s1",
                    payloadJson = "{}",
                    createdAtMs = clock.get(),
                ),
            )

            // Simulate transient Keystore read failure across restart!
            testCipher.failDecrypt.set(true)
            val restarted = DefaultVelvetDataClient.createForTesting(
                database = testDb,
                credentialsStore = testStore,
                accountClient = StremioAccountClient(apiBaseUrl = stremioServer.url("/").toString().trimEnd('/')),
            )
            try {
                // 1. Account-owned observers MUST withhold old-owner data while unreadable (yet keep Room intact on disk!).
                val unreadableAcct = restarted.account.observeAccountState().first()
                assertFalse(unreadableAcct.stremioSignedIn)
                assertFalse(unreadableAcct.traktConnected)
                assertEquals(0, unreadableAcct.pendingOfflineMutationsCount)
                assertTrue(restarted.library.observeLibrary().first().isEmpty())
                assertNull(restarted.library.observeItem("tt_old_owner").first())
                assertTrue(restarted.watchlist.observeWatchlist().first().isEmpty())
                assertTrue(restarted.account.observeInstalledAddons().first().isEmpty())

                // 2. flushOfflineQueue while unreadable MUST preserve the Trakt queue (1 -> 1, NEVER delete!).
                val flushWhileUnreadable = restarted.account.flushOfflineQueue()
                assertEquals(0, flushWhileUnreadable.droppedAsStale)
                assertEquals(1, flushWhileUnreadable.skippedByGuard)
                assertEquals("Trakt queue must stay intact while unreadable", 1, testDb.offlineMutationDao().getPendingCount())

                // 3. Stremio write & watchlist toggle while unreadable MUST return NotSaved with 0 PUTs and 0 Room mutations!
                val writeRes = restarted.library.recordPlaybackProgress(
                    MetaPreview("tt_unreadable_write", "movie", "Should Not Write"),
                    positionMs = 10_000L,
                    durationMs = 100_000L,
                    isNewPlaySession = true,
                )
                assertEquals(LibraryWriteResult.NotSaved("credentials_unreadable"), writeRes)
                assertEquals(0, stremioPuts.get())
                assertNull(testDb.libraryItemDao().getById("tt_unreadable_write"))

                val toggleRes = restarted.watchlist.toggleWatchlist(
                    MetaPreview("tt_unreadable_wl", "movie", "Should Not Toggle"),
                    add = true,
                )
                assertEquals(WatchlistToggleResult.NotSaved("credentials_unreadable"), toggleRes)

                // Room rows on disk MUST still be untouched before Keystore recovers.
                assertNotNull(testDb.libraryItemDao().getById("tt_old_owner"))
                assertEquals(1, testDb.watchlistDao().getAll().size)
                assertEquals(1, testDb.offlineMutationDao().getPendingCount())

                // 4. Keystore recovers -> startup validation MUST retry (proving startupValidated stayed false!)
                //    and reconcile the mismatched old owners (wiping user_old & alice rows, exposing user_new & bob)!
                testCipher.failDecrypt.set(false)
                val recoveredState = restarted.account.observeAccountState().first()
                assertTrue(recoveredState.stremioSignedIn)
                assertTrue(recoveredState.traktConnected)
                assertEquals("user_new", recoveredState.stremioUser?.id)
                assertNull("Mismatched user_old library must be cleaned upon startup validation recovery", testDb.libraryItemDao().getById("tt_old_owner"))
                assertTrue("Mismatched alice watchlist must be cleaned upon startup validation recovery", testDb.watchlistDao().getAll().isEmpty())
                assertEquals("Mismatched alice Trakt queue must be cleaned upon startup validation recovery", 0, testDb.offlineMutationDao().getPendingCount())
                assertEquals("user_new", testDb.syncMetadataDao().get("stremio_data_owner")?.value)
                assertEquals("bob", testDb.syncMetadataDao().get("trakt_data_owner")?.value)
            } finally {
                restarted.closeActor()
            }
        } finally {
            testDb.close()
        }
    }

    // --- Round 5 Fix #3: Account-switch paths (cached write, getMeta after PUT, unowned catalog URL, watchlist validation) ---

    @Test
    fun accountSwitchPaths_blockCachedWriteStaleMetaAfterPutUnownedCatalogUrlAndPreValidationWatchlist() = runTest {
        val unownedServer = MockWebServer().apply { start() }
        val metaServer = MockWebServer().apply { start() }
        val putPaused = CountDownLatch(1)
        val releasePut = CountDownLatch(1)
        val holdPut = AtomicBoolean(false)
        val unownedHits = AtomicInteger(0)

        unownedServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                unownedHits.incrementAndGet()
                return MockResponse().setBody("""{"metas":[{"id":"tt_leak","type":"movie","name":"Leaked"}]}""")
            }
        }
        metaServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setBody(
                """{"meta":{"id":"tt_meta_put","type":"series","name":"Series A","videos":[{"id":"tt_meta_put:1:1","season":1,"episode":1}]}}""",
            )
        }
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/logout" -> MockResponse().setBody("""{"result":{"success":true}}""")
                "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                "/api/datastorePut" -> {
                    if (holdPut.get()) {
                        putPaused.countDown()
                        releasePut.await(5, TimeUnit.SECONDS)
                    }
                    MockResponse().setBody("""{"result":{"success":true}}""")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        try {
            // 3a. Unowned catalog transport URL (not in installed_addons) returns empty & makes 0 HTTP requests!
            val unownedRef = CatalogRef("evil.addon", "Unowned", unownedServer.url("/manifest.json").toString(), "movie", "top", "Top")
            val unownedPage = client.catalogs.loadCatalogPage(unownedRef, forceRefresh = true)
            assertTrue(unownedPage.items.isEmpty())
            assertEquals(0, unownedHits.get())

            // 3b. Cached playback write paused mid-PUT during sign-out returns SessionChanged & does not write Room!
            credsStore.saveStremioSession("auth_a", StremioUser(id = "user_a"))
            val cachedItem = StremioLibraryItem(
                id = "tt_cached_sw",
                name = "Cached Switch",
                type = "movie",
                mtimeEpochMs = clock.get(),
                state = LibraryItemState(timeOffsetMs = 1_000L, durationMs = 100_000L),
            )
            db.libraryItemDao().upsert(
                LibraryItemEntity(
                    id = cachedItem.id, type = cachedItem.type, name = cachedItem.name, poster = null,
                    removed = false, temp = false, mtimeEpochMs = cachedItem.mtimeEpochMs, lastWatchedEpochMs = null,
                    timeOffsetMs = 1_000L, durationMs = 100_000L, timesWatched = 0, velvetAddedMirror = false,
                    itemJson = json.encodeToString(StremioLibraryItem.serializer(), cachedItem),
                ),
            )
            holdPut.set(true)
            val cachedWriteJob = async(Dispatchers.IO) {
                client.library.recordPlaybackProgress(MetaPreview("tt_cached_sw", "movie", "Cached Switch"), 50_000L, 100_000L, isSeek = true)
            }
            assertTrue(putPaused.await(5, TimeUnit.SECONDS))
            client.account.signOutStremio()
            releasePut.countDown()
            assertEquals(LibraryWriteResult.SessionChanged, cachedWriteJob.await())
            assertNull(client.library.observeItem("tt_cached_sw").first())

            // 3c. observeWatchlist() reads rows AFTER startup owner validation (mismatched Room watchlist rows never emitted)!
            val wlDb = VelvetDataDatabase.createInMemory(context)
            val wlStore = SecureCredentialsStore(context, cipher = IntegrationTestCipher(), prefsName = "wl_val_${System.nanoTime()}")
            try {
                wlStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
                wlStore.saveTraktSession("bob", TraktToken("tok_b", "ref_b", 7_776_000L, clock.get() / 1000L))
                wlDb.syncMetadataDao().upsert(SyncMetadataEntity("trakt_data_owner", "alice", clock.get()))
                wlDb.watchlistDao().upsert(
                    WatchlistItemEntity(
                        id = "tt_alice_wl", type = "movie", title = "Alice Private", year = 2025, poster = null,
                        listedAtEpochMs = clock.get(), source = WatchlistSource.TRAKT.name,
                        itemJson = json.encodeToString(WatchlistItem.serializer(), WatchlistItem("tt_alice_wl", "movie", "Alice Private")),
                    ),
                )
                val wlClient = DefaultVelvetDataClient.createForTesting(database = wlDb, credentialsStore = wlStore)
                try {
                    assertTrue("Mismatched Alice watchlist must never emit to Bob", wlClient.watchlist.observeWatchlist().first().isEmpty())
                } finally {
                    wlClient.closeActor()
                }
            } finally {
                wlDb.close()
            }
        } finally {
            unownedServer.shutdown()
            metaServer.shutdown()
        }
    }

    // --- Round 5 Fix #4: Six separate deterministic cancellation tests (one per guard, mutation-verified) ---

    @Test
    fun cancellationAtStopClaimBoundary_propagatesAndUnblocksWaiter(): Unit = runBlocking {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val calls = AtomicInteger(0)
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/scrobble/stop" -> {
                    if (calls.incrementAndGet() == 1) {
                        firstEntered.countDown()
                        releaseFirst.await(5, TimeUnit.SECONDS)
                        MockResponse().setResponseCode(503)
                    } else {
                        MockResponse().setBody("""{"id":7401,"action":"scrobble","progress":95.0}""")
                    }
                }
                request.path?.startsWith("/sync/history") == true -> MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                else -> MockResponse().setResponseCode(404)
            }
        }
        val req = TraktScrobbleRequest(TraktScrobbleAction.STOP, TraktMediaType.MOVIE, TraktMediaIds(imdb = "tt7400001"), progressPercent = 95.0, sessionId = "claim-stop", occurredAtEpochMs = clock.get())

        val first = launch(Dispatchers.IO) { client.scrobble.scrobble(req) }
        assertTrue(firstEntered.await(5, TimeUnit.SECONDS))
        val cancelledCaller = async(Dispatchers.IO) { client.scrobble.scrobble(req) }
        Thread.sleep(60)
        cancelledCaller.cancel()
        releaseFirst.countDown()
        first.join()
        assertTrue(cancelledCaller.isCancelled)

        val waiterRes = withTimeout(5_000L) { client.scrobble.scrobble(req) }
        assertTrue(waiterRes is ScrobbleExecutionResult.Sent)
    }

    @Test
    fun cancellationDuringStopCleanup_propagatesAndUnblocksWaiter(): Unit = runBlocking {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
        val stopEntered = CountDownLatch(1)
        val releaseStop = CountDownLatch(1)
        val calls = AtomicInteger(0)
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/scrobble/stop" -> {
                    if (calls.incrementAndGet() == 1) {
                        stopEntered.countDown()
                        releaseStop.await(5, TimeUnit.SECONDS)
                        MockResponse().setResponseCode(503)
                    } else {
                        MockResponse().setBody("""{"id":7402,"action":"scrobble","progress":95.0}""")
                    }
                }
                request.path?.startsWith("/sync/history") == true -> MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                else -> MockResponse().setResponseCode(404)
            }
        }
        val req = TraktScrobbleRequest(TraktScrobbleAction.STOP, TraktMediaType.MOVIE, TraktMediaIds(imdb = "tt7400002"), progressPercent = 95.0, sessionId = "cleanup-stop", occurredAtEpochMs = clock.get())

        val caller1 = launch(Dispatchers.IO) { client.scrobble.scrobble(req) }
        assertTrue(stopEntered.await(5, TimeUnit.SECONDS))
        // Register waiter on inFlightScrobbles gate BEFORE cancelling caller1!
        val waiter = async(Dispatchers.IO) { client.scrobble.scrobble(req) }
        Thread.sleep(80)
        caller1.cancel()
        releaseStop.countDown()
        caller1.join()
        assertTrue(caller1.isCancelled)

        val waiterRes = withTimeout(5_000L) { waiter.await() }
        val rows = db.offlineMutationDao().getAllPending()
        assertTrue("Expected Sent, got $waiterRes (calls=${calls.get()}, reqCount=${traktServer.requestCount}, rows=$rows)", waiterRes is ScrobbleExecutionResult.Sent)
    }

    @Test
    fun cancellationAtLibraryWriteClaimBoundary_propagatesAndUnblocksWaiter(): Unit = runBlocking {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val putEntered = CountDownLatch(1)
        val releasePut = CountDownLatch(1)
        val puts = AtomicInteger(0)
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                "/api/datastorePut" -> {
                    if (puts.incrementAndGet() == 1) {
                        putEntered.countDown()
                        releasePut.await(5, TimeUnit.SECONDS)
                    }
                    MockResponse().setBody("""{"result":{"success":true}}""")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        val movie = MetaPreview("tt7400003", "movie", "Claim Push Movie")

        val first = launch(Dispatchers.IO) { client.library.recordPlaybackProgress(movie, 5_000L, 100_000L, isSeek = true) }
        assertTrue(putEntered.await(5, TimeUnit.SECONDS))
        val cancelledCaller = async(Dispatchers.IO) {
            client.library.recordPlaybackProgress(movie, 10_000L, 100_000L, isSeek = true)
        }
        Thread.sleep(60)
        cancelledCaller.cancel()
        releasePut.countDown()
        first.join()
        assertTrue(cancelledCaller.isCancelled)

        val waiterRes = withTimeout(5_000L) {
            client.library.recordPlaybackProgress(movie, 25_000L, 100_000L, isSeek = true)
        }
        assertEquals(LibraryWriteResult.Saved, waiterRes)
    }

    @Test
    fun cancellationDuringLibraryWriteCleanup_propagatesAndUnblocksWaiter(): Unit = runBlocking {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val putEntered = CountDownLatch(1)
        val releasePut = CountDownLatch(1)
        val puts = AtomicInteger(0)
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                "/api/datastorePut" -> {
                    if (puts.incrementAndGet() == 1) {
                        putEntered.countDown()
                        releasePut.await(5, TimeUnit.SECONDS)
                    }
                    MockResponse().setBody("""{"result":{"success":true}}""")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        val movie = MetaPreview("tt7400004", "movie", "Cleanup Push Movie")

        val caller1 = launch(Dispatchers.IO) {
            client.library.recordPlaybackProgress(movie, 10_000L, 100_000L, isSeek = true)
        }
        assertTrue(putEntered.await(5, TimeUnit.SECONDS))
        // Waiter registers on inFlightLibraryWrites BEFORE caller1 cancels!
        val waiter = async(Dispatchers.IO) {
            client.library.recordPlaybackProgress(movie, 30_000L, 100_000L, isSeek = true)
        }
        Thread.sleep(80)
        caller1.cancel()
        releasePut.countDown()
        caller1.join()
        assertTrue(caller1.isCancelled)

        val waiterRes = withTimeout(5_000L) { waiter.await() }
        assertEquals(LibraryWriteResult.Saved, waiterRes)
        assertEquals(30_000L, client.library.observeItem(movie.id).first()!!.state.timeOffsetMs)
    }

    @Test
    fun traktRefresh400DisconnectsWithoutRemovingAppKeys(): Unit = runBlocking {
        assertTraktRefreshRejectionDisconnects(400)
    }

    @Test
    fun traktRefresh401DisconnectsWithoutRemovingAppKeys(): Unit = runBlocking {
        assertTraktRefreshRejectionDisconnects(401)
    }

    @Test
    fun traktReconnectRestoresChosenListsAndReplaysQueuedScrobblesAfterRestart(): Unit = runBlocking {
        val now = clock.get()
        credsStore.saveTraktCredentials(TraktClientCredentials("client-id", "client-secret"))
        credsStore.saveTraktSession("fixture", TraktToken("old-access", "old-refresh", 600L, now / 1000))
        fun enqueueListSync() {
            traktServer.enqueue(MockResponse().setBody("{}"))
            traktServer.enqueue(MockResponse().setBody("[]"))
            traktServer.enqueue(MockResponse().setBody("""[{"name":"Fixture List","ids":{"trakt":42,"slug":"fixture-list"}}]"""))
            traktServer.enqueue(MockResponse().setBody("[]"))
        }
        enqueueListSync()
        client.watchlist.syncWatchlistAndLists(forceRefresh = true)
        client.watchlist.setPersonalListEnabledOnHome("42", true)
        traktServer.enqueue(MockResponse().setResponseCode(503))
        val stop = TraktScrobbleRequest(
            TraktScrobbleAction.STOP, TraktMediaType.MOVIE, TraktMediaIds(imdb = "tt1234567"),
            progressPercent = 95.0, sessionId = "fixture-play", occurredAtEpochMs = now,
        )
        assertTrue(client.scrobble.scrobble(stop) is ScrobbleExecutionResult.QueuedOffline)
        assertEquals(1, db.offlineMutationDao().getPendingCount())

        clock.addAndGet(601_000L)
        traktServer.enqueue(MockResponse().setResponseCode(400))
        client.account.flushOfflineQueue()
        assertFalse(client.account.observeAccountState().first().traktConnected)
        assertEquals(1, db.offlineMutationDao().getPendingCount())

        client.closeActor()
        client = createClient()
        assertTrue(client.watchlist.observeHomePersonalLists().first().isEmpty())
        val requestsBeforeFlush = traktServer.requestCount
        assertEquals(1, client.account.flushOfflineQueue().skippedByGuard)
        assertEquals(requestsBeforeFlush, traktServer.requestCount)

        traktServer.enqueue(MockResponse().setBody("""{"access_token":"new-access","refresh_token":"new-refresh","expires_in":86400,"created_at":${clock.get() / 1000}}"""))
        traktServer.enqueue(MockResponse().setBody("""{"user":{"ids":{"slug":"fixture"}}}"""))
        assertTrue(client.account.pollTraktDeviceAuth("fixture-code") is TraktDevicePollResult.Authorized)
        traktServer.enqueue(MockResponse().setBody("[]"))
        traktServer.enqueue(MockResponse().setBody("""{"id":123,"action":"scrobble","progress":95}"""))
        assertEquals(1, client.account.flushOfflineQueue().succeeded)
        assertEquals(0, db.offlineMutationDao().getPendingCount())
        enqueueListSync()
        client.watchlist.syncWatchlistAndLists(forceRefresh = true)
        assertEquals(listOf("42"), client.watchlist.observeHomePersonalLists().first().map { it.id })
    }

    @Test
    fun traktReconnectDoesNotReplayRemovalSupersededByDisconnectedAdd(): Unit = runBlocking {
        assertTraktReconnectAfterDisconnectedAdd(reconnectDuringWrite = false)
    }

    @Test
    fun traktReconnectDuringDisconnectedAddDoesNotReplayQueuedRemoval(): Unit = runBlocking {
        assertTraktReconnectAfterDisconnectedAdd(reconnectDuringWrite = true)
    }

    @Test
    fun traktReconnectReplaysRemovalAfterDisconnectedAddGetFails(): Unit = runBlocking {
        assertTraktReconnectAfterDisconnectedAdd(reconnectDuringWrite = false, failure = StremioWriteFailure.GET)
    }

    @Test
    fun traktReconnectReplaysRemovalAfterDisconnectedAddPutFails(): Unit = runBlocking {
        assertTraktReconnectAfterDisconnectedAdd(reconnectDuringWrite = false, failure = StremioWriteFailure.PUT)
    }

    @Test
    fun traktReconnectDuringDisconnectedAddGetFailureDefersThenReplaysRemoval(): Unit = runBlocking {
        assertTraktReconnectAfterDisconnectedAdd(reconnectDuringWrite = true, failure = StremioWriteFailure.GET)
    }

    @Test
    fun traktReconnectDuringDisconnectedAddPutFailureDefersThenReplaysRemoval(): Unit = runBlocking {
        assertTraktReconnectAfterDisconnectedAdd(reconnectDuringWrite = true, failure = StremioWriteFailure.PUT)
    }

    private enum class StremioWriteFailure { GET, PUT }

    private suspend fun assertTraktReconnectAfterDisconnectedAdd(
        reconnectDuringWrite: Boolean,
        failure: StremioWriteFailure? = null,
    ): Unit = coroutineScope {
        connectR15Accounts()
        val stremio = installR15StremioRemote()
        val movie = MetaPreview("tt1234567", "movie", "Fixture Film")
        val title = R15TraktWatchlist.Title("movie", 42L, movie.id, null, movie.name)
        val trakt = R15TraktWatchlist(listOf(title))
        installR15TraktWatchlist(trakt)
        val watchlistDispatcher = traktServer.dispatcher
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/oauth/token" -> MockResponse().setResponseCode(401)
                "/oauth/device/token" -> MockResponse().setBody(
                    """{"access_token":"new-access","refresh_token":"new-refresh","expires_in":86400,"created_at":${clock.get() / 1000}}""",
                )
                "/users/settings" -> MockResponse().setBody("""{"user":{"ids":{"slug":"alice"}}}""")
                else -> watchlistDispatcher.dispatch(request)
            }
        }

        assertEquals(WatchlistToggleResult.Synced, client.watchlist.toggleWatchlist(movie, add = true))
        client.watchlist.syncWatchlistAndLists(forceRefresh = false)
        trakt.failPosts.set(true)
        assertEquals(WatchlistToggleResult.QueuedOffline, client.watchlist.toggleWatchlist(movie, add = false))
        assertEquals(OfflineMutationTypes.TRAKT_WATCHLIST_REMOVE, db.offlineMutationDao().getAllPending().single().mutationType)
        assertFalse(stremio.bookmarkActive(movie.id)!!)

        clock.addAndGet(7_776_001_000L)
        client.account.flushOfflineQueue()
        assertFalse(client.account.observeAccountState().first().traktConnected)
        val queuedRemovalId = db.offlineMutationDao().getAllPending().single().id
        suspend fun reconnectAndSync() {
            trakt.failPosts.set(false)
            assertTrue(client.account.pollTraktDeviceAuth("fixture-code") is TraktDevicePollResult.Authorized)
            client.account.flushOfflineQueue()
            assertFalse(client.watchlist.syncWatchlistAndLists(forceRefresh = false).skippedUnchangedByLastActivities)
        }

        stremio.failGets.set(failure == StremioWriteFailure.GET)
        if (failure == StremioWriteFailure.PUT) stremio.putMode.set("reject")
        val result = if (reconnectDuringWrite) {
            val writeEntered = CompletableDeferred<Unit>()
            val releaseWrite = CountDownLatch(1)
            val pause: () -> Unit = {
                writeEntered.complete(Unit)
                check(releaseWrite.await(5, TimeUnit.SECONDS)) { "Timed out waiting to release Stremio request" }
            }
            if (failure == StremioWriteFailure.GET) stremio.beforeGetAnswers = pause else stremio.beforePutAnswers = pause
            val add = async { client.watchlist.toggleWatchlist(movie, add = true) }
            try {
                withTimeout(5_000) { writeEntered.await() }
                reconnectAndSync()
                assertFalse("Stremio add must still be in flight after reconnect sync", add.isCompleted)
                assertEquals(listOf(queuedRemovalId), db.offlineMutationDao().getAllPending().map { it.id })
                assertEquals(listOf("add:42"), trakt.postLog.toList())
            } finally {
                releaseWrite.countDown()
            }
            add.await()
        } else {
            client.watchlist.toggleWatchlist(movie, add = true)
        }

        assertEquals(if (failure == null) WatchlistToggleResult.Synced else WatchlistToggleResult.Offline, result)
        assertEquals(if (failure == null) emptyList() else listOf(queuedRemovalId), db.offlineMutationDao().getAllPending().map { it.id })
        if (!reconnectDuringWrite) {
            reconnectAndSync()
        } else if (failure != null) {
            client.account.flushOfflineQueue()
        } else {
            assertFalse(client.watchlist.syncWatchlistAndLists(forceRefresh = false).skippedUnchangedByLastActivities)
        }

        assertEquals(if (failure == null) listOf("add:42") else listOf("add:42", "remove:42"), trakt.postLog.toList())
        assertEquals(0, db.offlineMutationDao().getPendingCount())
        assertEquals(failure == null, client.watchlist.observeIsOnWatchlist(movie.type, movie.id).first())
        assertEquals(failure == null, stremio.bookmarkActive(movie.id))
    }

    private suspend fun assertTraktRefreshRejectionDisconnects(status: Int): Unit = coroutineScope {
        val keys = TraktClientCredentials("client-id", "client-secret")
        credsStore.saveTraktCredentials(keys)
        credsStore.saveTraktSession("fixture", TraktToken("old-access", "old-refresh", 10L, 1_000L))
        traktServer.enqueue(MockResponse().setResponseCode(status))

        val sawConnected = CompletableDeferred<Unit>()
        val disconnected = async {
            client.account.observeAccountState()
                .onEach { if (it.traktConnected) sawConnected.complete(Unit) }
                .first { !it.traktConnected }
        }
        withTimeout(5_000) { sawConnected.await() }
        client.watchlist.syncWatchlistAndLists(forceRefresh = true)

        assertEquals("/oauth/token", traktServer.takeRequest(1, TimeUnit.SECONDS)?.path)
        val state = withTimeout(5_000) { disconnected.await() }
        assertFalse(state.traktConnected)
        assertTrue(state.traktCredentialsConfigured)
        assertNull(credsStore.getTraktToken())
        assertEquals(keys, credsStore.getTraktCredentials())
    }

    @Test
    fun traktTransientRefreshFailuresKeepSessionAndCachedRows(): Unit = runBlocking {
        val token = TraktToken("old-access", "old-refresh", 600L, clock.get() / 1000)
        credsStore.saveTraktCredentials(TraktClientCredentials("client-id", "client-secret"))
        credsStore.saveTraktSession("fixture", token)
        traktServer.enqueue(MockResponse().setBody("{}"))
        traktServer.enqueue(MockResponse().setBody("""[{"type":"movie","movie":{"title":"Fixture Film","ids":{"imdb":"tt1234567"}}}]"""))
        traktServer.enqueue(MockResponse().setBody("""[{"name":"Fixture List","ids":{"trakt":42,"slug":"fixture-list"}}]"""))
        traktServer.enqueue(MockResponse().setBody("[]"))
        assertEquals(1, client.watchlist.syncWatchlistAndLists(forceRefresh = true).itemCount)
        assertEquals(4, traktServer.requestCount)

        clock.addAndGet(601_000L)
        val failures = listOf(
            MockResponse().setResponseCode(429),
            MockResponse().setResponseCode(503),
            MockResponse().setBody("incomplete response").setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )
        for ((index, failure) in failures.withIndex()) {
            traktServer.enqueue(failure)
            client.watchlist.syncWatchlistAndLists(forceRefresh = true)

            assertEquals(5 + index, traktServer.requestCount)
            assertTrue(client.account.observeAccountState().first().traktConnected)
            assertEquals(token, credsStore.getTraktToken())
            assertEquals(listOf("tt1234567"), client.watchlist.observeWatchlist().first().map { it.id })
            assertEquals(listOf("42"), client.watchlist.observePersonalLists().first().map { it.id })
        }
    }

    @Test
    fun traktUnauthorizedSyncRetriesWithFreshToken(): Unit = runBlocking {
        assertTraktSyncAfterUnauthorized(retryStatus = 200, connected = true)
    }

    @Test
    fun traktUnauthorizedAfterRefreshDisconnects(): Unit = runBlocking {
        assertTraktSyncAfterUnauthorized(retryStatus = 401, connected = false)
    }

    private suspend fun assertTraktSyncAfterUnauthorized(retryStatus: Int, connected: Boolean) {
        val keys = TraktClientCredentials("client-id", "client-secret")
        credsStore.saveTraktCredentials(keys)
        credsStore.saveTraktSession("fixture", TraktToken("old-access", "old-refresh", 600L, clock.get() / 1000))
        traktServer.enqueue(MockResponse().setResponseCode(401))
        traktServer.enqueue(MockResponse().setBody("""{"access_token":"new-access","refresh_token":"new-refresh","expires_in":600,"created_at":1760000000}"""))
        traktServer.enqueue(MockResponse().setResponseCode(retryStatus).setBody("{}"))
        if (connected) repeat(2) { traktServer.enqueue(MockResponse().setBody("[]")) }

        client.watchlist.syncWatchlistAndLists(forceRefresh = true)

        val initial = traktServer.takeRequest(1, TimeUnit.SECONDS)
        assertEquals("/sync/last_activities", initial?.path)
        assertEquals("Bearer old-access", initial?.getHeader("Authorization"))
        assertEquals("/oauth/token", traktServer.takeRequest(1, TimeUnit.SECONDS)?.path)
        val retry = traktServer.takeRequest(1, TimeUnit.SECONDS)
        assertEquals("/sync/last_activities", retry?.path)
        assertEquals("Bearer new-access", retry?.getHeader("Authorization"))
        assertEquals(connected, client.account.observeAccountState().first().traktConnected)
        assertEquals(if (connected) "new-access" else null, credsStore.getTraktToken()?.accessToken)
        assertEquals(keys, credsStore.getTraktCredentials())
    }

    @Test
    fun cancellationAtTraktRefreshClaimBoundary_propagatesAndUnblocksWaiter(): Unit = runBlocking {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("expired", "ref_old", expiresInSec = 10L, createdAtEpochSec = 1_000L))
        credsStore.saveRemoteServerConfig(RemoteServerConfig.parse("http://198.51.100.11:11470").getOrThrow())
        val oauthCalls = AtomicInteger(0)
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/oauth/token" -> {
                    oauthCalls.incrementAndGet()
                    MockResponse().setBody("""{"access_token":"tok_new","refresh_token":"ref_new","expires_in":7776000,"created_at":1760000000}""")
                }
                request.path == "/sync/last_activities" -> MockResponse().setBody("""{}""")
                request.path?.startsWith("/sync/watchlist") == true -> MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                request.path?.startsWith("/users/me/lists") == true -> MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                else -> MockResponse().setResponseCode(404)
            }
        }

        // Hold the actor immediately AFTER cancelledLeader finishes its single origin snapshot in scrobble(START),
        // right as it enters requireValidTraktSession's NonCancellable claim step, then cancel the leader before
        // releasing the actor so the NonCancellable block genuinely claims inFlightTraktRefresh and cancellation
        // strikes post-claim at ensureActive() before /oauth/token.
        val originInActor = CountDownLatch(1)
        val holderQueued = CountDownLatch(1)
        val barrierEntered = CountDownLatch(1)
        val barrierRelease = CountDownLatch(1)
        val armedStart = AtomicBoolean(true)
        val armedBarrier = AtomicBoolean(true)
        cipher.onDecrypt = { plain ->
            when {
                plain.contains("ref_old") && armedStart.compareAndSet(true, false) -> {
                    originInActor.countDown()
                    holderQueued.await(5, TimeUnit.SECONDS)
                }
                plain.contains("198.51.100.11") && armedBarrier.compareAndSet(true, false) -> {
                    barrierEntered.countDown()
                    barrierRelease.await(5, TimeUnit.SECONDS)
                }
            }
        }
        try {
            val startReq = TraktScrobbleRequest(
                mediaType = TraktMediaType.MOVIE,
                ids = TraktMediaIds(imdb = "tt_claim_cancel"),
                progressPercent = 5.0,
                action = TraktScrobbleAction.START,
                sessionId = "sess_claim_cancel",
                occurredAtEpochMs = clock.get(),
            )
            val cancelledLeader = async(Dispatchers.IO) { client.scrobble.scrobble(startReq) }
            assertTrue(originInActor.await(5, TimeUnit.SECONDS))
            val holder = launch(Dispatchers.IO) { client.account.getRemoteServerConfig() }
            Thread.sleep(50)
            holderQueued.countDown()
            assertTrue(barrierEntered.await(5, TimeUnit.SECONDS))
            // cancelledLeader has finished its only pre-refresh runActor and is now queued on
            // requireValidTraktSession's NonCancellable claim step right behind holder.
            Thread.sleep(60)
            cancelledLeader.cancel()
            Thread.sleep(30)
            barrierRelease.countDown()
            holder.join()
            cancelledLeader.join()
            assertTrue(cancelledLeader.isCancelled)
            assertEquals("Cancelled leader at post-claim boundary must not send /oauth/token", 0, oauthCalls.get())
        } finally {
            cipher.onDecrypt = null
        }

        withTimeout(5_000L) { client.watchlist.syncWatchlistAndLists(forceRefresh = true) }
        assertEquals(1, oauthCalls.get())
        assertEquals("tok_new", credsStore.getTraktToken()?.accessToken)
    }

    @Test
    fun cancellationDuringTraktRefreshCleanup_propagatesAndUnblocksWaiter(): Unit = runBlocking {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("expired", "ref_old", expiresInSec = 10L, createdAtEpochSec = 1_000L))
        val refreshEntered = CountDownLatch(1)
        val releaseRefresh = CountDownLatch(1)
        val calls = AtomicInteger(0)
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/oauth/token" -> {
                    if (calls.incrementAndGet() == 1) {
                        refreshEntered.countDown()
                        releaseRefresh.await(5, TimeUnit.SECONDS)
                    }
                    MockResponse().setBody("""{"access_token":"tok_ref_${calls.get()}","refresh_token":"ref_${calls.get()}","expires_in":7776000,"created_at":1760000000}""")
                }
                request.path == "/sync/last_activities" -> MockResponse().setBody("""{}""")
                request.path?.startsWith("/sync/watchlist") == true -> MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                request.path?.startsWith("/users/me/lists") == true -> MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                else -> MockResponse().setResponseCode(404)
            }
        }

        val leader = launch(Dispatchers.IO) { client.watchlist.syncWatchlistAndLists(forceRefresh = true) }
        assertTrue(refreshEntered.await(5, TimeUnit.SECONDS))
        val waiter = async(Dispatchers.IO) { client.watchlist.syncWatchlistAndLists(forceRefresh = true) }
        Thread.sleep(80)
        leader.cancel()
        releaseRefresh.countDown()
        leader.join()
        assertTrue(leader.isCancelled)

        val syncRes = withTimeout(5_000L) { waiter.await() }
        val token = credsStore.getTraktToken()
        assertTrue("Expected tok_ref_*, got token=$token syncRes=$syncRes calls=${calls.get()} reqCount=${traktServer.requestCount}", token!!.accessToken.startsWith("tok_ref_"))
    }

    // --- Retained verified Round 2, 3, and 4 probes ---

    @Test
    fun concurrentFlushAndTraktAccountSwitch_neverSendsAccountAStopWithAccountBToken() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("account_a", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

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
                    request.path == "/oauth/device/token" -> MockResponse().setBody("""{"access_token":"tok_b","refresh_token":"ref_b","expires_in":7776000,"created_at":1760000010}""")
                    request.path == "/users/settings" -> MockResponse().setBody("""{"user":{"ids":{"slug":"account_b"}}}""")
                    request.path?.startsWith("/sync/history") == true -> MockResponse().setBody("[]")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val reqA = TraktScrobbleRequest(TraktScrobbleAction.STOP, TraktMediaType.MOVIE, TraktMediaIds(imdb = "tt3330001"), progressPercent = 95.0, sessionId = "play-a-1", occurredAtEpochMs = clock.get())
        val directStopJob = launch(Dispatchers.IO) { client.scrobble.scrobble(reqA) }
        assertTrue(stopInFlight.await(5, TimeUnit.SECONDS))

        val flushJob = launch(Dispatchers.IO) { client.account.flushOfflineQueue() }
        Thread.sleep(100)

        assertTrue(client.account.pollTraktDeviceAuth("dev_b") is TraktDevicePollResult.Authorized)
        releaseStopA.countDown()
        directStopJob.join()
        flushJob.join()

        assertFalse(scrobbleAuthHeaders.contains("Bearer tok_b"))
        assertEquals(0, db.offlineMutationDao().getPendingCount())
    }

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
                    """{"meta":{"id":"tt_series_a","type":"series","name":"Series A","videos":[{"id":"tt_series_a:1:1","season":1,"episode":1},{"id":"tt_series_a:1:2","season":1,"episode":2}]}}""",
                )
            }
        }
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/logout" -> MockResponse().setBody("""{"result":{"success":true}}""")
                    "/api/login" -> MockResponse().setBody("""{"result":{"authKey":"auth_b","user":{"_id":"user_b","email":"b@example.invalid"}}}""")
                    "/api/addonCollectionGet" -> MockResponse().setBody("""{"result":{"addons":[]}}""")
                    "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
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
            credsStore.saveStremioSession("auth_a", StremioUser(id = "user_a"))
            val addon = AddonDescriptor(transportUrl = metaServer.url("/manifest.json").toString(), manifest = AddonManifest("meta.addon", "1.0.0", "Meta", types = listOf("series"), resources = listOf(ManifestResource("meta"))))
            db.installedAddonDao().insertAll(listOf(InstalledAddonEntity(addon.transportUrl, "meta.addon", 0, json.encodeToString(AddonDescriptor.serializer(), addon), clock.get())))

            val writeAJob = launch(Dispatchers.IO) {
                client.library.markEpisodeWatched(MetaPreview("tt_series_a", "series", "Series A"), videoId = "tt_series_a:1:2", watched = true)
            }
            assertTrue(metaInFlight.await(5, TimeUnit.SECONDS))

            client.account.signOutStremio()
            client.library.recordPlaybackProgress(MetaPreview("tt_anon", "movie", "Anon Movie"), 5_000L, 60_000L)
            assertNotNull(client.library.observeItem("tt_anon").first())

            assertEquals("user_b", client.account.signInStremioWithPassword("b@example.invalid", "pw").id)
            assertNull(client.library.observeItem("tt_anon").first())

            releaseMeta.countDown()
            writeAJob.join()

            assertNull(client.library.observeItem("tt_series_a").first())
            assertTrue(putBodiesByAuth.none { (auth, body) -> auth == "auth_b" && body.contains("tt_series_a") })
        } finally {
            metaServer.shutdown()
        }
    }

    @Test
    fun watchlistAddDuringSync_isNeverTombstonedWhetherPostSucceedsOrFailsOffline() = runTest {
        credsStore.saveStremioSession("auth_live", StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val syncEnteredGetWatchlist = CountDownLatch(1)
        val releaseSyncGetWatchlist = CountDownLatch(1)
        val failNextPost = AtomicBoolean(false)

        val remoteStremioItems = Collections.synchronizedMap(mutableMapOf<String, String>())
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/datastoreGet" -> {
                        val matched = synchronized(remoteStremioItems) { remoteStremioItems.entries.filter { (k, _) -> body.contains("\"$k\"") }.map { it.value } }
                        MockResponse().setBody("""{"result":[${matched.joinToString(",")}]}""")
                    }
                    "/api/datastorePut" -> {
                        val changes = json.parseToJsonElement(body).jsonObject["changes"]?.jsonArray.orEmpty()
                        for (el in changes) {
                            val id = el.jsonObject["_id"]?.toString()?.trim('"') ?: continue
                            remoteStremioItems[id] = el.toString()
                        }
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                    else -> MockResponse().setBody("""{"result":{"success":true}}""")
                }
            }
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/sync/last_activities" -> MockResponse().setBody(
                    """{"movies":{"watchlisted_at":"2026-01-01T00:00:00.000Z"},"shows":{"watchlisted_at":"2026-01-01T00:00:00.000Z"},"lists":{"updated_at":"2026-01-01T00:00:00.000Z"}}""",
                )
                request.path?.startsWith("/sync/watchlist") == true && request.method == "GET" -> {
                    syncEnteredGetWatchlist.countDown()
                    releaseSyncGetWatchlist.await(5, TimeUnit.SECONDS)
                    MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                }
                request.path == "/sync/watchlist" && request.method == "POST" -> {
                    if (failNextPost.get()) MockResponse().setResponseCode(503)
                    else MockResponse().setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                }
                request.path?.startsWith("/users/me/lists") == true -> MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                else -> MockResponse().setResponseCode(404)
            }
        }

        val syncJob = launch(Dispatchers.IO) { client.watchlist.syncWatchlistAndLists(forceRefresh = true) }
        assertTrue(syncEnteredGetWatchlist.await(5, TimeUnit.SECONDS))

        failNextPost.set(false)
        assertEquals(WatchlistToggleResult.Synced, client.watchlist.toggleWatchlist(MetaPreview("tt4440001", "movie", "Online"), add = true))
        failNextPost.set(true)
        assertEquals(WatchlistToggleResult.QueuedOffline, client.watchlist.toggleWatchlist(MetaPreview("tt4440002", "movie", "Offline"), add = true))

        releaseSyncGetWatchlist.countDown()
        syncJob.join()

        assertFalse(client.library.observeItem("tt4440001").first()!!.removed)
        assertFalse(client.library.observeItem("tt4440002").first()!!.removed)
        val wlIds = client.watchlist.observeWatchlist().first().map { it.id }.toSet()
        assertTrue(wlIds.contains("tt4440001"))
        assertTrue(wlIds.contains("tt4440002"))
    }

    @Test
    fun concurrentWatchlistToggleAndSync_neverDeadlocks(): Unit = runBlocking {
        credsStore.saveStremioSession("auth_live", StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val remoteStremioItems = Collections.synchronizedMap(mutableMapOf<String, String>())
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/datastoreGet" -> {
                        val matched = synchronized(remoteStremioItems) { remoteStremioItems.entries.filter { (k, _) -> body.contains("\"$k\"") }.map { it.value } }
                        MockResponse().setBody("""{"result":[${matched.joinToString(",")}]}""")
                    }
                    "/api/datastorePut" -> {
                        val changes = json.parseToJsonElement(body).jsonObject["changes"]?.jsonArray.orEmpty()
                        for (el in changes) {
                            val id = el.jsonObject["_id"]?.toString()?.trim('"') ?: continue
                            remoteStremioItems[id] = el.toString()
                        }
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                    else -> MockResponse().setBody("""{"result":{"success":true}}""")
                }
            }
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/sync/last_activities" -> MockResponse().setBody("""{}""")
                request.path?.startsWith("/sync/watchlist") == true && request.method == "GET" -> MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                request.path == "/sync/watchlist" && request.method == "POST" -> MockResponse().setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                request.path == "/sync/watchlist/remove" && request.method == "POST" -> MockResponse().setBody("""{"deleted":{"movies":1,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                request.path?.startsWith("/users/me/lists") == true -> MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                else -> MockResponse().setResponseCode(404)
            }
        }

        // Above the clients' 20 s callTimeout, so a lost mock response ends as a client timeout
        // (a failed write) and only a real deadlock fails this test.
        withTimeout(30_000L) {
            (1..10).map { idx ->
                async(Dispatchers.IO) {
                    if (idx % 2 == 0) client.watchlist.syncWatchlistAndLists(forceRefresh = true)
                    else client.watchlist.toggleWatchlist(MetaPreview("tt555000$idx", "movie", "Movie $idx"), add = true)
                }
            }.awaitAll()
        }
    }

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

        val remoteStremioItems = Collections.synchronizedMap(mutableMapOf<String, String>())
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/datastoreGet" -> {
                        val matched = synchronized(remoteStremioItems) { remoteStremioItems.entries.filter { (k, _) -> body.contains("\"$k\"") }.map { it.value } }
                        MockResponse().setBody("""{"result":[${matched.joinToString(",")}]}""")
                    }
                    "/api/datastorePut" -> {
                        val changes = json.parseToJsonElement(body).jsonObject["changes"]?.jsonArray.orEmpty()
                        for (el in changes) {
                            val id = el.jsonObject["_id"]?.toString()?.trim('"') ?: continue
                            remoteStremioItems[id] = el.toString()
                        }
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                    else -> MockResponse().setBody("""{"result":{"success":true}}""")
                }
            }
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

        val movieX = MetaPreview("tt6200001", "movie", "Movie X")
        assertEquals(WatchlistToggleResult.QueuedOffline, client.watchlist.toggleWatchlist(movieX, add = true))

        failPosts.set(false)
        holdAddForX.set(true)
        val flushJob = launch(Dispatchers.IO) { client.account.flushOfflineQueue() }
        assertTrue(firstAddEntered.await(5, TimeUnit.SECONDS))

        val removeJob = launch(Dispatchers.IO) { client.watchlist.toggleWatchlist(movieX, add = false) }
        Thread.sleep(100)
        releaseFirstAdd.countDown()
        flushJob.join()
        removeJob.join()

        assertEquals(listOf("ADD:tt6200001", "REMOVE:tt6200001"), traktOps)
        assertFalse(client.watchlist.observeIsOnWatchlist(movieX.type, movieX.id).first())
        assertEquals(0, db.offlineMutationDao().getPendingCount())
    }

    @Test
    fun traktTokenRefreshDuringAccountSwitch_neverOverwritesAccountBToken() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("account_a", TraktToken("old_tok_a", "ref_a", expiresInSec = 10L, createdAtEpochSec = 1_000L))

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
                "/oauth/device/token" -> MockResponse().setBody("""{"access_token":"tok_b","refresh_token":"ref_b","expires_in":7776000,"created_at":1760000000}""")
                "/users/settings" -> MockResponse().setBody("""{"user":{"ids":{"slug":"account_b"}}}""")
                else -> MockResponse().setResponseCode(404)
            }
        }

        val job1 = launch(Dispatchers.IO) { client.watchlist.syncWatchlistAndLists(forceRefresh = true) }
        val job2 = launch(Dispatchers.IO) { client.watchlist.syncWatchlistAndLists(forceRefresh = true) }
        assertTrue(refreshEntered.await(5, TimeUnit.SECONDS))

        assertTrue(client.account.pollTraktDeviceAuth("dev_b") is TraktDevicePollResult.Authorized)
        releaseRefresh.countDown()
        job1.join()
        job2.join()

        assertEquals(1, refreshCount.get())
        assertEquals("account_b", credsStore.getTraktAccountId())
        assertEquals("tok_b", credsStore.getTraktToken()?.accessToken)
    }

    @Test
    fun traktReauthSettings503_preservesPriorSessionAndPendingStop() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a_old", "ref_a_old", 7_776_000L, clock.get() / 1000L))

        val settingsOnline = AtomicBoolean(false)
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/scrobble/stop" -> MockResponse().setResponseCode(503)
                "/oauth/device/token" -> MockResponse().setBody("""{"access_token":"tok_a_new","refresh_token":"ref_a_new","expires_in":7776000,"created_at":1760000010}""")
                "/users/settings" -> if (!settingsOnline.get()) MockResponse().setResponseCode(503) else MockResponse().setBody("""{"user":{"ids":{"slug":"alice"}}}""")
                else -> MockResponse().setResponseCode(404)
            }
        }

        val stopReq = TraktScrobbleRequest(TraktScrobbleAction.STOP, TraktMediaType.MOVIE, TraktMediaIds(imdb = "tt8880001"), progressPercent = 94.0, sessionId = "alice-play-1", occurredAtEpochMs = clock.get())
        assertTrue(client.scrobble.scrobble(stopReq) is ScrobbleExecutionResult.QueuedOffline)

        try {
            client.account.pollTraktDeviceAuth("dev_alice_reauth")
            fail("Expected TraktApiException on /users/settings 503")
        } catch (e: TraktApiException) {
            assertEquals(503, e.httpStatus)
        }
        assertEquals("tok_a_old", credsStore.getTraktToken()?.accessToken)
        assertEquals(1, db.offlineMutationDao().getPendingCount())

        settingsOnline.set(true)
        assertTrue(client.account.pollTraktDeviceAuth("dev_alice_reauth") is TraktDevicePollResult.Authorized)
        assertEquals("tok_a_new", credsStore.getTraktToken()?.accessToken)
        assertEquals(1, db.offlineMutationDao().getPendingCount())
    }

    @Test
    fun traktScrobbleReconciliation_usesOriginalTimestampAndConsumesHistoryIdWithinSameWindowAndAcrossDays() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val baseMs = clock.get()
        val sameWindowMs = baseMs + 2L * 60L * 1000L
        val day2Ms = baseMs + 24L * 60L * 60L * 1000L
        val stopPosts = AtomicInteger(0)
        val nextHistoryId = AtomicLong(9002L)
        val historyEntries = Collections.synchronizedList(mutableListOf<String>())
        val failPosts = AtomicBoolean(true)

        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/scrobble/stop" -> {
                    stopPosts.incrementAndGet()
                    if (failPosts.get()) MockResponse().setResponseCode(502)
                    else MockResponse().setBody("""{"id":${nextHistoryId.getAndIncrement()},"action":"scrobble","progress":95.0}""")
                }
                request.path?.startsWith("/sync/history") == true -> MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[${historyEntries.joinToString(",")}]")
                else -> MockResponse().setResponseCode(404)
            }
        }

        val play1 = TraktScrobbleRequest(TraktScrobbleAction.STOP, TraktMediaType.MOVIE, TraktMediaIds(imdb = "tt9990001"), progressPercent = 95.0, sessionId = "play-window-1", occurredAtEpochMs = baseMs)
        val play2SameWindow = play1.copy(sessionId = "play-window-2", occurredAtEpochMs = sameWindowMs)
        assertTrue(client.scrobble.scrobble(play1) is ScrobbleExecutionResult.QueuedOffline)
        assertTrue(client.scrobble.scrobble(play2SameWindow) is ScrobbleExecutionResult.QueuedOffline)
        assertEquals(2, stopPosts.get())

        historyEntries.add("""{"id":9001,"watched_at":"${Instant.ofEpochMilli(baseMs + 60_000L)}","type":"movie","movie":{"ids":{"imdb":"tt9990001"}}}""")

        val res1 = client.scrobble.scrobble(play1.copy(occurredAtEpochMs = baseMs + 2L * 60L * 60L * 1000L))
        assertTrue(res1 is ScrobbleExecutionResult.Sent)
        assertEquals(9001L, (res1 as ScrobbleExecutionResult.Sent).result.historyId)
        assertEquals(2, stopPosts.get())

        failPosts.set(false)
        assertEquals(1, client.account.flushOfflineQueue().succeeded)
        assertEquals(3, stopPosts.get())
        assertTrue(db.consumedTraktHistoryDao().exists("trakt:alice:9001"))
        assertTrue(db.consumedTraktHistoryDao().exists("trakt:alice:9002"))

        failPosts.set(true)
        assertTrue(client.scrobble.scrobble(play1.copy(sessionId = "play-day-2", occurredAtEpochMs = day2Ms)) is ScrobbleExecutionResult.QueuedOffline)
        failPosts.set(false)
        assertEquals(1, client.account.flushOfflineQueue().succeeded)
        assertTrue(db.consumedTraktHistoryDao().exists("trakt:alice:9003"))
        assertEquals(0, db.offlineMutationDao().getPendingCount())
    }

    @Test
    fun traktScrobbleDelayedRetryWithLostResponse_reconcilesAllAttemptWindowsWithoutDuplicatePost() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val t0 = clock.get()
        val t1 = t0 + 2L * 60L * 60L * 1000L
        val t2 = t1 + 30L * 60L * 1000L
        val stopPosts = AtomicInteger(0)
        val serverHistory = Collections.synchronizedList(mutableListOf<String>())

        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/scrobble/stop" -> when (stopPosts.incrementAndGet()) {
                    1 -> MockResponse().setResponseCode(503)
                    2 -> {
                        serverHistory.add("""{"id":7101,"watched_at":"${Instant.ofEpochMilli(t1)}","type":"movie","movie":{"ids":{"imdb":"tt6400001"}}}""")
                        MockResponse().setResponseCode(502)
                    }
                    else -> MockResponse().setBody("""{"id":7199,"action":"scrobble","progress":95.0}""")
                }
                request.path?.startsWith("/sync/history") == true -> MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[${serverHistory.joinToString(",")}]")
                else -> MockResponse().setResponseCode(404)
            }
        }

        val req = TraktScrobbleRequest(TraktScrobbleAction.STOP, TraktMediaType.MOVIE, TraktMediaIds(imdb = "tt6400001"), progressPercent = 95.0, sessionId = "delayed-retry-play", occurredAtEpochMs = t0)
        assertTrue(client.scrobble.scrobble(req) is ScrobbleExecutionResult.QueuedOffline)
        clock.set(t1)
        assertEquals(1, client.account.flushOfflineQueue().failed)
        assertEquals(2, stopPosts.get())

        clock.set(t2)
        assertEquals(1, client.account.flushOfflineQueue().succeeded)
        assertEquals(2, stopPosts.get())
        assertTrue(db.consumedTraktHistoryDao().exists("trakt:alice:7101"))
    }

    @Test
    fun traktMirrorOwnershipAndProgressRecheck_accountBEmptyWatchlistKeepsAccountAMirrorAnd45sProgressSurvivesSync() = runTest {
        credsStore.saveStremioSession("auth_live", StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("account_a", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val syncPausedInGet = CountDownLatch(1)
        val releaseSyncGet = CountDownLatch(1)
        val pauseNextWatchlistGet = AtomicBoolean(false)

        val remoteStremioItems = Collections.synchronizedMap(mutableMapOf<String, String>())
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/datastoreGet" -> {
                        val matched = synchronized(remoteStremioItems) { remoteStremioItems.entries.filter { (k, _) -> body.contains("\"$k\"") }.map { it.value } }
                        MockResponse().setBody("""{"result":[${matched.joinToString(",")}]}""")
                    }
                    "/api/datastorePut" -> {
                        val changes = json.parseToJsonElement(body).jsonObject["changes"]?.jsonArray.orEmpty()
                        for (el in changes) {
                            val id = el.jsonObject["_id"]?.toString()?.trim('"') ?: continue
                            remoteStremioItems[id] = el.toString()
                        }
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                    else -> MockResponse().setBody("""{"result":{"success":true}}""")
                }
            }
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/sync/watchlist" && request.method == "POST" -> MockResponse().setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                request.path == "/sync/last_activities" -> MockResponse().setBody("""{"movies":{"watchlisted_at":"2026-02-01T00:00:00.000Z"},"shows":{"watchlisted_at":"2026-02-01T00:00:00.000Z"},"lists":{"updated_at":"2026-02-01T00:00:00.000Z"}}""")
                request.path?.startsWith("/sync/watchlist") == true && request.method == "GET" -> {
                    if (pauseNextWatchlistGet.get()) {
                        syncPausedInGet.countDown()
                        releaseSyncGet.await(5, TimeUnit.SECONDS)
                    }
                    MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                }
                request.path?.startsWith("/users/me/lists") == true -> MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                request.path == "/oauth/device/token" -> MockResponse().setBody("""{"access_token":"tok_b","refresh_token":"ref_b","expires_in":7776000,"created_at":1760000010}""")
                request.path == "/users/settings" -> MockResponse().setBody("""{"user":{"ids":{"slug":"account_b"}}}""")
                else -> MockResponse().setResponseCode(404)
            }
        }

        val m1 = MetaPreview("tt7770001", "movie", "Account A Mirror")
        val m2 = MetaPreview("tt7770002", "movie", "Watched Mid-Sync Mirror")
        assertEquals(WatchlistToggleResult.Synced, client.watchlist.toggleWatchlist(m1, add = true))
        assertEquals(WatchlistToggleResult.Synced, client.watchlist.toggleWatchlist(m2, add = true))

        pauseNextWatchlistGet.set(true)
        val syncAJob = launch(Dispatchers.IO) { client.watchlist.syncWatchlistAndLists(forceRefresh = true) }
        assertTrue(syncPausedInGet.await(5, TimeUnit.SECONDS))

        clock.addAndGet(5_000L)
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(m2, 45_000L, 1_000_000L))

        releaseSyncGet.countDown()
        syncAJob.join()

        val m2AfterSync = client.library.observeItem(m2.id).first()!!
        assertFalse(m2AfterSync.removed)
        assertEquals(45_000L, m2AfterSync.state.timeOffsetMs)

        pauseNextWatchlistGet.set(false)
        assertEquals(WatchlistToggleResult.Synced, client.watchlist.toggleWatchlist(m1, add = true))
        assertTrue(client.account.pollTraktDeviceAuth("dev_b") is TraktDevicePollResult.Authorized)
        assertEquals(0, client.watchlist.syncWatchlistAndLists(forceRefresh = true).stremioMirrorsRemoved)
        assertFalse(client.library.observeItem(m1.id).first()!!.removed)
    }

    @Test
    fun progressUnloadSemantics_75PercentKeepsResumeOffsetWhile90PercentAndExplicitMarkClearIt() = runTest {
        val movie75 = MetaPreview("tt1110075", "movie", "Movie 75")
        val dur = 100_000L
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(movie75, 0L, dur, isNewPlaySession = true))
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(movie75, 40_000L, dur))
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(movie75, 75_000L, dur))
        assertEquals(1, client.library.observeItem(movie75.id).first()!!.state.timesWatched)
        assertEquals(75_000L, client.library.observeItem(movie75.id).first()!!.state.timeOffsetMs)

        assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(movie75, 75_000L, dur))
        assertEquals(75_000L, client.library.observeItem(movie75.id).first()!!.state.timeOffsetMs)

        // Resuming playback re-opens the play session; unloading past 90% clears resume offset.
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(movie75, 92_000L, dur))
        assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(movie75, 92_000L, dur))
        assertEquals(0L, client.library.observeItem(movie75.id).first()!!.state.timeOffsetMs)

        val movieExplicit = MetaPreview("tt1110050", "movie", "Movie Explicit")
        client.library.recordPlaybackProgress(movieExplicit, 0L, dur, isNewPlaySession = true)
        client.library.recordPlaybackProgress(movieExplicit, 50_000L, dur)
        client.library.markWatched(movieExplicit, watched = true)
        client.library.finishPlaybackSession(movieExplicit, 50_000L, dur)
        assertEquals(0L, client.library.observeItem(movieExplicit.id).first()!!.state.timeOffsetMs)
    }

    // --- Round 6 S-B & Fix #6: Online-only episode watch + compatible episode order protection ---

    @Test
    fun markEpisodeWatched_offlineReturnsOfflineAndPartialOrderRefusesWithoutErasingRemoteBits() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val allEpisodes = listOf("tt6600001:1:1", "tt6600001:1:2", "tt6600001:1:3")
        val remoteBf = StremioWatchedBitfield.constructEmpty(allEpisodes).apply {
            setVideo("tt6600001:1:1", true)
        }.serialize()!!
        val putBodies = CopyOnWriteArrayList<String>()

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/datastoreGet" -> MockResponse().setBody(
                    """{"result":[{"_id":"tt6600001","name":"Partial Meta Series","type":"series","removed":false,"temp":false,"_ctime":"2025-01-01T00:00:00.000Z","_mtime":"2026-01-01T00:00:00.000Z","state":{"timesWatched":1,"flaggedWatched":0,"timeOffset":0,"duration":100000,"watched":"$remoteBf"}}]}""",
                )
                "/api/datastorePut" -> {
                    putBodies.add(request.body.readUtf8())
                    MockResponse().setBody("""{"result":{"success":true}}""")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        val metaServer = MockWebServer().apply { start() }
        val metaOnline = AtomicBoolean(false)
        metaServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (!metaOnline.get()) return MockResponse().setResponseCode(503)
                return MockResponse().setBody(
                    """{"meta":{"id":"tt6600001","type":"series","name":"Partial Meta Series","videos":[{"id":"tt6600001:1:1","season":1,"episode":1},{"id":"tt6600001:1:2","season":1,"episode":2},{"id":"tt6600001:1:3","season":1,"episode":3}]}}""",
                )
            }
        }
        try {
            val addon = AddonDescriptor(transportUrl = metaServer.url("/manifest.json").toString(), manifest = AddonManifest("meta.addon", "1.0.0", "Meta", types = listOf("series"), resources = listOf(ManifestResource("meta"))))
            db.installedAddonDao().insertAll(listOf(InstalledAddonEntity(addon.transportUrl, "meta.addon", 0, json.encodeToString(AddonDescriptor.serializer(), addon), clock.get())))

            val series = MetaPreview("tt6600001", "series", "Partial Meta Series")

            // S-B & Round 8 Note: Episode order unavailable (meta 503) -> Offline, 0 PUTs, Room unchanged,
            // whether caller omits order OR supplies an order that cannot be verified while metadata is offline!
            assertEquals(LibraryWriteResult.Offline, client.library.markEpisodeWatched(series, videoId = "tt6600001:1:2", watched = true))
            assertEquals(
                LibraryWriteResult.Offline,
                client.library.markEpisodeWatched(series, videoId = "tt6600001:1:2", orderedVideoIds = listOf("tt6600001:1:2", "tt6600001:1:3"), watched = true),
            )
            assertEquals(0, putBodies.size)
            assertNull(client.library.observeItem(series.id).first())

            // With metadata online: partial order [ep2, ep3] missing anchor ep1 -> NotSaved("incompatible_episode_order"), 0 PUTs!
            metaOnline.set(true)
            assertEquals(
                LibraryWriteResult.NotSaved("incompatible_episode_order"),
                client.library.markEpisodeWatched(series, videoId = "tt6600001:1:2", orderedVideoIds = listOf("tt6600001:1:2", "tt6600001:1:3"), watched = true),
            )
            assertEquals("Partial order must NEVER PUT and erase ep1", 0, putBodies.size)
            assertNull(client.library.observeItem(series.id).first())

            // Compatible full order [ep1, ep2, ep3] verified against metadata -> Saved, preserves ep1 AND sets ep2!
            assertEquals(
                LibraryWriteResult.Saved,
                client.library.markEpisodeWatched(series, videoId = "tt6600001:1:2", orderedVideoIds = allEpisodes, watched = true),
            )
            assertEquals(1, putBodies.size)
            val saved = client.library.observeItem(series.id).first()!!
            val bf = StremioWatchedBitfield.constructAndResize(saved.state.watchedBitfield, allEpisodes)
            assertTrue("Remote ep1 bit must be preserved", bf.getVideo("tt6600001:1:1"))
            assertTrue("Newly marked ep2 bit must be set", bf.getVideo("tt6600001:1:2"))
            assertFalse(bf.getVideo("tt6600001:1:3"))
        } finally {
            metaServer.shutdown()
        }
    }

    // --- Round 8 Fix #1: Stremio runs BEFORE Trakt; Stremio failure leaves Room & Trakt 100% untouched ---

    @Test
    fun toggleWatchlistResultTable_coversAllStremioByTraktCombinations() {
        val stremioCases = listOf(
            LibraryWriteResult.Saved,
            LibraryWriteResult.SavedWithoutEpisodeBitfield("meta_unreachable"),
            LibraryWriteResult.Throttled,
            LibraryWriteResult.Offline,
            LibraryWriteResult.SessionChanged,
            LibraryWriteResult.PlaySessionClosed,
            LibraryWriteResult.NotSaved("credentials_unreadable"),
        )
        val traktCases = listOf<DefaultVelvetDataClient.TraktMutationSendResult?>(
            null,
            DefaultVelvetDataClient.TraktMutationSendResult.SUCCEEDED,
            DefaultVelvetDataClient.TraktMutationSendResult.ALREADY_HANDLED,
            DefaultVelvetDataClient.TraktMutationSendResult.QUEUED_OFFLINE,
            DefaultVelvetDataClient.TraktMutationSendResult.UNMATCHED,
            DefaultVelvetDataClient.TraktMutationSendResult.SESSION_CHANGED,
            DefaultVelvetDataClient.TraktMutationSendResult.Rejected("account_limit"),
            DefaultVelvetDataClient.TraktMutationSendResult.DROPPED_OTHER_ACCOUNT,
        )
        for (stremio in stremioCases) {
            for (trakt in traktCases) {
                val actual = DefaultVelvetDataClient.mapToggleWatchlistResult("tt_tbl", stremio, trakt)
                val expected = when (stremio) {
                    LibraryWriteResult.Offline -> WatchlistToggleResult.Offline
                    LibraryWriteResult.SessionChanged -> WatchlistToggleResult.SessionChanged
                    LibraryWriteResult.PlaySessionClosed -> WatchlistToggleResult.NotSaved("play_session_closed")
                    is LibraryWriteResult.NotSaved -> WatchlistToggleResult.NotSaved(stremio.reason)
                    LibraryWriteResult.Saved,
                    is LibraryWriteResult.SavedWithoutEpisodeBitfield,
                    LibraryWriteResult.Throttled,
                    -> when (trakt) {
                        null,
                        DefaultVelvetDataClient.TraktMutationSendResult.SUCCEEDED,
                        DefaultVelvetDataClient.TraktMutationSendResult.ALREADY_HANDLED,
                        -> WatchlistToggleResult.Synced
                        DefaultVelvetDataClient.TraktMutationSendResult.QUEUED_OFFLINE -> WatchlistToggleResult.QueuedOffline
                        DefaultVelvetDataClient.TraktMutationSendResult.UNMATCHED -> WatchlistToggleResult.UnmatchedOnTrakt("tt_tbl")
                        DefaultVelvetDataClient.TraktMutationSendResult.SESSION_CHANGED,
                        DefaultVelvetDataClient.TraktMutationSendResult.DROPPED_OTHER_ACCOUNT,
                        -> WatchlistToggleResult.SessionChanged
                        is DefaultVelvetDataClient.TraktMutationSendResult.Rejected -> WatchlistToggleResult.RejectedByTrakt("tt_tbl", trakt.reason)
                    }
                }
                assertEquals("Table mismatch for stremio=$stremio, trakt=$trakt", expected, actual)
            }
        }
    }

    @Test
    fun toggleWatchlist_traktConnectedWithStremio503ReturnsOfflineForAddAndRemove() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val traktPosts = AtomicInteger(0)
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                "/api/datastorePut" -> MockResponse().setResponseCode(503)
                else -> MockResponse().setResponseCode(404)
            }
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                traktPosts.incrementAndGet()
                return when (request.path) {
                    "/sync/watchlist" -> MockResponse().setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                    "/sync/watchlist/remove" -> MockResponse().setBody("""{"deleted":{"movies":1,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val movie = MetaPreview("tt_r7_b1", "movie", "Dual Write Failure")
        assertEquals(
            "Stremio 503 on add must return Offline before touching Trakt or Room",
            WatchlistToggleResult.Offline,
            client.watchlist.toggleWatchlist(movie, add = true),
        )
        assertEquals("Zero Trakt POSTs allowed when Stremio fails", 0, traktPosts.get())
        assertNull(client.library.observeItem(movie.id).first())
        assertFalse("Local watchlist_items must stay untouched on Stremio 503 add", client.watchlist.observeIsOnWatchlist(movie.type, movie.id).first())
        assertEquals(0, db.offlineMutationDao().getPendingCount())

        // Seed existing watchlist item & remote row for remove test; Stremio 503 must leave BOTH untouched!
        val seededWatchlistItem = WatchlistItem(
            id = movie.id,
            type = "movie",
            title = movie.name,
            poster = null,
            ids = TraktMediaIds(imdb = movie.id),
            listedAtEpochMs = clock.get(),
            source = WatchlistSource.TRAKT,
        )
        db.watchlistDao().upsert(
            WatchlistItemEntity(
                // Rows are stored under their (type, id) key.
                id = seededWatchlistItem.key.storageKey,
                type = seededWatchlistItem.type,
                title = seededWatchlistItem.title,
                year = seededWatchlistItem.year,
                poster = seededWatchlistItem.poster,
                listedAtEpochMs = seededWatchlistItem.listedAtEpochMs,
                source = seededWatchlistItem.source.name,
                itemJson = json.encodeToString(WatchlistItem.serializer(), seededWatchlistItem),
            ),
        )
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/datastoreGet" -> MockResponse().setBody(
                    """{"result":[{"_id":"tt_r7_b1","name":"Dual Write Failure","type":"movie","removed":false,"temp":false,"_ctime":"2025-01-01T00:00:00.000Z","_mtime":"2026-01-01T00:00:00.000Z","state":{"timesWatched":0,"flaggedWatched":0,"timeOffset":0,"duration":100000}}]}""",
                )
                "/api/datastorePut" -> MockResponse().setResponseCode(503)
                else -> MockResponse().setResponseCode(404)
            }
        }
        assertEquals(
            "Stremio 503 on remove must return Offline before touching Trakt or Room",
            WatchlistToggleResult.Offline,
            client.watchlist.toggleWatchlist(movie, add = false),
        )
        assertEquals("Zero Trakt POSTs allowed when Stremio fails on remove", 0, traktPosts.get())
        assertTrue("Existing local watchlist_items row must stay intact on Stremio 503 remove", client.watchlist.observeIsOnWatchlist(movie.type, movie.id).first())
        assertEquals(0, db.offlineMutationDao().getPendingCount())
    }

    // --- Round 7 Blocker #2 & Should Fix #8: 409 then history 503 persists conflict across replay and parks after expiry ---

    @Test
    fun trakt409ThenHistory503_persistsConflictAcrossReplayAndParksAfterExpiry() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val t0 = clock.get()
        val expiresAt = t0 + 3_600_000L
        val historyCalls = AtomicInteger(0)
        val stopPosts = AtomicInteger(0)
        val historyOnline = AtomicBoolean(false)

        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/scrobble/stop" -> {
                    stopPosts.incrementAndGet()
                    MockResponse()
                        .setResponseCode(409)
                        .setBody("""{"watched_at":"${Instant.ofEpochMilli(t0)}","expires_at":"${Instant.ofEpochMilli(expiresAt)}"}""")
                }
                request.path?.startsWith("/sync/history") == true -> {
                    historyCalls.incrementAndGet()
                    if (!historyOnline.get()) {
                        MockResponse().setResponseCode(503)
                    } else {
                        MockResponse()
                            .setHeader("X-Pagination-Page-Count", "1")
                            .setBody(
                                """[
                                    {"id":9401,"watched_at":"${Instant.ofEpochMilli(t0)}","type":"movie","movie":{"ids":{"imdb":"tt_r7_409"}}},
                                    {"id":9402,"watched_at":"${Instant.ofEpochMilli(t0)}","type":"movie","movie":{"ids":{"imdb":"tt_r7_409"}}}
                                ]""",
                            )
                    }
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        val req = TraktScrobbleRequest(TraktScrobbleAction.STOP, TraktMediaType.MOVIE, TraktMediaIds(imdb = "tt_r7_409"), progressPercent = 95.0, sessionId = "r7-409-503", occurredAtEpochMs = t0)
        // Direct 409 followed by history lookup 503 -> MUST persist unresolvedConflict BEFORE lookup!
        assertTrue(client.scrobble.scrobble(req) is ScrobbleExecutionResult.QueuedOffline)
        assertEquals(1, stopPosts.get())
        assertEquals(1, historyCalls.get())
        assertEquals(1, db.offlineMutationDao().getPendingCount())

        // Replay #1 (before expiresAt): history returns TWO tied entries -> MUST stay pending, NEVER claim!
        historyOnline.set(true)
        val flushBeforeExpiry = client.account.flushOfflineQueue()
        assertEquals(0, flushBeforeExpiry.succeeded)
        assertEquals(1, flushBeforeExpiry.failed)
        assertEquals("Must not re-POST on unresolved 409 tie", 1, stopPosts.get())
        assertEquals(2, historyCalls.get())
        assertFalse(db.consumedTraktHistoryDao().exists("trakt:alice:9401"))
        assertFalse(db.consumedTraktHistoryDao().exists("trakt:alice:9402"))
        assertEquals(1, db.offlineMutationDao().getPendingCount())

        // Replay #2 (after conflictExpiresAt): still ambiguous -> PARKS the conflict (keeps row visible)!
        clock.set(expiresAt + 1_000L)
        val flushAtExpiry = client.account.flushOfflineQueue()
        assertEquals(0, flushAtExpiry.succeeded)
        assertEquals(0, flushAtExpiry.failed)
        assertEquals(1, flushAtExpiry.skippedByGuard)
        assertEquals(3, historyCalls.get())
        val parkedRow = db.offlineMutationDao().getAllPending().single()
        assertEquals("scrobble_conflict_parked", parkedRow.lastError)

        // Replay #3: parked conflict makes ZERO history GETs while remaining visible!
        val flushAfterParked = client.account.flushOfflineQueue()
        assertEquals(0, flushAfterParked.succeeded)
        assertEquals(0, flushAfterParked.failed)
        assertEquals(1, flushAfterParked.skippedByGuard)
        assertEquals("Parked 409 must NOT issue another history GET on subsequent flushes", 3, historyCalls.get())
        assertEquals(1, db.offlineMutationDao().getPendingCount())
    }

    // --- Round 8 Fix #4: HTTP 409 without expires_at parks after default 24h deadline ---

    @Test
    fun trakt409WithoutExpiresAt_parksAfter24HoursDefaultDeadline() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val t0 = clock.get()
        val historyCalls = AtomicInteger(0)
        val stopPosts = AtomicInteger(0)

        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/scrobble/stop" -> {
                    stopPosts.incrementAndGet()
                    // 409 omits expires_at completely!
                    MockResponse()
                        .setResponseCode(409)
                        .setBody("""{"watched_at":"${Instant.ofEpochMilli(t0)}"}""")
                }
                request.path?.startsWith("/sync/history") == true -> {
                    historyCalls.incrementAndGet()
                    MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        val req = TraktScrobbleRequest(TraktScrobbleAction.STOP, TraktMediaType.MOVIE, TraktMediaIds(imdb = "tt_r8_409_noexp"), progressPercent = 95.0, sessionId = "r8-409-noexp", occurredAtEpochMs = t0)
        assertTrue(client.scrobble.scrobble(req) is ScrobbleExecutionResult.QueuedOffline)
        assertEquals(1, stopPosts.get())
        assertEquals(1, historyCalls.get())

        // At +23h: still before 24h fallback deadline -> stays pending.
        clock.set(t0 + 23L * 60L * 60L * 1000L)
        val flushBefore24h = client.account.flushOfflineQueue()
        assertEquals(1, flushBefore24h.failed)
        assertEquals(0, flushBefore24h.skippedByGuard)
        assertEquals(2, historyCalls.get())

        // At +24h + 1s: parks via default 24h deadline instead of looping forever!
        clock.set(t0 + 24L * 60L * 60L * 1000L + 1_000L)
        val flushAfter24h = client.account.flushOfflineQueue()
        assertEquals(0, flushAfter24h.failed)
        assertEquals(1, flushAfter24h.skippedByGuard)
        assertEquals(3, historyCalls.get())
        assertEquals("scrobble_conflict_parked", db.offlineMutationDao().getAllPending().single().lastError)

        // Subsequent flush makes ZERO history GETs.
        assertEquals(1, client.account.flushOfflineQueue().skippedByGuard)
        assertEquals(3, historyCalls.get())
    }

    // --- Round 7 Blocker #3 & Should Fix #7: Shifted partial order refuses & HTTP 200 videos=[] returns NotSaved ---

    @Test
    fun markEpisodeWatched_shiftedPartialOrderRefusesWithoutErasingAndEmptyVideosReturnsNotSaved() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val fullOrder = listOf("tt_r7_shift:1:1", "tt_r7_shift:1:2", "tt_r7_shift:1:3", "tt_r7_shift:1:4")
        val remoteBf = StremioWatchedBitfield.constructEmpty(fullOrder).apply {
            setVideo("tt_r7_shift:1:2", true)
            setVideo("tt_r7_shift:1:4", true)
        }.serialize()!!
        val putCount = AtomicInteger(0)

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/datastoreGet" -> MockResponse().setBody(
                    """{"result":[{"_id":"tt_r7_shift","name":"Shifted Series","type":"series","removed":false,"temp":false,"_ctime":"2025-01-01T00:00:00.000Z","_mtime":"2026-01-01T00:00:00.000Z","state":{"timesWatched":2,"flaggedWatched":0,"timeOffset":0,"duration":100000,"watched":"$remoteBf"}}]}""",
                )
                "/api/datastorePut" -> {
                    putCount.incrementAndGet()
                    MockResponse().setBody("""{"result":{"success":true}}""")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        val metaServer = MockWebServer().apply { start() }
        metaServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path?.contains("tt_r7_shift") == true -> MockResponse().setBody(
                    """{"meta":{"id":"tt_r7_shift","type":"series","name":"Shifted Series","videos":[{"id":"tt_r7_shift:1:1","season":1,"episode":1},{"id":"tt_r7_shift:1:2","season":1,"episode":2},{"id":"tt_r7_shift:1:3","season":1,"episode":3},{"id":"tt_r7_shift:1:4","season":1,"episode":4}]}}""",
                )
                request.path?.contains("tt_r7_empty_vids") == true -> MockResponse().setBody(
                    """{"meta":{"id":"tt_r7_empty_vids","type":"series","name":"Empty Videos Series","videos":[]}}""",
                )
                else -> MockResponse().setResponseCode(404)
            }
        }
        try {
            val addon = AddonDescriptor(transportUrl = metaServer.url("/manifest.json").toString(), manifest = AddonManifest("meta.r7", "1.0.0", "Meta R7", types = listOf("series"), resources = listOf(ManifestResource("meta"))))
            db.installedAddonDao().insertAll(listOf(InstalledAddonEntity(addon.transportUrl, "meta.r7", 0, json.encodeToString(AddonDescriptor.serializer(), addon), clock.get())))

            val series = MetaPreview("tt_r7_shift", "series", "Shifted Series")
            // Blocker #3: Episodes 2 and 4 watched; partial order [1,3,4] unwatching ep1 MUST refuse!
            assertEquals(
                LibraryWriteResult.NotSaved("incompatible_episode_order"),
                client.library.markEpisodeWatched(
                    series,
                    videoId = "tt_r7_shift:1:1",
                    orderedVideoIds = listOf("tt_r7_shift:1:1", "tt_r7_shift:1:3", "tt_r7_shift:1:4"),
                    watched = false,
                ),
            )
            assertEquals("Shifted partial order [1,3,4] must NEVER PUT and erase ep2", 0, putCount.get())

            // Full metadata order succeeds and preserves ep2 and ep4!
            assertEquals(
                LibraryWriteResult.Saved,
                client.library.markEpisodeWatched(series, videoId = "tt_r7_shift:1:1", watched = false),
            )
            assertEquals(1, putCount.get())
            val bf = StremioWatchedBitfield.constructAndResize(client.library.observeItem(series.id).first()!!.state.watchedBitfield, fullOrder)
            assertFalse(bf.getVideo("tt_r7_shift:1:1"))
            assertTrue("Episode 2 must remain watched", bf.getVideo("tt_r7_shift:1:2"))
            assertTrue("Episode 4 must remain watched", bf.getVideo("tt_r7_shift:1:4"))

            // Round 8 Fix #3: Even when metadata addon ITSELF shrinks pre-anchor episodes to [1, 3, 4]
            // and caller omits orderedVideoIds, tryConstructAndResize rejects offset > 0 ->
            // NotSaved("episode_order_changed") with ZERO PUTs and ep2/ep4 untouched!
            val shrunkMetaServer = MockWebServer().apply { start() }
            shrunkMetaServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setBody(
                    """{"meta":{"id":"tt_r7_shift","type":"series","name":"Shifted Series","videos":[{"id":"tt_r7_shift:1:1","season":1,"episode":1},{"id":"tt_r7_shift:1:3","season":1,"episode":3},{"id":"tt_r7_shift:1:4","season":1,"episode":4}]}}""",
                )
            }
            try {
                db.metaCacheDao().deleteAll()
                val shrunkAddon = AddonDescriptor(transportUrl = shrunkMetaServer.url("/manifest.json").toString(), manifest = AddonManifest("meta.r8.shrunk", "1.0.0", "Meta R8 Shrunk", types = listOf("series"), resources = listOf(ManifestResource("meta"))))
                db.installedAddonDao().deleteAll()
                db.installedAddonDao().insertAll(listOf(InstalledAddonEntity(shrunkAddon.transportUrl, "meta.r8.shrunk", 0, json.encodeToString(AddonDescriptor.serializer(), shrunkAddon), clock.get())))

                assertEquals(
                    LibraryWriteResult.NotSaved("episode_order_changed"),
                    client.library.markEpisodeWatched(series, videoId = "tt_r7_shift:1:1", watched = false),
                )
                assertEquals("Metadata-shrunk order [1,3,4] must NEVER PUT and erase ep2", 1, putCount.get())
            } finally {
                shrunkMetaServer.shutdown()
            }

            // Round 9 Fix #3: Inserting an episode before the anchor ([1,3,4]->[1,2,3,4], offset < 0)
            // MUST refuse markEpisodeWatched with NotSaved("episode_order_changed") and 0 PUTs, while
            // playback completion saves progress and leaves the remote watchedBitfield unchanged!
            val insertedBeforeAnchorBf = StremioWatchedBitfield.constructEmpty(
                listOf("tt_r9_ins:1:1", "tt_r9_ins:1:3", "tt_r9_ins:1:4"),
            ).apply {
                setVideo("tt_r9_ins:1:1", true)
                setVideo("tt_r9_ins:1:4", true)
            }.serialize()!!
            val insertedPuts = CopyOnWriteArrayList<String>()
            val insertedStremioDispatcher = stremioServer.dispatcher
            stremioServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/api/datastoreGet" -> MockResponse().setBody(
                        """{"result":[{"_id":"tt_r9_ins","name":"Inserted Series","type":"series","removed":false,"temp":false,"_ctime":"2025-01-01T00:00:00.000Z","_mtime":"2026-01-01T00:00:00.000Z","state":{"timesWatched":2,"flaggedWatched":0,"timeOffset":0,"duration":100000,"watched":"$insertedBeforeAnchorBf"}}]}""",
                    )
                    "/api/datastorePut" -> {
                        insertedPuts.add(request.body.readUtf8())
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            val insertedMetaServer = MockWebServer().apply { start() }
            insertedMetaServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setBody(
                    """{"meta":{"id":"tt_r9_ins","type":"series","name":"Inserted Series","videos":[{"id":"tt_r9_ins:1:1","season":1,"episode":1},{"id":"tt_r9_ins:1:2","season":1,"episode":2},{"id":"tt_r9_ins:1:3","season":1,"episode":3},{"id":"tt_r9_ins:1:4","season":1,"episode":4}]}}""",
                )
            }
            try {
                db.metaCacheDao().deleteAll()
                val insAddon = AddonDescriptor(transportUrl = insertedMetaServer.url("/manifest.json").toString(), manifest = AddonManifest("meta.r9.ins", "1.0.0", "Meta R9 Ins", types = listOf("series"), resources = listOf(ManifestResource("meta"))))
                db.installedAddonDao().deleteAll()
                db.installedAddonDao().insertAll(listOf(InstalledAddonEntity(insAddon.transportUrl, "meta.r9.ins", 0, json.encodeToString(AddonDescriptor.serializer(), insAddon), clock.get())))

                val insSeries = MetaPreview("tt_r9_ins", "series", "Inserted Series")
                assertEquals(
                    LibraryWriteResult.NotSaved("episode_order_changed"),
                    client.library.markEpisodeWatched(insSeries, videoId = "tt_r9_ins:1:2", watched = true),
                )
                assertEquals("Inserted pre-anchor episode must NEVER PUT on markEpisodeWatched", 0, insertedPuts.size)

                // Playback completion on ep2 (> 70%) still saves progress AND leaves remote bitfield unchanged!
                assertEquals(
                    LibraryWriteResult.Saved,
                    client.library.recordPlaybackProgress(insSeries, 0L, 100_000L, videoId = "tt_r9_ins:1:2", isNewPlaySession = true),
                )
                clock.addAndGet(80_000L)
                assertEquals(
                    LibraryWriteResult.SavedWithoutEpisodeBitfield("episode_order_changed"),
                    client.library.recordPlaybackProgress(insSeries, 80_000L, 100_000L, videoId = "tt_r9_ins:1:2"),
                )
                val afterComplete = client.library.observeItem(insSeries.id).first()!!
                assertEquals(80_000L, afterComplete.state.timeOffsetMs)
                assertEquals(1, afterComplete.state.flaggedWatched)
                assertEquals("Playback completion must preserve shifted remote bitfield verbatim", insertedBeforeAnchorBf, afterComplete.state.watchedBitfield)
            } finally {
                insertedMetaServer.shutdown()
                stremioServer.dispatcher = insertedStremioDispatcher
            }

            // Restore full-order addon for Should Fix #7 test.
            db.metaCacheDao().deleteAll()
            db.installedAddonDao().deleteAll()
            db.installedAddonDao().insertAll(listOf(InstalledAddonEntity(addon.transportUrl, "meta.r7", 0, json.encodeToString(AddonDescriptor.serializer(), addon), clock.get())))

            // Should Fix #7: HTTP 200 metadata with videos=[] MUST return NotSaved("episode_order_unavailable"), NOT Offline!
            assertEquals(
                LibraryWriteResult.NotSaved("episode_order_unavailable"),
                client.library.markEpisodeWatched(
                    MetaPreview("tt_r7_empty_vids", "series", "Empty Videos Series"),
                    videoId = "tt_r7_empty_vids:1:1",
                    watched = true,
                ),
            )
        } finally {
            metaServer.shutdown()
        }
    }

    // --- Round 8 S-C & S-D: finishPlaybackSession idempotency & no blind PUT-only retries ---

    @Test
    fun finishPlaybackSession_isIdempotentPerPlaySessionAndFailedPutRetainsPendingElapsed() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        var remoteItemJson: String? = null
        val getCount = AtomicInteger(0)
        val putCount = AtomicInteger(0)
        val failNextPut = AtomicBoolean(false)

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/datastoreGet" -> {
                        getCount.incrementAndGet()
                        val arr = remoteItemJson?.let { "[$it]" } ?: "[]"
                        MockResponse().setBody("""{"result":$arr}""")
                    }
                    "/api/datastorePut" -> {
                        putCount.incrementAndGet()
                        if (failNextPut.get()) {
                            MockResponse().setResponseCode(503)
                        } else {
                            val parsed = json.parseToJsonElement(body).jsonObject["changes"]?.jsonArray?.firstOrNull()
                            if (parsed != null) remoteItemJson = parsed.toString()
                            MockResponse().setBody("""{"result":{"success":true}}""")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val movie = MetaPreview("tt_r8_sc", "movie", "Idempotent Finish Movie")
        val duration = 3_600_000L

        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(movie, 0L, duration, isNewPlaySession = true))
        for (sec in 1..20) {
            clock.addAndGet(1_000L)
            assertEquals(LibraryWriteResult.Throttled, client.library.recordPlaybackProgress(movie, sec * 1_000L, duration))
        }
        // Failed progress PUT at 30s keeps pending elapsed time locally until a positive PUT ACK.
        for (sec in 21..29) {
            clock.addAndGet(1_000L)
            assertEquals(LibraryWriteResult.Throttled, client.library.recordPlaybackProgress(movie, sec * 1_000L, duration))
        }
        failNextPut.set(true)
        clock.addAndGet(1_000L)
        assertEquals(LibraryWriteResult.Offline, client.library.recordPlaybackProgress(movie, 30_000L, duration))

        // First finishPlaybackSession succeeds, flushing the retained 35s and closing the play session.
        failNextPut.set(false)
        clock.addAndGet(5_000L)
        assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(movie, 35_000L, duration))
        assertEquals(35_000L, client.library.observeItem(movie.id).first()!!.state.timeWatchedMs)
        val getsAfterFirstFinish = getCount.get()
        val putsAfterFirstFinish = putCount.get()

        // S-C: Duplicate finishPlaybackSession for the same closed play session is a no-op (0 extra GETs/PUTs)!
        assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(movie, 35_000L, duration))
        assertEquals(getsAfterFirstFinish, getCount.get())
        assertEquals(putsAfterFirstFinish, putCount.get())
        assertEquals(35_000L, client.library.observeItem(movie.id).first()!!.state.timeWatchedMs)

        // New playback progress re-opens the play session so a later finishPlaybackSession sends again.
        clock.addAndGet(30_000L)
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(movie, 45_000L, duration, isSeek = true))
        clock.addAndGet(5_000L)
        assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(movie, 50_000L, duration))
        assertEquals(putsAfterFirstFinish + 2, putCount.get())
        assertEquals(40_000L, client.library.observeItem(movie.id).first()!!.state.timeWatchedMs)
    }

    @Test
    fun stremioLibraryPutFailure_doesNotBlindRetryAndNextWriteFetchesFreshRemoteRow() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val getCount = AtomicInteger(0)
        val putCount = AtomicInteger(0)
        val putBodies = CopyOnWriteArrayList<String>()
        val failPut = AtomicBoolean(true)
        val remoteRemoved = AtomicBoolean(false)

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/datastoreGet" -> {
                        getCount.incrementAndGet()
                        MockResponse().setBody(
                            """{"result":[{"_id":"tt_r8_sd","name":"No Blind Retry","type":"movie","removed":${remoteRemoved.get()},"temp":false,"_ctime":"2025-01-01T00:00:00.000Z","_mtime":"2026-01-01T00:00:00.000Z","state":{"timesWatched":1,"flaggedWatched":0,"timeOffset":10000,"duration":100000}}]}""",
                        )
                    }
                    "/api/datastorePut" -> {
                        putCount.incrementAndGet()
                        putBodies.add(body)
                        if (failPut.get()) MockResponse().setResponseCode(503)
                        else MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val movie = MetaPreview("tt_r8_sd", "movie", "No Blind Retry")
        // S-D: Single PUT attempt fails with 503 -> returns Offline immediately with ZERO blind PUT-only retry!
        assertEquals(LibraryWriteResult.Offline, client.library.markWatched(movie, watched = true))
        assertEquals(1, getCount.get())
        assertEquals("S-D must perform exactly 1 PUT with zero automatic retries", 1, putCount.get())
        assertNull(client.library.observeItem(movie.id).first())

        // Another device removes the title remotely while Velvet is offline.
        remoteRemoved.set(true)
        failPut.set(false)

        // Next user write starts from a fresh GET and preserves removed=true (no resurrection!).
        assertEquals(LibraryWriteResult.Saved, client.library.markWatched(movie, watched = true))
        assertEquals(2, getCount.get())
        assertEquals(2, putCount.get())
        assertTrue("Fresh GET before next PUT must preserve remote removal", putBodies.last().contains("\"removed\":true"))
        assertTrue(client.library.observeItem(movie.id).first()!!.removed)
    }

    // --- Round 9 Fix #1: One-shot bodies + retryOnConnectionFailure(false) block OkHttp 503 Retry-After: 0 replays ---

    @Test
    fun okhttpWriteOneShot_503RetryAfterZeroNeverReplaysDatastorePutOrTraktPosts() = runTest {
        assertFalse(StremioAccountClient.defaultHttpClient().retryOnConnectionFailure)
        assertFalse(TraktClient.defaultHttpClient().retryOnConnectionFailure)

        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val putCount = AtomicInteger(0)
        val stopPostCount = AtomicInteger(0)
        val watchlistPostCount = AtomicInteger(0)
        val stremioPutMode = AtomicInteger(1) // 1=503 Retry-After:0 on 1st PUT then 200 if replayed, 2=200 OK

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/datastoreGet" -> MockResponse().setBody(
                    """{"result":[{"_id":"tt_r9_retry","name":"Retry After Zero","type":"movie","removed":false,"temp":false,"_ctime":"2025-01-01T00:00:00.000Z","_mtime":"2026-01-01T00:00:00.000Z","state":{"timesWatched":0,"flaggedWatched":0,"timeOffset":0,"duration":100000}}]}""",
                )
                "/api/datastorePut" -> {
                    if (stremioPutMode.get() == 2) {
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    } else if (putCount.incrementAndGet() == 1) {
                        MockResponse().setResponseCode(503).addHeader("Retry-After", "0")
                    } else {
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/scrobble/stop" -> {
                    if (stopPostCount.incrementAndGet() == 1) {
                        MockResponse().setResponseCode(503).addHeader("Retry-After", "0")
                    } else {
                        MockResponse().setBody("""{"id":9901,"action":"scrobble","progress":95.0}""")
                    }
                }
                "/sync/watchlist" -> {
                    if (watchlistPostCount.incrementAndGet() == 1) {
                        MockResponse().setResponseCode(503).addHeader("Retry-After", "0")
                    } else {
                        MockResponse().setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                    }
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        // GPT probe: datastorePut returning 503 + Retry-After: 0 MUST NOT be replayed by OkHttp!
        val movie = MetaPreview("tt_r9_retry", "movie", "Retry After Zero")
        assertEquals(LibraryWriteResult.Offline, client.library.markWatched(movie, watched = true))
        assertEquals("OkHttp must NOT replay one-shot datastorePut on 503 Retry-After: 0", 1, putCount.get())
        assertNull(client.library.observeItem(movie.id).first())

        // Trakt STOP scrobble returning 503 + Retry-After: 0 MUST NOT be replayed by OkHttp!
        val stopReq = TraktScrobbleRequest(TraktScrobbleAction.STOP, TraktMediaType.MOVIE, TraktMediaIds(imdb = "tt_r9_retry"), progressPercent = 95.0, sessionId = "r9-retry-s1", occurredAtEpochMs = clock.get())
        assertTrue(client.scrobble.scrobble(stopReq) is ScrobbleExecutionResult.QueuedOffline)
        assertEquals("OkHttp must NOT replay one-shot Trakt scrobble POST on 503 Retry-After: 0", 1, stopPostCount.get())

        // Trakt watchlist POST returning 503 + Retry-After: 0 MUST NOT be replayed by OkHttp!
        stremioPutMode.set(2)
        assertEquals(WatchlistToggleResult.QueuedOffline, client.watchlist.toggleWatchlist(movie, add = true))
        assertEquals("OkHttp must NOT replay one-shot Trakt watchlist POST on 503 Retry-After: 0", 1, watchlistPostCount.get())
    }

    // --- Round 9 Fix #2: Idempotent watch time per play session (GPT 240s sequence + lost-ack sequences) ---

    @Test
    fun watchTimeIdempotent_gpt240sSequenceAndLostAcksNeverOvercountOrFalselyComplete() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        var remoteItemJson: String? = null
        val putCall = AtomicInteger(0)

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/datastoreGet" -> {
                        val arr = remoteItemJson?.let { "[$it]" } ?: "[]"
                        MockResponse().setBody("""{"result":$arr}""")
                    }
                    "/api/datastorePut" -> {
                        val parsed = json.parseToJsonElement(body).jsonObject["changes"]?.jsonArray?.firstOrNull()
                        when (putCall.incrementAndGet()) {
                            2, 3 -> {
                                // Ticks 30s and 60s: genuine 503 failures (NOT stored on server).
                                MockResponse().setResponseCode(503)
                            }
                            4, 6, 8 -> {
                                // Tick 90s (#4), tick 150s (#6), and finish 190s (#8): server STORES row, then ACK drops with 502!
                                if (parsed != null) remoteItemJson = parsed.toString()
                                MockResponse().setResponseCode(502)
                            }
                            else -> {
                                if (parsed != null) remoteItemJson = parsed.toString()
                                MockResponse().setBody("""{"result":{"success":true}}""")
                            }
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val movie = MetaPreview("tt_r9_wt", "movie", "240s Idempotent Watch Time")
        val duration = 240_000L // 70% completion threshold = 168_000ms

        // t=0: PUT #1 succeeds (baseline = 0).
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(movie, 0L, duration, isNewPlaySession = true))

        // t=1..30s: PUT #2 fails 503 (not stored).
        for (sec in 1..29) {
            clock.addAndGet(1_000L)
            assertEquals(LibraryWriteResult.Throttled, client.library.recordPlaybackProgress(movie, sec * 1_000L, duration))
        }
        clock.addAndGet(1_000L)
        assertEquals(LibraryWriteResult.Offline, client.library.recordPlaybackProgress(movie, 30_000L, duration))

        // t=31..60s: PUT #3 fails 503 (not stored).
        for (sec in 31..59) {
            clock.addAndGet(1_000L)
            assertEquals(LibraryWriteResult.Throttled, client.library.recordPlaybackProgress(movie, sec * 1_000L, duration))
        }
        clock.addAndGet(1_000L)
        assertEquals(LibraryWriteResult.Offline, client.library.recordPlaybackProgress(movie, 60_000L, duration))

        // t=61..90s: PUT #4 STORED on server (90_000ms), ACK lost (502)!
        for (sec in 61..89) {
            clock.addAndGet(1_000L)
            assertEquals(LibraryWriteResult.Throttled, client.library.recordPlaybackProgress(movie, sec * 1_000L, duration))
        }
        clock.addAndGet(1_000L)
        assertEquals(LibraryWriteResult.Offline, client.library.recordPlaybackProgress(movie, 90_000L, duration))

        // t=91..120s: PUT #5 succeeds -> MUST be 120_000ms (NOT 210_000ms!) and NOT marked watched!
        for (sec in 91..119) {
            clock.addAndGet(1_000L)
            assertEquals(LibraryWriteResult.Throttled, client.library.recordPlaybackProgress(movie, sec * 1_000L, duration))
        }
        clock.addAndGet(1_000L)
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(movie, 120_000L, duration))
        val at120 = client.library.observeItem(movie.id).first()!!
        assertEquals("GPT probe: 120s playback must yield 120s timeWatched, not 210s", 120_000L, at120.state.timeWatchedMs)
        assertEquals(120_000L, at120.state.overallTimeWatchedMs)
        assertEquals("240s movie at 120s must NOT be falsely marked watched", 0, at120.state.timesWatched)
        assertEquals(0, at120.state.flaggedWatched)

        // Earlier lost-ack sequence: t=121..150s stores 150s then loses ACK (#6);
        // retries stay throttled for 30s (even across 70% at 169s!), then t=180s succeeds (#7) at exact 180s!
        for (sec in 121..149) {
            clock.addAndGet(1_000L)
            assertEquals(LibraryWriteResult.Throttled, client.library.recordPlaybackProgress(movie, sec * 1_000L, duration))
        }
        clock.addAndGet(1_000L)
        assertEquals(LibraryWriteResult.Offline, client.library.recordPlaybackProgress(movie, 150_000L, duration))
        for (sec in 151..179) {
            clock.addAndGet(1_000L)
            assertEquals(LibraryWriteResult.Throttled, client.library.recordPlaybackProgress(movie, sec * 1_000L, duration))
        }
        clock.addAndGet(1_000L)
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(movie, 180_000L, duration))
        val at180 = client.library.observeItem(movie.id).first()!!
        assertEquals(180_000L, at180.state.timeWatchedMs)
        assertEquals(180_000L, at180.state.overallTimeWatchedMs)
        assertEquals(1, at180.state.timesWatched)
        assertEquals(1, at180.state.flaggedWatched)

        // Finish at 190s: first finish (#8) stores 190s then loses ACK (502); retry (#9) succeeds at exact 190s!
        clock.addAndGet(10_000L)
        assertEquals(LibraryWriteResult.Offline, client.library.finishPlaybackSession(movie, 190_000L, duration))
        assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(movie, 190_000L, duration))
        val at190 = client.library.observeItem(movie.id).first()!!
        assertEquals(190_000L, at190.state.timeWatchedMs)
        assertEquals(190_000L, at190.state.overallTimeWatchedMs)
        assertEquals(1, at190.state.timesWatched)
    }

    // --- Round 10 Fix #1: Rewatch / new-play reset persists across failed opening GET or PUT ---

    @Test
    fun rewatchAfterFailedOpeningWrite_appliesNewSessionResetOnceAcrossProgressAndFinish() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val remoteById = Collections.synchronizedMap(mutableMapOf<String, String>())
        val failNextGet = AtomicBoolean(false)
        val failNextPut = AtomicBoolean(false)
        val loseNextPutAckAfterStore = AtomicBoolean(false)

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/datastoreGet" -> {
                        if (failNextGet.compareAndSet(true, false)) {
                            MockResponse().setResponseCode(503)
                        } else {
                            val matched = synchronized(remoteById) { remoteById.entries.filter { (k, _) -> body.contains("\"$k\"") }.map { it.value } }
                            MockResponse().setBody("""{"result":[${matched.joinToString(",")}]}""")
                        }
                    }
                    "/api/datastorePut" -> {
                        val parsed = json.parseToJsonElement(body).jsonObject["changes"]?.jsonArray?.firstOrNull()
                        val id = parsed?.jsonObject?.get("_id")?.toString()?.trim('"')
                        when {
                            failNextPut.compareAndSet(true, false) -> MockResponse().setResponseCode(503)
                            loseNextPutAckAfterStore.compareAndSet(true, false) -> {
                                if (id != null) remoteById[id] = parsed.toString()
                                MockResponse().setResponseCode(502)
                            }
                            else -> {
                                if (id != null) remoteById[id] = parsed.toString()
                                MockResponse().setBody("""{"result":{"success":true}}""")
                            }
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        // Case 1 (GPT probe #1): 65s play of 100s movie, then new play whose first GET fails,
        // finished at 10s -> MUST write timeWatched=10s, timeOffset=10s, NOT complete (timesWatched=0)!
        val m1 = MetaPreview("tt_r10_finish", "movie", "New Play Failed Opening GET")
        val dur = 100_000L
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(m1, 0L, dur, isNewPlaySession = true))
        clock.addAndGet(35_000L)
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(m1, 35_000L, dur))
        clock.addAndGet(30_000L)
        assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(m1, 65_000L, dur))
        assertEquals(65_000L, client.library.observeItem(m1.id).first()!!.state.timeWatchedMs)
        assertEquals(65_000L, client.library.observeItem(m1.id).first()!!.state.timeOffsetMs)

        // Start a brand-new play whose opening GET fails with 503!
        failNextGet.set(true)
        clock.addAndGet(30_000L)
        assertEquals(LibraryWriteResult.Offline, client.library.recordPlaybackProgress(m1, 0L, dur, isNewPlaySession = true))
        for (sec in 1..9) {
            clock.addAndGet(1_000L)
            assertEquals(LibraryWriteResult.Throttled, client.library.recordPlaybackProgress(m1, sec * 1_000L, dur))
        }
        clock.addAndGet(1_000L)
        assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(m1, 10_000L, dur))

        val afterFinish10 = client.library.observeItem(m1.id).first()!!
        assertEquals("Finish after failed opening GET must NOT add onto prior play's 65s", 10_000L, afterFinish10.state.timeWatchedMs)
        assertEquals(75_000L, afterFinish10.state.overallTimeWatchedMs)
        assertEquals("Finish must NOT restore prior play's 65s resume offset", 10_000L, afterFinish10.state.timeOffsetMs)
        assertEquals("10s new play must NOT be marked complete", 0, afterFinish10.state.timesWatched)
        assertEquals(0, afterFinish10.state.flaggedWatched)

        // Case 2 (GPT probe #2): Completed 1st viewing (timesWatched=1), rewatch opening PUT fails 503,
        // 2nd viewing plays past 70% -> MUST count as timesWatched=2 (not stuck at 1)!
        val m2 = MetaPreview("tt_r10_rewatch", "movie", "Rewatch Failed Opening PUT")
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(m2, 0L, dur, isNewPlaySession = true))
        clock.addAndGet(75_000L)
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(m2, 75_000L, dur))
        assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(m2, 95_000L, dur))
        assertEquals(1, client.library.observeItem(m2.id).first()!!.state.timesWatched)
        assertEquals(1, client.library.observeItem(m2.id).first()!!.state.flaggedWatched)

        failNextPut.set(true)
        clock.addAndGet(30_000L)
        assertEquals(LibraryWriteResult.Offline, client.library.recordPlaybackProgress(m2, 0L, dur, isNewPlaySession = true))
        // Next progress write at 30s applies the persisted new-session reset once (flaggedWatched=0, timeWatched=30s).
        clock.addAndGet(30_000L)
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(m2, 30_000L, dur))
        val midRewatch = client.library.observeItem(m2.id).first()!!
        assertEquals(30_000L, midRewatch.state.timeWatchedMs)
        assertEquals(0, midRewatch.state.flaggedWatched)
        assertEquals(1, midRewatch.state.timesWatched)
        // Crossing 70% completes the 2nd viewing -> timesWatched == 2!
        clock.addAndGet(45_000L)
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(m2, 75_000L, dur))
        val completedRewatch = client.library.observeItem(m2.id).first()!!
        assertEquals(75_000L, completedRewatch.state.timeWatchedMs)
        assertEquals(1, completedRewatch.state.flaggedWatched)
        assertEquals("Second viewing after failed opening PUT must count twice", 2, completedRewatch.state.timesWatched)

        // Case 3 (Round 10 cb59b74 sequence, D-1/D-2/D-4): Rewatch whose opening PUT fails (503) AND
        // completion PUT at 75s stores with a lost ACK (502); 15s later stays throttled per the 30s
        // outage retry window, and the next write commits exact D-2 state (flaggedWatched, timeOffset,
        // videoId, Continue Watching) while cumulative counters stay non-decreasing (D-1 best-effort).
        assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(m2, 95_000L, dur))
        failNextPut.set(true)
        clock.addAndGet(30_000L)
        assertEquals(LibraryWriteResult.Offline, client.library.recordPlaybackProgress(m2, 0L, dur, isNewPlaySession = true))
        loseNextPutAckAfterStore.set(true)
        clock.addAndGet(75_000L)
        assertEquals(LibraryWriteResult.Offline, client.library.recordPlaybackProgress(m2, 75_000L, dur))
        clock.addAndGet(15_000L)
        assertEquals(LibraryWriteResult.Throttled, client.library.recordPlaybackProgress(m2, 90_000L, dur))
        clock.addAndGet(15_000L)
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(m2, 90_000L, dur))
        val afterLostAckRewatch = client.library.observeItem(m2.id).first()!!
        assertEquals(1, afterLostAckRewatch.state.flaggedWatched)
        assertEquals(90_000L, afterLostAckRewatch.state.timeOffsetMs)
        assertEquals(m2.id, afterLostAckRewatch.state.videoId)
        assertTrue(afterLostAckRewatch.isInContinueWatching)
        assertTrue(afterLostAckRewatch.state.timeWatchedMs >= 90_000L)
        assertTrue(afterLostAckRewatch.state.timesWatched >= 3)

        // Immediate finishPlaybackSession 15s after lost-ACK completion commits exact D-2 state.
        val m3 = MetaPreview("tt_r12_fin_ack", "movie", "Rewatch Lost Ack Then Finish")
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(m3, 0L, dur, isNewPlaySession = true))
        clock.addAndGet(75_000L)
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(m3, 75_000L, dur))
        assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(m3, 95_000L, dur))
        failNextPut.set(true)
        clock.addAndGet(30_000L)
        assertEquals(LibraryWriteResult.Offline, client.library.recordPlaybackProgress(m3, 0L, dur, isNewPlaySession = true))
        loseNextPutAckAfterStore.set(true)
        clock.addAndGet(75_000L)
        assertEquals(LibraryWriteResult.Offline, client.library.recordPlaybackProgress(m3, 75_000L, dur))
        clock.addAndGet(15_000L)
        assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(m3, 90_000L, dur))
        val afterLostAckFinish = client.library.observeItem(m3.id).first()!!
        assertEquals(1, afterLostAckFinish.state.flaggedWatched)
        assertEquals(90_000L, afterLostAckFinish.state.timeOffsetMs)
        assertEquals(m3.id, afterLostAckFinish.state.videoId)
        assertTrue(afterLostAckFinish.isInContinueWatching)
        assertTrue(afterLostAckFinish.state.timeWatchedMs >= 90_000L)
        assertTrue(afterLostAckFinish.state.timesWatched >= 2)
    }

    // --- Round 11: Explicit PlaySession state machine (GPT cases a, b, c) & Claude outage throttle past 70% ---

    @Test
    fun playSessionStateMachine_gptCasesA_B_C_andOutageThrottlePast70Percent() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val remoteById = Collections.synchronizedMap(mutableMapOf<String, String>())
        val failNextGet = AtomicBoolean(false)
        val failNextPut = AtomicBoolean(false)
        val outageAll = AtomicBoolean(false)
        val getCount = AtomicInteger(0)

        val metaServer = MockWebServer().apply { start() }
        metaServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path?.contains("tt_r11_a") == true -> MockResponse().setBody(
                    """{"meta":{"id":"tt_r11_a","type":"series","name":"Series A","videos":[{"id":"tt_r11_a:1:1","season":1,"episode":1},{"id":"tt_r11_a:1:2","season":1,"episode":2}]}}""",
                )
                request.path?.contains("tt_r11_b") == true -> MockResponse().setBody(
                    """{"meta":{"id":"tt_r11_b","type":"series","name":"Series B","videos":[{"id":"tt_r11_b:1:1","season":1,"episode":1},{"id":"tt_r11_b:1:2","season":1,"episode":2}]}}""",
                )
                else -> MockResponse().setResponseCode(404)
            }
        }
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/datastoreGet" -> {
                        getCount.incrementAndGet()
                        if (outageAll.get() || failNextGet.compareAndSet(true, false)) {
                            MockResponse().setResponseCode(503)
                        } else {
                            val matched = synchronized(remoteById) { remoteById.entries.filter { (k, _) -> body.contains("\"$k\"") }.map { it.value } }
                            MockResponse().setBody("""{"result":[${matched.joinToString(",")}]}""")
                        }
                    }
                    "/api/datastorePut" -> {
                        if (outageAll.get() || failNextPut.compareAndSet(true, false)) {
                            MockResponse().setResponseCode(503)
                        } else {
                            val parsed = json.parseToJsonElement(body).jsonObject["changes"]?.jsonArray?.firstOrNull()
                            val id = parsed?.jsonObject?.get("_id")?.toString()?.trim('"')
                            if (id != null) remoteById[id] = parsed.toString()
                            MockResponse().setBody("""{"result":{"success":true}}""")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        try {
            val addon = AddonDescriptor(transportUrl = metaServer.url("/manifest.json").toString(), manifest = AddonManifest("meta.r11", "1.0.0", "Meta R11", types = listOf("series"), resources = listOf(ManifestResource("meta"))))
            db.installedAddonDao().insertAll(listOf(InstalledAddonEntity(addon.transportUrl, "meta.r11", 0, json.encodeToString(AddonDescriptor.serializer(), addon), clock.get())))

            val dur = 100_000L

            // GPT Case (a): opening GET fails, mark playing episode watched, progress 30s, finish 75s ->
            // MUST have 1 watch (NOT 2) and 0s offset (NOT 75s)!
            val seriesA = MetaPreview("tt_r11_a", "series", "Series A")
            val epA1 = "tt_r11_a:1:1"
            failNextGet.set(true)
            assertEquals(LibraryWriteResult.Offline, client.library.recordPlaybackProgress(seriesA, 0L, dur, videoId = epA1, isNewPlaySession = true))
            assertEquals(LibraryWriteResult.Saved, client.library.markEpisodeWatched(seriesA, videoId = epA1, watched = true))
            clock.addAndGet(30_000L)
            assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(seriesA, 30_000L, dur, videoId = epA1))
            clock.addAndGet(45_000L)
            assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(seriesA, 75_000L, dur, videoId = epA1))
            val resA = client.library.observeItem(seriesA.id).first()!!
            assertEquals("GPT case (a): explicitly marked episode must count 1 watch, not 2", 1, resA.state.timesWatched)
            assertEquals("GPT case (a): finish after explicit mark must clear offset to 0", 0L, resA.state.timeOffsetMs)
            assertEquals(1, resA.state.flaggedWatched)

            // GPT Case (b): complete ep1, rewatch ep1 with failed opening PUT, mark ep2 watched, finish ep1 at 75% ->
            // MUST count 3 watches (ep1 first + ep2 mark + ep1 rewatch), NOT 2!
            val seriesB = MetaPreview("tt_r11_b", "series", "Series B")
            val epB1 = "tt_r11_b:1:1"
            val epB2 = "tt_r11_b:1:2"
            assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(seriesB, 0L, dur, videoId = epB1, isNewPlaySession = true))
            clock.addAndGet(75_000L)
            assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(seriesB, 75_000L, dur, videoId = epB1))
            assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(seriesB, 95_000L, dur, videoId = epB1))
            assertEquals(1, client.library.observeItem(seriesB.id).first()!!.state.timesWatched)

            // Rewatch ep1 with failed opening PUT, then mark ep2 watched, then finish ep1 at 75%!
            failNextPut.set(true)
            clock.addAndGet(30_000L)
            assertEquals(LibraryWriteResult.Offline, client.library.recordPlaybackProgress(seriesB, 0L, dur, videoId = epB1, isNewPlaySession = true))
            assertEquals(LibraryWriteResult.Saved, client.library.markEpisodeWatched(seriesB, videoId = epB2, watched = true))
            assertEquals(2, client.library.observeItem(seriesB.id).first()!!.state.timesWatched)
            clock.addAndGet(75_000L)
            assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(seriesB, 75_000L, dur, videoId = epB1))
            val resB = client.library.observeItem(seriesB.id).first()!!
            assertEquals("GPT case (b): ep2 mark must NOT swallow ep1 rewatch completion (expect 3 watches)", 3, resB.state.timesWatched)
            assertEquals(1, resB.state.flaggedWatched)
            val bfB = StremioWatchedBitfield.constructAndResize(resB.state.watchedBitfield, listOf(epB1, epB2))
            assertTrue(bfB.getVideo(epB1))
            assertTrue(bfB.getVideo(epB2))

            // GPT Case (c): 85s viewing, rewatch with failed opening GET, mark movie unwatched, finish at 10s ->
            // MUST write 10s watched (95s overall), 10s offset (NOT 85s), 0 completions (NOT 1)!
            val movieC = MetaPreview("tt_r11_c", "movie", "Movie C")
            assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(movieC, 0L, dur, isNewPlaySession = true))
            clock.addAndGet(85_000L)
            assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(movieC, 85_000L, dur))
            assertEquals(85_000L, client.library.observeItem(movieC.id).first()!!.state.timeWatchedMs)
            assertEquals(1, client.library.observeItem(movieC.id).first()!!.state.timesWatched)

            failNextGet.set(true)
            clock.addAndGet(30_000L)
            assertEquals(LibraryWriteResult.Offline, client.library.recordPlaybackProgress(movieC, 0L, dur, isNewPlaySession = true))
            assertEquals(LibraryWriteResult.Saved, client.library.markWatched(movieC, watched = false))
            clock.addAndGet(10_000L)
            assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(movieC, 10_000L, dur))
            val resC = client.library.observeItem(movieC.id).first()!!
            assertEquals("GPT case (c): timeWatched must be 10s, not 95s", 10_000L, resC.state.timeWatchedMs)
            assertEquals(95_000L, resC.state.overallTimeWatchedMs)
            assertEquals("GPT case (c): timeOffset must be 10s, not 85s", 10_000L, resC.state.timeOffsetMs)
            assertEquals("GPT case (c): must NOT be marked complete", 0, resC.state.timesWatched)
            assertEquals(0, resC.state.flaggedWatched)

            // Claude's note: during an outage past 70%, ticks MUST throttle retries to <= 1 GET per 30s!
            val movieOutage = MetaPreview("tt_r11_out", "movie", "Outage Past 70")
            assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(movieOutage, 0L, dur, isNewPlaySession = true))
            for (sec in 1..70) {
                clock.addAndGet(1_000L)
                client.library.recordPlaybackProgress(movieOutage, sec * 1_000L, dur)
            }
            val getsBeforeOutage = getCount.get()
            outageAll.set(true)
            // First tick past 70% (71s): pushes immediately and fails (1 GET).
            clock.addAndGet(1_000L)
            assertEquals(LibraryWriteResult.Offline, client.library.recordPlaybackProgress(movieOutage, 71_000L, dur))
            assertEquals(getsBeforeOutage + 1, getCount.get())

            // Next 29 one-second ticks (72s..100s, ALL past 70%) MUST be throttled with ZERO GETs!
            for (sec in 72..100) {
                clock.addAndGet(1_000L)
                assertEquals(
                    "Outage tick at ${sec}s past 70% must be throttled",
                    LibraryWriteResult.Throttled,
                    client.library.recordPlaybackProgress(movieOutage, sec * 1_000L, dur),
                )
            }
            assertEquals("Zero extra GETs allowed during 30s outage retry window past 70%", getsBeforeOutage + 1, getCount.get())

            // At 101s (30s after 71s): retries ONCE!
            clock.addAndGet(1_000L)
            assertEquals(LibraryWriteResult.Offline, client.library.recordPlaybackProgress(movieOutage, 100_000L, dur))
            assertEquals(getsBeforeOutage + 2, getCount.get())

            // Outage recovers at +30s: completion succeeds cleanly once!
            outageAll.set(false)
            clock.addAndGet(30_000L)
            assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(movieOutage, 100_000L, dur))
            assertEquals(1, client.library.observeItem(movieOutage.id).first()!!.state.timesWatched)
        } finally {
            metaServer.shutdown()
        }
    }

    // --- Round 12: Ep2 baseline isolation, closed-session permanence across mark-unwatched, and completedInThisSession mutant killers ---

    @Test
    fun round12_ep2WatchTimeIsolation_duplicateFinishAfterMarkUnwatched_andCompletedFlagMutants() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val remoteById = Collections.synchronizedMap(mutableMapOf<String, String>())
        val failNextGet = AtomicBoolean(false)
        val getCount = AtomicInteger(0)
        val putCount = AtomicInteger(0)

        val metaServer = MockWebServer().apply { start() }
        metaServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path?.contains("tt_r12_ep") == true -> MockResponse().setBody(
                    """{"meta":{"id":"tt_r12_ep","type":"series","name":"Series Ep Isolation","videos":[{"id":"tt_r12_ep:1:1","season":1,"episode":1},{"id":"tt_r12_ep:1:2","season":1,"episode":2}]}}""",
                )
                else -> MockResponse().setResponseCode(404)
            }
        }
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/datastoreGet" -> {
                        getCount.incrementAndGet()
                        if (failNextGet.compareAndSet(true, false)) {
                            MockResponse().setResponseCode(503)
                        } else {
                            val matched = synchronized(remoteById) { remoteById.entries.filter { (k, _) -> body.contains("\"$k\"") }.map { it.value } }
                            MockResponse().setBody("""{"result":[${matched.joinToString(",")}]}""")
                        }
                    }
                    "/api/datastorePut" -> {
                        putCount.incrementAndGet()
                        val parsed = json.parseToJsonElement(body).jsonObject["changes"]?.jsonArray?.firstOrNull()
                        val id = parsed?.jsonObject?.get("_id")?.toString()?.trim('"')
                        if (id != null) remoteById[id] = parsed.toString()
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        try {
            val addon = AddonDescriptor(transportUrl = metaServer.url("/manifest.json").toString(), manifest = AddonManifest("meta.r12", "1.0.0", "Meta R12", types = listOf("series"), resources = listOf(ManifestResource("meta"))))
            db.installedAddonDao().insertAll(listOf(InstalledAddonEntity(addon.transportUrl, "meta.r12", 0, json.encodeToString(AddonDescriptor.serializer(), addon), clock.get())))

            val dur = 100_000L

            // GPT #2: Watch ep1 85s, ep2 opening GET fails, mark ep2 watched, finish ep2 at 10s ->
            // ep2 MUST have 10s watch time (NOT 95s inherited from ep1!), 95s overall, 2 watches, 0 offset!
            val series = MetaPreview("tt_r12_ep", "series", "Series Ep Isolation")
            val ep1 = "tt_r12_ep:1:1"
            val ep2 = "tt_r12_ep:1:2"
            assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(series, 0L, dur, videoId = ep1, isNewPlaySession = true))
            clock.addAndGet(85_000L)
            assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(series, 85_000L, dur, videoId = ep1))
            assertEquals(85_000L, client.library.observeItem(series.id).first()!!.state.timeWatchedMs)

            failNextGet.set(true)
            clock.addAndGet(30_000L)
            assertEquals(LibraryWriteResult.Offline, client.library.recordPlaybackProgress(series, 0L, dur, videoId = ep2, isNewPlaySession = true))
            assertEquals(LibraryWriteResult.Saved, client.library.markEpisodeWatched(series, videoId = ep2, watched = true))
            clock.addAndGet(10_000L)
            assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(series, 10_000L, dur, videoId = ep2))
            val ep2Res = client.library.observeItem(series.id).first()!!
            assertEquals("ep2 must NOT inherit ep1's 85s watch time", 10_000L, ep2Res.state.timeWatchedMs)
            assertEquals(95_000L, ep2Res.state.overallTimeWatchedMs)
            assertEquals(2, ep2Res.state.timesWatched)
            assertEquals(0L, ep2Res.state.timeOffsetMs)
            assertEquals(ep2, ep2Res.state.videoId)

            // GPT #3: Finish at 85%, mark unwatched, duplicate finish delivered again ->
            // closed session stays closed (0 GETs/PUTs), timesWatched MUST remain 0 (NOT 1)!
            val movieDup = MetaPreview("tt_r12_dup", "movie", "Duplicate Finish After Unwatch")
            assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(movieDup, 0L, dur, isNewPlaySession = true))
            clock.addAndGet(85_000L)
            assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(movieDup, 85_000L, dur))
            assertEquals(1, client.library.observeItem(movieDup.id).first()!!.state.timesWatched)
            assertEquals(LibraryWriteResult.Saved, client.library.markWatched(movieDup, watched = false))
            assertEquals(0, client.library.observeItem(movieDup.id).first()!!.state.timesWatched)

            val getsBeforeDup = getCount.get()
            val putsBeforeDup = putCount.get()
            assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(movieDup, 85_000L, dur))
            assertEquals("Closed session must stay closed after mark-unwatched (0 GETs)", getsBeforeDup, getCount.get())
            assertEquals("Closed session must stay closed after mark-unwatched (0 PUTs)", putsBeforeDup, putCount.get())
            assertEquals("Duplicate finish after mark-unwatched must NOT re-increment timesWatched", 0, client.library.observeItem(movieDup.id).first()!!.state.timesWatched)

            // Mutant killer A: Fails if `established.completedInThisSession = true` on commit is deleted!
            val movieMutA = MetaPreview("tt_r12_mut_a", "movie", "Mutant A Commit Flag")
            assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(movieMutA, 0L, dur, isNewPlaySession = true))
            clock.addAndGet(75_000L)
            assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(movieMutA, 75_000L, dur))
            assertEquals(1, client.library.observeItem(movieMutA.id).first()!!.state.timesWatched)
            // Clear remote flaggedWatched to 0 while session remains open; completedInThisSession MUST prevent a 2nd increment!
            remoteById[movieMutA.id] = remoteById.getValue(movieMutA.id).replace("\"flaggedWatched\":1", "\"flaggedWatched\":0")
            clock.addAndGet(30_000L)
            assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(movieMutA, 85_000L, dur))
            assertEquals(
                "completedInThisSession set on commit must block second increment even if remote flaggedWatched cleared",
                1,
                client.library.observeItem(movieMutA.id).first()!!.state.timesWatched,
            )

            // Mutant killer B: Fails if establishment from remote flaggedWatched==1 starts completedInThisSession=false!
            val movieMutB = MetaPreview("tt_r12_mut_b", "movie", "Mutant B Establish Flag")
            remoteById[movieMutB.id] = """{"_id":"tt_r12_mut_b","name":"Mutant B Establish Flag","type":"movie","removed":false,"temp":false,"_ctime":"2025-01-01T00:00:00.000Z","_mtime":"2026-01-01T00:00:00.000Z","state":{"video_id":"tt_r12_mut_b","timesWatched":1,"flaggedWatched":1,"timeOffset":75000,"timeWatched":75000,"overallTimeWatched":75000,"duration":100000}}"""
            assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(movieMutB, 75_000L, dur, isNewPlaySession = false))
            // Clear remote flaggedWatched to 0 after establishment; established completedInThisSession==true MUST block 2nd increment!
            remoteById[movieMutB.id] = remoteById.getValue(movieMutB.id).replace("\"flaggedWatched\":1", "\"flaggedWatched\":0")
            clock.addAndGet(30_000L)
            assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(movieMutB, 85_000L, dur))
            assertEquals(
                "Session established from remote flaggedWatched==1 must set completedInThisSession=true",
                1,
                client.library.observeItem(movieMutB.id).first()!!.state.timesWatched,
            )
        } finally {
            metaServer.shutdown()
        }
    }

    // --- Round 13 D-2 verification: lost-ack before new session, retried markWatched, and marked rewatch ---

    @Test
    fun round13_d2Invariants_lostAckBeforeNewSession_retriedMark_andMarkedRewatch() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val remoteById = Collections.synchronizedMap(mutableMapOf<String, String>())
        val failNextPut = AtomicBoolean(false)
        val loseNextPutAckAfterStore = AtomicBoolean(false)

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/datastoreGet" -> {
                        val matched = synchronized(remoteById) { remoteById.entries.filter { (k, _) -> body.contains("\"$k\"") }.map { it.value } }
                        MockResponse().setBody("""{"result":[${matched.joinToString(",")}]}""")
                    }
                    "/api/datastorePut" -> {
                        val parsed = json.parseToJsonElement(body).jsonObject["changes"]?.jsonArray?.firstOrNull()
                        val id = parsed?.jsonObject?.get("_id")?.toString()?.trim('"')
                        when {
                            failNextPut.compareAndSet(true, false) -> MockResponse().setResponseCode(503)
                            loseNextPutAckAfterStore.compareAndSet(true, false) -> {
                                if (id != null) remoteById[id] = parsed.toString()
                                MockResponse().setResponseCode(502)
                            }
                            else -> {
                                if (id != null) remoteById[id] = parsed.toString()
                                MockResponse().setBody("""{"result":{"success":true}}""")
                            }
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val dur = 100_000L

        // Sequence 1: Lost-ACK finish on play #1 followed by a brand-new rewatch (play #2) ->
        // play #1's lost ACK MUST NOT overwrite play #2's session or D-2 fields!
        val m1 = MetaPreview("tt_r13_s1", "movie", "Lost Ack Before Rewatch")
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(m1, 0L, dur, isNewPlaySession = true))
        clock.addAndGet(95_000L)
        loseNextPutAckAfterStore.set(true)
        assertEquals(LibraryWriteResult.Offline, client.library.finishPlaybackSession(m1, 95_000L, dur))

        clock.addAndGet(30_000L)
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(m1, 0L, dur, isNewPlaySession = true))
        clock.addAndGet(75_000L)
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(m1, 75_000L, dur))
        val res1 = client.library.observeItem(m1.id).first()!!
        assertEquals(1, res1.state.flaggedWatched)
        assertEquals(75_000L, res1.state.timeOffsetMs)
        assertEquals(m1.id, res1.state.videoId)
        assertTrue(res1.isInContinueWatching)
        assertEquals(75_000L, res1.state.timeWatchedMs)
        assertEquals(2, res1.state.timesWatched)

        // Sequence 2: Retried markWatched after lost ACK preserves exact D-2 fields!
        val m2 = MetaPreview("tt_r13_s2", "movie", "Retried Mark Watched")
        loseNextPutAckAfterStore.set(true)
        assertEquals(LibraryWriteResult.Offline, client.library.markWatched(m2, watched = true))
        assertEquals(LibraryWriteResult.Saved, client.library.markWatched(m2, watched = true))
        val res2 = client.library.observeItem(m2.id).first()!!
        assertEquals(1, res2.state.flaggedWatched)
        assertEquals(0L, res2.state.timeOffsetMs)
        assertEquals(m2.id, res2.state.videoId)
        assertFalse(res2.isInContinueWatching)
        assertTrue(res2.state.timesWatched >= 1)

        // Sequence 3: Marked rewatch after failed opening PUT does NOT restore previous viewing's 85s time/offset!
        val m3 = MetaPreview("tt_r13_s3", "movie", "Marked Rewatch Failed Opening PUT")
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(m3, 0L, dur, isNewPlaySession = true))
        clock.addAndGet(85_000L)
        assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(m3, 85_000L, dur))

        failNextPut.set(true)
        clock.addAndGet(30_000L)
        assertEquals(LibraryWriteResult.Offline, client.library.recordPlaybackProgress(m3, 0L, dur, isNewPlaySession = true))
        assertEquals(LibraryWriteResult.Saved, client.library.markWatched(m3, watched = true))
        clock.addAndGet(10_000L)
        assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(m3, 10_000L, dur))
        val res3 = client.library.observeItem(m3.id).first()!!
        assertEquals(1, res3.state.flaggedWatched)
        assertEquals(0L, res3.state.timeOffsetMs)
        assertEquals(m3.id, res3.state.videoId)
        assertFalse(res3.isInContinueWatching)
        assertEquals("Marked rewatch after failed opening PUT must not restore prior 85s timeWatched", 10_000L, res3.state.timeWatchedMs)
    }

    // --- Round 9 Fix #4 & Claude Note: Active toggle outcome never evicted by >256 completions & flush counts alreadyHandled ---

    @Test
    fun toggleWatchlist_activeOutcomeSurvivesOver256CompletionsAndFlushCountsAlreadyHandled(): Unit = runBlocking {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val firstItemPaused = CountDownLatch(1)
        val releaseFirstItem = CountDownLatch(1)
        val pauseFirstItem = AtomicBoolean(false)
        val failTraktAll = AtomicBoolean(false)

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                "/api/datastorePut" -> MockResponse().setBody("""{"result":{"success":true}}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/sync/watchlist" -> when {
                        failTraktAll.get() -> MockResponse().setResponseCode(503)
                        body.contains("tt_r9_evict") -> MockResponse().setBody(
                            """{"added":{"movies":0,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[{"ids":{"imdb":"tt_r9_evict"}}],"shows":[]}}""",
                        )
                        body.contains("tt_r9_note_first") && pauseFirstItem.get() -> {
                            firstItemPaused.countDown()
                            releaseFirstItem.await(5, TimeUnit.SECONDS)
                            MockResponse().setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                        }
                        else -> MockResponse().setBody(
                            """{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""",
                        )
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        // Fix #4 (GPT probe): Hold queueMutex with a blocker toggle, queue flushJob ahead of evictJob
        // (FIFO on queueMutex) + 260 filler rows behind tt_r9_evict, then release the blocker.
        // flushJob steals tt_r9_evict (gets not_found) AND completes 260 other items (> old 256 cap)
        // BEFORE evictJob wakes up; evictJob MUST still return UnmatchedOnTrakt!
        val blockerPaused = CountDownLatch(1)
        val releaseBlocker = CountDownLatch(1)
        val baseTrakt = traktServer.dispatcher
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val peek = request.body.clone().readUtf8()
                if (request.path == "/sync/watchlist" && peek.contains("tt_r9_blocker")) {
                    blockerPaused.countDown()
                    releaseBlocker.await(15, TimeUnit.SECONDS)
                    return MockResponse().setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                }
                return baseTrakt.dispatch(request)
            }
        }

        val blockerJob = async(Dispatchers.IO) {
            client.watchlist.toggleWatchlist(MetaPreview("tt_r9_blocker", "movie", "Queue Blocker"), add = true)
        }
        assertTrue(blockerPaused.await(5, TimeUnit.SECONDS))

        // FIFO #1 on queueMutex: flushOfflineQueue()
        val competingFlush = async(Dispatchers.IO) { client.account.flushOfflineQueue() }
        Thread.sleep(50)

        // FIFO #2 on queueMutex: evictJob enqueues tt_r9_evict + retains its row waiter, then waits behind competingFlush.
        val evictJob = async(Dispatchers.IO) {
            client.watchlist.toggleWatchlist(MetaPreview("tt_r9_evict", "movie", "Eviction Probe"), add = true)
        }
        withTimeout(5_000L) {
            val evictKey = WatchlistKey.of("movie", "tt_r9_evict").storageKey
            while (db.offlineMutationDao().getAllPending().none { it.dedupeKey == evictKey }) {
                kotlinx.coroutines.delay(5)
            }
        }
        Thread.sleep(50)

        // Enqueue 260 distinct filler rows behind tt_r9_evict so competingFlush completes all 260 before evictJob resumes.
        for (i in 1..260) {
            val fillerPayload = json.encodeToString(
                TraktWatchlistMutation.serializer(),
                TraktWatchlistMutation(
                    add = true,
                    itemId = "tt_r9_fill_$i",
                    type = "movie",
                    ids = TraktMediaIds(imdb = "tt_r9_fill_$i"),
                    createdAtEpochMs = clock.get() + i,
                    title = "Filler $i",
                    stremioUserId = "u1",
                    stremioOwnerKnown = true,
                ),
            )
            db.offlineMutationDao().insert(
                OfflineMutationEntity(
                    accountScope = "trakt:alice",
                    mutationType = OfflineMutationTypes.TRAKT_WATCHLIST_ADD,
                    dedupeKey = WatchlistKey.of("movie", "tt_r9_fill_$i").storageKey,
                    payloadJson = fillerPayload,
                    createdAtMs = clock.get() + i,
                ),
            )
        }

        releaseBlocker.countDown()
        assertEquals(WatchlistToggleResult.Synced, blockerJob.await())
        val flushNotFound = competingFlush.await()
        assertEquals(260, flushNotFound.succeeded)
        assertEquals(1, flushNotFound.skippedByGuard)
        assertEquals(0, flushNotFound.failed)
        assertEquals(
            "Active toggle not_found outcome must NEVER be evicted by 260 other completions",
            WatchlistToggleResult.UnmatchedOnTrakt("tt_r9_evict"),
            evictJob.await(),
        )
        assertFalse(client.watchlist.observeIsOnWatchlist("movie", "tt_r9_evict").first())
        assertEquals(0, db.offlineMutationDao().getPendingCount())

        // Claude NOTE: flushOfflineQueue must count a row already replaced/handled by a concurrent toggle as alreadyHandled = 1, NOT succeeded!
        failTraktAll.set(true)
        assertEquals(WatchlistToggleResult.QueuedOffline, client.watchlist.toggleWatchlist(MetaPreview("tt_r9_note_first", "movie", "First"), add = true))
        assertEquals(WatchlistToggleResult.QueuedOffline, client.watchlist.toggleWatchlist(MetaPreview("tt_r9_note_second", "movie", "Second"), add = true))
        val secondOldRowId = db.offlineMutationDao().findByDedupeKey(
            "trakt:alice",
            OfflineMutationTypes.TRAKT_WATCHLIST_ADD,
            WatchlistKey.of("movie", "tt_r9_note_second").storageKey,
        )!!.id
        assertEquals(2, db.offlineMutationDao().getPendingCount())

        failTraktAll.set(false)
        pauseFirstItem.set(true)
        val flushJob = async(Dispatchers.IO) { client.account.flushOfflineQueue() }
        assertTrue(firstItemPaused.await(5, TimeUnit.SECONDS))

        val concurrentToggle = async(Dispatchers.IO) {
            client.watchlist.toggleWatchlist(MetaPreview("tt_r9_note_second", "movie", "Second"), add = true)
        }
        // Wait until concurrentToggle's Step 1 has replaced secondOldRowId in Room before releasing the first item.
        withTimeout(5_000L) {
            while (db.offlineMutationDao().findById(secondOldRowId) != null) {
                kotlinx.coroutines.delay(5)
            }
        }
        releaseFirstItem.countDown()
        val flushResult = flushJob.await()
        assertEquals(WatchlistToggleResult.Synced, concurrentToggle.await())
        assertEquals(1, flushResult.succeeded)
        assertEquals("Row handled by concurrent toggle must be counted as alreadyHandled", 1, flushResult.alreadyHandled)
        assertEquals(0, flushResult.failed)
        assertEquals(0, flushResult.droppedAsStale)
        assertEquals(0, flushResult.skippedByGuard)
        assertEquals(0, db.offlineMutationDao().getPendingCount())
    }

    // --- Round 7 Should Fix #5: removeFromLibrary when remote row is absent deletes stale local active row ---

    @Test
    fun removeFromLibrary_whenRemoteRowAbsentDeletesStaleLocalActiveRow() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val putCount = AtomicInteger(0)
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                "/api/datastorePut" -> {
                    putCount.incrementAndGet()
                    MockResponse().setBody("""{"result":{"success":true}}""")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        val staleLocal = StremioLibraryItem(
            id = "tt_r7_stale_rem",
            name = "Stale Active Local",
            type = "movie",
            removed = false,
            temp = false,
            mtimeEpochMs = clock.get(),
        )
        db.libraryItemDao().upsert(
            LibraryItemEntity(
                id = staleLocal.id, type = staleLocal.type, name = staleLocal.name, poster = null,
                removed = false, temp = false, mtimeEpochMs = staleLocal.mtimeEpochMs, lastWatchedEpochMs = null,
                timeOffsetMs = 0L, durationMs = 0L, timesWatched = 0, velvetAddedMirror = false,
                itemJson = json.encodeToString(StremioLibraryItem.serializer(), staleLocal),
            ),
        )
        assertEquals(1, client.library.observeLibrary().first().size)

        assertEquals(LibraryWriteResult.Saved, client.library.removeFromLibrary(staleLocal.type, staleLocal.id))
        assertEquals("No PUT needed when remote row is confirmed absent", 0, putCount.get())
        assertNull("Stale local row must be removed when confirmed absent remotely", client.library.observeItem(staleLocal.id).first())
        assertTrue(client.library.observeLibrary().first().isEmpty())
    }

    // --- Round 7 Should Fix #6 & Round 8 Fix #2: Watchlist toggle accuracy on disconnect+503 & concurrent flush (OK + not_found) ---

    @Test
    fun toggleWatchlist_traktDisconnectDuring503ReturnsSessionChangedAndConcurrentFlushPropagatesOutcome(): Unit = runBlocking {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val traktPostPaused = CountDownLatch(1)
        val releaseTraktPost = CountDownLatch(1)
        val mode = AtomicInteger(1) // 1=disconnect during 503, 2=concurrent flush OK, 3=concurrent flush not_found

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                "/api/datastorePut" -> MockResponse().setBody("""{"result":{"success":true}}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/sync/watchlist" -> when (mode.get()) {
                    1 -> {
                        traktPostPaused.countDown()
                        releaseTraktPost.await(5, TimeUnit.SECONDS)
                        MockResponse().setResponseCode(503)
                    }
                    3 -> MockResponse().setBody(
                        """{"added":{"movies":0,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[{"ids":{"imdb":"tt_r8_unmatched"}}],"shows":[]}}""",
                    )
                    else -> MockResponse().setBody(
                        """{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""",
                    )
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        // 6a: Trakt disconnects while POST /sync/watchlist is in flight, then POST gets 503 -> SessionChanged (NOT QueuedOffline!)
        mode.set(1)
        val job6a = async(Dispatchers.IO) {
            client.watchlist.toggleWatchlist(MetaPreview("tt_r7_6a", "movie", "Disconnect 503"), add = true)
        }
        assertTrue(traktPostPaused.await(5, TimeUnit.SECONDS))
        client.account.disconnectTrakt()
        releaseTraktPost.countDown()
        assertEquals(WatchlistToggleResult.SessionChanged, job6a.await())
        assertEquals(0, db.offlineMutationDao().getPendingCount())

        // 6b & Round 8 Fix #2: Competing flushOfflineQueue() sends the toggle's row first (via FIFO queueMutex
        // ordering behind a paused blocker toggle) and propagates both 200 OK -> Synced and not_found -> UnmatchedOnTrakt.
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
        var blockerPaused = CountDownLatch(1)
        var releaseBlocker = CountDownLatch(1)
        val baseTrakt2 = traktServer.dispatcher
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val peek = request.body.clone().readUtf8()
                if (request.path == "/sync/watchlist" && peek.contains("tt_r7_blocker")) {
                    blockerPaused.countDown()
                    releaseBlocker.await(5, TimeUnit.SECONDS)
                    return MockResponse().setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                }
                return baseTrakt2.dispatch(request)
            }
        }

        // 6b: Competing flush succeeds -> flush.succeeded == 1 and toggleWatchlist returns Synced!
        mode.set(2)
        val blocker6b = async(Dispatchers.IO) {
            client.watchlist.toggleWatchlist(MetaPreview("tt_r7_blocker_6b", "movie", "Blocker 6b"), add = true)
        }
        assertTrue(blockerPaused.await(5, TimeUnit.SECONDS))
        val flush6bJob = async(Dispatchers.IO) { client.account.flushOfflineQueue() }
        Thread.sleep(50)
        val job6b = async(Dispatchers.IO) {
            client.watchlist.toggleWatchlist(MetaPreview("tt_r7_6b", "movie", "Concurrent Flush OK"), add = true)
        }
        withTimeout(5_000L) {
            val key6b = WatchlistKey.of("movie", "tt_r7_6b").storageKey
            while (db.offlineMutationDao().getAllPending().none { it.dedupeKey == key6b }) {
                kotlinx.coroutines.delay(5)
            }
        }
        Thread.sleep(50)
        releaseBlocker.countDown()
        assertEquals(WatchlistToggleResult.Synced, blocker6b.await())
        val flush6b = flush6bJob.await()
        assertEquals(1, flush6b.succeeded)
        assertEquals(0, flush6b.skippedByGuard)
        assertEquals(WatchlistToggleResult.Synced, job6b.await())
        assertEquals(0, db.offlineMutationDao().getPendingCount())

        // Round 8 Fix #2: Competing flush gets Trakt not_found -> flush.skippedByGuard == 1,
        // local watchlist row is removed, and toggleWatchlist returns UnmatchedOnTrakt (NOT Synced!).
        blockerPaused = CountDownLatch(1)
        releaseBlocker = CountDownLatch(1)
        mode.set(3)
        val blocker8 = async(Dispatchers.IO) {
            client.watchlist.toggleWatchlist(MetaPreview("tt_r7_blocker_8", "movie", "Blocker 8"), add = true)
        }
        assertTrue(blockerPaused.await(5, TimeUnit.SECONDS))
        val flushUnmatchedJob = async(Dispatchers.IO) { client.account.flushOfflineQueue() }
        Thread.sleep(50)
        val jobUnmatched = async(Dispatchers.IO) {
            client.watchlist.toggleWatchlist(MetaPreview("tt_r8_unmatched", "movie", "Concurrent Flush Unmatched"), add = true)
        }
        withTimeout(5_000L) {
            val keyUnmatched = WatchlistKey.of("movie", "tt_r8_unmatched").storageKey
            while (db.offlineMutationDao().getAllPending().none { it.dedupeKey == keyUnmatched }) {
                kotlinx.coroutines.delay(5)
            }
        }
        Thread.sleep(50)
        releaseBlocker.countDown()
        assertEquals(WatchlistToggleResult.Synced, blocker8.await())
        val flushUnmatched = flushUnmatchedJob.await()
        assertEquals(0, flushUnmatched.succeeded)
        assertEquals(1, flushUnmatched.skippedByGuard)
        assertEquals(WatchlistToggleResult.UnmatchedOnTrakt("tt_r8_unmatched"), jobUnmatched.await())
        assertEquals(0, db.offlineMutationDao().getPendingCount())
        assertFalse("Unmatched add must remove local watchlist_items row", client.watchlist.observeIsOnWatchlist("movie", "tt_r8_unmatched").first())
    }

    // --- Round 6 Fix #2: toggleWatchlist explicit Offline / SessionChanged / QueuedOffline ---

    @Test
    fun toggleWatchlist_returnsExplicitOfflineSessionChangedAndReservesQueuedOfflineForTrakt() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val putPaused = CountDownLatch(1)
        val releasePut = CountDownLatch(1)
        val mode = AtomicInteger(1) // 1=stremio 503, 2=stremio pause+signout, 3=trakt 503, 4=trakt pause+disconnect

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/logout" -> MockResponse().setBody("""{"result":{"success":true}}""")
                "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                "/api/datastorePut" -> when (mode.get()) {
                    1 -> MockResponse().setResponseCode(503)
                    2 -> {
                        putPaused.countDown()
                        releasePut.await(5, TimeUnit.SECONDS)
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                    else -> MockResponse().setBody("""{"result":{"success":true}}""")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        val traktPaused = CountDownLatch(1)
        val releaseTrakt = CountDownLatch(1)
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/sync/watchlist" -> when (mode.get()) {
                    3 -> MockResponse().setResponseCode(503)
                    4 -> {
                        traktPaused.countDown()
                        releaseTrakt.await(5, TimeUnit.SECONDS)
                        MockResponse().setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                    }
                    else -> MockResponse().setResponseCode(500)
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        // 2a. Trakt disconnected + Stremio PUT 503 -> Offline (NOT QueuedOffline!), 0 queued rows!
        mode.set(1)
        assertEquals(
            WatchlistToggleResult.Offline,
            client.watchlist.toggleWatchlist(MetaPreview("tt_wl_off", "movie", "Offline BM"), add = true),
        )
        assertEquals(0, db.offlineMutationDao().getPendingCount())
        assertNull(client.library.observeItem("tt_wl_off").first())

        // 2b. Trakt disconnected + Stremio sign-out mid-PUT -> SessionChanged (NOT Synced!)
        mode.set(2)
        val staleJob = async(Dispatchers.IO) {
            client.watchlist.toggleWatchlist(MetaPreview("tt_wl_sw", "movie", "Switch BM"), add = true)
        }
        assertTrue(putPaused.await(5, TimeUnit.SECONDS))
        client.account.signOutStremio()
        releasePut.countDown()
        assertEquals(WatchlistToggleResult.SessionChanged, staleJob.await())

        // 2c. Trakt connected + Trakt 503 -> QueuedOffline WITH 1 durable Trakt row!
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
        mode.set(3)
        assertEquals(
            WatchlistToggleResult.QueuedOffline,
            client.watchlist.toggleWatchlist(MetaPreview("tt_wl_trakt_q", "movie", "Trakt Queued"), add = true),
        )
        assertEquals(1, db.offlineMutationDao().getPendingCount())
        db.offlineMutationDao().deleteAll()

        // 2d. Trakt connected + disconnect mid-POST -> SessionChanged!
        mode.set(4)
        val traktSwitchJob = async(Dispatchers.IO) {
            client.watchlist.toggleWatchlist(MetaPreview("tt_wl_trakt_sw", "movie", "Trakt Switch"), add = true)
        }
        assertTrue(traktPaused.await(5, TimeUnit.SECONDS))
        client.account.disconnectTrakt()
        releaseTrakt.countDown()
        assertEquals(WatchlistToggleResult.SessionChanged, traktSwitchJob.await())
    }

    // --- Round 6 Fix #3: syncWithRemote skips in-flight writes and never rolls back newer local mtime ---

    @Test
    fun syncWithRemote_skipsInFlightWriteAndDoesNotRollBackNewerLocalMtime(): Unit = runBlocking {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val baseMtime = clock.get()
        val baseIso = Instant.ofEpochMilli(baseMtime).toString()

        val syncGetEntered = CountDownLatch(1)
        val releaseSyncGet = CountDownLatch(1)
        val writePutEntered = CountDownLatch(1)
        val releaseWritePut = CountDownLatch(1)
        val holdSyncGet = AtomicBoolean(true)
        val holdWritePut = AtomicBoolean(false)

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/datastoreGet" -> {
                        if (body.contains("\"all\":true")) {
                            if (holdSyncGet.get()) {
                                syncGetEntered.countDown()
                                releaseSyncGet.await(5, TimeUnit.SECONDS)
                            }
                            MockResponse().setBody(
                                """{"result":[
                                    {"_id":"tt_sync_rem","name":"Removed Item","type":"movie","removed":false,"temp":false,"_ctime":"$baseIso","_mtime":"$baseIso","state":{"timesWatched":0,"flaggedWatched":0,"timeOffset":0,"duration":100000}},
                                    {"_id":"tt_sync_inflight","name":"InFlight Item","type":"movie","removed":false,"temp":false,"_ctime":"$baseIso","_mtime":"$baseIso","state":{"timesWatched":0,"flaggedWatched":0,"timeOffset":1000,"duration":100000}}
                                ]}""",
                            )
                        } else if (body.contains("tt_sync_rem")) {
                            MockResponse().setBody(
                                """{"result":[{"_id":"tt_sync_rem","name":"Removed Item","type":"movie","removed":false,"temp":false,"_ctime":"$baseIso","_mtime":"$baseIso","state":{"timesWatched":0,"flaggedWatched":0,"timeOffset":0,"duration":100000}}]}""",
                            )
                        } else {
                            MockResponse().setBody(
                                """{"result":[{"_id":"tt_sync_inflight","name":"InFlight Item","type":"movie","removed":false,"temp":false,"_ctime":"$baseIso","_mtime":"$baseIso","state":{"timesWatched":0,"flaggedWatched":0,"timeOffset":1000,"duration":100000}}]}""",
                            )
                        }
                    }
                    "/api/datastorePut" -> {
                        if (holdWritePut.get() && body.contains("tt_sync_inflight")) {
                            writePutEntered.countDown()
                            releaseWritePut.await(5, TimeUnit.SECONDS)
                        }
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        // Case A: syncWithRemote pauses after fetching stale removed=false @ baseMtime;
        // meanwhile removeFromLibrary completes @ baseMtime + 5000 (removed=true);
        // syncWithRemote resumes -> MUST NOT roll back tt_sync_rem!
        val syncJob1 = async(Dispatchers.IO) { client.library.syncWithRemote() }
        assertTrue(syncGetEntered.await(5, TimeUnit.SECONDS))
        clock.addAndGet(5_000L)
        assertEquals(LibraryWriteResult.Saved, client.library.removeFromLibrary("movie", "tt_sync_rem"))
        releaseSyncGet.countDown()
        syncJob1.await()
        val afterSync1 = client.library.observeItem("tt_sync_rem").first()!!
        assertTrue("Delayed sync must NOT roll back newer acknowledged removal", afterSync1.removed)

        // Case B: seed tt_sync_inflight locally at an OLDER mtime; hold an in-flight write on it while
        // syncWithRemote runs -> syncWithRemote MUST skip tt_sync_inflight (not overwrite during in-flight gate)!
        holdSyncGet.set(false)
        holdWritePut.set(true)
        db.libraryItemDao().upsert(
            LibraryItemEntity(
                id = "tt_sync_inflight", type = "movie", name = "Local Pre-Write", poster = null,
                removed = false, temp = false, mtimeEpochMs = baseMtime - 1_000L, lastWatchedEpochMs = null,
                timeOffsetMs = 500L, durationMs = 100_000L, timesWatched = 0, velvetAddedMirror = false,
                itemJson = json.encodeToString(
                    StremioLibraryItem.serializer(),
                    StremioLibraryItem(id = "tt_sync_inflight", name = "Local Pre-Write", type = "movie", removed = false, temp = false, mtimeEpochMs = baseMtime - 1_000L, state = LibraryItemState(timeOffsetMs = 500L, durationMs = 100_000L)),
                ),
            ),
        )
        val inFlightWrite = async(Dispatchers.IO) {
            client.library.recordPlaybackProgress(MetaPreview("tt_sync_inflight", "movie", "InFlight Item"), 50_000L, 100_000L, isSeek = true)
        }
        assertTrue(writePutEntered.await(5, TimeUnit.SECONDS))
        val sync2Outcome = client.library.syncWithRemote()
        assertEquals("Both tt_sync_rem (newer mtime) and tt_sync_inflight (active gate) must be skipped", 0, sync2Outcome.syncedRemoteCount)
        assertEquals("In-flight item must not be overwritten while gate is held", 500L, db.libraryItemDao().getById("tt_sync_inflight")!!.timeOffsetMs)
        releaseWritePut.countDown()
        assertEquals(LibraryWriteResult.Saved, inFlightWrite.await())
        assertEquals(50_000L, client.library.observeItem("tt_sync_inflight").first()!!.state.timeOffsetMs)
    }

    // --- Round 6 Fix #5: Session pinned before waiting on busy library write & direct STOP gates ---

    @Test
    fun sessionPinnedBeforeWaiting_rejectsLibraryWriteAndDirectStopAcrossAccountSwitch(): Unit = runBlocking {
        // 5a. Library write gate: Account A write 2 waits behind Account A write 1, then user switches to Account B!
        credsStore.saveStremioSession("auth_a", StremioUser(id = "user_a"))
        val put1Entered = CountDownLatch(1)
        val releasePut1 = CountDownLatch(1)
        val authBPuts = AtomicInteger(0)

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/logout" -> MockResponse().setBody("""{"result":{"success":true}}""")
                    "/api/login" -> MockResponse().setBody("""{"result":{"authKey":"auth_b","user":{"_id":"user_b","email":"b@example.invalid"}}}""")
                    "/api/addonCollectionGet" -> MockResponse().setBody("""{"result":{"addons":[]}}""")
                    "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                    "/api/datastorePut" -> {
                        if (body.contains("\"authKey\":\"auth_b\"")) authBPuts.incrementAndGet()
                        if (body.contains("\"authKey\":\"auth_a\"")) {
                            put1Entered.countDown()
                            releasePut1.await(5, TimeUnit.SECONDS)
                        }
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val movie = MetaPreview("tt_pin_lib", "movie", "Pinned Movie")
        val write1 = async(Dispatchers.IO) { client.library.recordPlaybackProgress(movie, 10_000L, 100_000L, isSeek = true) }
        assertTrue(put1Entered.await(5, TimeUnit.SECONDS))
        // Write 2 pins Account A on its first actor turn BEFORE waiting on busyGate!
        val write2 = async(Dispatchers.IO) { client.library.recordPlaybackProgress(movie, 20_000L, 100_000L, isSeek = true) }
        Thread.sleep(80)

        client.account.signOutStremio()
        client.account.signInStremioWithPassword("b@example.invalid", "pw")
        releasePut1.countDown()

        assertEquals(LibraryWriteResult.SessionChanged, write1.await())
        assertEquals("Waiting write must reject Account B via pinned Account A session", LibraryWriteResult.SessionChanged, write2.await())
        assertEquals("Zero PUTs may run under Account B", 0, authBPuts.get())

        // 5b. Direct STOP gate: Trakt Account A STOP 2 waits behind STOP 1, then user switches to Trakt Account B!
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_alice", "ref_alice", 7_776_000L, clock.get() / 1000L))
        val stop1Entered = CountDownLatch(1)
        val releaseStop1 = CountDownLatch(1)
        val bobStopPosts = AtomicInteger(0)

        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/scrobble/stop" -> {
                    val auth = request.getHeader("Authorization").orEmpty()
                    if (auth.contains("tok_bob")) bobStopPosts.incrementAndGet()
                    if (auth.contains("tok_alice")) {
                        stop1Entered.countDown()
                        releaseStop1.await(5, TimeUnit.SECONDS)
                    }
                    MockResponse().setBody("""{"id":8801,"action":"scrobble","progress":95.0}""")
                }
                "/oauth/device/token" -> MockResponse().setBody("""{"access_token":"tok_bob","refresh_token":"ref_bob","expires_in":7776000,"created_at":1760000000}""")
                "/users/settings" -> MockResponse().setBody("""{"user":{"ids":{"slug":"bob"}}}""")
                else -> MockResponse().setResponseCode(404)
            }
        }

        val req = TraktScrobbleRequest(TraktScrobbleAction.STOP, TraktMediaType.MOVIE, TraktMediaIds(imdb = "tt_pin_stop"), progressPercent = 95.0, sessionId = "pin-s1", occurredAtEpochMs = clock.get())
        val stop1 = async(Dispatchers.IO) { client.scrobble.scrobble(req) }
        assertTrue(stop1Entered.await(5, TimeUnit.SECONDS))
        // Direct STOP 2 pins Alice BEFORE waiting on existingGate!
        val stop2 = async(Dispatchers.IO) { client.scrobble.scrobble(req) }
        Thread.sleep(80)

        client.account.disconnectTrakt()
        client.account.pollTraktDeviceAuth("dev_bob")
        releaseStop1.countDown()

        stop1.await()
        val stop2Res = stop2.await()
        assertTrue("Waiting direct STOP must reject Account B via pinned Alice session: $stop2Res", stop2Res is ScrobbleExecutionResult.Skipped && stop2Res.reason == "account_scope_mismatch")
        assertEquals("Zero STOP POSTs may run under Bob's token", 0, bobStopPosts.get())
    }

    // --- Round 6 Fix #7: Throttled 1s ticks accumulate full elapsed watched time across 90s ---

    @Test
    fun throttledProgressTicks_accumulateFullElapsedWatchedTimeAcross90Seconds() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val putBodies = CopyOnWriteArrayList<String>()
        var remoteItemJson: String? = null

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/datastoreGet" -> {
                        val arr = remoteItemJson?.let { "[$it]" } ?: "[]"
                        MockResponse().setBody("""{"result":$arr}""")
                    }
                    "/api/datastorePut" -> {
                        putBodies.add(body)
                        // Echo back the pushed item as the new remote state for subsequent S-A GETs!
                        val parsed = json.parseToJsonElement(body).jsonObject["changes"]?.jsonArray?.firstOrNull()
                        if (parsed != null) remoteItemJson = parsed.toString()
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val movie = MetaPreview("tt_accum_90", "movie", "Accumulate 90s")
        val duration = 3_600_000L

        // Initial tick at t=0, pos=0 (pushes immediately).
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(movie, 0L, duration, isNewPlaySession = true))
        var throttledCount = 0
        for (sec in 1..90) {
            clock.addAndGet(1_000L)
            val res = client.library.recordPlaybackProgress(movie, sec * 1_000L, duration)
            if (res == LibraryWriteResult.Throttled) throttledCount++
        }

        assertTrue("Most 1s ticks must be throttled (got $throttledCount)", throttledCount >= 80)
        assertEquals("Only 4 remote PUTs expected across 0..90s at 30s interval", 4, putBodies.size)
        val stored90 = client.library.observeItem(movie.id).first()!!
        assertEquals("Full 90s elapsed watched time must accumulate across throttled ticks", 90_000L, stored90.state.timeWatchedMs)
        assertEquals(90_000L, stored90.state.overallTimeWatchedMs)
        assertTrue(putBodies.last().contains("\"timeWatched\":90000"))

        // Also verify trailing throttled ticks (91..105s) flush cleanly on finishPlaybackSession!
        for (sec in 91..105) {
            clock.addAndGet(1_000L)
            assertEquals(LibraryWriteResult.Throttled, client.library.recordPlaybackProgress(movie, sec * 1_000L, duration))
        }
        assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(movie, 105_000L, duration))
        val stored105 = client.library.observeItem(movie.id).first()!!
        assertEquals(105_000L, stored105.state.timeWatchedMs)
        assertEquals(105_000L, stored105.state.overallTimeWatchedMs)
    }

    // --- Round 6 Fix #8 & Nit #2: finishPlaybackSession switches episode & markWatched(false) clears series bitfield ---

    @Test
    fun finishPlaybackSession_switchesEpisodeResettingOffsetAndMarkUnwatchedSeriesClearsBitfield() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val episodes = listOf("tt_ep_sw:1:1", "tt_ep_sw:1:2", "tt_ep_sw:1:3")
        val initialBf = StremioWatchedBitfield.constructEmpty(episodes).apply {
            setVideo("tt_ep_sw:1:1", true)
        }.serialize()!!
        val putBodies = CopyOnWriteArrayList<String>()
        var remoteItemJson = """{"_id":"tt_ep_sw","name":"Episode Switch Show","type":"series","removed":false,"temp":false,"_ctime":"2025-01-01T00:00:00.000Z","_mtime":"2026-01-01T00:00:00.000Z","state":{"video_id":"tt_ep_sw:1:1","timesWatched":1,"flaggedWatched":0,"timeOffset":60000,"duration":3600000,"watched":"$initialBf"}}"""

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/datastoreGet" -> MockResponse().setBody("""{"result":[$remoteItemJson]}""")
                    "/api/datastorePut" -> {
                        putBodies.add(body)
                        val parsed = json.parseToJsonElement(body).jsonObject["changes"]?.jsonArray?.firstOrNull()
                        if (parsed != null) remoteItemJson = parsed.toString()
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val series = MetaPreview("tt_ep_sw", "series", "Episode Switch Show")

        // Fix #8: Finish ep2 at 20s against remote ep1 resume at 60s -> MUST save ep2 at 20s!
        assertEquals(
            LibraryWriteResult.Saved,
            client.library.finishPlaybackSession(series, positionMs = 20_000L, durationMs = 3_600_000L, videoId = "tt_ep_sw:1:2"),
        )
        val afterFinish = client.library.observeItem(series.id).first()!!
        assertEquals("tt_ep_sw:1:2", afterFinish.state.videoId)
        assertEquals(20_000L, afterFinish.state.timeOffsetMs)
        assertTrue(putBodies.last().contains("\"video_id\":\"tt_ep_sw:1:2\""))
        assertTrue(putBodies.last().contains("\"timeOffset\":20000"))

        // Nit #2: markWatched(false) on a series without videoId MUST clear the whole watchedBitfield!
        assertEquals(
            LibraryWriteResult.Saved,
            client.library.markWatched(series, watched = false, videoId = null),
        )
        val afterUnwatch = client.library.observeItem(series.id).first()!!
        assertEquals(0, afterUnwatch.state.timesWatched)
        assertEquals(0, afterUnwatch.state.flaggedWatched)
        assertNull("markWatched(false) without videoId must clear series bitfield", afterUnwatch.state.watchedBitfield)
        assertTrue(putBodies.last().contains("\"watched\":null"))
    }

    @Test
    fun progressThrottleDuring503Outage_throttlesOnLastAttemptNotLastSuccess() = runTest {
        credsStore.saveStremioSession("auth_live", StremioUser(id = "u1"))
        val putCount = AtomicInteger(0)
        val serverOnline = AtomicBoolean(false)
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                "/api/datastorePut" -> {
                    putCount.incrementAndGet()
                    if (serverOnline.get()) MockResponse().setBody("""{"result":{"success":true}}""")
                    else MockResponse().setResponseCode(503)
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        val movie = MetaPreview("tt_throttle_503", "movie", "Throttle 503 Movie")
        assertEquals(LibraryWriteResult.Offline, client.library.recordPlaybackProgress(movie, 0L, 1_000_000L))
        for (i in 1..4) {
            clock.set(1_760_000_000_000L + i * 5_000L)
            assertEquals(LibraryWriteResult.Throttled, client.library.recordPlaybackProgress(movie, i * 5_000L, 1_000_000L))
        }
        assertEquals(1, putCount.get())
        assertNull("Offline ticks must leave local Room unchanged", client.library.observeItem(movie.id).first())

        clock.set(1_760_000_035_000L)
        assertEquals(LibraryWriteResult.Offline, client.library.recordPlaybackProgress(movie, 35_000L, 1_000_000L))
        assertEquals(2, putCount.get())

        serverOnline.set(true)
        clock.set(1_760_000_040_000L)
        assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(movie, 40_000L, 1_000_000L))
        assertEquals(3, putCount.get())
        assertEquals(40_000L, client.library.observeItem(movie.id).first()!!.state.timeOffsetMs)
    }

    @Test
    fun traktScrobble_linkedAndUnlinkedAccountsBothRecordExactlyOneHistoryEntryOnReplay() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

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
                    } else "[]"
                    MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody(body)
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        credsStore.saveStremioSession("auth_l", StremioUser(id = "u_linked", traktLinked = true))
        val linkedStop = TraktScrobbleRequest(TraktScrobbleAction.STOP, TraktMediaType.MOVIE, TraktMediaIds(imdb = "tt1010101"), progressPercent = 93.0, sessionId = "linked-session-1", occurredAtEpochMs = clock.get())
        assertTrue(client.scrobble.scrobble(linkedStop) is ScrobbleExecutionResult.QueuedOffline)
        failStop.set(false)
        assertEquals(1, client.account.flushOfflineQueue().succeeded)
        assertTrue(client.scrobble.scrobble(linkedStop) is ScrobbleExecutionResult.Skipped)

        credsStore.saveStremioSession("auth_u", StremioUser(id = "u_unlinked", traktLinked = false))
        return409.set(true)
        val res409 = client.scrobble.scrobble(linkedStop.copy(sessionId = "unlinked-session-1", ids = TraktMediaIds(imdb = "tt1010102")))
        assertTrue(res409 is ScrobbleExecutionResult.Sent)
        assertEquals(5002L, (res409 as ScrobbleExecutionResult.Sent).result.historyId)
        assertEquals(0, db.offlineMutationDao().getPendingCount())
    }

    @Test
    fun watchlistSync_paginatedWatchlistRecoveryAliasMatchingPersonalListsAndOfflineReplay() = runTest {
        credsStore.saveStremioSession("auth_live", StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val watchlistPostOnline = AtomicBoolean(true)
        val remoteStremioItems = Collections.synchronizedMap(mutableMapOf<String, String>())
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/datastoreGet" -> {
                        val matched = synchronized(remoteStremioItems) { remoteStremioItems.entries.filter { (k, _) -> body.contains("\"$k\"") }.map { it.value } }
                        MockResponse().setBody("""{"result":[${matched.joinToString(",")}]}""")
                    }
                    "/api/datastorePut" -> {
                        val changes = json.parseToJsonElement(body).jsonObject["changes"]?.jsonArray.orEmpty()
                        for (el in changes) {
                            val id = el.jsonObject["_id"]?.toString()?.trim('"') ?: continue
                            remoteStremioItems[id] = el.toString()
                        }
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                    else -> MockResponse().setBody("""{"result":{"success":true}}""")
                }
            }
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val body = request.body.readUtf8()
                return when {
                    path == "/sync/watchlist" && request.method == "POST" -> when {
                        !watchlistPostOnline.get() -> MockResponse().setResponseCode(503)
                        body.contains("tt_missing_trakt") -> MockResponse().setBody("""{"added":{"movies":0,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[{"ids":{"imdb":"tt_missing_trakt"}}],"shows":[]}}""")
                        else -> MockResponse().setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                    }
                    path == "/sync/last_activities" -> MockResponse().setBody("""{"movies":{"watchlisted_at":"2026-03-01T00:00:00.000Z"},"shows":{"watchlisted_at":"2026-03-01T00:00:00.000Z"},"lists":{"updated_at":"2026-03-01T00:00:00.000Z"}}""")
                    path.startsWith("/sync/watchlist") && request.method == "GET" -> {
                        if (path.contains("page=2")) {
                            MockResponse().setHeader("X-Pagination-Page-Count", "2").setBody(
                                """[{"listed_at":"2026-01-02T00:00:00.000Z","type":"movie","movie":{"title":"Alias Movie","year":1999,"ids":{"imdb":"tt0137523","tmdb":550,"trakt":100}}}]""",
                            )
                        } else {
                            MockResponse().setHeader("X-Pagination-Page-Count", "2").setBody(
                                """[{"listed_at":"2026-01-01T00:00:00.000Z","type":"movie","movie":{"title":"Page 1 Movie","year":2024,"ids":{"imdb":"tt2000001","trakt":201}}}]""",
                            )
                        }
                    }
                    path.startsWith("/users/me/lists?") -> MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody(
                        """[{"name":"4K Reference","description":"Curated","item_count":1,"updated_at":"2026-01-01T00:00:00.000Z","ids":{"trakt":42,"slug":"4k-ref"}}]""",
                    )
                    path.startsWith("/users/me/lists/42/items") -> MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody(
                        """[{"rank":1,"listed_at":"2026-01-01T00:00:00.000Z","type":"movie","movie":{"title":"Ref Film","year":2025,"ids":{"imdb":"tt3000001","trakt":301}}}]""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        assertEquals(WatchlistToggleResult.Synced, client.watchlist.toggleWatchlist(MetaPreview("tmdb:550", "movie", "Alias Movie"), add = true))
        assertEquals(WatchlistToggleResult.UnmatchedOnTrakt("tt_missing_trakt"), client.watchlist.toggleWatchlist(MetaPreview("tt_missing_trakt", "movie", "Missing"), add = true))
        assertFalse(db.libraryItemDao().getById("tt_missing_trakt")!!.velvetAddedMirror)

        watchlistPostOnline.set(false)
        assertEquals(WatchlistToggleResult.QueuedOffline, client.watchlist.toggleWatchlist(MetaPreview("tt_offline_wl", "movie", "Offline WL"), add = true))

        val sync1 = client.watchlist.syncWatchlistAndLists(forceRefresh = true)
        assertEquals(3, sync1.itemCount)
        assertEquals(1, sync1.personalListsCount)
        assertEquals(0, sync1.stremioMirrorsRemoved)
        assertFalse(client.library.observeItem("tmdb:550").first()!!.removed)
        assertFalse(client.library.observeItem("tt_missing_trakt").first()!!.removed)
        assertEquals("Ref Film", client.watchlist.observePersonalListItems("42").first().single().title)

        client.watchlist.setPersonalListEnabledOnHome("42", true)
        client.watchlist.syncWatchlistAndLists(forceRefresh = true)
        assertEquals(listOf("42"), client.watchlist.observeHomePersonalLists().first().map { it.id })

        watchlistPostOnline.set(true)
        assertEquals(1, client.account.flushOfflineQueue().succeeded)
        assertEquals(0, db.offlineMutationDao().getPendingCount())
    }

    @Test
    fun traktListRefreshRetriesAfterAnItemFetchFailsAndSkipsUnchangedActivities() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("fixture-user", TraktToken("tok_fixture", "ref_fixture", expiresInSec = 7_776_000L, createdAtEpochSec = clock.get() / 1000))
        val requests = CopyOnWriteArrayList<String>()
        val revision = AtomicInteger(1)
        val itemsUnavailable = AtomicBoolean(false)
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath
                requests += path
                return when (path) {
                    "/sync/last_activities" -> MockResponse().setBody("""{"lists":{"updated_at":"2026-03-0${revision.get()}T00:00:00.000Z"}}""")
                    "/sync/watchlist" -> MockResponse().setBody("[]")
                    "/users/me/lists" -> MockResponse().setBody("""[{"name":"Fixture list","item_count":1,"ids":{"trakt":42,"slug":"fixture-list"}}]""")
                    "/users/me/lists/42/items" -> if (itemsUnavailable.get()) MockResponse().setResponseCode(503)
                    else MockResponse().setBody("""[{"rank":1,"type":"movie","movie":{"title":"Fixture film ${revision.get()}","ids":{"imdb":"tt300000${revision.get()}"}}}]""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        assertFalse(client.watchlist.syncWatchlistAndLists(forceRefresh = false).skippedUnchangedByLastActivities)
        assertEquals("Fixture film 1", client.watchlist.observePersonalListItems("42").first().single().title)

        revision.set(2)
        itemsUnavailable.set(true)
        val failure = runCatching { client.watchlist.syncWatchlistAndLists(forceRefresh = false) }.exceptionOrNull()
        assertEquals(listOf("Fixture film 1"), client.watchlist.observePersonalListItems("42").first().map { it.title })
        assertEquals(503, (failure as? TraktApiException)?.httpStatus)

        itemsUnavailable.set(false)
        requests.clear()
        assertFalse(client.watchlist.syncWatchlistAndLists(forceRefresh = false).skippedUnchangedByLastActivities)
        assertEquals(listOf("/sync/last_activities", "/sync/watchlist", "/users/me/lists", "/users/me/lists/42/items"), requests.toList())
        assertEquals("Fixture film 2", client.watchlist.observePersonalListItems("42").first().single().title)

        requests.clear()
        assertTrue(client.watchlist.syncWatchlistAndLists(forceRefresh = false).skippedUnchangedByLastActivities)
        assertEquals(listOf("/sync/last_activities"), requests.toList())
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
        val delayNextMeta = AtomicBoolean(false)

        metaServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (delayNextMeta.get()) {
                    metaInFlight.countDown()
                    releaseMeta.await(5, TimeUnit.SECONDS)
                }
                return MockResponse().setBody("""{"meta":{"id":"tt_private_a","type":"movie","name":"Private Fixture A","videos":[]}}""")
            }
        }
        try {
            credsStore.saveStremioSession("auth_a", StremioUser(id = "user_a"))
            val addon = AddonDescriptor(transportUrl = metaServer.url("/manifest.json").toString(), manifest = AddonManifest("meta.addon", "1.0.0", "Meta", types = listOf("movie"), resources = listOf(ManifestResource("meta"))))
            db.installedAddonDao().insertAll(listOf(InstalledAddonEntity(addon.transportUrl, "meta.addon", 0, json.encodeToString(AddonDescriptor.serializer(), addon), clock.get())))

            assertEquals("Private Fixture A", client.meta.getMeta("movie", "tt_private_a")?.name)
            client.account.signOutStremio()
            assertNull(client.meta.getMeta("movie", "tt_private_a"))

            db.installedAddonDao().insertAll(listOf(InstalledAddonEntity(addon.transportUrl, "meta.addon", 0, json.encodeToString(AddonDescriptor.serializer(), addon), clock.get())))
            delayNextMeta.set(true)
            val inFlightJob = launch(Dispatchers.IO) { client.meta.getMeta("movie", "tt_private_a", forceRefresh = true) }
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
    fun catalogCacheIsolatesTwoInstalledInstancesOfSameAddonManifestId() = runTest {
        val serverA = MockWebServer().apply { start() }
        val serverB = MockWebServer().apply { start() }
        serverA.enqueue(MockResponse().setBody("""{"metas":[{"id":"tt_a1","type":"movie","name":"Instance A Movie"}]}"""))
        serverB.enqueue(MockResponse().setBody("""{"metas":[{"id":"tt_b1","type":"movie","name":"Instance B Movie"}]}"""))
        try {
            val urlA = serverA.url("/manifest.json").toString()
            val urlB = serverB.url("/manifest.json").toString()
            val manifest = AddonManifest("shared.addon", "1.0.0", "Shared", types = listOf("movie"), resources = listOf(ManifestResource("catalog")), catalogs = listOf(ManifestCatalog("movie", "top")))
            db.installedAddonDao().insertAll(
                listOf(
                    InstalledAddonEntity(urlA, "shared.addon", 0, json.encodeToString(AddonDescriptor.serializer(), AddonDescriptor(transportUrl = urlA, manifest = manifest)), clock.get()),
                    InstalledAddonEntity(urlB, "shared.addon", 1, json.encodeToString(AddonDescriptor.serializer(), AddonDescriptor(transportUrl = urlB, manifest = manifest)), clock.get()),
                ),
            )
            val refA = CatalogRef("shared.addon", "Shared", urlA, "movie", "top", "Top")
            val refB = CatalogRef("shared.addon", "Shared", urlB, "movie", "top", "Top")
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
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val stalePollEntered = CountDownLatch(1)
        val releaseStalePoll = CountDownLatch(1)
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/oauth/device/token" -> {
                    if (request.body.readUtf8().contains("stale_dev")) {
                        stalePollEntered.countDown()
                        releaseStalePoll.await(5, TimeUnit.SECONDS)
                        MockResponse().setBody("""{"access_token":"tok_stale","refresh_token":"ref_s","expires_in":7776000,"created_at":1760000000}""")
                    } else {
                        MockResponse().setBody("""{"access_token":"tok_b","refresh_token":"ref_b","expires_in":7776000,"created_at":1760000000}""")
                    }
                }
                "/users/settings" -> {
                    val slug = if (request.getHeader("Authorization") == "Bearer tok_stale") "alice" else "bob"
                    MockResponse().setBody("""{"user":{"ids":{"slug":"$slug"}}}""")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        db.offlineMutationDao().enqueueReplacingDedupe(
            OfflineMutationEntity(accountScope = "trakt:alice", mutationType = OfflineMutationTypes.TRAKT_SCROBBLE, dedupeKey = "STOP:MOVIE:tt1:s1", payloadJson = "{}", createdAtMs = clock.get()),
        )

        val staleJob = async(Dispatchers.IO) { client.account.pollTraktDeviceAuth("stale_dev") }
        assertTrue(stalePollEntered.await(5, TimeUnit.SECONDS))
        client.account.disconnectTrakt()
        releaseStalePoll.countDown()
        assertEquals(TraktDevicePollResult.Expired, staleJob.await())
        assertNull(credsStore.getTraktToken())
        assertEquals(0, db.offlineMutationDao().getPendingCount())

        assertTrue(client.account.pollTraktDeviceAuth("dev_bob") is TraktDevicePollResult.Authorized)
        assertEquals("bob", credsStore.getTraktAccountId())
        assertEquals("tok_b", credsStore.getTraktToken()?.accessToken)
    }

    @Test
    fun startupValidationAcrossRestart_cleansTornCredentialsAndMismatchedRoomOwnership() = runTest {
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
                    id = "tt_stale_a", type = "movie", name = "Stale A", poster = null, removed = false, temp = false,
                    mtimeEpochMs = clock.get(), lastWatchedEpochMs = null, timeOffsetMs = 0L, durationMs = 0L,
                    timesWatched = 0, velvetAddedMirror = false,
                    itemJson = json.encodeToString(StremioLibraryItem.serializer(), StremioLibraryItem("tt_stale_a", "Stale A", "movie", mtimeEpochMs = clock.get())),
                ),
            )
            tornDb.offlineMutationDao().enqueueReplacingDedupe(
                OfflineMutationEntity(accountScope = "trakt:alice", mutationType = OfflineMutationTypes.TRAKT_SCROBBLE, dedupeKey = "k1", payloadJson = "{}", createdAtMs = clock.get()),
            )

            val restarted = DefaultVelvetDataClient.createForTesting(database = tornDb, credentialsStore = tornStore)
            try {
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

            tornStore.saveStremioSession("auth_b", StremioUser(id = "user_b"))
            tornDb.syncMetadataDao().upsert(SyncMetadataEntity("stremio_data_owner", "user_a", clock.get()))
            tornDb.libraryItemDao().upsert(
                LibraryItemEntity(
                    id = "tt_user_a_only", type = "movie", name = "User A Only", poster = null, removed = false, temp = false,
                    mtimeEpochMs = clock.get(), lastWatchedEpochMs = null, timeOffsetMs = 0L, durationMs = 0L,
                    timesWatched = 0, velvetAddedMirror = false,
                    itemJson = json.encodeToString(StremioLibraryItem.serializer(), StremioLibraryItem("tt_user_a_only", "User A Only", "movie", mtimeEpochMs = clock.get())),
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

    @Test
    fun stalePasswordLogin_isRejectedAndLogsOutStaleAuthKey() = runTest {
        val loginAEntered = CountDownLatch(1)
        val releaseLoginA = CountDownLatch(1)
        val loggedOutAuthKeys = CopyOnWriteArrayList<String>()

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/login" -> {
                        if (body.contains("a@example.invalid")) {
                            loginAEntered.countDown()
                            releaseLoginA.await(5, TimeUnit.SECONDS)
                            MockResponse().setBody("""{"result":{"authKey":"auth_a_stale","user":{"_id":"user_a","email":"a@example.invalid"}}}""")
                        } else {
                            MockResponse().setBody("""{"result":{"authKey":"auth_b","user":{"_id":"user_b","email":"b@example.invalid"}}}""")
                        }
                    }
                    "/api/logout" -> {
                        Regex(""""authKey"\s*:\s*"([^"]+)"""").find(body)?.groupValues?.get(1)?.let(loggedOutAuthKeys::add)
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                    "/api/addonCollectionGet" -> MockResponse().setBody("""{"result":{"addons":[]}}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val loginAJob = async(Dispatchers.IO) { runCatching { client.account.signInStremioWithPassword("a@example.invalid", "pw") } }
        assertTrue(loginAEntered.await(5, TimeUnit.SECONDS))

        assertEquals("user_b", client.account.signInStremioWithPassword("b@example.invalid", "pw").id)
        releaseLoginA.countDown()
        val loginAResult = loginAJob.await()
        assertTrue(loginAResult.isFailure)
        assertEquals("stale_login_rejected", (loginAResult.exceptionOrNull() as StremioAccountException).errorCode)
        assertEquals("user_b", credsStore.getStremioUser()?.id)
        assertTrue("Stale authKey must be logged out", loggedOutAuthKeys.contains("auth_a_stale"))
    }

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
                    MockResponse().setBody("""{"result":{"addons":[{"transportUrl":"https://private.addon.invalid/secret-token/manifest.json","manifest":{"id":"priv.addon","version":"1.0.0","name":"Private Addon"}}]}}""")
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
            val addon = AddonDescriptor(transportUrl = addonServer.url("/manifest.json").toString(), manifest = AddonManifest("priv.addon", "1.0.0", "Private", types = listOf("movie"), resources = listOf(ManifestResource("meta"), ManifestResource("catalog")), catalogs = listOf(ManifestCatalog("movie", "top"))))
            db.installedAddonDao().insertAll(listOf(InstalledAddonEntity(addon.transportUrl, "priv.addon", 0, json.encodeToString(AddonDescriptor.serializer(), addon), clock.get())))

            val addonsJob = async(Dispatchers.IO) { client.account.refreshAddons() }
            val metaJob = async(Dispatchers.IO) { client.meta.getMeta("movie", "tt_secret_1", forceRefresh = true) }
            val catalogJob = async(Dispatchers.IO) {
                client.catalogs.loadCatalogPage(CatalogRef("priv.addon", "Private", addon.transportUrl, "movie", "top", "Top"), forceRefresh = true)
            }
            assertTrue(addonsInFlight.await(5, TimeUnit.SECONDS))
            assertTrue(metaInFlight.await(5, TimeUnit.SECONDS))
            assertTrue(catalogInFlight.await(5, TimeUnit.SECONDS))

            client.account.signOutStremio()
            releaseAddons.countDown()
            releaseMeta.countDown()
            releaseCatalog.countDown()

            assertTrue(addonsJob.await().isEmpty())
            assertNull(metaJob.await())
            assertTrue(catalogJob.await().items.isEmpty())
        } finally {
            addonServer.shutdown()
        }
    }

    @Test
    fun fakeVelvetDataClient_supportsSeparateDevicePollTransitionsEpisodeBitfieldAndRemoteServerConfig() = runTest {
        val fake = FakeVelvetDataClient(initialTraktConnected = false, initialStremioSignedIn = true)
        assertFalse(fake.account.observeAccountState().first().traktConnected)

        val code = fake.account.startTraktDeviceAuth()
        assertEquals(TraktDevicePollResult.Pending, fake.account.pollTraktDeviceAuth(code.deviceCode))
        assertFalse(fake.account.observeAccountState().first().traktConnected)

        assertTrue(fake.account.pollTraktDeviceAuth(code.deviceCode) is TraktDevicePollResult.Authorized)
        assertTrue(fake.account.observeAccountState().first().traktConnected)

        val series = MetaPreview("tt9000101", "series", "Signal North")
        assertEquals(LibraryWriteResult.Saved, fake.library.markEpisodeWatched(series, videoId = "tt9000101:1:1", watched = true))
        assertNotNull(fake.library.observeItem("tt9000101").first()?.state?.watchedBitfield)

        val cfg = RemoteServerConfig.parse("https://server.example.invalid:11470").getOrThrow()
        fake.account.setRemoteServerConfig(cfg)
        assertEquals("https://server.example.invalid:11470", fake.account.getRemoteServerConfig()?.baseUrl)
    }

    // --- Round 14: 7 reviewer probes (failed backward seek, cross-account delayed finish,
    //     Trakt STOP history window, cold-meta episode completion, first episode mark flaggedWatched,
    //     Trakt alias bookmark lookup, queued Trakt removal surviving sync) ---

    @Test
    fun round14_failedBackwardSeekPreservesLowerResumeOffsetAcrossPutAndGetFailures() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val remoteById = Collections.synchronizedMap(mutableMapOf<String, String>())
        val failNextGet = AtomicBoolean(false)
        val failNextPut = AtomicBoolean(false)

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/datastoreGet" -> {
                        if (failNextGet.compareAndSet(true, false)) {
                            MockResponse().setResponseCode(503)
                        } else {
                            val matched = synchronized(remoteById) { remoteById.entries.filter { (k, _) -> body.contains("\"$k\"") }.map { it.value } }
                            MockResponse().setBody("""{"result":[${matched.joinToString(",")}]}""")
                        }
                    }
                    "/api/datastorePut" -> {
                        if (failNextPut.compareAndSet(true, false)) {
                            MockResponse().setResponseCode(503)
                        } else {
                            val parsed = json.parseToJsonElement(body).jsonObject["changes"]?.jsonArray?.firstOrNull()
                            val id = parsed?.jsonObject?.get("_id")?.toString()?.trim('"')
                            if (id != null) remoteById[id] = parsed.toString()
                            MockResponse().setBody("""{"result":{"success":true}}""")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val dur = 200_000L

        // Case A: save 60s -> backward seek to 10s fails on PUT -> finish at 40s MUST write 40s (not 60s).
        val moviePut = MetaPreview("tt_r14_seek_put", "movie", "Seek Put Fail")
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(moviePut, 60_000L, dur, isNewPlaySession = true))
        assertEquals(60_000L, client.library.observeItem(moviePut.id).first()!!.state.timeOffsetMs)

        failNextPut.set(true)
        clock.addAndGet(5_000L)
        assertEquals(LibraryWriteResult.Offline, client.library.recordPlaybackProgress(moviePut, 10_000L, dur, isSeek = true))
        clock.addAndGet(30_000L)
        assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(moviePut, 40_000L, dur))
        assertEquals(
            "Finish after failed backward-seek PUT must persist 40s, not restore older 60s offset",
            40_000L,
            client.library.observeItem(moviePut.id).first()!!.state.timeOffsetMs,
        )

        // Case B: remote starts at 60s (NotEstablished) -> backward seek to 10s fails on GET ->
        // subsequent normal progress at 35s MUST write 35s (not 60s).
        val movieGet = MetaPreview("tt_r14_seek_get", "movie", "Seek Get Fail")
        remoteById[movieGet.id] = """{"_id":"tt_r14_seek_get","name":"Seek Get Fail","type":"movie","removed":false,"temp":false,"_ctime":"2025-01-01T00:00:00.000Z","_mtime":"2026-01-01T00:00:00.000Z","state":{"video_id":"tt_r14_seek_get","timesWatched":0,"flaggedWatched":0,"timeOffset":60000,"timeWatched":60000,"overallTimeWatched":60000,"duration":200000}}"""

        failNextGet.set(true)
        assertEquals(LibraryWriteResult.Offline, client.library.recordPlaybackProgress(movieGet, 10_000L, dur, isSeek = true))
        clock.addAndGet(35_000L)
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(movieGet, 35_000L, dur))
        assertEquals(
            "Progress after failed backward-seek GET must persist 35s, not restore older 60s offset",
            35_000L,
            client.library.observeItem(movieGet.id).first()!!.state.timeOffsetMs,
        )
    }

    @Test
    fun round14_delayedFinishAfterAccountSwitchReturnsSessionChangedWithZeroNetworkCalls() = runTest {
        val remoteByAuth = Collections.synchronizedMap(mutableMapOf<String, MutableMap<String, String>>())
        val getCount = AtomicInteger(0)
        val putCount = AtomicInteger(0)

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                val auth = json.parseToJsonElement(body).jsonObject["authKey"]?.toString()?.trim('"') ?: ""
                val store = remoteByAuth.getOrPut(auth) { Collections.synchronizedMap(mutableMapOf()) }
                return when (request.path) {
                    "/api/datastoreGet" -> {
                        getCount.incrementAndGet()
                        val matched = synchronized(store) { store.entries.filter { (k, _) -> body.contains("\"$k\"") }.map { it.value } }
                        MockResponse().setBody("""{"result":[${matched.joinToString(",")}]}""")
                    }
                    "/api/datastorePut" -> {
                        putCount.incrementAndGet()
                        val parsed = json.parseToJsonElement(body).jsonObject["changes"]?.jsonArray?.firstOrNull()
                        val id = parsed?.jsonObject?.get("_id")?.toString()?.trim('"')
                        if (id != null) store[id] = parsed.toString()
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val movie = MetaPreview("tt_r14_acc", "movie", "Account Switch Movie")
        val dur = 120_000L

        // Account A plays movie.
        credsStore.saveStremioSession("auth_a", StremioUser(id = "user_a"))
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(movie, 30_000L, dur, isNewPlaySession = true))

        // Account A signs out and Account B signs in.
        client.account.signOutStremio()
        credsStore.saveStremioSession("auth_b", StremioUser(id = "user_b"))
        getCount.set(0)
        putCount.set(0)

        // Account A's delayed teardown finish MUST be rejected with SessionChanged and 0 network calls.
        assertEquals(LibraryWriteResult.SessionChanged, client.library.finishPlaybackSession(movie, 45_000L, dur))
        assertEquals("Delayed finish from previous account must issue 0 GETs", 0, getCount.get())
        assertEquals("Delayed finish from previous account must issue 0 PUTs", 0, putCount.get())
        assertNull("Account B local library must stay empty", client.library.observeItem(movie.id).first())
        assertTrue("Account B remote library must stay empty", remoteByAuth["auth_b"].orEmpty().isEmpty())

        // Account A's delayed non-new progress tick MUST also be rejected with SessionChanged and 0 network calls.
        assertEquals(LibraryWriteResult.SessionChanged, client.library.recordPlaybackProgress(movie, 50_000L, dur, isNewPlaySession = false))
        assertEquals(0, getCount.get())
        assertEquals(0, putCount.get())

        // Account B starting a genuine new play session succeeds normally for Account B.
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(movie, 5_000L, dur, isNewPlaySession = true))
        clock.addAndGet(15_000L)
        assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(movie, 20_000L, dur))
        assertEquals(20_000L, client.library.observeItem(movie.id).first()!!.state.timeOffsetMs)
        assertTrue(remoteByAuth["auth_b"]!!.containsKey(movie.id))
    }

    @Test
    fun round14_traktStopReplayDoesNotClaimEarlierHistoryEntryBeforeFirstAttempt() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val t0 = clock.get()
        val fiveMinBeforeIso = java.time.Instant.ofEpochMilli(t0 - 5L * 60L * 1000L).toString()
        val failFirstStop = AtomicBoolean(true)
        val stopPosts = AtomicInteger(0)
        val historyQueries = CopyOnWriteArrayList<String>()

        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/scrobble/stop" -> {
                    val n = stopPosts.incrementAndGet()
                    if (failFirstStop.compareAndSet(true, false)) {
                        MockResponse().setResponseCode(503)
                    } else {
                        MockResponse().setBody("""{"id":777002,"action":"scrobble","progress":95.0,"movie":{"ids":{"imdb":"tt_r14_hist","trakt":5001}}}""")
                    }
                }
                request.path?.startsWith("/sync/history") == true -> {
                    historyQueries.add(request.path!!)
                    // Server returns an earlier play dated 5 minutes BEFORE t0 (simulating a server
                    // ignoring or widening date filters); client MUST reject it as predating attempt!
                    MockResponse()
                        .setHeader("X-Pagination-Page-Count", "1")
                        .setBody("""[{"id":777001,"watched_at":"$fiveMinBeforeIso","type":"movie","movie":{"ids":{"imdb":"tt_r14_hist","trakt":5001}}}]""")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        val req = TraktScrobbleRequest(
            action = TraktScrobbleAction.STOP,
            mediaType = TraktMediaType.MOVIE,
            ids = TraktMediaIds(imdb = "tt_r14_hist"),
            progressPercent = 95.0,
            sessionId = "r14_replay_sess",
            occurredAtEpochMs = t0,
        )

        // First attempt at t0 returns 503 before creating any history entry.
        val first = client.scrobble.scrobble(req)
        assertTrue(first is ScrobbleExecutionResult.QueuedOffline)
        assertEquals(1, stopPosts.get())

        // Replay at t0 + 60s MUST NOT claim the 5-minute-earlier history entry (777001); it MUST POST a new STOP!
        clock.addAndGet(60_000L)
        val flush = client.account.flushOfflineQueue()
        assertEquals(1, flush.succeeded)
        assertEquals(0, flush.failed)
        assertEquals("Replay must POST new STOP instead of claiming 5-min-earlier entry", 2, stopPosts.get())
        assertFalse(
            "History entry predating first attempt by 5 minutes must NEVER be consumed",
            db.consumedTraktHistoryDao().exists("trakt:alice:777001"),
        )
        assertTrue(db.consumedTraktHistoryDao().exists("trakt:alice:777002"))
    }

    @Test
    fun round14_coldMetaCacheSeriesCompletionFetchesMetaOrReportsMissingBitfieldExplicitly() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val remoteById = Collections.synchronizedMap(mutableMapOf<String, String>())
        val metaMode = AtomicReference("online") // "online", "offline", "empty"

        val metaServer = MockWebServer().apply { start() }
        metaServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (metaMode.get()) {
                "offline" -> MockResponse().setResponseCode(503)
                "empty" -> MockResponse().setBody("""{"meta":{"id":"tt_r14_empty","type":"series","name":"Empty Meta Show","videos":[]}}""")
                else -> when {
                    request.path?.contains("tt_r14_cold1") == true -> MockResponse().setBody(
                        """{"meta":{"id":"tt_r14_cold1","type":"series","name":"Cold Show 1","videos":[{"id":"tt_r14_cold1:1:1","season":1,"episode":1},{"id":"tt_r14_cold1:1:2","season":1,"episode":2}]}}""",
                    )
                    request.path?.contains("tt_r14_cold2") == true -> MockResponse().setBody(
                        """{"meta":{"id":"tt_r14_cold2","type":"series","name":"Cold Show 2","videos":[{"id":"tt_r14_cold2:1:1","season":1,"episode":1},{"id":"tt_r14_cold2:1:2","season":1,"episode":2}]}}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/datastoreGet" -> {
                        val matched = synchronized(remoteById) { remoteById.entries.filter { (k, _) -> body.contains("\"$k\"") }.map { it.value } }
                        MockResponse().setBody("""{"result":[${matched.joinToString(",")}]}""")
                    }
                    "/api/datastorePut" -> {
                        val parsed = json.parseToJsonElement(body).jsonObject["changes"]?.jsonArray?.firstOrNull()
                        val id = parsed?.jsonObject?.get("_id")?.toString()?.trim('"')
                        if (id != null) remoteById[id] = parsed.toString()
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        try {
            val addon = AddonDescriptor(
                transportUrl = metaServer.url("/manifest.json").toString(),
                manifest = AddonManifest("meta.r14", "1.0.0", "Meta R14", types = listOf("series"), resources = listOf(ManifestResource("meta"))),
            )
            db.installedAddonDao().insertAll(
                listOf(InstalledAddonEntity(addon.transportUrl, "meta.r14", 0, json.encodeToString(AddonDescriptor.serializer(), addon), clock.get())),
            )
            val dur = 100_000L

            // Case A: Cold meta cache + meta addon online -> recordPlaybackProgress past 70% fetches meta & sets watched bit!
            db.metaCacheDao().deleteAll()
            val show1 = MetaPreview("tt_r14_cold1", "series", "Cold Show 1")
            assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(show1, 0L, dur, videoId = "tt_r14_cold1:1:2", isNewPlaySession = true))
            clock.addAndGet(80_000L)
            assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(show1, 80_000L, dur, videoId = "tt_r14_cold1:1:2"))
            val saved1 = client.library.observeItem(show1.id).first()!!
            assertEquals(1, saved1.state.flaggedWatched)
            assertNotNull("Cold-cache progress completion must populate watchedBitfield", saved1.state.watchedBitfield)
            val bf1 = StremioWatchedBitfield.constructAndResize(saved1.state.watchedBitfield, listOf("tt_r14_cold1:1:1", "tt_r14_cold1:1:2"))
            assertFalse(bf1.getVideo("tt_r14_cold1:1:1"))
            assertTrue(bf1.getVideo("tt_r14_cold1:1:2"))

            // Case B: Cold meta cache + meta addon online -> finishPlaybackSession past 70% fetches meta & sets watched bit!
            db.metaCacheDao().deleteAll()
            val show2 = MetaPreview("tt_r14_cold2", "series", "Cold Show 2")
            assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(show2, 0L, dur, videoId = "tt_r14_cold2:1:1", isNewPlaySession = true))
            clock.addAndGet(10_000L)
            assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(show2, 80_000L, dur, videoId = "tt_r14_cold2:1:1"))
            val saved2 = client.library.observeItem(show2.id).first()!!
            assertEquals(1, saved2.state.flaggedWatched)
            assertNotNull("Cold-cache finish completion must populate watchedBitfield", saved2.state.watchedBitfield)
            val bf2 = StremioWatchedBitfield.constructAndResize(saved2.state.watchedBitfield, listOf("tt_r14_cold2:1:1", "tt_r14_cold2:1:2"))
            assertTrue(bf2.getVideo("tt_r14_cold2:1:1"))

            // Case C: Cold meta cache + meta addon offline -> saves progress & reports SavedWithoutEpisodeBitfield("meta_unreachable").
            db.metaCacheDao().deleteAll()
            metaMode.set("offline")
            val showOff = MetaPreview("tt_r14_off", "series", "Offline Meta Show")
            assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(showOff, 0L, dur, videoId = "tt_r14_off:1:1", isNewPlaySession = true))
            clock.addAndGet(80_000L)
            assertEquals(
                LibraryWriteResult.SavedWithoutEpisodeBitfield("meta_unreachable"),
                client.library.recordPlaybackProgress(showOff, 80_000L, dur, videoId = "tt_r14_off:1:1"),
            )
            val savedOff = client.library.observeItem(showOff.id).first()!!
            assertEquals(1, savedOff.state.flaggedWatched)
            assertEquals(80_000L, savedOff.state.timeOffsetMs)
            assertNull(savedOff.state.watchedBitfield)

            // Case D: Cold meta cache + meta addon returns HTTP 200 videos=[] -> saves progress & reports SavedWithoutEpisodeBitfield("episode_order_unavailable").
            db.metaCacheDao().deleteAll()
            metaMode.set("empty")
            val showEmpty = MetaPreview("tt_r14_empty", "series", "Empty Meta Show")
            assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(showEmpty, 0L, dur, videoId = "tt_r14_empty:1:1", isNewPlaySession = true))
            clock.addAndGet(10_000L)
            assertEquals(
                LibraryWriteResult.SavedWithoutEpisodeBitfield("episode_order_unavailable"),
                client.library.finishPlaybackSession(showEmpty, 80_000L, dur, videoId = "tt_r14_empty:1:1"),
            )
            val savedEmpty = client.library.observeItem(showEmpty.id).first()!!
            assertEquals(1, savedEmpty.state.flaggedWatched)
            assertNull(savedEmpty.state.watchedBitfield)
        } finally {
            metaServer.shutdown()
        }
    }

    @Test
    fun round14_firstExplicitEpisodeMarkOnFreshSeriesRowSetsFlaggedWatched() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val remoteById = Collections.synchronizedMap(mutableMapOf<String, String>())
        val metaServer = MockWebServer().apply { start() }
        metaServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setBody(
                """{"meta":{"id":"tt_r14_epmark","type":"series","name":"Fresh Ep Mark","videos":[{"id":"tt_r14_epmark:1:1","season":1,"episode":1},{"id":"tt_r14_epmark:1:2","season":1,"episode":2}]}}""",
            )
        }
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/datastoreGet" -> {
                        val matched = synchronized(remoteById) { remoteById.entries.filter { (k, _) -> body.contains("\"$k\"") }.map { it.value } }
                        MockResponse().setBody("""{"result":[${matched.joinToString(",")}]}""")
                    }
                    "/api/datastorePut" -> {
                        val parsed = json.parseToJsonElement(body).jsonObject["changes"]?.jsonArray?.firstOrNull()
                        val id = parsed?.jsonObject?.get("_id")?.toString()?.trim('"')
                        if (id != null) remoteById[id] = parsed.toString()
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        try {
            val addon = AddonDescriptor(
                transportUrl = metaServer.url("/manifest.json").toString(),
                manifest = AddonManifest("meta.r14.ep", "1.0.0", "Meta R14 Ep", types = listOf("series"), resources = listOf(ManifestResource("meta"))),
            )
            db.installedAddonDao().insertAll(
                listOf(InstalledAddonEntity(addon.transportUrl, "meta.r14.ep", 0, json.encodeToString(AddonDescriptor.serializer(), addon), clock.get())),
            )

            val series = MetaPreview("tt_r14_epmark", "series", "Fresh Ep Mark")
            assertEquals(
                LibraryWriteResult.Saved,
                client.library.markEpisodeWatched(series, videoId = "tt_r14_epmark:1:1", watched = true),
            )
            val saved = client.library.observeItem(series.id).first()!!
            assertEquals("tt_r14_epmark:1:1", saved.state.videoId)
            assertEquals("First explicit episode mark on fresh row must set flaggedWatched == 1", 1, saved.state.flaggedWatched)
            assertEquals(0L, saved.state.timeOffsetMs)
            assertEquals(1, saved.state.timesWatched)
            val bf = StremioWatchedBitfield.constructAndResize(saved.state.watchedBitfield, listOf("tt_r14_epmark:1:1", "tt_r14_epmark:1:2"))
            assertTrue(bf.getVideo("tt_r14_epmark:1:1"))
            assertFalse(bf.getVideo("tt_r14_epmark:1:2"))
        } finally {
            metaServer.shutdown()
        }
    }

    @Test
    fun round15_watchlistLookupAndRemovalMatchExactCanonicalKeyAndSendStoredIds() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                "/api/datastorePut" -> MockResponse().setBody("""{"result":{"success":true}}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
        val removeBodies = CopyOnWriteArrayList<String>()
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/sync/last_activities" -> MockResponse().setBody("""{"all":"2026-06-01T00:00:00.000Z"}""")
                request.path?.startsWith("/sync/watchlist/remove") == true -> {
                    removeBodies.add(request.body.readUtf8())
                    MockResponse().setBody("""{"deleted":{"movies":1,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                }
                request.path?.startsWith("/sync/watchlist") == true -> MockResponse()
                    .setHeader("X-Pagination-Page-Count", "1")
                    .setBody(
                        """[{"listed_at":"2026-06-01T00:00:00.000Z","type":"movie","movie":{"title":"Alias Sync Movie","year":2025,"ids":{"trakt":100,"slug":"alias-sync-movie","imdb":"tt0137523","tmdb":550}}}]""",
                    )
                request.path?.startsWith("/users/me/lists") == true -> MockResponse()
                    .setHeader("X-Pagination-Page-Count", "1")
                    .setBody("[]")
                else -> MockResponse().setResponseCode(404)
            }
        }

        val syncOutcome = client.watchlist.syncWatchlistAndLists(forceRefresh = true)
        assertEquals(1, syncOutcome.itemCount)

        // The Trakt row maps to exactly one canonical key: (movie, IMDb id). No alias matches.
        assertTrue(client.watchlist.observeIsOnWatchlist("movie", "tt0137523").first())
        assertFalse("TMDB id is not an alias of the IMDb-keyed row", client.watchlist.observeIsOnWatchlist("movie", "tmdb:550").first())
        assertFalse("Trakt id is not an alias", client.watchlist.observeIsOnWatchlist("movie", "trakt:100").first())
        assertFalse("Slug is not an alias", client.watchlist.observeIsOnWatchlist("movie", "alias-sync-movie").first())
        assertFalse("Same id under another type is another key", client.watchlist.observeIsOnWatchlist("series", "tt0137523").first())

        // A removal under a different id is a different key: the canonical row stays.
        assertEquals(
            WatchlistToggleResult.Synced,
            client.watchlist.toggleWatchlist(item = MetaPreview("tmdb:550", "movie", "Alias Sync Movie"), add = false),
        )
        assertTrue(client.watchlist.observeIsOnWatchlist("movie", "tt0137523").first())

        // Removing the canonical key sends the full Trakt ids stored for that row.
        removeBodies.clear()
        assertEquals(
            WatchlistToggleResult.Synced,
            client.watchlist.toggleWatchlist(item = MetaPreview("tt0137523", "movie", "Alias Sync Movie"), add = false),
        )
        assertFalse(client.watchlist.observeIsOnWatchlist("movie", "tt0137523").first())
        val sent = json.parseToJsonElement(removeBodies.single()).jsonObject["movies"]!!.jsonArray.single()
            .jsonObject["ids"]!!.jsonObject
        assertEquals("tt0137523", sent["imdb"]!!.toString().trim('"'))
        assertEquals("550", sent["tmdb"]!!.toString())
        assertEquals("100", sent["trakt"]!!.toString())
    }

    @Test
    fun round14_queuedTraktWatchlistRemovalSurvivesSyncAndRemainsRemovedAfterFlush() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val traktRemoveFails = AtomicBoolean(true)
        val traktRemovePosts = AtomicInteger(0)
        val remoteWatchlistIds = Collections.synchronizedSet(mutableSetOf("tt_r14_rem1", "tt_r14_rem2"))

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                "/api/datastorePut" -> MockResponse().setBody("""{"result":{"success":true}}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/sync/last_activities" -> MockResponse().setBody("""{"all":"2026-06-02T00:00:00.000Z"}""")
                request.path?.startsWith("/sync/watchlist/remove") == true -> {
                    traktRemovePosts.incrementAndGet()
                    val body = request.body.readUtf8()
                    if (traktRemoveFails.get()) {
                        MockResponse().setResponseCode(503)
                    } else {
                        if (body.contains("tt_r14_rem1")) remoteWatchlistIds.remove("tt_r14_rem1")
                        if (body.contains("889")) remoteWatchlistIds.remove("tt_r14_rem2")
                        MockResponse().setBody("""{"deleted":{"movies":1,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                    }
                }
                request.path?.startsWith("/sync/watchlist") == true -> {
                    val entries = buildList {
                        if ("tt_r14_rem1" in remoteWatchlistIds) {
                            add("""{"listed_at":"2026-06-01T00:00:00.000Z","type":"movie","movie":{"title":"Rem One","year":2025,"ids":{"trakt":8801,"imdb":"tt_r14_rem1","tmdb":888}}}""")
                        }
                        if ("tt_r14_rem2" in remoteWatchlistIds) {
                            add("""{"listed_at":"2026-06-01T00:00:00.000Z","type":"movie","movie":{"title":"Rem Two","year":2025,"ids":{"trakt":8802,"imdb":"tt_r14_rem2","tmdb":889}}}""")
                        }
                    }
                    MockResponse()
                        .setHeader("X-Pagination-Page-Count", "1")
                        .setBody("[${entries.joinToString(",")}]")
                }
                request.path?.startsWith("/users/me/lists") == true -> MockResponse()
                    .setHeader("X-Pagination-Page-Count", "1")
                    .setBody("[]")
                else -> MockResponse().setResponseCode(404)
            }
        }

        // Initial sync populates both bookmarks.
        assertEquals(2, client.watchlist.syncWatchlistAndLists(forceRefresh = true).itemCount)
        assertTrue(client.watchlist.observeIsOnWatchlist("movie", "tt_r14_rem1").first())

        // Queue removals during Trakt 503 by canonical key; the second removal is sent with the
        // stored Trakt ids (the dispatcher recognizes it by its TMDB number).
        assertEquals(
            WatchlistToggleResult.QueuedOffline,
            client.watchlist.toggleWatchlist(MetaPreview("tt_r14_rem1", "movie", "Rem One"), add = false),
        )
        assertEquals(
            WatchlistToggleResult.QueuedOffline,
            client.watchlist.toggleWatchlist(MetaPreview("tt_r14_rem2", "movie", "Rem Two"), add = false),
        )
        assertFalse(client.watchlist.observeIsOnWatchlist("movie", "tt_r14_rem1").first())
        assertFalse(client.watchlist.observeIsOnWatchlist("movie", "tt_r14_rem2").first())

        // Sync runs while Trakt remove is STILL 503 and remote watchlist STILL returns both items ->
        // queued removals MUST NOT be undone by sync!
        val midSync = client.watchlist.syncWatchlistAndLists(forceRefresh = true)
        assertEquals("Sync must exclude items shadowed by pending TRAKT_WATCHLIST_REMOVE", 0, midSync.itemCount)
        assertFalse(client.watchlist.observeIsOnWatchlist("movie", "tt_r14_rem1").first())
        assertFalse(client.watchlist.observeIsOnWatchlist("movie", "tt_r14_rem2").first())

        // Trakt recovers -> flush sends both removals and local watchlist stays removed!
        traktRemoveFails.set(false)
        val flush = client.account.flushOfflineQueue()
        assertEquals(2, flush.succeeded)
        assertEquals(0, flush.failed)
        assertFalse(client.watchlist.observeIsOnWatchlist("movie", "tt_r14_rem1").first())
        assertFalse(client.watchlist.observeIsOnWatchlist("movie", "tt_r14_rem2").first())
        assertTrue(remoteWatchlistIds.isEmpty())
    }

    // --- Round 15: play-session handles, canonical watchlist keys, STOP lower bound, bit repair ---

    /** Per-auth in-memory Stremio datastore used by the round-15 probes. */
    private class R15StremioRemote {
        val rowsByAuth: MutableMap<String, MutableMap<String, String>> = Collections.synchronizedMap(mutableMapOf())
        val gets = AtomicInteger(0)
        val puts = AtomicInteger(0)

        /** Runs (blocking) before a datastoreGet answers; used to interleave account switches. */
        @Volatile var beforeGetAnswers: (() -> Unit)? = null
        @Volatile var beforePutAnswers: (() -> Unit)? = null
        val failGets = AtomicBoolean(false)

        /** "ok", "reject" before storing, or "lost_ack" after storing. */
        val putMode = AtomicReference("ok")

        fun rows(auth: String): MutableMap<String, String> =
            rowsByAuth.getOrPut(auth) { Collections.synchronizedMap(mutableMapOf()) }
    }

    private fun installR15StremioRemote(): R15StremioRemote {
        val remote = R15StremioRemote()
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                val auth = runCatching {
                    json.parseToJsonElement(body).jsonObject["authKey"]?.toString()?.trim('"')
                }.getOrNull().orEmpty()
                val store = remote.rows(auth)
                return when (request.path) {
                    "/api/datastoreGet" -> {
                        remote.gets.incrementAndGet()
                        remote.beforeGetAnswers?.invoke()
                        if (remote.failGets.get()) return MockResponse().setResponseCode(503)
                        val all = json.parseToJsonElement(body).jsonObject["all"]?.toString() == "true"
                        val matched = synchronized(store) { store.entries.filter { (k, _) -> all || body.contains("\"$k\"") }.map { it.value } }
                        MockResponse().setBody("""{"result":[${matched.joinToString(",")}]}""")
                    }
                    "/api/datastorePut" -> {
                        remote.puts.incrementAndGet()
                        remote.beforePutAnswers?.invoke()
                        if (remote.putMode.get() == "reject") return MockResponse().setResponseCode(503)
                        val parsed = json.parseToJsonElement(body).jsonObject["changes"]?.jsonArray?.firstOrNull()
                        val id = parsed?.jsonObject?.get("_id")?.toString()?.trim('"')
                        if (id != null) store[id] = parsed.toString()
                        if (remote.putMode.get() == "lost_ack") {
                            MockResponse().setResponseCode(503)
                        } else {
                            MockResponse().setBody("""{"result":{"success":true}}""")
                        }
                    }
                    else -> MockResponse().setBody("""{"result":{"success":true}}""")
                }
            }
        }
        return remote
    }

    private fun R15StremioRemote.state(auth: String, id: String): kotlinx.serialization.json.JsonObject? =
        rows(auth)[id]?.let { json.parseToJsonElement(it).jsonObject["state"]?.jsonObject }

    private fun kotlinx.serialization.json.JsonObject.num(field: String): Long? =
        this[field]?.toString()?.trim('"')?.toLongOrNull()

    @Test
    fun round15_resumeAfterSignOutOpensNewHandleForSameAndOtherUserAndOldHandlesAreRefusedWithoutNetwork() = runTest {
        val remote = installR15StremioRemote()
        val movie = MetaPreview("tt_r15_resume", "movie", "Resume Movie")
        val dur = 120_000L

        credsStore.saveStremioSession("auth_a", StremioUser(id = "user_a"))
        val firstPlay = client.library.openPlaySession(movie, videoId = movie.id, isNewPlay = true)
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(firstPlay, 30_000L, dur))

        // Same user signs out and back in, then resumes (not a new play): the resume is saved.
        client.account.signOutStremio()
        credsStore.saveStremioSession("auth_a", StremioUser(id = "user_a"))
        val resumeSameUser = client.library.openPlaySession(movie, videoId = movie.id, isNewPlay = false)
        clock.addAndGet(31_000L)
        assertEquals(
            "Resume after sign-out by the same user must be saved",
            LibraryWriteResult.Saved,
            client.library.recordPlaybackProgress(resumeSameUser, 40_000L, dur),
        )
        assertEquals(40_000L, remote.state("auth_a", movie.id)!!.num("timeOffset"))

        // The handle from before the sign-out is dead: refused with zero network calls.
        remote.gets.set(0)
        remote.puts.set(0)
        assertEquals(LibraryWriteResult.SessionChanged, client.library.recordPlaybackProgress(firstPlay, 90_000L, dur))
        assertEquals(LibraryWriteResult.SessionChanged, client.library.finishPlaybackSession(firstPlay, 95_000L, dur))
        assertEquals(0, remote.gets.get())
        assertEquals(0, remote.puts.get())
        assertEquals(40_000L, remote.state("auth_a", movie.id)!!.num("timeOffset"))

        // Another user signs in and resumes the same title: saved to that user's library only.
        client.account.signOutStremio()
        credsStore.saveStremioSession("auth_b", StremioUser(id = "user_b"))
        val resumeOtherUser = client.library.openPlaySession(movie, videoId = movie.id, isNewPlay = false)
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(resumeOtherUser, 10_000L, dur))
        assertEquals(10_000L, remote.state("auth_b", movie.id)!!.num("timeOffset"))

        remote.gets.set(0)
        remote.puts.set(0)
        assertEquals(LibraryWriteResult.SessionChanged, client.library.finishPlaybackSession(resumeSameUser, 100_000L, dur))
        assertEquals(0, remote.gets.get())
        assertEquals(0, remote.puts.get())
        assertEquals(40_000L, remote.state("auth_a", movie.id)!!.num("timeOffset"))
        assertEquals(10_000L, remote.state("auth_b", movie.id)!!.num("timeOffset"))
    }

    @Test
    fun round15_delayedFinishFromAccountANeverOverwritesAccountBNewPlayOfSameMovie() = runTest {
        val remote = installR15StremioRemote()
        val movie = MetaPreview("tt_r15_overwrite", "movie", "Shared Movie")
        val dur = 7_200_000L

        credsStore.saveStremioSession("auth_a", StremioUser(id = "user_a"))
        val playA = client.library.openPlaySession(movie, videoId = movie.id, isNewPlay = true)
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(playA, 3_000_000L, dur))

        client.account.signOutStremio()
        credsStore.saveStremioSession("auth_b", StremioUser(id = "user_b"))
        val playB = client.library.openPlaySession(movie, videoId = movie.id, isNewPlay = true)
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(playB, 600_000L, dur))

        // A's player tears down late, after B started a new play of the same movie.
        remote.gets.set(0)
        remote.puts.set(0)
        assertEquals(LibraryWriteResult.SessionChanged, client.library.finishPlaybackSession(playA, 3_600_000L, dur))
        assertEquals(0, remote.gets.get())
        assertEquals(0, remote.puts.get())
        assertEquals(600_000L, remote.state("auth_b", movie.id)!!.num("timeOffset"))
        assertEquals(600_000L, client.library.observeItem(movie.id).first()!!.state.timeOffsetMs)

        // B's own play continues normally.
        clock.addAndGet(31_000L)
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(playB, 630_000L, dur))
        assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(playB, 640_000L, dur))
        assertEquals(640_000L, remote.state("auth_b", movie.id)!!.num("timeOffset"))
    }

    @Test
    fun round15_metaFetchStartedUnderAccountANeverReachesAccountBAddonsOrCache(): Unit = runBlocking {
        val remote = installR15StremioRemote()
        val metaA = MockWebServer().apply { start() }
        val metaB = MockWebServer().apply { start() }
        val metaBody = """{"meta":{"id":"tt_r15_leak","type":"series","name":"Private Show","videos":[{"id":"tt_r15_leak:1:1","season":1,"episode":1},{"id":"tt_r15_leak:1:2","season":1,"episode":2}]}}"""
        metaA.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setBody(metaBody)
        }
        metaB.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setBody(metaBody)
        }
        fun addonEntity(server: MockWebServer, id: String): InstalledAddonEntity {
            val addon = AddonDescriptor(
                transportUrl = server.url("/manifest.json").toString(),
                manifest = AddonManifest(id, "1.0.0", id, types = listOf("series"), resources = listOf(ManifestResource("meta"))),
            )
            return InstalledAddonEntity(addon.transportUrl, id, 0, json.encodeToString(AddonDescriptor.serializer(), addon), clock.get())
        }
        try {
            credsStore.saveStremioSession("auth_a", StremioUser(id = "user_a"))
            db.installedAddonDao().insertAll(listOf(addonEntity(metaA, "meta.a")))
            val show = MetaPreview("tt_r15_leak", "series", "Private Show")
            val dur = 100_000L
            val play = client.library.openPlaySession(show, videoId = "tt_r15_leak:1:2", isNewPlay = true)
            assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(play, 0L, dur))
            db.metaCacheDao().deleteAll()

            // The completing tick's GET is answered only after A signed out and B signed in with
            // B's own addon, so the cold-cache meta fetch happens under B's session.
            val getEntered = CountDownLatch(1)
            val switched = CountDownLatch(1)
            remote.beforeGetAnswers = {
                getEntered.countDown()
                switched.await(5, TimeUnit.SECONDS)
            }
            clock.addAndGet(80_000L)
            val write = async(Dispatchers.IO) { client.library.recordPlaybackProgress(play, 80_000L, dur) }
            assertTrue(getEntered.await(5, TimeUnit.SECONDS))
            remote.beforeGetAnswers = null
            client.account.signOutStremio()
            credsStore.saveStremioSession("auth_b", StremioUser(id = "user_b"))
            db.installedAddonDao().insertAll(listOf(addonEntity(metaB, "meta.b")))
            val metaARequestsBefore = metaA.requestCount
            switched.countDown()

            assertEquals(LibraryWriteResult.SessionChanged, withTimeout(10_000L) { write.await() })
            assertEquals("A's title must never reach B's addon", 0, metaB.requestCount)
            assertEquals("A's addons are gone; no meta request at all", metaARequestsBefore, metaA.requestCount)
            assertNull("Nothing cached under B", db.metaCacheDao().get("series|${show.id}"))
            assertTrue("Nothing written to B's library", remote.rows("auth_b").isEmpty())
        } finally {
            metaA.shutdown()
            metaB.shutdown()
        }
    }

    @Test
    fun round15_supersededAndFinishedHandlesAreRefusedAndDuplicateFinishIsNoOp() = runTest {
        val remote = installR15StremioRemote()
        credsStore.saveStremioSession("auth_a", StremioUser(id = "user_a"))
        val movie = MetaPreview("tt_r15_handles", "movie", "Handle Movie")
        val dur = 100_000L

        val first = client.library.openPlaySession(movie, videoId = movie.id, isNewPlay = true)
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(first, 10_000L, dur))
        val second = client.library.openPlaySession(movie, videoId = movie.id, isNewPlay = false)
        remote.gets.set(0)
        remote.puts.set(0)
        assertEquals(LibraryWriteResult.PlaySessionClosed, client.library.recordPlaybackProgress(first, 20_000L, dur))
        assertEquals(LibraryWriteResult.PlaySessionClosed, client.library.finishPlaybackSession(first, 20_000L, dur))
        assertEquals(0, remote.gets.get())
        assertEquals(0, remote.puts.get())

        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(second, 15_000L, dur))
        assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(second, 25_000L, dur))
        remote.gets.set(0)
        remote.puts.set(0)
        assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(second, 99_000L, dur))
        assertEquals(LibraryWriteResult.PlaySessionClosed, client.library.recordPlaybackProgress(second, 99_000L, dur))
        assertEquals(0, remote.gets.get())
        assertEquals(0, remote.puts.get())
        assertEquals(25_000L, remote.state("auth_a", movie.id)!!.num("timeOffset"))
    }

    /**
     * In-memory Trakt watchlist with Trakt's own identity rule: a POST names a title by any of its
     * ids (within movies or shows), so two Velvet keys can name one Trakt title.
     */
    private class R15TraktWatchlist(val catalog: List<Title>) {
        data class Title(val type: String, val trakt: Long, val imdb: String?, val tmdb: Long?, val name: String)

        val listed: MutableSet<Long> = Collections.synchronizedSet(LinkedHashSet())
        val failPosts = AtomicBoolean(false)
        val postLog = CopyOnWriteArrayList<String>()

        /** HTTP status Trakt answers for a POST naming this Trakt id (for example 420 account limit). */
        val rejectStatusByTraktId: MutableMap<Long, Int> = java.util.concurrent.ConcurrentHashMap()

        /** The rejection's headers arrive but the connection drops during its body. */
        val dropRejectionBody = AtomicBoolean(false)

        /** Runs (blocking) after the watchlist GET captured its snapshot and before it answers. */
        @Volatile var afterWatchlistSnapshot: (() -> Unit)? = null
    }

    private fun installR15TraktWatchlist(fake: R15TraktWatchlist) {
        fun idsJson(t: R15TraktWatchlist.Title) = buildString {
            append("{\"trakt\":${t.trakt}")
            t.imdb?.let { append(",\"imdb\":\"$it\"") }
            t.tmdb?.let { append(",\"tmdb\":$it") }
            append("}")
        }
        fun resolve(body: String): List<R15TraktWatchlist.Title> {
            val root = json.parseToJsonElement(body).jsonObject
            return listOf("movies" to "movie", "shows" to "show").flatMap { (field, type) ->
                root[field]?.jsonArray.orEmpty().flatMap { entry ->
                    val ids = entry.jsonObject["ids"]!!.jsonObject
                    val imdb = ids["imdb"]?.toString()?.trim('"')
                    val tmdb = ids["tmdb"]?.toString()?.toLongOrNull()
                    val trakt = ids["trakt"]?.toString()?.toLongOrNull()
                    fake.catalog.filter { t ->
                        t.type == type && ((imdb != null && t.imdb == imdb) || (tmdb != null && t.tmdb == tmdb) || (trakt != null && t.trakt == trakt))
                    }
                }
            }
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/sync/last_activities" -> MockResponse().setBody("""{"all":"2026-12-01T00:00:00.000Z"}""")
                    path.startsWith("/users/me/lists") -> MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                    request.method == "POST" && (path == "/sync/watchlist" || path == "/sync/watchlist/remove") -> {
                        val remove = path.endsWith("/remove")
                        if (fake.failPosts.get()) return MockResponse().setResponseCode(503)
                        val titles = resolve(request.body.readUtf8())
                        titles.firstNotNullOfOrNull { fake.rejectStatusByTraktId[it.trakt] }?.let { status ->
                            val rejection = MockResponse().setResponseCode(status)
                            return if (fake.dropRejectionBody.get()) {
                                rejection.setBody("x".repeat(64 * 1024))
                                    .setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                            } else {
                                rejection
                            }
                        }
                        titles.forEach { t ->
                            if (remove) fake.listed.remove(t.trakt) else fake.listed.add(t.trakt)
                            fake.postLog.add((if (remove) "remove:" else "add:") + t.trakt)
                        }
                        val movies = titles.count { it.type == "movie" }
                        val shows = titles.count { it.type == "show" }
                        MockResponse().setBody(
                            if (remove) {
                                """{"deleted":{"movies":$movies,"shows":$shows},"not_found":{"movies":[],"shows":[]}}"""
                            } else {
                                """{"added":{"movies":$movies,"shows":$shows},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}"""
                            },
                        )
                    }
                    path.startsWith("/sync/watchlist") -> {
                        val snapshot = fake.catalog.filter { it.trakt in fake.listed }
                        fake.afterWatchlistSnapshot?.invoke()
                        val rows = snapshot.joinToString(",") { t ->
                            """{"listed_at":"2026-12-01T00:00:00.000Z","type":"${t.type}","${t.type}":{"title":"${t.name}","year":2025,"ids":${idsJson(t)}}}"""
                        }
                        MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[$rows]")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
    }

    private fun connectR15Accounts() {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
    }

    private fun R15StremioRemote.bookmarkActive(id: String): Boolean? =
        rows("auth_u1")[id]?.let { raw ->
            val obj = json.parseToJsonElement(raw).jsonObject
            obj["removed"]?.toString() == "false" && obj["temp"]?.toString() != "true"
        }

    @Test
    fun round15_movieAndShowSharingTmdbNumberAreDistinctKeysThroughSyncLookupAndRemoval() = runTest {
        connectR15Accounts()
        installR15StremioRemote()
        val fake = R15TraktWatchlist(
            listOf(
                R15TraktWatchlist.Title("movie", 9101L, imdb = null, tmdb = 550L, name = "Shared Tmdb Movie"),
                R15TraktWatchlist.Title("show", 9102L, imdb = null, tmdb = 550L, name = "Shared Tmdb Show"),
            ),
        )
        fake.listed.addAll(listOf(9101L, 9102L))
        installR15TraktWatchlist(fake)

        assertEquals(2, client.watchlist.syncWatchlistAndLists(forceRefresh = true).itemCount)
        assertEquals(2, client.watchlist.observeWatchlist().first().size)
        assertTrue(client.watchlist.observeIsOnWatchlist("movie", "tmdb:550").first())
        assertTrue(client.watchlist.observeIsOnWatchlist("series", "tmdb:550").first())

        assertEquals(
            WatchlistToggleResult.Synced,
            client.watchlist.toggleWatchlist(MetaPreview("tmdb:550", "series", "Shared Tmdb Show"), add = false),
        )
        assertEquals(listOf("remove:9102"), fake.postLog.toList())
        assertFalse(client.watchlist.observeIsOnWatchlist("series", "tmdb:550").first())
        assertTrue("Removing the show must leave the movie", client.watchlist.observeIsOnWatchlist("movie", "tmdb:550").first())
        assertEquals(1, client.watchlist.syncWatchlistAndLists(forceRefresh = true).itemCount)
        assertTrue(client.watchlist.observeIsOnWatchlist("movie", "tmdb:550").first())
    }

    @Test
    fun round15_watchlistMembershipAndStremioBookmarkAgreeForEveryKeyAfterRemovalUnderAnotherId() = runTest {
        connectR15Accounts()
        val remote = installR15StremioRemote()
        val fake = R15TraktWatchlist(
            listOf(R15TraktWatchlist.Title("movie", 9201L, imdb = "tt9201000", tmdb = 9201L, name = "Bookmarked Movie")),
        )
        installR15TraktWatchlist(fake)

        // Bookmark under the IMDb id (Stremio bookmark + Trakt) and sync.
        val imdbItem = MetaPreview("tt9201000", "movie", "Bookmarked Movie")
        assertEquals(WatchlistToggleResult.Synced, client.watchlist.toggleWatchlist(imdbItem, add = true))
        assertEquals(1, client.watchlist.syncWatchlistAndLists(forceRefresh = true).itemCount)
        assertEquals(true, remote.bookmarkActive("tt9201000"))

        // A removal under another id of the same title is a different key: it must not hide the
        // IMDb-keyed bookmark locally while that Stremio bookmark stays active.
        client.watchlist.toggleWatchlist(MetaPreview("tmdb:9201", "movie", "Bookmarked Movie"), add = false)
        for (id in listOf("tt9201000", "tmdb:9201")) {
            assertEquals(
                "Watchlist membership and Stremio bookmark must agree for $id",
                remote.bookmarkActive(id) == true,
                client.watchlist.observeIsOnWatchlist("movie", id).first(),
            )
        }

        // Removing the bookmarked key removes both the Stremio bookmark and the watchlist row.
        assertEquals(WatchlistToggleResult.Synced, client.watchlist.toggleWatchlist(imdbItem, add = false))
        assertEquals(false, remote.bookmarkActive("tt9201000"))
        assertFalse(client.watchlist.observeIsOnWatchlist("movie", "tt9201000").first())
    }

    @Test
    fun round15_olderQueuedRemovalUnderTmdbIdNeverUndoesNewerImdbAddOfSameTitle() = runTest {
        connectR15Accounts()
        installR15StremioRemote()
        val fake = R15TraktWatchlist(
            listOf(R15TraktWatchlist.Title("movie", 9301L, imdb = "tt9301000", tmdb = 9301L, name = "Order Movie")),
        )
        fake.listed.add(9301L)
        installR15TraktWatchlist(fake)

        // The title is bookmarked under its TMDB id; then, with Trakt down, that bookmark is removed
        // and the removal is queued.
        assertEquals(
            WatchlistToggleResult.Synced,
            client.watchlist.toggleWatchlist(MetaPreview("tmdb:9301", "movie", "Order Movie"), add = true),
        )
        fake.postLog.clear()
        fake.failPosts.set(true)
        assertEquals(
            WatchlistToggleResult.QueuedOffline,
            client.watchlist.toggleWatchlist(MetaPreview("tmdb:9301", "movie", "Order Movie"), add = false),
        )
        // Trakt recovers; the user adds the same title under its IMDb id. The older removal must
        // reach Trakt first, so the newer add is what Trakt keeps.
        fake.failPosts.set(false)
        assertEquals(
            WatchlistToggleResult.Synced,
            client.watchlist.toggleWatchlist(MetaPreview("tt9301000", "movie", "Order Movie"), add = true),
        )
        assertEquals(listOf("remove:9301", "add:9301"), fake.postLog.toList())
        val flush = client.account.flushOfflineQueue()
        assertEquals(0, flush.succeeded + flush.failed)
        assertTrue(9301L in fake.listed)
        assertEquals(1, client.watchlist.syncWatchlistAndLists(forceRefresh = true).itemCount)
        assertTrue(client.watchlist.observeIsOnWatchlist("movie", "tt9301000").first())

        // Same key: the newest intent replaces the queued one, so only it is ever sent.
        fake.postLog.clear()
        fake.failPosts.set(true)
        val sameKey = MetaPreview("tt9301000", "movie", "Order Movie")
        assertEquals(WatchlistToggleResult.QueuedOffline, client.watchlist.toggleWatchlist(sameKey, add = false))
        assertEquals(WatchlistToggleResult.QueuedOffline, client.watchlist.toggleWatchlist(sameKey, add = true))
        fake.failPosts.set(false)
        assertEquals(1, client.account.flushOfflineQueue().succeeded)
        assertEquals(listOf("add:9301"), fake.postLog.toList())
        assertTrue(client.watchlist.observeIsOnWatchlist("movie", "tt9301000").first())
    }

    @Test
    fun round15_syncCommitHonorsRemovalFlushedConcurrentlyAfterItsTraktFetch(): Unit = runBlocking {
        connectR15Accounts()
        installR15StremioRemote()
        val fake = R15TraktWatchlist(
            listOf(R15TraktWatchlist.Title("movie", 9401L, imdb = "tt9401000", tmdb = 9401L, name = "Flushed Movie")),
        )
        fake.listed.add(9401L)
        installR15TraktWatchlist(fake)
        val movie = MetaPreview("tt9401000", "movie", "Flushed Movie")

        assertEquals(1, client.watchlist.syncWatchlistAndLists(forceRefresh = true).itemCount)
        fake.failPosts.set(true)
        assertEquals(WatchlistToggleResult.QueuedOffline, client.watchlist.toggleWatchlist(movie, add = false))

        // A sync starts while Trakt POSTs still fail (its own flush leaves the removal queued) and
        // fetches the stale list; before it commits, another flush delivers the removal.
        val fetched = CountDownLatch(1)
        val flushed = CountDownLatch(1)
        fake.afterWatchlistSnapshot = {
            fake.afterWatchlistSnapshot = null
            fetched.countDown()
            flushed.await(5, TimeUnit.SECONDS)
        }
        val sync = async(Dispatchers.IO) { client.watchlist.syncWatchlistAndLists(forceRefresh = true) }
        assertTrue(fetched.await(5, TimeUnit.SECONDS))
        fake.failPosts.set(false)
        assertEquals(1, client.account.flushOfflineQueue().succeeded)
        assertFalse(9401L in fake.listed)
        flushed.countDown()

        assertEquals(0, withTimeout(10_000L) { sync.await() }.itemCount)
        assertFalse(
            "Sync must not re-insert a bookmark whose removal was flushed after its Trakt fetch",
            client.watchlist.observeIsOnWatchlist("movie", movie.id).first(),
        )
    }

    @Test
    fun round15_stopReplayClaimsOnlyHistoryAtOrAfterFirstSendInTraktServerTime() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        fun httpDate(epochMs: Long): String =
            java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.ofEpochMilli(epochMs).atZone(java.time.ZoneOffset.UTC))
        fun iso(epochMs: Long): String = Instant.ofEpochMilli(epochMs).toString()

        val firstStopResponse = AtomicReference<MockResponse?>(null)
        val historyWatchedAt = AtomicLong(0L)
        val stopPosts = AtomicInteger(0)
        val nextHistoryId = AtomicLong(880_100L)
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/scrobble/stop" -> {
                        stopPosts.incrementAndGet()
                        firstStopResponse.getAndSet(null)
                            ?: MockResponse().setBody("""{"id":${nextHistoryId.incrementAndGet()},"action":"scrobble","progress":95.0}""")
                    }
                    path.startsWith("/sync/history") -> MockResponse()
                        .setHeader("X-Pagination-Page-Count", "1")
                        .setBody(
                            """[{"id":880001,"watched_at":"${iso(historyWatchedAt.get())}","type":"movie","movie":{"ids":{"imdb":"tt_r15_stop","trakt":8800}}}]""",
                        )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        fun stop(session: String) = TraktScrobbleRequest(
            action = TraktScrobbleAction.STOP,
            mediaType = TraktMediaType.MOVIE,
            ids = TraktMediaIds(imdb = "tt_r15_stop"),
            progressPercent = 95.0,
            sessionId = session,
            occurredAtEpochMs = clock.get(),
        )

        // A: same clocks. First POST gets a 503 dated t0; history only holds another play 30 s
        // before t0. Replay must not claim it and must POST again.
        val t0 = clock.get()
        firstStopResponse.set(MockResponse().setResponseCode(503).setHeader("Date", httpDate(t0)))
        historyWatchedAt.set(t0 - 30_000L)
        assertTrue(client.scrobble.scrobble(stop("r15_a")) is ScrobbleExecutionResult.QueuedOffline)
        clock.addAndGet(60_000L)
        assertEquals(1, client.account.flushOfflineQueue().succeeded)
        assertEquals("Replay must POST instead of claiming an entry 30 s before the first send", 2, stopPosts.get())
        assertFalse(db.consumedTraktHistoryDao().exists("trakt:alice:880001"))

        // B: device clock 2 minutes AHEAD of Trakt. The first POST was recorded at Trakt time T
        // but its answer was a 503 dated T. Replay claims that entry (server time), no new POST.
        stopPosts.set(0)
        clock.addAndGet(3_600_000L)
        val deviceSend = clock.get()
        val serverT = deviceSend - 120_000L
        firstStopResponse.set(MockResponse().setResponseCode(503).setHeader("Date", httpDate(serverT)))
        historyWatchedAt.set(serverT)
        assertTrue(client.scrobble.scrobble(stop("r15_b")) is ScrobbleExecutionResult.QueuedOffline)
        clock.addAndGet(60_000L)
        assertEquals(1, client.account.flushOfflineQueue().succeeded)
        assertEquals("Replay must claim the entry recorded at the first send in Trakt time", 1, stopPosts.get())
        assertTrue(db.consumedTraktHistoryDao().exists("trakt:alice:880001"))

        // C: the first POST gets no response at all: the device send time bounds the replay.
        stopPosts.set(0)
        clock.addAndGet(3_600_000L)
        val t2 = clock.get()
        firstStopResponse.set(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST))
        historyWatchedAt.set(t2 - 30_000L)
        db.consumedTraktHistoryDao().deleteAll()
        assertTrue(client.scrobble.scrobble(stop("r15_c")) is ScrobbleExecutionResult.QueuedOffline)
        clock.addAndGet(60_000L)
        assertEquals(1, client.account.flushOfflineQueue().succeeded)
        assertEquals(2, stopPosts.get())
        assertFalse(db.consumedTraktHistoryDao().exists("trakt:alice:880001"))
    }

    @Test
    fun round15_lostAckCompletionWithMetaOfflineGetsEpisodeBitOnceMetaRecovers() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val remote = installR15StremioRemote()
        val metaOnline = AtomicBoolean(false)
        val metaServer = MockWebServer().apply { start() }
        metaServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = if (!metaOnline.get()) {
                MockResponse().setResponseCode(503)
            } else {
                MockResponse().setBody(
                    """{"meta":{"id":"tt_r15_bit","type":"series","name":"Bit Show","videos":[{"id":"tt_r15_bit:1:1","season":1,"episode":1},{"id":"tt_r15_bit:1:2","season":1,"episode":2}]}}""",
                )
            }
        }
        try {
            val addon = AddonDescriptor(
                transportUrl = metaServer.url("/manifest.json").toString(),
                manifest = AddonManifest("meta.r15", "1.0.0", "Meta R15", types = listOf("series"), resources = listOf(ManifestResource("meta"))),
            )
            db.installedAddonDao().insertAll(
                listOf(InstalledAddonEntity(addon.transportUrl, "meta.r15", 0, json.encodeToString(AddonDescriptor.serializer(), addon), clock.get())),
            )
            val show = MetaPreview("tt_r15_bit", "series", "Bit Show")
            val order = listOf("tt_r15_bit:1:1", "tt_r15_bit:1:2")
            val dur = 100_000L
            val play = client.library.openPlaySession(show, videoId = "tt_r15_bit:1:2", isNewPlay = true)
            assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(play, 0L, dur))

            // Completion with metadata offline: Stremio stores flaggedWatched = 1 without the bit,
            // but the acknowledgement is lost.
            remote.putMode.set("lost_ack")
            clock.addAndGet(80_000L)
            assertEquals(LibraryWriteResult.Offline, client.library.recordPlaybackProgress(play, 80_000L, dur))
            val stored = remote.state("auth_u1", show.id)!!
            assertEquals(1L, stored.num("flaggedWatched"))
            assertEquals("null", stored["watched"].toString())

            // Metadata and Stremio recover: a later write of the same play (past the 60 s retry
            // spacing after the failed attempt) sees the flagged episode and sets its bit.
            remote.putMode.set("ok")
            metaOnline.set(true)
            clock.addAndGet(61_000L)
            assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(play, 85_000L, dur))
            val repaired = remote.state("auth_u1", show.id)!!
            assertEquals(1L, repaired.num("flaggedWatched"))
            val bits = StremioWatchedBitfield.constructAndResize(repaired["watched"].toString().trim('"'), order)
            assertTrue("Episode bit must be set once metadata is available", bits.getVideo("tt_r15_bit:1:2"))
            assertFalse(bits.getVideo("tt_r15_bit:1:1"))
            assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(play, 86_000L, dur))
            val local = client.library.observeItem(show.id).first()!!
            assertTrue(StremioWatchedBitfield.constructAndResize(local.state.watchedBitfield, order).getVideo("tt_r15_bit:1:2"))
        } finally {
            metaServer.shutdown()
        }
    }

    @Test
    fun round15_lostAckCompletionThenFinishRepairsBitWhenResetAlreadyCommitted() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val remote = installR15StremioRemote()
        val metaOnline = AtomicBoolean(false)
        val metaServer = MockWebServer().apply { start() }
        metaServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = if (!metaOnline.get()) {
                MockResponse().setResponseCode(503)
            } else {
                MockResponse().setBody(
                    """{"meta":{"id":"tt_r15_fin","type":"series","name":"Finish Show","videos":[{"id":"tt_r15_fin:1:1","season":1,"episode":1},{"id":"tt_r15_fin:1:2","season":1,"episode":2}]}}""",
                )
            }
        }
        try {
            val addon = AddonDescriptor(
                transportUrl = metaServer.url("/manifest.json").toString(),
                manifest = AddonManifest("meta.r15f", "1.0.0", "Meta R15F", types = listOf("series"), resources = listOf(ManifestResource("meta"))),
            )
            db.installedAddonDao().insertAll(
                listOf(InstalledAddonEntity(addon.transportUrl, "meta.r15f", 0, json.encodeToString(AddonDescriptor.serializer(), addon), clock.get())),
            )
            val show = MetaPreview("tt_r15_fin", "series", "Finish Show")
            val order = listOf("tt_r15_fin:1:1", "tt_r15_fin:1:2")
            val dur = 100_000L
            // Resume play: the opening write commits, so no reset is pending afterwards.
            val play = client.library.openPlaySession(show, videoId = "tt_r15_fin:1:1", isNewPlay = false)
            assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(play, 0L, dur))
            remote.putMode.set("lost_ack")
            clock.addAndGet(80_000L)
            assertEquals(LibraryWriteResult.Offline, client.library.recordPlaybackProgress(play, 80_000L, dur))
            assertEquals(1L, remote.state("auth_u1", show.id)!!.num("flaggedWatched"))

            remote.putMode.set("ok")
            metaOnline.set(true)
            // Past the 60 s retry spacing, the finish of the same play repairs the bit.
            clock.addAndGet(61_000L)
            assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(play, 81_000L, dur))
            val bits = StremioWatchedBitfield.constructAndResize(
                remote.state("auth_u1", show.id)!!["watched"].toString().trim('"'),
                order,
            )
            assertTrue("Finish after a lost-ack completion must set the episode bit", bits.getVideo("tt_r15_fin:1:1"))
        } finally {
            metaServer.shutdown()
        }
    }

    @Test
    fun round15_tmdbKeyedBookmarkKeepsItsKeyThroughSyncAndPendingRemovalKeepsItHidden() = runTest {
        connectR15Accounts()
        installR15StremioRemote()
        val fake = R15TraktWatchlist(
            listOf(R15TraktWatchlist.Title("movie", 9501L, imdb = "tt9501000", tmdb = 9501L, name = "Tmdb Addon Movie")),
        )
        installR15TraktWatchlist(fake)
        val tmdbItem = MetaPreview("tmdb:9501", "movie", "Tmdb Addon Movie")

        // Bookmarked from an addon that uses TMDB ids; Trakt also knows the IMDb id.
        assertEquals(WatchlistToggleResult.Synced, client.watchlist.toggleWatchlist(tmdbItem, add = true))
        assertEquals(1, client.watchlist.syncWatchlistAndLists(forceRefresh = true).itemCount)
        assertTrue("The bookmark keeps the id the addon uses", client.watchlist.observeIsOnWatchlist("movie", "tmdb:9501").first())
        assertFalse(client.watchlist.observeIsOnWatchlist("movie", "tt9501000").first())

        // Removal while Trakt is down stays queued; a sync that still sees the Trakt row must not
        // show the title again under its IMDb id.
        fake.failPosts.set(true)
        assertEquals(WatchlistToggleResult.QueuedOffline, client.watchlist.toggleWatchlist(tmdbItem, add = false))
        assertEquals(0, client.watchlist.syncWatchlistAndLists(forceRefresh = true).itemCount)
        assertTrue(client.watchlist.observeWatchlist().first().isEmpty())

        fake.failPosts.set(false)
        assertEquals(1, client.account.flushOfflineQueue().succeeded)
        assertFalse(9501L in fake.listed)
        assertEquals(0, client.watchlist.syncWatchlistAndLists(forceRefresh = true).itemCount)
    }

    // --- Round 15 follow-up: durable credential clears and Trakt-gated observations ---

    private fun newClientOn(store: SecureCredentialsStore): DefaultVelvetDataClient =
        DefaultVelvetDataClient.createForTesting(
            database = db,
            credentialsStore = store,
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

    private suspend fun seedTraktListRows(listId: String) {
        db.personalListDao().upsertLists(
            listOf(com.velvet.core.storage.data.PersonalListEntity(listId, "slug-$listId", "List $listId", null, 1, 1L, enabledOnHome = true)),
        )
        val item = com.velvet.core.model.PersonalListItem(listId = listId, rank = 1, id = "tt_list_item", type = "movie", title = "List Item")
        db.personalListDao().replaceItemsForList(
            listId,
            listOf(
                com.velvet.core.storage.data.PersonalListItemEntity(
                    "$listId|tt_list_item|1", listId, 1, "tt_list_item", "movie", "List Item",
                    json.encodeToString(com.velvet.core.model.PersonalListItem.serializer(), item),
                ),
            ),
        )
    }

    @Test
    fun round15_disconnectTraktFailsAndChangesNothingWhenTokenRemovalIsNotPersisted() = runTest {
        val prefs = DiskBackedTestPrefs()
        val store = SecureCredentialsStore(context, cipher = cipher, prefsName = "r15_disk_trakt", openPreferences = { _, _ -> prefs })
        store.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        store.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
        seedTraktListRows("list_r15")
        val first = newClientOn(store)
        try {
            assertTrue(first.account.observeAccountState().first().traktConnected)
            assertEquals(1, first.watchlist.observeHomePersonalLists().first().size)

            prefs.failDiskWrites.set(true)
            val error = runCatching { first.account.disconnectTrakt() }.exceptionOrNull()
            assertTrue("disconnectTrakt must fail when the token removal is not persisted", error is CredentialsNotPersistedException)
            assertTrue("Still connected in memory", first.account.observeAccountState().first().traktConnected)
            assertEquals("Trakt data must stay intact", 1, first.watchlist.observeHomePersonalLists().first().size)
        } finally {
            first.closeActor()
        }

        // After a restart the token is still there, matching what the failed call reported.
        prefs.restart()
        val restarted = newClientOn(SecureCredentialsStore(context, cipher = cipher, prefsName = "r15_disk_trakt", openPreferences = { _, _ -> prefs }))
        try {
            assertTrue(restarted.account.observeAccountState().first().traktConnected)
            assertEquals(1, restarted.watchlist.observeHomePersonalLists().first().size)

            // Once the disk accepts the write, disconnect succeeds and survives a restart.
            prefs.failDiskWrites.set(false)
            restarted.account.disconnectTrakt()
            assertFalse(restarted.account.observeAccountState().first().traktConnected)
        } finally {
            restarted.closeActor()
        }
        prefs.restart()
        val afterDisconnect = newClientOn(SecureCredentialsStore(context, cipher = cipher, prefsName = "r15_disk_trakt", openPreferences = { _, _ -> prefs }))
        try {
            assertFalse(afterDisconnect.account.observeAccountState().first().traktConnected)
            assertTrue(afterDisconnect.watchlist.observePersonalLists().first().isEmpty())
        } finally {
            afterDisconnect.closeActor()
        }
    }

    @Test
    fun round15_stremioSignOutFailsAndChangesNothingWhenSessionRemovalIsNotPersisted() = runTest {
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setBody("""{"result":{"success":true}}""")
        }
        val prefs = DiskBackedTestPrefs()
        val store = SecureCredentialsStore(context, cipher = cipher, prefsName = "r15_disk_stremio", openPreferences = { _, _ -> prefs })
        store.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val signedIn = newClientOn(store)
        try {
            assertTrue(signedIn.account.observeAccountState().first().stremioSignedIn)
            db.libraryItemDao().upsert(
                LibraryItemEntity(
                    id = "tt_r15_keep", type = "movie", name = "Keep", poster = null, removed = false, temp = false,
                    mtimeEpochMs = 1L, lastWatchedEpochMs = null, timeOffsetMs = 0L, durationMs = 0L, timesWatched = 0,
                    velvetAddedMirror = false,
                    itemJson = json.encodeToString(
                        StremioLibraryItem.serializer(),
                        StremioLibraryItem(id = "tt_r15_keep", name = "Keep", type = "movie", mtimeEpochMs = 1L),
                    ),
                ),
            )

            prefs.failDiskWrites.set(true)
            val error = runCatching { signedIn.account.signOutStremio() }.exceptionOrNull()
            assertTrue("signOutStremio must fail when the session removal is not persisted", error is CredentialsNotPersistedException)
            assertTrue(signedIn.account.observeAccountState().first().stremioSignedIn)
            assertNotNull("Library must stay intact", signedIn.library.observeItem("tt_r15_keep").first())
            assertTrue("No logout request was sent", stremioServer.requestCount == 0)
        } finally {
            signedIn.closeActor()
        }
        prefs.restart()
        val restarted = newClientOn(SecureCredentialsStore(context, cipher = cipher, prefsName = "r15_disk_stremio", openPreferences = { _, _ -> prefs }))
        try {
            assertTrue(restarted.account.observeAccountState().first().stremioSignedIn)
            assertNotNull(restarted.library.observeItem("tt_r15_keep").first())
        } finally {
            restarted.closeActor()
        }
    }

    @Test
    fun round15_traktDerivedObservationsAreEmptyWhileTraktIsDisconnected() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        // Trakt rows left in Room with no Trakt token (disconnected, credentials still configured).
        seedTraktListRows("list_left")
        db.watchlistDao().upsert(
            WatchlistItemEntity(
                id = "movie|tt_trakt_only", type = "movie", title = "Trakt Only", year = null, poster = null,
                listedAtEpochMs = 1L, source = WatchlistSource.TRAKT.name,
                itemJson = json.encodeToString(
                    WatchlistItem.serializer(),
                    WatchlistItem(id = "tt_trakt_only", type = "movie", title = "Trakt Only"),
                ),
            ),
        )

        assertFalse(client.account.observeAccountState().first().traktConnected)
        assertTrue(client.watchlist.observePersonalLists().first().isEmpty())
        assertTrue(client.watchlist.observeHomePersonalLists().first().isEmpty())
        assertTrue(client.watchlist.observePersonalListItems("list_left").first().isEmpty())
        assertFalse(client.watchlist.observeWatchlist().first().any { it.id == "tt_trakt_only" })
        assertFalse(client.watchlist.observeIsOnWatchlist("movie", "tt_trakt_only").first())
        client.watchlist.setPersonalListEnabledOnHome("list_left", enabled = false)
        assertTrue("A disconnected toggle must not edit Trakt rows", db.personalListDao().getLists().single().enabledOnHome)

        // Connected: the same rows are served.
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
        assertEquals(1, client.watchlist.observePersonalLists().first().size)
        assertEquals(1, client.watchlist.observeHomePersonalLists().first().size)
        assertEquals(1, client.watchlist.observePersonalListItems("list_left").first().size)
        assertTrue(client.watchlist.observeIsOnWatchlist("movie", "tt_trakt_only").first())
    }

    // --- Round 16 probes ---

    private fun r16StopDispatcher(
        firstStopResponse: AtomicReference<(() -> MockResponse)?>,
        historyWatchedAt: AtomicLong,
        stopPosts: AtomicInteger,
    ): Dispatcher = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path.orEmpty()
            return when {
                path == "/scrobble/stop" -> {
                    stopPosts.incrementAndGet()
                    firstStopResponse.getAndSet(null)?.invoke()
                        ?: MockResponse().setBody("""{"id":${990_000L + stopPosts.get()},"action":"scrobble","progress":95.0}""")
                }
                path.startsWith("/sync/history") -> MockResponse()
                    .setHeader("X-Pagination-Page-Count", "1")
                    .setBody(
                        """[{"id":990001,"watched_at":"${Instant.ofEpochMilli(historyWatchedAt.get())}","type":"movie","movie":{"ids":{"imdb":"tt_r16_stop","trakt":9900}}}]""",
                    )
                else -> MockResponse().setResponseCode(404)
            }
        }
    }

    private fun r16Stop(session: String) = TraktScrobbleRequest(
        action = TraktScrobbleAction.STOP,
        mediaType = TraktMediaType.MOVIE,
        ids = TraktMediaIds(imdb = "tt_r16_stop"),
        progressPercent = 95.0,
        sessionId = session,
        occurredAtEpochMs = clock.get(),
    )

    @Test
    fun round16_stopReplayClaimsOwnEntryReportedInWholeSecondsAfterMsPrecisionSend() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
        // Device clock with milliseconds; the first POST's 503 carries no Date header, so the bound
        // comes from the device send time.
        clock.set(1_760_000_000_437L)
        val send = clock.get()
        val first = AtomicReference<(() -> MockResponse)?>({ MockResponse().setResponseCode(503) })
        // Trakt recorded the play 50 ms after the send and reports watched_at in whole seconds.
        val watchedAt = AtomicLong(Math.floorDiv(send + 50L, 1000L) * 1000L)
        val stopPosts = AtomicInteger(0)
        traktServer.dispatcher = r16StopDispatcher(first, watchedAt, stopPosts)

        assertTrue(client.scrobble.scrobble(r16Stop("r16_ms")) is ScrobbleExecutionResult.QueuedOffline)
        clock.addAndGet(60_000L)
        assertEquals(1, client.account.flushOfflineQueue().succeeded)
        assertEquals("The play's own entry must be claimed without a second STOP", 1, stopPosts.get())
        assertTrue(db.consumedTraktHistoryDao().exists("trakt:alice:990001"))
    }

    @Test
    fun round16_stopReplayNeverClaimsEntryBeforeDelayedFirstResponseDate() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
        val send = clock.get()
        fun httpDate(epochMs: Long): String =
            java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.ofEpochMilli(epochMs).atZone(java.time.ZoneOffset.UTC))
        // The first POST's 503 arrives 4 s later, dated send + 4 s.
        val first = AtomicReference<(() -> MockResponse)?>({
            clock.addAndGet(4_000L)
            MockResponse().setResponseCode(503).setHeader("Date", httpDate(send + 4_000L))
        })
        val watchedAt = AtomicLong(send + 2_000L)
        val stopPosts = AtomicInteger(0)
        traktServer.dispatcher = r16StopDispatcher(first, watchedAt, stopPosts)

        assertTrue(client.scrobble.scrobble(r16Stop("r16_delay")) is ScrobbleExecutionResult.QueuedOffline)
        clock.addAndGet(60_000L)
        assertEquals(1, client.account.flushOfflineQueue().succeeded)
        assertEquals("An entry 2 s before the first response's Date must not be claimed", 2, stopPosts.get())
        assertFalse(db.consumedTraktHistoryDao().exists("trakt:alice:990001"))
    }

    @Test
    fun round16_terminalTraktRejectionDropsIntentRollsBackAndNeverBlocksLaterIntents() = runTest {
        connectR15Accounts()
        installR15StremioRemote()
        val fake = R15TraktWatchlist(
            listOf(
                R15TraktWatchlist.Title("movie", 9611L, imdb = "tt9611000", tmdb = 9611L, name = "Limit Movie"),
                R15TraktWatchlist.Title("movie", 9612L, imdb = "tt9612000", tmdb = 9612L, name = "Later Movie"),
                R15TraktWatchlist.Title("movie", 9613L, imdb = "tt9613000", tmdb = 9613L, name = "Bad Request Movie"),
            ),
        )
        installR15TraktWatchlist(fake)
        val limited = MetaPreview("tt9611000", "movie", "Limit Movie")
        val later = MetaPreview("tt9612000", "movie", "Later Movie")
        val badRequest = MetaPreview("tt9613000", "movie", "Bad Request Movie")

        // Direct toggle: HTTP 420 (account limit) is final.
        fake.rejectStatusByTraktId[9611L] = 420
        assertEquals(
            WatchlistToggleResult.RejectedByTrakt(limited.id, "account_limit"),
            client.watchlist.toggleWatchlist(limited, add = true),
        )
        assertFalse(client.watchlist.observeIsOnWatchlist("movie", limited.id).first())
        assertFalse("Mirror flag rolled back", db.libraryItemDao().getById(limited.id)!!.velvetAddedMirror)
        assertEquals(0, db.offlineMutationDao().getPendingCount())

        // Queued behind a rejected intent: the later intent still reaches Trakt.
        fake.failPosts.set(true)
        assertEquals(WatchlistToggleResult.QueuedOffline, client.watchlist.toggleWatchlist(badRequest, add = true))
        assertEquals(WatchlistToggleResult.QueuedOffline, client.watchlist.toggleWatchlist(later, add = true))
        fake.failPosts.set(false)
        fake.rejectStatusByTraktId[9613L] = 422
        val flush = client.account.flushOfflineQueue()
        assertEquals(1, flush.rejected)
        assertEquals(1, flush.succeeded)
        assertEquals(0, flush.failed)
        assertTrue(9612L in fake.listed)
        assertTrue(client.watchlist.observeIsOnWatchlist("movie", later.id).first())
        assertFalse(client.watchlist.observeIsOnWatchlist("movie", badRequest.id).first())
        assertEquals(0, db.offlineMutationDao().getPendingCount())

        // Retryable statuses stay queued.
        fake.rejectStatusByTraktId[9611L] = 429
        assertEquals(WatchlistToggleResult.QueuedOffline, client.watchlist.toggleWatchlist(limited, add = true))
        assertEquals(1, db.offlineMutationDao().getPendingCount())
    }

    @Test
    fun round17_everyPlayNamesItsVideoAndASeriesPlayMustNameTheEpisode() = runTest {
        // D-4: no unresolved handles exist. A series play without an episode is refused up front.
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        installR15StremioRemote()
        val show = MetaPreview("tt_r17_ser", "series", "Named Show")
        val refused = runCatching { client.library.openPlaySession(show, videoId = show.id, isNewPlay = false) }.exceptionOrNull()
        assertTrue(refused is IllegalArgumentException)
        val play = client.library.openPlaySession(show, videoId = "tt_r17_ser:1:3", isNewPlay = false)
        assertEquals("tt_r17_ser:1:3", play.videoId)
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(play, 10_000L, 2_400_000L))
        assertEquals("tt_r17_ser:1:3", client.library.observeItem(show.id).first()!!.state.videoId)
    }

    @Test
    fun round16_completionRefetchesMetaWhenCachedOrderLacksThePlayingEpisode() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val remote = installR15StremioRemote()
        val metaServer = MockWebServer().apply { start() }
        metaServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setBody(
                """{"meta":{"id":"tt_r16_new","type":"series","name":"New Episode Show","videos":[{"id":"tt_r16_new:1:1","season":1,"episode":1},{"id":"tt_r16_new:1:2","season":1,"episode":2}]}}""",
            )
        }
        try {
            val addon = AddonDescriptor(
                transportUrl = metaServer.url("/manifest.json").toString(),
                manifest = AddonManifest("meta.r16", "1.0.0", "Meta R16", types = listOf("series"), resources = listOf(ManifestResource("meta"))),
            )
            db.installedAddonDao().insertAll(
                listOf(InstalledAddonEntity(addon.transportUrl, "meta.r16", 0, json.encodeToString(AddonDescriptor.serializer(), addon), clock.get())),
            )
            // A fresh cache entry from before episode 2 aired.
            val stale = MetaItem(
                id = "tt_r16_new", type = "series", name = "New Episode Show",
                videos = listOf(VideoEpisode(id = "tt_r16_new:1:1", title = "E1", season = 1, episode = 1)),
            )
            db.metaCacheDao().upsert(MetaCacheEntity("series|tt_r16_new", "series", "tt_r16_new", json.encodeToString(MetaItem.serializer(), stale), clock.get()))

            val show = MetaPreview("tt_r16_new", "series", "New Episode Show")
            val play = client.library.openPlaySession(show, videoId = "tt_r16_new:1:2", isNewPlay = true)
            assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(play, 0L, 100_000L))
            clock.addAndGet(80_000L)
            assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(play, 80_000L, 100_000L))
            val bits = StremioWatchedBitfield.constructAndResize(
                remote.state("auth_u1", show.id)!!["watched"].toString().trim('"'),
                listOf("tt_r16_new:1:1", "tt_r16_new:1:2"),
            )
            assertTrue(bits.getVideo("tt_r16_new:1:2"))
            assertTrue("Metadata must have been refetched", metaServer.requestCount >= 1)
        } finally {
            metaServer.shutdown()
        }
    }

    private fun R15StremioRemote.putRow(id: String, type: String, removed: Boolean = false, mtimeIso: String = "2026-01-01T00:00:00.000Z") {
        rows("auth_u1")[id] =
            """{"_id":"$id","name":"Row $id","type":"$type","removed":$removed,"temp":false,"_ctime":"2026-01-01T00:00:00.000Z","_mtime":"$mtimeIso","state":{}}"""
    }

    private fun R15StremioRemote.rowType(id: String): String? =
        rows("auth_u1")[id]?.let { json.parseToJsonElement(it).jsonObject["type"].toString().trim('"') }

    @Test
    fun round17_writeMeetingSameIdRowOfAnotherTypeIsRefusedAndTouchesNothing() = runTest {
        connectR15Accounts()
        val remote = installR15StremioRemote()
        val fake = R15TraktWatchlist(
            listOf(
                R15TraktWatchlist.Title("movie", 9711L, imdb = null, tmdb = 9701L, name = "Same Number Movie"),
                R15TraktWatchlist.Title("show", 9712L, imdb = null, tmdb = 9701L, name = "Same Number Show"),
                R15TraktWatchlist.Title("show", 9722L, imdb = null, tmdb = 9721L, name = "Replaced Show"),
                R15TraktWatchlist.Title("show", 9732L, imdb = null, tmdb = 9731L, name = "Limit Show"),
            ),
        )
        fake.listed.addAll(listOf(9711L, 9712L))
        installR15TraktWatchlist(fake)
        remote.putRow("tmdb:9701", "movie")
        assertEquals(2, client.watchlist.syncWatchlistAndLists(forceRefresh = true).itemCount)

        // Toggle: the show shares the movie's Stremio id; refused, no Stremio PUT, no Trakt call.
        fake.postLog.clear()
        var puts = remote.puts.get()
        assertEquals(
            WatchlistToggleResult.NotSaved("type_conflict"),
            client.watchlist.toggleWatchlist(MetaPreview("tmdb:9701", "series", "Same Number Show"), add = false),
        )
        assertTrue(fake.postLog.isEmpty())
        assertEquals(puts, remote.puts.get())
        assertEquals(true, remote.bookmarkActive("tmdb:9701"))
        assertTrue("Nothing touched on the watchlist either", client.watchlist.observeIsOnWatchlist("series", "tmdb:9701").first())

        // Progress: a series play never copies the movie's row.
        val play = client.library.openPlaySession(MetaPreview("tmdb:9701", "series", "Same Number Show"), videoId = "tmdb:9701:1:1", isNewPlay = true)
        assertEquals(LibraryWriteResult.NotSaved("type_conflict"), client.library.recordPlaybackProgress(play, 10_000L, 100_000L))
        assertEquals(puts, remote.puts.get())
        assertEquals("movie", remote.rowType("tmdb:9701"))

        // Sync: a Velvet-added series mirror whose id now holds a movie is not tombstoned.
        assertEquals(
            WatchlistToggleResult.Synced,
            client.watchlist.toggleWatchlist(MetaPreview("tmdb:9721", "series", "Replaced Show"), add = true),
        )
        assertTrue(db.libraryItemDao().getById("tmdb:9721")!!.velvetAddedMirror)
        remote.putRow("tmdb:9721", "movie", mtimeIso = "2026-12-01T00:00:00.000Z")
        fake.listed.remove(9722L)
        puts = remote.puts.get()
        client.watchlist.syncWatchlistAndLists(forceRefresh = true)
        assertEquals(puts, remote.puts.get())
        assertEquals(true, remote.bookmarkActive("tmdb:9721"))
        assertEquals("movie", remote.rowType("tmdb:9721"))

        // 420 rollback of a series intent never clears a same-id movie row's mirror flag.
        fake.failPosts.set(true)
        assertEquals(
            WatchlistToggleResult.QueuedOffline,
            client.watchlist.toggleWatchlist(MetaPreview("tmdb:9731", "series", "Limit Show"), add = true),
        )
        val seriesMirror = db.libraryItemDao().getById("tmdb:9731")!!
        db.libraryItemDao().upsert(seriesMirror.copy(type = "movie"))
        fake.failPosts.set(false)
        fake.rejectStatusByTraktId[9732L] = 420
        assertEquals(1, client.account.flushOfflineQueue().rejected)
        assertTrue("The movie row's mirror flag stays", db.libraryItemDao().getById("tmdb:9731")!!.velvetAddedMirror)
    }

    @Test
    fun round16_removingAKeyWithNoBookmarkIsANoOp() = runTest {
        connectR15Accounts()
        val remote = installR15StremioRemote()
        val fake = R15TraktWatchlist(
            listOf(R15TraktWatchlist.Title("movie", 9801L, imdb = "tt9801000", tmdb = 9801L, name = "Kept Movie")),
        )
        fake.listed.add(9801L)
        installR15TraktWatchlist(fake)
        assertEquals(1, client.watchlist.syncWatchlistAndLists(forceRefresh = true).itemCount)
        val putsBefore = remote.puts.get()

        assertEquals(
            WatchlistToggleResult.Synced,
            client.watchlist.toggleWatchlist(MetaPreview("tmdb:9801", "movie", "Kept Movie"), add = false),
        )
        assertTrue("No Trakt removal for a key that is not bookmarked", fake.postLog.isEmpty())
        assertEquals(putsBefore, remote.puts.get())
        assertTrue(9801L in fake.listed)
        assertEquals(1, client.watchlist.syncWatchlistAndLists(forceRefresh = true).itemCount)
        assertTrue(client.watchlist.observeIsOnWatchlist("movie", "tt9801000").first())
    }

    @Test
    fun round16_syncKeepsTheKeyTheUserBookmarkedWhenTwoLocalRowsNameOneTitle() = runTest {
        connectR15Accounts()
        installR15StremioRemote()
        val fake = R15TraktWatchlist(
            listOf(R15TraktWatchlist.Title("movie", 9901L, imdb = "tt9901000", tmdb = 9901L, name = "Two Keys Movie")),
        )
        fake.listed.add(9901L)
        installR15TraktWatchlist(fake)
        // First sync stores the title under its IMDb id; then the user bookmarks it in Velvet from
        // an addon that uses TMDB ids.
        assertEquals(1, client.watchlist.syncWatchlistAndLists(forceRefresh = true).itemCount)
        clock.addAndGet(1_000L)
        assertEquals(
            WatchlistToggleResult.Synced,
            client.watchlist.toggleWatchlist(MetaPreview("tmdb:9901", "movie", "Two Keys Movie"), add = true),
        )
        clock.addAndGet(1_000L)
        assertEquals(1, client.watchlist.syncWatchlistAndLists(forceRefresh = true).itemCount)
        assertTrue("The key the user bookmarked must stay present", client.watchlist.observeIsOnWatchlist("movie", "tmdb:9901").first())
        assertEquals(1, client.watchlist.syncWatchlistAndLists(forceRefresh = true).itemCount)
        assertTrue(client.watchlist.observeIsOnWatchlist("movie", "tmdb:9901").first())
    }

    @Test
    fun round16_queuedIntentsKeepInsertionOrderWhenTheWallClockMovesBack() = runTest {
        connectR15Accounts()
        installR15StremioRemote()
        val fake = R15TraktWatchlist(
            listOf(R15TraktWatchlist.Title("movie", 9951L, imdb = "tt9951000", tmdb = 9951L, name = "Clock Movie")),
        )
        installR15TraktWatchlist(fake)
        assertEquals(
            WatchlistToggleResult.Synced,
            client.watchlist.toggleWatchlist(MetaPreview("tmdb:9951", "movie", "Clock Movie"), add = true),
        )
        fake.postLog.clear()
        fake.failPosts.set(true)
        assertEquals(
            WatchlistToggleResult.QueuedOffline,
            client.watchlist.toggleWatchlist(MetaPreview("tmdb:9951", "movie", "Clock Movie"), add = false),
        )
        // The device clock is corrected backwards before the next intent.
        clock.addAndGet(-600_000L)
        assertEquals(
            WatchlistToggleResult.QueuedOffline,
            client.watchlist.toggleWatchlist(MetaPreview("tt9951000", "movie", "Clock Movie"), add = true),
        )
        fake.failPosts.set(false)
        assertEquals(2, client.account.flushOfflineQueue().succeeded)
        assertEquals(listOf("remove:9951", "add:9951"), fake.postLog.toList())
        assertTrue("The user's last intent (add) wins on Trakt", 9951L in fake.listed)
    }

    @Test
    fun round16_accountSwitchAfterMetadataDecisionNeverSendsTitleToNewAccountAddon(): Unit = runBlocking {
        val remote = installR15StremioRemote()
        val metaA = MockWebServer().apply { start() }
        val metaB = MockWebServer().apply { start() }
        val body = """{"meta":{"id":"tt_r16_pin","type":"series","name":"Pinned Show","videos":[{"id":"tt_r16_pin:1:1","season":1,"episode":1},{"id":"tt_r16_pin:1:2","season":1,"episode":2}]}}"""
        listOf(metaA, metaB).forEach { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setBody(body)
            }
        }
        fun addonEntity(server: MockWebServer, id: String): InstalledAddonEntity {
            val addon = AddonDescriptor(
                transportUrl = server.url("/manifest.json").toString(),
                manifest = AddonManifest(id, "1.0.0", id, types = listOf("series"), resources = listOf(ManifestResource("meta"))),
            )
            return InstalledAddonEntity(addon.transportUrl, id, 0, json.encodeToString(AddonDescriptor.serializer(), addon), clock.get())
        }
        val switchOnce = AtomicBoolean(false)
        val baseStremio = stremioServer.dispatcher
        val hooked = DefaultVelvetDataClient.createForTesting(
            database = db,
            credentialsStore = credsStore,
            accountClient = StremioAccountClient(
                apiBaseUrl = stremioServer.url("/api").toString().trimEnd('/'),
                linkApiBaseUrl = stremioServer.url("/link").toString().trimEnd('/'),
            ),
            clockMs = { clock.get() },
            progressSyncIntervalMs = 30_000L,
        )
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val res = baseStremio.dispatch(request)
                if (request.path == "/api/datastoreGet" && switchOnce.compareAndSet(true, false)) {
                    runBlocking {
                        hooked.account.signOutStremio()
                        credsStore.saveStremioSession("auth_b", StremioUser(id = "user_b"))
                        db.installedAddonDao().insertAll(listOf(addonEntity(metaB, "meta.b")))
                    }
                }
                return res
            }
        }
        try {
            credsStore.saveStremioSession("auth_a", StremioUser(id = "user_a"))
            db.installedAddonDao().insertAll(listOf(addonEntity(metaA, "meta.a")))
            val show = MetaPreview("tt_r16_pin", "series", "Pinned Show")
            val play = hooked.library.openPlaySession(show, videoId = "tt_r16_pin:1:2", isNewPlay = true)
            assertEquals(LibraryWriteResult.Saved, hooked.library.recordPlaybackProgress(play, 0L, 100_000L))
            db.metaCacheDao().deleteAll()
            clock.addAndGet(80_000L)
            switchOnce.set(true)
            assertEquals(LibraryWriteResult.SessionChanged, hooked.library.recordPlaybackProgress(play, 80_000L, 100_000L))
            assertFalse("The switch during datastoreGet must have run", switchOnce.get())
            assertEquals("A's title must never reach B's addon", 0, metaB.requestCount)
            assertNull(db.metaCacheDao().get("series|${show.id}"))
            assertTrue(remote.rows("auth_b").isEmpty())
        } finally {
            hooked.closeActor()
            metaA.shutdown()
            metaB.shutdown()
        }
    }

    // --- Round 17 probes ---

    @Test
    fun round17_datedStopResponseWithUnreadableBodyKeepsTraktClockForReplayBound() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
        fun httpDate(epochMs: Long): String =
            java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.ofEpochMilli(epochMs).atZone(java.time.ZoneOffset.UTC))
        // Device clock 2 minutes ahead of Trakt. Trakt records the STOP and answers 200 with a Date
        // but an unreadable body.
        val serverT = clock.get() - 120_000L
        val first = AtomicReference<(() -> MockResponse)?>({
            MockResponse().setResponseCode(200).setHeader("Date", httpDate(serverT)).setBody("<html>not json</html>")
        })
        val stopPosts = AtomicInteger(0)
        traktServer.dispatcher = r16StopDispatcher(first, AtomicLong(serverT), stopPosts)

        assertTrue(client.scrobble.scrobble(r16Stop("r17_body")) is ScrobbleExecutionResult.QueuedOffline)
        clock.addAndGet(60_000L)
        assertEquals(1, client.account.flushOfflineQueue().succeeded)
        assertEquals("The recorded play is claimed using the Date of the unreadable 200", 1, stopPosts.get())
        assertTrue(db.consumedTraktHistoryDao().exists("trakt:alice:990001"))
    }

    @Test
    fun round17_removalRefusedByTraktRestoresOnlyTheLocalTraktRowNeverStremio() = runTest {
        connectR15Accounts()
        val remote = installR15StremioRemote()
        val fake = R15TraktWatchlist(
            listOf(R15TraktWatchlist.Title("movie", 9661L, imdb = "tt9661000", tmdb = 9661L, name = "Locked Movie")),
        )
        installR15TraktWatchlist(fake)
        val movie = MetaPreview("tt9661000", "movie", "Locked Movie")
        assertEquals(WatchlistToggleResult.Synced, client.watchlist.toggleWatchlist(movie, add = true))
        assertTrue(db.libraryItemDao().getById(movie.id)!!.velvetAddedMirror)

        fake.rejectStatusByTraktId[9661L] = 423
        val putsBefore = remote.puts.get()
        assertEquals(
            WatchlistToggleResult.RejectedByTrakt(movie.id, "http_423"),
            client.watchlist.toggleWatchlist(movie, add = false),
        )
        assertTrue("Trakt still has it, so it is still on the watchlist", client.watchlist.observeIsOnWatchlist("movie", movie.id).first())
        assertEquals("Locked Movie", client.watchlist.observeWatchlist().first().single().title)
        // D-5: a rollback never writes Stremio. Only the toggle's own removal PUT happened.
        assertEquals(putsBefore + 1, remote.puts.get())
        assertEquals(false, remote.bookmarkActive(movie.id))
        assertEquals(0, db.offlineMutationDao().getPendingCount())
        assertTrue(9661L in fake.listed)
    }

    @Test
    fun round17_rejectionStatusSurvivesALostResponseBody() = runTest {
        connectR15Accounts()
        installR15StremioRemote()
        val fake = R15TraktWatchlist(
            listOf(R15TraktWatchlist.Title("movie", 9671L, imdb = "tt9671000", tmdb = 9671L, name = "Dropped Body Movie")),
        )
        installR15TraktWatchlist(fake)
        fake.rejectStatusByTraktId[9671L] = 420
        fake.dropRejectionBody.set(true)
        assertEquals(
            WatchlistToggleResult.RejectedByTrakt("tt9671000", "account_limit"),
            client.watchlist.toggleWatchlist(MetaPreview("tt9671000", "movie", "Dropped Body Movie"), add = true),
        )
        assertEquals(0, db.offlineMutationDao().getPendingCount())
    }

    @Test
    fun round17_incompleteCachedEpisodeListIsRefetchedOncePerPlayAndForMarks() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val remote = installR15StremioRemote()
        val served = AtomicReference("""[{"id":"tt_r17_ord:1:1","season":1,"episode":1},{"id":"tt_r17_ord:1:2","season":1,"episode":2}]""")
        val metaServer = MockWebServer().apply { start() }
        metaServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val reqId = request.path?.substringAfterLast("/")?.removeSuffix(".json") ?: "tt_r17_ord"
                return MockResponse().setBody(
                    """{"meta":{"id":"$reqId","type":"series","name":"Order Show","videos":${served.get()}}}""",
                )
            }
        }
        fun cacheVideos(videos: List<VideoEpisode>) {
            val meta = MetaItem(id = "tt_r17_ord", type = "series", name = "Order Show", videos = videos)
            kotlinx.coroutines.runBlocking {
                db.metaCacheDao().upsert(MetaCacheEntity("series|tt_r17_ord", "series", "tt_r17_ord", json.encodeToString(MetaItem.serializer(), meta), clock.get()))
            }
        }
        val order = listOf("tt_r17_ord:1:1", "tt_r17_ord:1:2")
        try {
            val addon = AddonDescriptor(
                transportUrl = metaServer.url("/manifest.json").toString(),
                manifest = AddonManifest("meta.r17", "1.0.0", "Meta R17", types = listOf("series"), resources = listOf(ManifestResource("meta"))),
            )
            db.installedAddonDao().insertAll(
                listOf(InstalledAddonEntity(addon.transportUrl, "meta.r17", 0, json.encodeToString(AddonDescriptor.serializer(), addon), clock.get())),
            )
            val show = MetaPreview("tt_r17_ord", "series", "Order Show")

            // A fresh but EMPTY cached list: completion refetches and sets the bit.
            cacheVideos(emptyList())
            val play = client.library.openPlaySession(show, videoId = "tt_r17_ord:1:2", isNewPlay = true)
            assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(play, 0L, 100_000L))
            clock.addAndGet(80_000L)
            assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(play, 80_000L, 100_000L))
            assertTrue(
                StremioWatchedBitfield.constructAndResize(remote.state("auth_u1", show.id)!!["watched"].toString().trim('"'), order)
                    .getVideo("tt_r17_ord:1:2"),
            )

            // At most one refetch per play: the addon still lacks episode 2, later ticks do not refetch.
            served.set("""[{"id":"tt_r17_ord:1:1","season":1,"episode":1}]""")
            cacheVideos(listOf(VideoEpisode(id = "tt_r17_ord:1:1", season = 1, episode = 1)))
            val replay = client.library.openPlaySession(show, videoId = "tt_r17_ord:1:2", isNewPlay = true)
            assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(replay, 0L, 100_000L))
            val before = metaServer.requestCount
            clock.addAndGet(80_000L)
            assertEquals(
                LibraryWriteResult.SavedWithoutEpisodeBitfield("episode_order_unavailable"),
                client.library.recordPlaybackProgress(replay, 80_000L, 100_000L),
            )
            for (tick in 1..3) {
                clock.addAndGet(31_000L)
                client.library.recordPlaybackProgress(replay, 80_000L + tick * 1_000L, 100_000L)
            }
            assertEquals("One refetch for this play, not one per tick", before + 1, metaServer.requestCount)

            // Explicit mark: a cached list missing the episode is refetched before refusing.
            val markShow = MetaPreview("tt_r17_mark", "series", "Order Show")
            served.set("""[{"id":"tt_r17_mark:1:1","season":1,"episode":1},{"id":"tt_r17_mark:1:2","season":1,"episode":2}]""")
            val markMeta = MetaItem(id = "tt_r17_mark", type = "series", name = "Order Show", videos = listOf(VideoEpisode(id = "tt_r17_mark:1:1", season = 1, episode = 1)))
            db.metaCacheDao().upsert(MetaCacheEntity("series|tt_r17_mark", "series", "tt_r17_mark", json.encodeToString(MetaItem.serializer(), markMeta), clock.get()))
            assertEquals(
                LibraryWriteResult.Saved,
                client.library.markEpisodeWatched(markShow, videoId = "tt_r17_mark:1:2", watched = true),
            )
        } finally {
            metaServer.shutdown()
        }
    }

    @Test
    fun round17_addThenImmediateRemoveOfTheSameKeyEndsRemoved(): Unit = runBlocking {
        connectR15Accounts()
        val remote = installR15StremioRemote()
        val fake = R15TraktWatchlist(
            listOf(R15TraktWatchlist.Title("movie", 9681L, imdb = "tt9681000", tmdb = 9681L, name = "Double Tap Movie")),
        )
        installR15TraktWatchlist(fake)
        val movie = MetaPreview("tt9681000", "movie", "Double Tap Movie")
        // The add's Stremio GET is held, so the remove is decided while the add is still in flight.
        val addInFlight = CountDownLatch(1)
        val releaseAdd = CountDownLatch(1)
        val firstGet = AtomicBoolean(true)
        remote.beforeGetAnswers = {
            if (firstGet.compareAndSet(true, false)) {
                addInFlight.countDown()
                releaseAdd.await(5, TimeUnit.SECONDS)
            }
        }
        val addResult = async(Dispatchers.IO) { client.watchlist.toggleWatchlist(movie, add = true) }
        assertTrue(addInFlight.await(5, TimeUnit.SECONDS))
        val removeResult = async(Dispatchers.IO) { client.watchlist.toggleWatchlist(movie, add = false) }
        kotlinx.coroutines.delay(300L)
        releaseAdd.countDown()
        assertEquals(WatchlistToggleResult.Synced, withTimeout(10_000L) { addResult.await() })
        assertEquals(WatchlistToggleResult.Synced, withTimeout(10_000L) { removeResult.await() })
        assertEquals(listOf("add:9681", "remove:9681"), fake.postLog.toList())
        assertFalse(9681L in fake.listed)
        assertFalse(client.watchlist.observeIsOnWatchlist("movie", movie.id).first())
        assertEquals(false, remote.bookmarkActive(movie.id))
    }

    // --- Round 18 probes ---

    @Test
    fun round18_durableIntentsOfAnotherStremioAccountAreDroppedUnsent() = runTest {
        connectR15Accounts()
        installR15StremioRemote()
        val fake = R15TraktWatchlist(
            listOf(R15TraktWatchlist.Title("movie", 9811L, imdb = "tt9811000", tmdb = 9811L, name = "Account A Movie")),
        )
        installR15TraktWatchlist(fake)
        val stopPosts = AtomicInteger(0)
        val base = traktServer.dispatcher
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path == "/scrobble/stop") {
                    stopPosts.incrementAndGet()
                    MockResponse().setResponseCode(503)
                } else {
                    base.dispatch(request)
                }
        }
        // Under Stremio account u1 (Trakt stays connected): a watchlist add and a STOP stay queued.
        fake.failPosts.set(true)
        assertEquals(
            WatchlistToggleResult.QueuedOffline,
            client.watchlist.toggleWatchlist(MetaPreview("tt9811000", "movie", "Account A Movie"), add = true),
        )
        val stop = TraktScrobbleRequest(
            action = TraktScrobbleAction.STOP,
            mediaType = TraktMediaType.MOVIE,
            ids = TraktMediaIds(imdb = "tt9811000"),
            progressPercent = 95.0,
            sessionId = "r18_owner",
            occurredAtEpochMs = clock.get(),
        )
        assertTrue(client.scrobble.scrobble(stop) is ScrobbleExecutionResult.QueuedOffline)
        assertEquals(1, stopPosts.get())

        // Another Stremio account signs in on this device; Trakt recovers.
        client.account.signOutStremio()
        credsStore.saveStremioSession("auth_b", StremioUser(id = "user_b"))
        fake.failPosts.set(false)
        fake.postLog.clear()
        val flush = client.account.flushOfflineQueue()
        assertEquals("Both of u1's intents are dropped", 2, flush.droppedAsStale)
        assertEquals(0, flush.succeeded)
        assertTrue("No watchlist POST for another account's intent", fake.postLog.isEmpty())
        assertEquals("No STOP POST for another account's play", 1, stopPosts.get())
        assertEquals(0, db.offlineMutationDao().getPendingCount())
    }

    @Test
    fun round18_removeFromLibraryAndSyncNeverActOnASameIdRowOfAnotherType() = runTest {
        connectR15Accounts()
        val remote = installR15StremioRemote()
        val fake = R15TraktWatchlist(
            listOf(R15TraktWatchlist.Title("show", 9822L, imdb = null, tmdb = 9821L, name = "Mirror Show")),
        )
        installR15TraktWatchlist(fake)
        // A Velvet-added series mirror and a plain series row, then another client replaces both
        // ids with movies.
        assertEquals(
            WatchlistToggleResult.Synced,
            client.watchlist.toggleWatchlist(MetaPreview("tmdb:9821", "series", "Mirror Show"), add = true),
        )
        assertTrue(db.libraryItemDao().getById("tmdb:9821")!!.velvetAddedMirror)
        remote.putRow("tt_r18_rm", "series")
        client.library.syncWithRemote()
        assertEquals("series", db.libraryItemDao().getById("tt_r18_rm")!!.type)
        remote.putRow("tmdb:9821", "movie", mtimeIso = "2026-12-05T00:00:00.000Z")
        remote.putRow("tt_r18_rm", "movie", mtimeIso = "2026-12-05T00:00:00.000Z")

        // removeFromLibrary carries the caller's type and refuses.
        val puts = remote.puts.get()
        assertEquals(LibraryWriteResult.NotSaved("type_conflict"), client.library.removeFromLibrary("series", "tt_r18_rm"))
        assertEquals(puts, remote.puts.get())
        assertEquals(true, remote.bookmarkActive("tt_r18_rm"))

        // Library sync takes the movie rows but never copies the series' Velvet mirror flag.
        client.library.syncWithRemote()
        val synced = db.libraryItemDao().getById("tmdb:9821")!!
        assertEquals("movie", synced.type)
        assertFalse("Mirror flag stays with the title it was set on", synced.velvetAddedMirror)
        assertNull(synced.mirrorTraktAccountScope)
    }

    @Test
    fun round18_episodeMarkReportsTypeConflictBeforeMissingMetadata() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val remote = installR15StremioRemote()
        // No metadata addon is installed (metadata unreachable); Stremio is online and holds a movie
        // under the series' id.
        remote.putRow("tt_r18_mark", "movie")
        assertEquals(
            LibraryWriteResult.NotSaved("type_conflict"),
            client.library.markEpisodeWatched(MetaPreview("tt_r18_mark", "series", "Mark Show"), videoId = "tt_r18_mark:1:1", watched = true),
        )
        // Same call without a conflicting row: metadata is unreachable, so Offline.
        assertEquals(
            LibraryWriteResult.Offline,
            client.library.markEpisodeWatched(MetaPreview("tt_r18_free", "series", "Free Show"), videoId = "tt_r18_free:1:1", watched = true),
        )
    }

    @Test
    fun round18_aMoviePlayMustUseTheMovieIdAsItsVideo() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        installR15StremioRemote()
        val movie = MetaPreview("tt_r18_movie", "movie", "Movie")
        val refused = runCatching { client.library.openPlaySession(movie, videoId = "tt_r18_movie:1:1", isNewPlay = true) }.exceptionOrNull()
        assertTrue(refused is IllegalArgumentException)
        assertEquals("tt_r18_movie", client.library.openPlaySession(movie, videoId = movie.id, isNewPlay = true).videoId)
    }

    @Test
    fun round18_addonItemTypedShowCompletesAsASeriesAndGetsItsEpisodeBit() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val remote = installR15StremioRemote()
        val metaServer = MockWebServer().apply { start() }
        metaServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setBody(
                """{"meta":{"id":"tt_r18_show","type":"show","name":"Show Typed","videos":[{"id":"tt_r18_show:1:1","season":1,"episode":1},{"id":"tt_r18_show:1:2","season":1,"episode":2}]}}""",
            )
        }
        try {
            val addon = AddonDescriptor(
                transportUrl = metaServer.url("/manifest.json").toString(),
                manifest = AddonManifest("meta.r18", "1.0.0", "Meta R18", types = listOf("show"), resources = listOf(ManifestResource("meta"))),
            )
            db.installedAddonDao().insertAll(
                listOf(InstalledAddonEntity(addon.transportUrl, "meta.r18", 0, json.encodeToString(AddonDescriptor.serializer(), addon), clock.get())),
            )
            val show = MetaPreview("tt_r18_show", "show", "Show Typed")
            val play = client.library.openPlaySession(show, videoId = "tt_r18_show:1:2", isNewPlay = true)
            assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(play, 0L, 100_000L))
            clock.addAndGet(80_000L)
            assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(play, 80_000L, 100_000L))
            val bits = StremioWatchedBitfield.constructAndResize(
                remote.state("auth_u1", show.id)!!["watched"].toString().trim('"'),
                listOf("tt_r18_show:1:1", "tt_r18_show:1:2"),
            )
            assertTrue(bits.getVideo("tt_r18_show:1:2"))
        } finally {
            metaServer.shutdown()
        }
    }

    @Test
    fun round18_truncated409StopIsAConflictNotATransportError() = runTest {
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
        val stopPosts = AtomicInteger(0)
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/scrobble/stop" -> {
                    stopPosts.incrementAndGet()
                    MockResponse().setResponseCode(409).setBody("x".repeat(64 * 1024))
                        .setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                }
                request.path?.startsWith("/sync/history") == true ->
                    MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                else -> MockResponse().setResponseCode(404)
            }
        }
        val stop = TraktScrobbleRequest(
            action = TraktScrobbleAction.STOP,
            mediaType = TraktMediaType.MOVIE,
            ids = TraktMediaIds(imdb = "tt_r18_409"),
            progressPercent = 95.0,
            sessionId = "r18_409",
            occurredAtEpochMs = clock.get(),
        )
        assertTrue(client.scrobble.scrobble(stop) is ScrobbleExecutionResult.QueuedOffline)
        val payload = json.parseToJsonElement(db.offlineMutationDao().getAllPending().single().payloadJson).jsonObject
        assertEquals("The 409 status wins over the lost body", "true", payload["unresolvedConflict"].toString())
        clock.addAndGet(60_000L)
        assertEquals(1, client.account.flushOfflineQueue().failed)
        assertEquals("The conflict path never re-POSTs inside the conflict window", 1, stopPosts.get())
    }

    @Test
    fun round18_addThenImmediateRemoveOfAnAddonIdWithExplicitTraktIdsEndsRemoved(): Unit = runBlocking {
        connectR15Accounts()
        val remote = installR15StremioRemote()
        val fake = R15TraktWatchlist(
            listOf(R15TraktWatchlist.Title("movie", 9891L, imdb = null, tmdb = 9891L, name = "Addon Id Movie")),
        )
        installR15TraktWatchlist(fake)
        val item = MetaPreview("kitsu:9891", "movie", "Addon Id Movie")
        val addInFlight = CountDownLatch(1)
        val releaseAdd = CountDownLatch(1)
        val firstGet = AtomicBoolean(true)
        remote.beforeGetAnswers = {
            if (firstGet.compareAndSet(true, false)) {
                addInFlight.countDown()
                releaseAdd.await(5, TimeUnit.SECONDS)
            }
        }
        val addResult = async(Dispatchers.IO) {
            client.watchlist.toggleWatchlist(item, add = true, explicitIds = TraktMediaIds(tmdb = 9891L))
        }
        assertTrue(addInFlight.await(5, TimeUnit.SECONDS))
        // The removal carries no Trakt ids of its own: it must use the ones the add stores.
        val removeResult = async(Dispatchers.IO) { client.watchlist.toggleWatchlist(item, add = false) }
        kotlinx.coroutines.delay(300L)
        releaseAdd.countDown()
        assertEquals(WatchlistToggleResult.Synced, withTimeout(10_000L) { addResult.await() })
        assertEquals(WatchlistToggleResult.Synced, withTimeout(10_000L) { removeResult.await() })
        assertEquals(listOf("add:9891", "remove:9891"), fake.postLog.toList())
        assertFalse(client.watchlist.observeIsOnWatchlist("movie", item.id).first())
    }

    @Test
    fun round18_failedMetadataAttemptsAreRetriedAtMostOncePer60SecondsWithinAPlay() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        installR15StremioRemote()
        val metaServer = MockWebServer().apply { start() }
        metaServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setResponseCode(503)
        }
        try {
            val addon = AddonDescriptor(
                transportUrl = metaServer.url("/manifest.json").toString(),
                manifest = AddonManifest("meta.r18d", "1.0.0", "Meta R18D", types = listOf("series"), resources = listOf(ManifestResource("meta"))),
            )
            db.installedAddonDao().insertAll(
                listOf(InstalledAddonEntity(addon.transportUrl, "meta.r18d", 0, json.encodeToString(AddonDescriptor.serializer(), addon), clock.get())),
            )
            val show = MetaPreview("tt_r18_down", "series", "Down Show")
            val play = client.library.openPlaySession(show, videoId = "tt_r18_down:1:1", isNewPlay = true)
            assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(play, 0L, 100_000L))
            clock.addAndGet(80_000L)
            assertEquals(
                LibraryWriteResult.SavedWithoutEpisodeBitfield("meta_unreachable"),
                client.library.recordPlaybackProgress(play, 80_000L, 100_000L),
            )
            assertEquals(1, metaServer.requestCount)
            // Ticks every 31 s: a retry only once 60 s passed since the last failed attempt.
            val expected = listOf(1, 2, 2, 3) // +31 s, +62 s, +93 s, +124 s
            for ((tick, requests) in expected.withIndex()) {
                clock.addAndGet(31_000L)
                client.library.recordPlaybackProgress(play, 81_000L + tick * 1_000L, 100_000L)
                assertEquals("after tick ${tick + 1}", requests, metaServer.requestCount)
            }
        } finally {
            metaServer.shutdown()
        }
    }

    @Test
    fun round18_fakeClientRefusesExactlyWhatTheRealClientRefuses() = runTest {
        val fakeClient = FakeVelvetDataClient()
        val movie = fakeClient.library.observeLibrary().first().first { it.type == "movie" }
        // D-4
        assertTrue(runCatching { fakeClient.library.openPlaySession(MetaPreview(movie.id, "movie", movie.name), videoId = "${movie.id}:1:1") }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { fakeClient.library.openPlaySession(MetaPreview("tt_fake_ser", "series", "S"), videoId = "tt_fake_ser") }.exceptionOrNull() is IllegalArgumentException)
        // D-3: the same id typed as a series is another title.
        val asSeries = MetaPreview(movie.id, "series", movie.name)
        val play = fakeClient.library.openPlaySession(asSeries, videoId = "${movie.id}:1:1", isNewPlay = true)
        assertEquals(LibraryWriteResult.NotSaved("type_conflict"), fakeClient.library.recordPlaybackProgress(play, 1_000L, 100_000L))
        assertEquals(LibraryWriteResult.NotSaved("type_conflict"), fakeClient.library.finishPlaybackSession(play, 1_000L, 100_000L))
        assertEquals(LibraryWriteResult.NotSaved("type_conflict"), fakeClient.library.markWatched(asSeries, watched = true))
        assertEquals(LibraryWriteResult.NotSaved("type_conflict"), fakeClient.library.markEpisodeWatched(asSeries, videoId = "${movie.id}:1:1", watched = true))
        assertEquals(WatchlistToggleResult.NotSaved("type_conflict"), fakeClient.watchlist.toggleWatchlist(asSeries, add = true))
        assertEquals("movie", fakeClient.library.observeItem(movie.id).first()!!.type)
    }

    @Test
    fun round18_bookmarkAddThenRemoveKeepsAnInProgressTitleInContinueWatching() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val remote = installR15StremioRemote()
        // An in-progress title outside the library: a temp row with a resume point.
        remote.rows("auth_u1")["tt_r18_cw"] =
            """{"_id":"tt_r18_cw","name":"In Progress","type":"movie","removed":true,"temp":true,"_ctime":"2026-01-01T00:00:00.000Z","_mtime":"2026-01-01T00:00:00.000Z","state":{"timeOffset":1200000,"duration":7200000,"timeWatched":1200000}}"""
        client.library.syncWithRemote()
        assertTrue(client.library.observeContinueWatching().first().any { it.id == "tt_r18_cw" })
        val title = MetaPreview("tt_r18_cw", "movie", "In Progress")

        assertEquals(WatchlistToggleResult.Synced, client.watchlist.toggleWatchlist(title, add = true))
        assertEquals(WatchlistToggleResult.Synced, client.watchlist.toggleWatchlist(title, add = false))
        val row = json.parseToJsonElement(remote.rows("auth_u1")["tt_r18_cw"]!!).jsonObject
        assertEquals("true", row["removed"].toString())
        assertEquals("Back to a temp row", "true", row["temp"].toString())
        assertEquals(1_200_000L, row["state"]!!.jsonObject.num("timeOffset"))
        assertTrue("Still in Continue Watching", client.library.observeContinueWatching().first().any { it.id == "tt_r18_cw" })

        // A title that had no row: add then remove leaves a plain removed row.
        val fresh = MetaPreview("tt_r18_new", "movie", "Fresh")
        client.watchlist.toggleWatchlist(fresh, add = true)
        client.watchlist.toggleWatchlist(fresh, add = false)
        val freshRow = json.parseToJsonElement(remote.rows("auth_u1")["tt_r18_new"]!!).jsonObject
        assertEquals("true", freshRow["removed"].toString())
        assertEquals("false", freshRow["temp"].toString())
        assertFalse(client.library.observeContinueWatching().first().any { it.id == "tt_r18_new" })
    }

    // --- Round 19 probes ---

    private suspend fun seedSeriesOrder(id: String, episodes: List<String>) {
        val meta = MetaItem(
            id = id, type = "series", name = "Seeded Show",
            videos = episodes.mapIndexed { i, v -> VideoEpisode(id = v, season = 1, episode = i + 1) },
        )
        db.metaCacheDao().upsert(MetaCacheEntity("series|$id", "series", id, json.encodeToString(MetaItem.serializer(), meta), clock.get()))
    }

    @Test
    fun round19_resumeAfterExplicitUnwatchedMarkDoesNotRewatchFromTheStartingPosition() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val remote = installR15StremioRemote()
        val order = listOf("tt_r19_un:1:1", "tt_r19_un:1:2")
        seedSeriesOrder("tt_r19_un", order)
        val show = MetaPreview("tt_r19_un", "series", "Unmark Show")
        val play = client.library.openPlaySession(show, videoId = "tt_r19_un:1:1", isNewPlay = true)
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(play, 0L, 100_000L))
        clock.addAndGet(80_000L)
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(play, 80_000L, 100_000L))
        assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(play, 80_000L, 100_000L))
        assertEquals(1L, remote.state("auth_u1", show.id)!!.num("flaggedWatched"))

        assertEquals(LibraryWriteResult.Saved, client.library.markEpisodeWatched(show, videoId = "tt_r19_un:1:1", orderedVideoIds = order, watched = false))
        assertEquals(0L, remote.state("auth_u1", show.id)!!.num("flaggedWatched"))

        // Resume at the same position: the first tick must not mark the episode watched again.
        val resume = client.library.openPlaySession(show, videoId = "tt_r19_un:1:1", isNewPlay = false)
        clock.addAndGet(31_000L)
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(resume, 80_000L, 100_000L))
        val state = remote.state("auth_u1", show.id)!!
        assertEquals("Unwatched mark survives the resume", 0L, state.num("flaggedWatched"))
        assertFalse(StremioWatchedBitfield.constructAndResize(state["watched"].toString().trim('"'), order).getVideo("tt_r19_un:1:1"))
    }

    @Test
    fun round19_newPlayAfterBookmarkAndUnbookmarkOfAnUnplayedMovieShowsInContinueWatching() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        installR15StremioRemote()
        val movie = MetaPreview("tt_r19_cw", "movie", "Bookmarked Once")
        assertEquals(WatchlistToggleResult.Synced, client.watchlist.toggleWatchlist(movie, add = true))
        assertEquals(WatchlistToggleResult.Synced, client.watchlist.toggleWatchlist(movie, add = false))
        val play = client.library.openPlaySession(movie, videoId = movie.id, isNewPlay = true)
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(play, 600_000L, 7_200_000L))
        assertTrue("A played title outside the library is in Continue Watching", client.library.observeContinueWatching().first().any { it.id == movie.id })
    }

    @Test
    fun round19_removeFromLibraryUsesTheCallersTypeNotTheCachedRow() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val remote = installR15StremioRemote()
        // Room still has a stale movie row; the account's row is now the series the caller shows.
        remote.putRow("tt_r19_rm", "movie")
        client.library.syncWithRemote()
        remote.putRow("tt_r19_rm", "series", mtimeIso = "2026-12-05T00:00:00.000Z")
        assertEquals(LibraryWriteResult.Saved, client.library.removeFromLibrary("series", "tt_r19_rm"))
        assertEquals(false, remote.bookmarkActive("tt_r19_rm"))
        assertEquals("series", remote.rowType("tt_r19_rm"))
    }

    @Test
    fun round19_marksNeverCopyTheOwnershipFlagOntoARowOfAnotherType() = runTest {
        connectR15Accounts()
        val remote = installR15StremioRemote()
        val fake = R15TraktWatchlist(listOf(R15TraktWatchlist.Title("show", 9932L, imdb = null, tmdb = 9931L, name = "Owned Show")))
        installR15TraktWatchlist(fake)
        assertEquals(WatchlistToggleResult.Synced, client.watchlist.toggleWatchlist(MetaPreview("tmdb:9931", "series", "Owned Show"), add = true))
        assertTrue(db.libraryItemDao().getById("tmdb:9931")!!.velvetAddedMirror)
        // Another client replaced the id with a movie; marking that movie watched must not make
        // the movie a Velvet-owned mirror.
        remote.putRow("tmdb:9931", "movie", mtimeIso = "2026-12-05T00:00:00.000Z")
        assertEquals(LibraryWriteResult.Saved, client.library.markWatched(MetaPreview("tmdb:9931", "movie", "Other Movie"), watched = true))
        val row = db.libraryItemDao().getById("tmdb:9931")!!
        assertEquals("movie", row.type)
        assertFalse(row.velvetAddedMirror)
        assertNull(row.mirrorTraktAccountScope)
    }

    @Test
    fun round19_typeConflictIsReportedBeforeOrderAndMappingRefusals() = runTest {
        connectR15Accounts()
        val remote = installR15StremioRemote()
        installR15TraktWatchlist(R15TraktWatchlist(emptyList()))
        remote.putRow("tt_r19_ord", "movie")
        // An explicit order without the episode would be episode_order_unavailable; the type wins.
        assertEquals(
            LibraryWriteResult.NotSaved("type_conflict"),
            client.library.markEpisodeWatched(
                MetaPreview("tt_r19_ord", "series", "Order Show"),
                videoId = "tt_r19_ord:1:9",
                orderedVideoIds = listOf("tt_r19_ord:1:1"),
                watched = true,
            ),
        )
        // An addon id with no Trakt ids would be UnmappedForTrakt; the type wins.
        remote.putRow("kitsu:9941", "movie")
        assertEquals(
            WatchlistToggleResult.NotSaved("type_conflict"),
            client.watchlist.toggleWatchlist(MetaPreview("kitsu:9941", "series", "Anime"), add = true),
        )
        // Without a conflicting row the mapping refusal still applies.
        assertEquals(
            WatchlistToggleResult.UnmappedForTrakt("kitsu:9942"),
            client.watchlist.toggleWatchlist(MetaPreview("kitsu:9942", "series", "Anime 2"), add = true),
        )
    }

    @Test
    fun round19_droppedIntentsOfAnotherAccountUndoTheirLocalRows() = runTest {
        connectR15Accounts()
        installR15StremioRemote()
        val fake = R15TraktWatchlist(
            listOf(
                R15TraktWatchlist.Title("movie", 9951L, imdb = "tt9951100", tmdb = 9951L, name = "Queued Add"),
                R15TraktWatchlist.Title("movie", 9952L, imdb = "tt9952100", tmdb = 9952L, name = "Queued Remove"),
            ),
        )
        fake.listed.add(9952L)
        installR15TraktWatchlist(fake)
        assertEquals(1, client.watchlist.syncWatchlistAndLists(forceRefresh = true).itemCount)
        fake.failPosts.set(true)
        assertEquals(WatchlistToggleResult.QueuedOffline, client.watchlist.toggleWatchlist(MetaPreview("tt9951100", "movie", "Queued Add"), add = true))
        assertEquals(WatchlistToggleResult.QueuedOffline, client.watchlist.toggleWatchlist(MetaPreview("tt9952100", "movie", "Queued Remove"), add = false))
        assertTrue(client.watchlist.observeIsOnWatchlist("movie", "tt9951100").first())
        assertFalse(client.watchlist.observeIsOnWatchlist("movie", "tt9952100").first())

        client.account.signOutStremio()
        credsStore.saveStremioSession("auth_b", StremioUser(id = "user_b"))
        fake.failPosts.set(false)
        assertEquals(2, client.account.flushOfflineQueue().droppedAsStale)
        assertTrue(fake.postLog.isEmpty())
        assertFalse("A dropped add is undone locally", client.watchlist.observeIsOnWatchlist("movie", "tt9951100").first())
        assertTrue("A dropped removal leaves the title listed, as on Trakt", client.watchlist.observeIsOnWatchlist("movie", "tt9952100").first())
    }

    @Test
    fun round19_everyStopIsOwnerCheckedIncludingLiveReuseAndParkedRows() = runTest {
        credsStore.saveStremioSession("auth_a", StremioUser(id = "user_a"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
        installR15StremioRemote()
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/scrobble/stop" -> MockResponse().setResponseCode(503)
                request.path?.startsWith("/sync/history") == true -> MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                else -> MockResponse().setResponseCode(404)
            }
        }
        val stop = TraktScrobbleRequest(
            action = TraktScrobbleAction.STOP,
            mediaType = TraktMediaType.MOVIE,
            ids = TraktMediaIds(imdb = "tt_r19_stop"),
            progressPercent = 95.0,
            sessionId = "r19_shared_session",
            occurredAtEpochMs = clock.get(),
        )
        assertTrue(client.scrobble.scrobble(stop) is ScrobbleExecutionResult.QueuedOffline)
        fun owners() = kotlinx.coroutines.runBlocking {
            db.offlineMutationDao().getAllPending().map {
                json.parseToJsonElement(it.payloadJson).jsonObject["stremioUserId"].toString().trim('"')
            }
        }
        assertEquals(listOf("user_a"), owners())

        // Another account signs in and a live STOP reuses the same idempotency key: it must not
        // adopt user_a's queued row.
        client.account.signOutStremio()
        credsStore.saveStremioSession("auth_b", StremioUser(id = "user_b"))
        assertTrue(client.scrobble.scrobble(stop) is ScrobbleExecutionResult.QueuedOffline)
        assertEquals(listOf("user_b"), owners())

        // A parked 409 row of user_a is dropped by a flush under user_b, not kept.
        val parked = """{"playId":"STOP:MOVIE:tt_r19_parked:s","request":{"action":"STOP","mediaType":"MOVIE","ids":{"imdb":"tt_r19_parked"},"progressPercent":95.0,"sessionId":"s","occurredAtEpochMs":${clock.get()}},"originalAttemptEpochMs":${clock.get()},"unresolvedConflict":true,"conflictParked":true,"stremioUserId":"user_a"}"""
        db.offlineMutationDao().insert(
            OfflineMutationEntity(accountScope = "trakt:alice", mutationType = OfflineMutationTypes.TRAKT_SCROBBLE, dedupeKey = "STOP:MOVIE:tt_r19_parked:s", payloadJson = parked, createdAtMs = clock.get()),
        )
        val flush = client.account.flushOfflineQueue()
        assertEquals(1, flush.droppedAsStale)
        assertEquals(listOf("user_b"), owners())
    }

    @Test
    fun round19_intentOwnerComesFromMemoryWhenACredentialReadFails() = runTest {
        val prefsName = "r19_owner_${System.nanoTime()}"
        val store = SecureCredentialsStore(context, cipher = cipher, prefsName = prefsName)
        store.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        store.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        store.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setResponseCode(503)
        }
        val owned = newClientOn(store)
        try {
            assertTrue(owned.account.observeAccountState().first().stremioSignedIn)
            // The stored Stremio user becomes unreadable (Trakt credentials stay readable).
            context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit()
                .putString("stremio_user_enc", cipher.encrypt("{not json")).commit()
            val stop = TraktScrobbleRequest(
                action = TraktScrobbleAction.STOP,
                mediaType = TraktMediaType.MOVIE,
                ids = TraktMediaIds(imdb = "tt_r19_mem"),
                progressPercent = 95.0,
                sessionId = "r19_mem",
                occurredAtEpochMs = clock.get(),
            )
            assertTrue(owned.scrobble.scrobble(stop) is ScrobbleExecutionResult.QueuedOffline)
            val owner = json.parseToJsonElement(db.offlineMutationDao().getAllPending().single().payloadJson)
                .jsonObject["stremioUserId"].toString().trim('"')
            assertEquals("u1", owner)
        } finally {
            owned.closeActor()
        }
    }

    // --- Round 20 probes and missing tests ---

    @Test
    fun round20_watchedThresholdIsComparedExactlyInIntegerMilliseconds() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val remote = installR15StremioRemote()
        // A 45-minute movie; 70 % is exactly 31:30 (1 890 000 ms).
        val movie = MetaPreview("tt_r20_exact", "movie", "Exact Threshold")
        val dur = 2_700_000L
        val flags = mutableListOf<Long>()
        val first = client.library.openPlaySession(movie, videoId = movie.id, isNewPlay = true)
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(first, 0L, dur))
        clock.addAndGet(1_890_000L)
        client.library.recordPlaybackProgress(first, 1_890_000L, dur)
        client.library.finishPlaybackSession(first, 1_890_000L, dur)
        flags += remote.state("auth_u1", movie.id)!!.num("flaggedWatched")!!
        // The next play crosses 70 % from exactly the threshold: that crossing counts.
        val second = client.library.openPlaySession(movie, videoId = movie.id, isNewPlay = false)
        clock.addAndGet(31_000L)
        client.library.recordPlaybackProgress(second, 1_890_000L, dur)
        clock.addAndGet(31_000L)
        client.library.recordPlaybackProgress(second, 1_921_000L, dur)
        flags += remote.state("auth_u1", movie.id)!!.num("flaggedWatched")!!
        assertEquals(listOf(0L, 1L), flags)
    }

    @Test
    fun round20_resumeBelowTheThresholdThatCrossesItCompletes() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val remote = installR15StremioRemote()
        val movie = MetaPreview("tt_r20_resume", "movie", "Resume Crosses")
        val dur = 1_000_000L
        val first = client.library.openPlaySession(movie, videoId = movie.id, isNewPlay = true)
        client.library.recordPlaybackProgress(first, 0L, dur)
        clock.addAndGet(600_000L)
        client.library.recordPlaybackProgress(first, 600_000L, dur)
        client.library.finishPlaybackSession(first, 600_000L, dur)
        assertEquals(0L, remote.state("auth_u1", movie.id)!!.num("flaggedWatched"))
        val resume = client.library.openPlaySession(movie, videoId = movie.id, isNewPlay = false)
        clock.addAndGet(31_000L)
        client.library.recordPlaybackProgress(resume, 600_000L, dur)
        clock.addAndGet(150_000L)
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(resume, 750_000L, dur))
        assertEquals("Resumed at 60 %, crossed 70 % in this play", 1L, remote.state("auth_u1", movie.id)!!.num("flaggedWatched"))
    }

    @Test
    fun round20_finishAlsoMakesAPlayedNonLibraryRowTemp() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        installR15StremioRemote()
        val movie = MetaPreview("tt_r20_finish", "movie", "Finish Only")
        client.watchlist.toggleWatchlist(movie, add = true)
        client.watchlist.toggleWatchlist(movie, add = false)
        val play = client.library.openPlaySession(movie, videoId = movie.id, isNewPlay = true)
        // No progress tick: the finish alone writes the resume point.
        assertEquals(LibraryWriteResult.Saved, client.library.finishPlaybackSession(play, 600_000L, 7_200_000L))
        assertTrue(client.library.observeContinueWatching().first().any { it.id == movie.id })
    }

    @Test
    fun round20_toggleAddAndProgressNeverInheritAnotherTypesOwnershipFlag() = runTest {
        connectR15Accounts()
        val remote = installR15StremioRemote()
        val fake = R15TraktWatchlist(
            listOf(
                R15TraktWatchlist.Title("show", 9973L, imdb = null, tmdb = 9971L, name = "Owned Show"),
                R15TraktWatchlist.Title("movie", 9972L, imdb = null, tmdb = 9971L, name = "Other Movie"),
                R15TraktWatchlist.Title("show", 9975L, imdb = null, tmdb = 9974L, name = "Owned Show 2"),
            ),
        )
        installR15TraktWatchlist(fake)
        for (id in listOf("tmdb:9971", "tmdb:9974")) {
            assertEquals(WatchlistToggleResult.Synced, client.watchlist.toggleWatchlist(MetaPreview(id, "series", "Owned"), add = true))
            assertTrue(db.libraryItemDao().getById(id)!!.velvetAddedMirror)
            // Another client replaced the id with an active movie row.
            remote.putRow(id, "movie", mtimeIso = "2026-12-05T00:00:00.000Z")
        }
        // Toggle add of the movie (else-branch of the mirror decision).
        assertEquals(WatchlistToggleResult.Synced, client.watchlist.toggleWatchlist(MetaPreview("tmdb:9971", "movie", "Other Movie"), add = true))
        assertFalse(db.libraryItemDao().getById("tmdb:9971")!!.velvetAddedMirror)
        // Progress write of the movie.
        val play = client.library.openPlaySession(MetaPreview("tmdb:9974", "movie", "Other Movie 2"), videoId = "tmdb:9974", isNewPlay = true)
        assertEquals(LibraryWriteResult.Saved, client.library.recordPlaybackProgress(play, 10_000L, 100_000L))
        val row = db.libraryItemDao().getById("tmdb:9974")!!
        assertEquals("movie", row.type)
        assertFalse(row.velvetAddedMirror)
    }

    @Test
    fun round20_fakeClientMatchesCompletionCrossingAndTempOnPlay() = runTest {
        val fakeClient = FakeVelvetDataClient()
        val movie = MetaPreview("tt_fake_r20", "movie", "Fake Movie")
        val first = fakeClient.library.openPlaySession(movie, videoId = movie.id, isNewPlay = true)
        fakeClient.library.recordPlaybackProgress(first, 0L, 100_000L)
        fakeClient.library.recordPlaybackProgress(first, 80_000L, 100_000L)
        assertEquals(1, fakeClient.library.observeItem(movie.id).first()!!.state.flaggedWatched)
        fakeClient.library.markWatched(movie, watched = false)
        // A resume that starts past 70 % does not re-mark it watched.
        val resume = fakeClient.library.openPlaySession(movie, videoId = movie.id, isNewPlay = false)
        fakeClient.library.recordPlaybackProgress(resume, 80_000L, 100_000L)
        assertEquals(0, fakeClient.library.observeItem(movie.id).first()!!.state.flaggedWatched)

        // A removed (non-library) row that is played becomes temp and shows in Continue Watching.
        val other = MetaPreview("tt_fake_r20_cw", "movie", "Fake CW")
        val p1 = fakeClient.library.openPlaySession(other, videoId = other.id, isNewPlay = true)
        fakeClient.library.recordPlaybackProgress(p1, 0L, 7_200_000L)
        fakeClient.library.removeFromLibrary("movie", other.id)
        assertFalse(fakeClient.library.observeContinueWatching().first().any { it.id == other.id })
        val p2 = fakeClient.library.openPlaySession(other, videoId = other.id, isNewPlay = true)
        fakeClient.library.recordPlaybackProgress(p2, 600_000L, 7_200_000L)
        assertTrue(fakeClient.library.observeContinueWatching().first().any { it.id == other.id })
    }

    @Test
    fun issue16_stopScrobbleWithCorruptStremioUserAtProcessStartIsSentOnceReadableNotDropped() = runTest {
        val prefsName = "issue16_corrupt_${System.nanoTime()}"
        val store = SecureCredentialsStore(context, cipher = cipher, prefsName = prefsName)
        store.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        store.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        store.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
        // Corrupt the stored Stremio user BEFORE the process reads any credentials (Trakt stays readable).
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val validUserEnc = requireNotNull(prefs.getString("stremio_user_enc", null))
        prefs.edit().putString("stremio_user_enc", cipher.encrypt("{not json")).commit()

        val posted = java.util.concurrent.atomic.AtomicInteger(0)
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/scrobble/stop") {
                    posted.incrementAndGet()
                    return MockResponse().setResponseCode(201).setBody("""{"id":777,"action":"scrobble","progress":95.0}""")
                }
                return MockResponse().setResponseCode(200).setBody("[]")
            }
        }

        val owned = newClientOn(store)
        try {
            val stop = TraktScrobbleRequest(
                action = TraktScrobbleAction.STOP,
                mediaType = TraktMediaType.MOVIE,
                ids = TraktMediaIds(imdb = "tt_issue16_start"),
                progressPercent = 95.0,
                sessionId = "issue16_start",
                occurredAtEpochMs = clock.get(),
            )
            // Created while Stremio owner is unknown: queued pending owner resolution, not dropped or sent yet.
            assertTrue(owned.scrobble.scrobble(stop) is ScrobbleExecutionResult.QueuedOffline)
            assertEquals("must not POST before Stremio owner is known", 0, posted.get())

            // Stremio session becomes readable for the same account; flush sends the intent instead of dropping it.
            prefs.edit().putString("stremio_user_enc", validUserEnc).commit()
            val flush = owned.account.flushOfflineQueue()
            assertEquals("intent must be sent once Stremio becomes readable", 1, flush.succeeded)
            assertEquals("intent must not be dropped as another account's", 0, flush.droppedAsStale)
            assertEquals(1, posted.get())
        } finally {
            owned.closeActor()
        }
    }

    @Test
    fun issue16_unknownOwnerIntentIsDroppedWhenDifferentAccountSignsInAndSignedOutIntentStillDrops() = runTest {
        val prefsName = "issue16_diff_${System.nanoTime()}"
        val store = SecureCredentialsStore(context, cipher = cipher, prefsName = prefsName)
        store.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        store.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        store.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
        // Record u1 as the persisted Room owner from a prior healthy process start before corruption.
        val prior = newClientOn(store)
        try {
            prior.account.flushOfflineQueue()
        } finally {
            prior.closeActor()
        }
        // Corrupt Stremio user before startup so owner is unknown.
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        prefs.edit().putString("stremio_user_enc", cipher.encrypt("{bad")).commit()

        val posted = java.util.concurrent.atomic.AtomicInteger(0)
        val failScrobble = java.util.concurrent.atomic.AtomicBoolean(false)
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/scrobble/stop") {
                    if (failScrobble.get()) return MockResponse().setResponseCode(503)
                    posted.incrementAndGet()
                    return MockResponse().setResponseCode(201).setBody("""{"id":778,"action":"scrobble","progress":95.0}""")
                }
                return MockResponse().setResponseCode(200).setBody("[]")
            }
        }

        val owned = newClientOn(store)
        try {
            val stop1 = TraktScrobbleRequest(
                action = TraktScrobbleAction.STOP,
                mediaType = TraktMediaType.MOVIE,
                ids = TraktMediaIds(imdb = "tt_issue16_diff"),
                progressPercent = 95.0,
                sessionId = "issue16_diff",
                occurredAtEpochMs = clock.get(),
            )
            assertTrue(owned.scrobble.scrobble(stop1) is ScrobbleExecutionResult.QueuedOffline)
            // Different user u2 replaces the session (confirmed mismatch with DB's previous owner u1 -> stamped u1 and dropped).
            store.saveStremioSession("auth_u2", StremioUser(id = "u2"))
            val flushAfterDiff = owned.account.flushOfflineQueue()
            assertEquals(0, flushAfterDiff.succeeded)
            assertEquals("must drop u1's unknown-owner intent when u2 is signed in", 1, flushAfterDiff.droppedAsStale)
            assertEquals(0, posted.get())

            // Genuinely signed-out (no Stremio session at all) STOP intent queued while Trakt is offline
            // must stay stamped with null owner and be dropped when u1 signs in.
            owned.account.signOutStremio()
            failScrobble.set(true)
            val stop2 = stop1.copy(ids = TraktMediaIds(imdb = "tt_issue16_signedout"), sessionId = "issue16_signedout")
            assertTrue(owned.scrobble.scrobble(stop2) is ScrobbleExecutionResult.QueuedOffline)
            failScrobble.set(false)
            store.saveStremioSession("auth_u1", StremioUser(id = "u1"))
            val flushAfterSignedOut = owned.account.flushOfflineQueue()
            assertEquals(0, flushAfterSignedOut.succeeded)
            assertEquals("genuinely signed-out intent must not be sent under u1", 1, flushAfterSignedOut.droppedAsStale)
            assertEquals(0, posted.get())
        } finally {
            owned.closeActor()
        }
    }

    @Test
    fun issue16_explicitSignInWithNoRoomOwnerMarkerDropsUnknownOwnerStop() = runTest {
        val prefsName = "issue16_explicit_switch_${System.nanoTime()}"
        val store = SecureCredentialsStore(context, cipher = cipher, prefsName = prefsName)
        store.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        store.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        store.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
        // No prior healthy session ran against Room, so KEY_STREMIO_DATA_OWNER is absent.
        // Corrupt Stremio user before startup so owner is unknown.
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        prefs.edit().putString("stremio_user_enc", cipher.encrypt("{corrupt")).commit()

        val posted = java.util.concurrent.atomic.AtomicInteger(0)
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/scrobble/stop") {
                    posted.incrementAndGet()
                    return MockResponse().setResponseCode(201).setBody("""{"id":779,"action":"scrobble","progress":95.0}""")
                }
                return MockResponse().setResponseCode(200).setBody("[]")
            }
        }
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/login" -> MockResponse().setBody("""{"result":{"authKey":"auth_u2","user":{"_id":"u2","email":"u2@example.invalid"}}}""")
                else -> MockResponse().setResponseCode(200).setBody("""{"result":[]}""")
            }
        }

        val owned = newClientOn(store)
        try {
            val stop = TraktScrobbleRequest(
                action = TraktScrobbleAction.STOP,
                mediaType = TraktMediaType.MOVIE,
                ids = TraktMediaIds(imdb = "tt_issue16_no_marker"),
                progressPercent = 95.0,
                sessionId = "issue16_no_marker",
                occurredAtEpochMs = clock.get(),
            )
            assertTrue(owned.scrobble.scrobble(stop) is ScrobbleExecutionResult.QueuedOffline)
            // Explicit sign-in as u2 with no Room owner marker must NOT assign the pre-login unknown-owner STOP to u2.
            assertEquals("u2", owned.account.signInStremioWithPassword("u2@example.invalid", "pw").id)
            val flush = owned.account.flushOfflineQueue()
            assertEquals("unknown-owner STOP created before explicit sign-in must not send as u2", 0, flush.succeeded)
            assertEquals("unknown-owner STOP must be dropped as stale on explicit sign-in", 1, flush.droppedAsStale)
            assertEquals(0, posted.get())
        } finally {
            owned.closeActor()
        }
    }

    @Test
    fun issue16_singlePublicWatchlistToggleDuringUnreadableCredentialsFlushesOnceStremioFirstAfterRecovery() = runTest {
        val prefsName = "issue16_wl_single_${System.nanoTime()}"
        val store = SecureCredentialsStore(context, cipher = cipher, prefsName = prefsName)
        store.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        store.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        store.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val validUserEnc = requireNotNull(prefs.getString("stremio_user_enc", null))
        prefs.edit().putString("stremio_user_enc", cipher.encrypt("{corrupt")).commit()

        val callOrder = java.util.Collections.synchronizedList(mutableListOf<String>())
        val stremioPutFails = java.util.concurrent.atomic.AtomicBoolean(false)
        val traktPosts = java.util.concurrent.atomic.AtomicInteger(0)
        val stremioPuts = java.util.concurrent.atomic.AtomicInteger(0)

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/datastoreGet" -> {
                    callOrder.add("stremio:datastoreGet")
                    MockResponse().setBody("""{"result":[]}""")
                }
                "/api/datastorePut" -> {
                    callOrder.add("stremio:datastorePut")
                    stremioPuts.incrementAndGet()
                    if (stremioPutFails.get()) {
                        MockResponse().setResponseCode(503)
                    } else {
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                }
                else -> MockResponse().setResponseCode(200).setBody("""{"result":[]}""")
            }
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/sync/watchlist" -> {
                    callOrder.add("trakt:/sync/watchlist")
                    traktPosts.incrementAndGet()
                    MockResponse().setResponseCode(201).setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                }
                else -> MockResponse().setResponseCode(200).setBody("[]")
            }
        }

        val owned = newClientOn(store)
        try {
            val movie = MetaPreview("tt_issue16_single", "movie", "Single Toggle Movie")

            // 1. Exactly ONE public toggleWatchlist during unreadable Stremio credentials defers the whole operation
            //    without mutating Room or calling Stremio/Trakt.
            assertEquals(WatchlistToggleResult.QueuedOffline, owned.watchlist.toggleWatchlist(movie, add = true))
            assertTrue("no network calls while Stremio credentials are unreadable", callOrder.isEmpty())
            assertTrue("Room watchlist must stay untouched until Stremio saves", db.watchlistDao().getAll().isEmpty())
            assertNull("Room library must stay untouched until Stremio saves", db.libraryItemDao().getById(movie.id))

            // 2. Flushing while Stremio is STILL unreadable holds the deferred toggle untouched.
            val heldFlush = owned.account.flushOfflineQueue()
            assertEquals(0, heldFlush.succeeded)
            assertEquals(0, heldFlush.droppedAsStale)
            assertEquals(1, heldFlush.failed)
            assertTrue(callOrder.isEmpty())

            // 3. Stremio recovers to the SAME account, but Stremio PUT fails (503): Stremio-first invariant
            //    MUST hold (no Trakt POST, no Room mutation, deferred row stays queued for retry).
            prefs.edit().putString("stremio_user_enc", validUserEnc).commit()
            stremioPutFails.set(true)
            val stremioOfflineFlush = owned.account.flushOfflineQueue()
            assertEquals(0, stremioOfflineFlush.succeeded)
            assertEquals(0, stremioOfflineFlush.droppedAsStale)
            assertEquals(1, stremioOfflineFlush.failed)
            assertEquals("Stremio PUT must be attempted before Trakt", 1, stremioPuts.get())
            assertEquals("Trakt MUST NOT be called when Stremio fails", 0, traktPosts.get())
            assertTrue("Room watchlist must stay untouched when Stremio fails", db.watchlistDao().getAll().isEmpty())
            assertNull("Room library must stay untouched when Stremio fails", db.libraryItemDao().getById(movie.id))

            // 4. Stremio succeeds -> flush completes the SINGLE original toggle once with NO second toggleWatchlist call!
            callOrder.clear()
            stremioPutFails.set(false)
            val recoveredFlush = owned.account.flushOfflineQueue()
            assertEquals("single deferred toggle must flush successfully once", 1, recoveredFlush.succeeded)
            assertEquals(0, recoveredFlush.failed)
            assertEquals(0, recoveredFlush.droppedAsStale)
            assertEquals(
                "Stremio GET+PUT MUST precede Trakt watchlist POST",
                listOf("stremio:datastoreGet", "stremio:datastorePut", "trakt:/sync/watchlist"),
                callOrder.toList(),
            )
            assertEquals(1, traktPosts.get())
            assertTrue(owned.watchlist.observeWatchlist().first().any { it.id == movie.id })
            assertNotNull(db.libraryItemDao().getById(movie.id))

            // 5. Subsequent flush is a no-op (intent already completed).
            val secondFlush = owned.account.flushOfflineQueue()
            assertEquals(0, secondFlush.succeeded)
            assertEquals(0, secondFlush.failed)
            assertEquals(0, secondFlush.droppedAsStale)
            assertEquals(1, traktPosts.get())
        } finally {
            owned.closeActor()
        }
    }

    @Test
    fun issue16_deferredWatchlistToggleDroppedOnExplicitAccountSwitchAndSignOut() = runTest {
        // Case A: Explicit switch to a different account (with no prior Room owner marker) must drop prior deferred toggle.
        val prefsNameA = "issue16_wl_switch_${System.nanoTime()}"
        val storeA = SecureCredentialsStore(context, cipher = cipher, prefsName = prefsNameA)
        storeA.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        storeA.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        storeA.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
        context.getSharedPreferences(prefsNameA, Context.MODE_PRIVATE)
            .edit().putString("stremio_user_enc", cipher.encrypt("{corrupt")).commit()

        val stremioPuts = java.util.concurrent.atomic.AtomicInteger(0)
        val traktPosts = java.util.concurrent.atomic.AtomicInteger(0)
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/login" -> {
                    val body = request.body.readUtf8()
                    val uid = if (body.contains("u1@")) "u1" else "u2"
                    MockResponse().setBody("""{"result":{"authKey":"auth_$uid","user":{"_id":"$uid","email":"$uid@example.invalid"}}}""")
                }
                "/api/datastorePut" -> {
                    stremioPuts.incrementAndGet()
                    MockResponse().setBody("""{"result":{"success":true}}""")
                }
                else -> MockResponse().setResponseCode(200).setBody("""{"result":[]}""")
            }
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/sync/watchlist" -> {
                    traktPosts.incrementAndGet()
                    MockResponse().setResponseCode(201).setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                }
                else -> MockResponse().setResponseCode(200).setBody("[]")
            }
        }

        val clientA = newClientOn(storeA)
        try {
            val movieA = MetaPreview("tt_issue16_switch", "movie", "Switch Movie")
            assertEquals(WatchlistToggleResult.QueuedOffline, clientA.watchlist.toggleWatchlist(movieA, add = true))
            assertEquals("u2", clientA.account.signInStremioWithPassword("u2@example.invalid", "pw").id)
            val flushA = clientA.account.flushOfflineQueue()
            assertEquals(0, flushA.succeeded)
            assertEquals("explicit account switch must drop prior deferred watchlist toggle", 1, flushA.droppedAsStale)
            assertEquals(0, stremioPuts.get())
            assertEquals(0, traktPosts.get())
            assertTrue(clientA.watchlist.observeWatchlist().first().isEmpty())
        } finally {
            clientA.closeActor()
        }

        // Case B: Explicit sign-out (even if u1 later signs back in) must never apply a pre-sign-out deferred toggle.
        val prefsNameB = "issue16_wl_signout_${System.nanoTime()}"
        val storeB = SecureCredentialsStore(context, cipher = cipher, prefsName = prefsNameB)
        storeB.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        storeB.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        storeB.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
        // Seed Room owner as u1 first.
        val seed = newClientOn(storeB)
        try {
            seed.account.flushOfflineQueue()
        } finally {
            seed.closeActor()
        }
        context.getSharedPreferences(prefsNameB, Context.MODE_PRIVATE)
            .edit().putString("stremio_user_enc", cipher.encrypt("{corrupt")).commit()

        val clientB = newClientOn(storeB)
        try {
            val movieB = MetaPreview("tt_issue16_signout", "movie", "SignOut Movie")
            assertEquals(WatchlistToggleResult.QueuedOffline, clientB.watchlist.toggleWatchlist(movieB, add = true))
            clientB.account.signOutStremio()
            // Even re-signing in as u1 after explicit sign-out must NOT apply the pre-sign-out deferred toggle.
            assertEquals("u1", clientB.account.signInStremioWithPassword("u1@example.invalid", "pw").id)
            val flushB = clientB.account.flushOfflineQueue()
            assertEquals(0, flushB.succeeded)
            assertEquals("explicit sign-out must prevent applying prior deferred watchlist toggle", 1, flushB.droppedAsStale)
            assertEquals(0, stremioPuts.get())
            assertEquals(0, traktPosts.get())
            assertTrue(clientB.watchlist.observeWatchlist().first().isEmpty())
        } finally {
            clientB.closeActor()
        }
    }

    @Test
    fun issue16_fakeFinishBeforeFirstTickCreatesResumeRowAndCrosses70PercentFrom69To71() = runTest {
        val fakeClient = FakeVelvetDataClient()

        // 1. Finishing before the first progress tick must create a resume row (parity with DefaultVelvetDataClient).
        val shortMovie = MetaPreview("tt_fake_i16_short", "movie", "Short Finish")
        val p1 = fakeClient.library.openPlaySession(shortMovie, videoId = shortMovie.id, isNewPlay = true)
        assertEquals(LibraryWriteResult.Saved, fakeClient.library.finishPlaybackSession(p1, 120_000L, 600_000L))
        val created = fakeClient.library.observeItem(shortMovie.id).first()
        assertNotNull("finish before first progress tick must create a resume row", created)
        assertEquals(120_000L, created!!.state.timeOffsetMs)
        assertTrue(fakeClient.library.observeContinueWatching().first().any { it.id == shortMovie.id })

        // 2. Progress at 69 % followed by finish at 71 % must cross 70 % and mark watched.
        val crossed = MetaPreview("tt_fake_i16_cross", "movie", "Cross 70")
        val dur = 1_000_000L
        val p2 = fakeClient.library.openPlaySession(crossed, videoId = crossed.id, isNewPlay = true)
        assertEquals(LibraryWriteResult.Saved, fakeClient.library.recordPlaybackProgress(p2, 0L, dur))
        assertEquals(LibraryWriteResult.Saved, fakeClient.library.recordPlaybackProgress(p2, 690_000L, dur))
        assertEquals(0, fakeClient.library.observeItem(crossed.id).first()!!.state.flaggedWatched)
        assertEquals(LibraryWriteResult.Saved, fakeClient.library.finishPlaybackSession(p2, 710_000L, dur))
        val finished = fakeClient.library.observeItem(crossed.id).first()!!
        assertEquals("finish at 71 % after progress at 69 % must mark watched", 1, finished.state.flaggedWatched)
        assertEquals(1, finished.state.timesWatched)
    }

    @Test
    fun issue16_deferredReplayPinsSessionAcrossInterleavedExplicitSignIn() = runTest {
        val prefsName = "issue16_r3_pin_${System.nanoTime()}"
        val store = SecureCredentialsStore(context, cipher = cipher, prefsName = prefsName)
        store.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        store.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        store.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val validUserEnc = requireNotNull(prefs.getString("stremio_user_enc", null))
        prefs.edit().putString("stremio_user_enc", cipher.encrypt("{corrupt")).commit()

        val stremioPutAuthKeys = java.util.Collections.synchronizedList(mutableListOf<String>())
        val traktPosts = java.util.concurrent.atomic.AtomicInteger(0)
        val getEntered = CountDownLatch(1)
        val releaseGet = CountDownLatch(1)
        val pauseNextGet = AtomicBoolean(false)
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/login" -> MockResponse().setBody("""{"result":{"authKey":"auth_u2","user":{"_id":"u2","email":"u2@example.invalid"}}}""")
                "/api/addonCollectionGet" -> MockResponse().setBody("""{"result":{"addons":[]}}""")
                "/api/datastoreGet" -> {
                    if (pauseNextGet.compareAndSet(true, false)) {
                        getEntered.countDown()
                        releaseGet.await(5, TimeUnit.SECONDS)
                    }
                    MockResponse().setBody("""{"result":[]}""")
                }
                "/api/datastorePut" -> {
                    stremioPutAuthKeys.add(request.body.readUtf8())
                    MockResponse().setBody("""{"result":{"success":true}}""")
                }
                else -> MockResponse().setResponseCode(200).setBody("""{"result":{}}""")
            }
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/sync/watchlist" -> {
                    traktPosts.incrementAndGet()
                    MockResponse().setResponseCode(201).setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                }
                else -> MockResponse().setResponseCode(200).setBody("[]")
            }
        }

        val owned = DefaultVelvetDataClient.createForTesting(
            database = db,
            credentialsStore = store,
            addonClient = StremioAddonClient(),
            accountClient = StremioAccountClient(apiBaseUrl = stremioServer.url("/api").toString().trimEnd('/')),
            traktClient = TraktClient(apiBaseUrl = traktServer.url("/").toString().trimEnd('/')),
            clockMs = { clock.get() },
        )
        try {
            val movie = MetaPreview("tt_r3_pin", "movie", "Pinned Session Movie")
            assertEquals(WatchlistToggleResult.QueuedOffline, owned.watchlist.toggleWatchlist(movie, add = true))

            // Recover u1, pause deferred replay inside Stremio datastoreGet, then sign in as u2 before PUT.
            prefs.edit().putString("stremio_user_enc", validUserEnc).commit()
            pauseNextGet.set(true)
            val flushJob = async(Dispatchers.IO) { owned.account.flushOfflineQueue() }
            assertTrue(getEntered.await(5, TimeUnit.SECONDS))
            assertEquals("u2", owned.account.signInStremioWithPassword("u2@example.invalid", "pw").id)
            releaseGet.countDown()
            val flush = flushJob.await()
            assertTrue("u2 credentials must NEVER be used to write u1's deferred toggle", stremioPutAuthKeys.isEmpty())
            assertEquals("Trakt must not receive u1's deferred toggle under u2", 0, traktPosts.get())
            assertEquals(0, flush.succeeded)
            assertEquals(1, flush.droppedAsStale)
        } finally {
            releaseGet.countDown()
            owned.closeActor()
        }
    }

    @Test
    fun issue16_deferredRemovalPromotedInPlacePreservesOrderBehindLaterAddForSameTraktTitle() = runTest {
        val prefsName = "issue16_r3_order_${System.nanoTime()}"
        val store = SecureCredentialsStore(context, cipher = cipher, prefsName = prefsName)
        store.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        store.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        store.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val validUserEnc = requireNotNull(prefs.getString("stremio_user_enc", null))

        val traktOffline = java.util.concurrent.atomic.AtomicBoolean(false)
        val traktCallPaths = java.util.Collections.synchronizedList(mutableListOf<String>())
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                "/api/datastorePut" -> MockResponse().setBody("""{"result":{"success":true}}""")
                else -> MockResponse().setResponseCode(200).setBody("""{"result":[]}""")
            }
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/sync/watchlist" -> {
                    if (traktOffline.get()) {
                        MockResponse().setResponseCode(503)
                    } else {
                        traktCallPaths.add("add")
                        MockResponse().setResponseCode(201).setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                    }
                }
                "/sync/watchlist/remove" -> {
                    if (traktOffline.get()) {
                        MockResponse().setResponseCode(503)
                    } else {
                        traktCallPaths.add("remove")
                        MockResponse().setResponseCode(200).setBody("""{"deleted":{"movies":1,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                    }
                }
                else -> MockResponse().setResponseCode(200).setBody("[]")
            }
        }

        val imdbMovie = MetaPreview("tt3330001", "movie", "Order Movie")
        val tmdbAlias = MetaPreview("tmdb:3330001", "movie", "Order Movie")
        val sharedIds = TraktMediaIds(imdb = "tt3330001", tmdb = 3330001)

        // 1. Seed initial bookmark under key1 (movie:tt3330001) so a later remove of key1 is real.
        val seed = newClientOn(store)
        try {
            assertEquals(WatchlistToggleResult.Synced, seed.watchlist.toggleWatchlist(imdbMovie, add = true, explicitIds = sharedIds))
            traktCallPaths.clear()
        } finally {
            seed.closeActor()
        }

        // 2. Process starts with unreadable Stremio user: viewer queues a deferred REMOVE of key1 (earlier intent).
        prefs.edit().putString("stremio_user_enc", cipher.encrypt("{corrupt")).commit()
        val owned = newClientOn(store)
        try {
            assertEquals(WatchlistToggleResult.QueuedOffline, owned.watchlist.toggleWatchlist(imdbMovie, add = false))

            // 3. Stremio recovers while Trakt is offline: viewer adds the SAME Trakt title via key2 (later intent).
            //    Older deferred remove stays blocked because Trakt is offline, while key2's add queues AFTER it!
            prefs.edit().putString("stremio_user_enc", validUserEnc).commit()
            traktOffline.set(true)
            assertEquals(WatchlistToggleResult.QueuedOffline, owned.watchlist.toggleWatchlist(tmdbAlias, add = true, explicitIds = sharedIds))

            // 4. Trakt comes back online: flush MUST send REMOVE (key1) FIRST, then ADD (key2) SECOND!
            traktOffline.set(false)
            val flush = owned.account.flushOfflineQueue()
            assertEquals(2, flush.succeeded)
            assertEquals(0, flush.failed)
            assertEquals(
                "deferred removal promoted after Stremio save must NOT reorder behind later add for same Trakt title",
                listOf("remove", "add"),
                traktCallPaths.toList(),
            )
        } finally {
            owned.closeActor()
        }
    }

    @Test
    fun issue16_olderInFlightPutDoesNotDeleteNewerOppositeDeferredToggle(): Unit = runBlocking {
        val prefsName = "issue16_r3_race_${System.nanoTime()}"
        val store = SecureCredentialsStore(context, cipher = cipher, prefsName = prefsName)
        store.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        store.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        store.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val validUserEnc = requireNotNull(prefs.getString("stremio_user_enc", null))

        val firstPutEntered = java.util.concurrent.CountDownLatch(1)
        val releaseFirstPut = java.util.concurrent.CountDownLatch(1)
        val putCount = java.util.concurrent.atomic.AtomicInteger(0)
        val traktOps = java.util.Collections.synchronizedList(mutableListOf<String>())

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                "/api/datastorePut" -> {
                    if (putCount.incrementAndGet() == 1) {
                        firstPutEntered.countDown()
                        releaseFirstPut.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    MockResponse().setBody("""{"result":{"success":true}}""")
                }
                else -> MockResponse().setResponseCode(200).setBody("""{"result":[]}""")
            }
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/sync/watchlist" -> {
                    traktOps.add("add")
                    MockResponse().setResponseCode(201).setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                }
                "/sync/watchlist/remove" -> {
                    traktOps.add("remove")
                    MockResponse().setResponseCode(200).setBody("""{"deleted":{"movies":1,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                }
                else -> MockResponse().setResponseCode(200).setBody("[]")
            }
        }

        val owned = newClientOn(store)
        try {
            val movie = MetaPreview("tt_r3_race", "movie", "Race Movie")

            // T1: older add enters Stremio datastorePut and pauses mid-flight.
            val t1 = async(Dispatchers.IO) { owned.watchlist.toggleWatchlist(movie, add = true) }
            assertTrue(firstPutEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))

            // While T1's PUT is in flight, Stremio credentials glitch unreadable and user triggers T2 (opposite remove).
            // T2 serializes on the item's write gate instead of racing T1's PUT; when credentials recover right before
            // T1 commits, T1 finishes add and T2 executes remove strictly after T1 without being deleted!
            prefs.edit().putString("stremio_user_enc", cipher.encrypt("{corrupt")).commit()
            val t2 = async(Dispatchers.IO) { owned.watchlist.toggleWatchlist(movie, add = false) }
            kotlinx.coroutines.delay(100L)
            prefs.edit().putString("stremio_user_enc", validUserEnc).commit()
            releaseFirstPut.countDown()

            assertEquals(WatchlistToggleResult.Synced, t1.await())
            val t2Result = t2.await()
            assertTrue(
                "T2 must either sync directly after T1 or queue deferred remove; got $t2Result",
                t2Result == WatchlistToggleResult.Synced || t2Result == WatchlistToggleResult.QueuedOffline,
            )

            // Flush any deferred toggle and assert T2's newer removal won on both Room and Trakt!
            owned.account.flushOfflineQueue()
            assertTrue("newer opposite toggle must win over older in-flight add", owned.watchlist.observeWatchlist().first().isEmpty())
            assertEquals("final Trakt operation must be T2's remove", listOf("add", "remove"), traktOps.toList())

            // Case B: T1 finishes Stremio PUT & enters Trakt add, then pauses in Trakt HTTP while credentials
            // glitch unreadable and T2 queues a deferred remove. T1 finishes add, T2's deferred remove survives
            // strictly after it, and recovery flush sends remove last!
            traktOps.clear()
            val t1InTrakt = java.util.concurrent.CountDownLatch(1)
            val releaseT1Trakt = java.util.concurrent.CountDownLatch(1)
            val pauseNextTraktAdd = java.util.concurrent.atomic.AtomicBoolean(true)
            val prevTrakt = traktServer.dispatcher
            traktServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path == "/sync/watchlist" && pauseNextTraktAdd.compareAndSet(true, false)) {
                        t1InTrakt.countDown()
                        releaseT1Trakt.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    return prevTrakt.dispatch(request)
                }
            }
            try {
                val movie2 = MetaPreview("tt_r3_race2", "movie", "Race Movie 2")
                val addJob = async(Dispatchers.IO) { owned.watchlist.toggleWatchlist(movie2, add = true) }
                assertTrue(t1InTrakt.await(5, java.util.concurrent.TimeUnit.SECONDS))
                prefs.edit().putString("stremio_user_enc", cipher.encrypt("{corrupt")).commit()
                assertEquals(WatchlistToggleResult.QueuedOffline, owned.watchlist.toggleWatchlist(movie2, add = false))
                releaseT1Trakt.countDown()
                addJob.await()

                prefs.edit().putString("stremio_user_enc", validUserEnc).commit()
                val flush2 = owned.account.flushOfflineQueue()
                assertTrue(flush2.succeeded >= 1)
                assertTrue("deferred remove queued after T1 PUT must clear watchlist", owned.watchlist.observeWatchlist().first().isEmpty())
                assertEquals("add must precede deferred remove", listOf("add", "remove"), traktOps.toList())
            } finally {
                releaseT1Trakt.countDown()
            }
        } finally {
            releaseFirstPut.countDown()
            owned.closeActor()
        }
    }

    @Test
    fun issue16_directRemoveAfterRecoveryCancelsPendingDeferredAddInsteadOfReturningNoOp() = runTest {
        val prefsName = "issue16_r3_cancel_${System.nanoTime()}"
        val store = SecureCredentialsStore(context, cipher = cipher, prefsName = prefsName)
        store.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        store.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        store.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val validUserEnc = requireNotNull(prefs.getString("stremio_user_enc", null))
        prefs.edit().putString("stremio_user_enc", cipher.encrypt("{corrupt")).commit()

        val stremioPuts = java.util.concurrent.atomic.AtomicInteger(0)
        val traktPosts = java.util.concurrent.atomic.AtomicInteger(0)
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                "/api/datastorePut" -> {
                    stremioPuts.incrementAndGet()
                    MockResponse().setBody("""{"result":{"success":true}}""")
                }
                else -> MockResponse().setResponseCode(200).setBody("""{"result":[]}""")
            }
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/sync/watchlist" -> {
                    traktPosts.incrementAndGet()
                    MockResponse().setResponseCode(201).setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                }
                else -> MockResponse().setResponseCode(200).setBody("[]")
            }
        }

        val owned = newClientOn(store)
        try {
            val movie = MetaPreview("tt_r3_cancel", "movie", "Cancel Deferred Add")
            // 1. Deferred add while Stremio is unreadable (Room watchlist stays empty).
            assertEquals(WatchlistToggleResult.QueuedOffline, owned.watchlist.toggleWatchlist(movie, add = true))

            // 2. Stremio recovers; before flush runs, user directly removes the movie.
            prefs.edit().putString("stremio_user_enc", validUserEnc).commit()
            assertEquals(WatchlistToggleResult.Synced, owned.watchlist.toggleWatchlist(movie, add = false))

            // 3. Subsequent flush MUST NOT resurrect the cancelled deferred add!
            val flush = owned.account.flushOfflineQueue()
            assertEquals("cancelled deferred add must not flush later", 0, flush.succeeded)
            assertEquals(0, flush.failed)
            assertEquals(0, stremioPuts.get())
            assertEquals(0, traktPosts.get())
            assertTrue(owned.watchlist.observeWatchlist().first().isEmpty())
        } finally {
            owned.closeActor()
        }
    }

    @Test
    fun issue16_concurrentFlushesAfterInPlacePromotionPreserveRetryWhenTraktFails(): Unit = runBlocking {
        val prefsName = "issue16_r4_stale_promo_${System.nanoTime()}"
        val store = SecureCredentialsStore(context, cipher = cipher, prefsName = prefsName)
        store.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        store.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        store.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val validUserEnc = requireNotNull(prefs.getString("stremio_user_enc", null))

        val scrobbleFails = java.util.concurrent.atomic.AtomicBoolean(false)
        val watchlistRemoveFails = java.util.concurrent.atomic.AtomicBoolean(false)
        val flush2EnteredScrobble = java.util.concurrent.CountDownLatch(1)
        val releaseFlush2 = java.util.concurrent.CountDownLatch(1)
        val holdFlush2Scrobble = java.util.concurrent.atomic.AtomicBoolean(false)
        val scrobbleHitsDuringRace = java.util.concurrent.atomic.AtomicInteger(0)
        val watchlistRemoveSuccesses = java.util.concurrent.atomic.AtomicInteger(0)

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                "/api/datastorePut" -> MockResponse().setBody("""{"result":{"success":true}}""")
                else -> MockResponse().setResponseCode(200).setBody("""{"result":[]}""")
            }
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/scrobble/stop" -> {
                    if (holdFlush2Scrobble.get() && scrobbleHitsDuringRace.incrementAndGet() == 2) {
                        flush2EnteredScrobble.countDown()
                        releaseFlush2.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    if (scrobbleFails.get()) {
                        MockResponse().setResponseCode(503)
                    } else {
                        MockResponse().setResponseCode(201).setBody("""{"id":901,"action":"scrobble","progress":95.0}""")
                    }
                }
                "/sync/watchlist" -> MockResponse().setResponseCode(201)
                    .setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                "/sync/watchlist/remove" -> {
                    if (watchlistRemoveFails.get()) {
                        MockResponse().setResponseCode(503)
                    } else {
                        watchlistRemoveSuccesses.incrementAndGet()
                        MockResponse().setResponseCode(200)
                            .setBody("""{"deleted":{"movies":1,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                    }
                }
                else -> MockResponse().setResponseCode(200).setBody("[]")
            }
        }

        val movie = MetaPreview("tt4440099", "movie", "Concurrent Flush Movie")
        val owned = newClientOn(store)
        try {
            // 1. Seed movie on watchlist so removal is real, then queue a failing STOP scrobble ahead of it.
            assertEquals(WatchlistToggleResult.Synced, owned.watchlist.toggleWatchlist(movie, add = true))
            scrobbleFails.set(true)
            val stop = TraktScrobbleRequest(
                action = TraktScrobbleAction.STOP,
                mediaType = TraktMediaType.MOVIE,
                ids = TraktMediaIds(imdb = "tt4440098"),
                progressPercent = 95.0,
                sessionId = "r4_concurrent_flush",
                occurredAtEpochMs = clock.get(),
            )
            assertTrue(owned.scrobble.scrobble(stop) is ScrobbleExecutionResult.QueuedOffline)

            // 2. Corrupt Stremio user and queue a deferred removal after the STOP scrobble.
            prefs.edit().putString("stremio_user_enc", cipher.encrypt("{corrupt")).commit()
            assertEquals(WatchlistToggleResult.QueuedOffline, owned.watchlist.toggleWatchlist(movie, add = false))

            // 3. Recover Stremio while Trakt watchlist remove still fails (503). Launch two flushes so BOTH
            //    snapshot the deferred removal as DEFERRED_WATCHLIST_TOGGLE before Flush 1 promotes it in place!
            prefs.edit().putString("stremio_user_enc", validUserEnc).commit()
            watchlistRemoveFails.set(true)
            holdFlush2Scrobble.set(true)

            val flush1 = async(Dispatchers.IO) { owned.account.flushOfflineQueue() }
            val flush2 = async(Dispatchers.IO) { owned.account.flushOfflineQueue() }

            // Wait until Flush 1 finishes (having promoted the deferred row in place and hit Trakt 503)
            // while Flush 2 is still paused on the earlier STOP scrobble with its stale DEFERRED snapshot.
            assertTrue("Flush 2 must have snapshotted the queue before releasing", flush2EnteredScrobble.await(5, java.util.concurrent.TimeUnit.SECONDS))
            flush1.await()
            releaseFlush2.countDown()
            flush2.await()

            // 4. Trakt recovers: Flush 3 MUST still find and send the promoted removal retry (never deleted by Flush 2)!
            holdFlush2Scrobble.set(false)
            scrobbleFails.set(false)
            watchlistRemoveFails.set(false)
            val flush3 = owned.account.flushOfflineQueue()
            assertEquals("promoted removal retry must survive concurrent stale-snapshot flush and succeed on retry", 1, watchlistRemoveSuccesses.get())
            assertTrue(flush3.succeeded >= 1)
            assertEquals(0, flush3.failed)
        } finally {
            releaseFlush2.countDown()
            owned.closeActor()
        }
    }

    @Test
    fun issue16_directRemoveAfterRemoteAddCommittedWithoutLocalRowRemovesRemoteBookmark() = runTest {
        val prefsName = "issue16_r4_remote_orphan_${System.nanoTime()}"
        val store = SecureCredentialsStore(context, cipher = cipher, prefsName = prefsName)
        store.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        store.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        store.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val validUserEnc = requireNotNull(prefs.getString("stremio_user_enc", null))

        val remote = installR15StremioRemote()
        val baseStremioDispatcher = stremioServer.dispatcher
        val corruptAfterNextPut = java.util.concurrent.atomic.AtomicBoolean(false)
        val traktRemoveCalls = java.util.concurrent.atomic.AtomicInteger(0)

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val response = baseStremioDispatcher.dispatch(request)
                // Simulate credential failure occurring right after Stremio accepts the PUT
                // and before Room commits locally!
                if (request.path == "/api/datastorePut" && corruptAfterNextPut.compareAndSet(true, false)) {
                    prefs.edit().putString("stremio_user_enc", cipher.encrypt("{corrupt")).commit()
                }
                return response
            }
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/sync/watchlist/remove" -> {
                    traktRemoveCalls.incrementAndGet()
                    MockResponse().setResponseCode(200)
                        .setBody("""{"deleted":{"movies":1,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                }
                else -> MockResponse().setResponseCode(200).setBody("[]")
            }
        }

        val movie = MetaPreview("tt4440100", "movie", "Remote Orphan Movie")
        val owned = newClientOn(store)
        try {
            // 1. Add reaches Stremio (accepted remotely!), then credential failure blocks Room commit.
            corruptAfterNextPut.set(true)
            assertEquals(WatchlistToggleResult.NotSaved("credentials_unreadable"), owned.watchlist.toggleWatchlist(movie, add = true))
            assertEquals("Stremio remote accepted the add", true, remote.bookmarkActive(movie.id))
            assertTrue("Room watchlist stayed empty due to failed commit", owned.watchlist.observeWatchlist().first().isEmpty())

            // 2. Credentials recover; user directly removes the movie -> MUST remove the remote Stremio bookmark!
            prefs.edit().putString("stremio_user_enc", validUserEnc).commit()
            assertEquals(WatchlistToggleResult.Synced, owned.watchlist.toggleWatchlist(movie, add = false))
            assertEquals(
                "direct remove must remove the active remote Stremio bookmark even when local watchlist_items is empty",
                false,
                remote.bookmarkActive(movie.id),
            )
            assertEquals("no spurious Trakt remove when key was not in local Trakt watchlist", 0, traktRemoveCalls.get())
        } finally {
            owned.closeActor()
        }
    }

    @Test
    fun issue16_promotionAfterBothFlushesClaimedBlocksLaterAddForSameTraktTitleAcrossEntryPoints(): Unit = runBlocking {
        val prefsName = "issue16_r5_claim_race_${System.nanoTime()}"
        val store = SecureCredentialsStore(context, cipher = cipher, prefsName = prefsName)
        store.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        store.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        store.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val validUserEnc = requireNotNull(prefs.getString("stremio_user_enc", null))

        val remote = installR15StremioRemote()
        val baseStremioDispatcher = stremioServer.dispatcher
        val failGetForId = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val traktRemoveFails = java.util.concurrent.atomic.AtomicBoolean(false)
        val traktAddFails = java.util.concurrent.atomic.AtomicBoolean(false)
        val traktOps = java.util.Collections.synchronizedList(mutableListOf<String>())

        val pauseNextPut = java.util.concurrent.atomic.AtomicBoolean(false)
        var putEntered = java.util.concurrent.CountDownLatch(1)
        var releasePut = java.util.concurrent.CountDownLatch(1)

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val peek = request.body.clone().readUtf8()
                val blockedId = failGetForId.get()
                if (request.path == "/api/datastoreGet" && blockedId != null && peek.contains("\"$blockedId\"")) {
                    return MockResponse().setResponseCode(503)
                }
                if (request.path == "/api/datastorePut" && pauseNextPut.compareAndSet(true, false)) {
                    putEntered.countDown()
                    releasePut.await(5, java.util.concurrent.TimeUnit.SECONDS)
                }
                return baseStremioDispatcher.dispatch(request)
            }
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/sync/watchlist" -> {
                    if (traktAddFails.get()) {
                        MockResponse().setResponseCode(503)
                    } else {
                        traktOps.add("add")
                        MockResponse().setResponseCode(201)
                            .setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                    }
                }
                "/sync/watchlist/remove" -> {
                    if (traktRemoveFails.get()) {
                        MockResponse().setResponseCode(503)
                    } else {
                        traktOps.add("remove")
                        MockResponse().setResponseCode(200)
                            .setBody("""{"deleted":{"movies":1,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                    }
                }
                else -> MockResponse().setResponseCode(200).setBody("[]")
            }
        }

        val owned = DefaultVelvetDataClient.createForTesting(
            database = db,
            credentialsStore = store,
            addonClient = StremioAddonClient(),
            accountClient = StremioAccountClient(apiBaseUrl = stremioServer.url("/api").toString().trimEnd('/')),
            traktClient = TraktClient(apiBaseUrl = traktServer.url("/").toString().trimEnd('/')),
            clockMs = { clock.get() },
        )
        try {
            // --- Part A: Two concurrent flushOfflineQueue() calls while deferred REMOVE promotes and hits 503 ---
            val imdb1 = MetaPreview("tt5550001", "movie", "Claim Race Movie 1")
            val tmdb1 = MetaPreview("tmdb:5550001", "movie", "Claim Race Movie 1")
            val ids1 = TraktMediaIds(imdb = "tt5550001", tmdb = 5550001)
            assertEquals(WatchlistToggleResult.Synced, owned.watchlist.toggleWatchlist(imdb1, add = true, explicitIds = ids1))
            traktOps.clear()

            prefs.edit().putString("stremio_user_enc", cipher.encrypt("{corrupt")).commit()
            assertEquals(WatchlistToggleResult.QueuedOffline, owned.watchlist.toggleWatchlist(imdb1, add = false))

            prefs.edit().putString("stremio_user_enc", validUserEnc).commit()
            failGetForId.set(imdb1.id)
            traktAddFails.set(true)
            assertEquals(WatchlistToggleResult.QueuedOffline, owned.watchlist.toggleWatchlist(tmdb1, add = true, explicitIds = ids1))
            failGetForId.set(null)
            traktAddFails.set(false)
            traktRemoveFails.set(true)

            pauseNextPut.set(true)
            val flush1 = async(Dispatchers.IO) { owned.account.flushOfflineQueue() }
            assertTrue(putEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val flush2 = async(Dispatchers.IO) { owned.account.flushOfflineQueue() }
            kotlinx.coroutines.delay(50)
            releasePut.countDown()
            flush1.await()
            flush2.await()

            assertTrue(
                "Flush 2 must NOT send newer ADD ahead of promoted-but-still-pending REMOVE; saw $traktOps",
                traktOps.isEmpty(),
            )

            traktRemoveFails.set(false)
            val flush3 = owned.account.flushOfflineQueue()
            assertEquals(2, flush3.succeeded)
            assertEquals(0, flush3.failed)
            assertEquals(listOf("remove", "add"), traktOps.toList())

            // --- Part B: Direct toggleWatchlist vs Flush 1 while deferred REMOVE promotes and hits 503 ---
            traktOps.clear()
            putEntered = java.util.concurrent.CountDownLatch(1)
            releasePut = java.util.concurrent.CountDownLatch(1)

            val imdb2 = MetaPreview("tt5550002", "movie", "Claim Race Movie 2")
            val tmdb2 = MetaPreview("tmdb:5550002", "movie", "Claim Race Movie 2")
            val ids2 = TraktMediaIds(imdb = "tt5550002", tmdb = 5550002)
            assertEquals(WatchlistToggleResult.Synced, owned.watchlist.toggleWatchlist(imdb2, add = true, explicitIds = ids2))
            traktOps.clear()

            prefs.edit().putString("stremio_user_enc", cipher.encrypt("{corrupt")).commit()
            assertEquals(WatchlistToggleResult.QueuedOffline, owned.watchlist.toggleWatchlist(imdb2, add = false))

            prefs.edit().putString("stremio_user_enc", validUserEnc).commit()
            traktRemoveFails.set(true)
            pauseNextPut.set(true)

            val flushJob = async(Dispatchers.IO) { owned.account.flushOfflineQueue() }
            assertTrue(putEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val directAddJob = async(Dispatchers.IO) { owned.watchlist.toggleWatchlist(tmdb2, add = true, explicitIds = ids2) }
            kotlinx.coroutines.delay(50)
            releasePut.countDown()
            flushJob.await()
            val directResult = directAddJob.await()

            assertEquals("direct add must stay QueuedOffline behind promoted-but-pending REMOVE", WatchlistToggleResult.QueuedOffline, directResult)
            assertTrue("direct add must NOT overtake promoted REMOVE; saw $traktOps", traktOps.isEmpty())

            traktRemoveFails.set(false)
            val finalFlush = owned.account.flushOfflineQueue()
            assertEquals(2, finalFlush.succeeded)
            assertEquals(listOf("remove", "add"), traktOps.toList())
        } finally {
            releasePut.countDown()
            owned.closeActor()
        }
    }

    @Test
    fun issue16_removeDeferredAddDoesNotMaskTraktFaultStremioFaultOrSignOutBeforeCancellation(): Unit = runBlocking {
        val prefsName = "issue16_r5_cancel_faults_${System.nanoTime()}"
        val store = SecureCredentialsStore(context, cipher = cipher, prefsName = prefsName)
        store.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        store.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        store.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val validStremioUserEnc = requireNotNull(prefs.getString("stremio_user_enc", null))
        val validTraktTokenEnc = requireNotNull(prefs.getString("trakt_token_enc", null))

        val remote = installR15StremioRemote()
        val baseStremioDispatcher = stremioServer.dispatcher
        val onNextDatastoreGet = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>(null)
        val traktPosts = java.util.concurrent.atomic.AtomicInteger(0)

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/api/datastoreGet") {
                    onNextDatastoreGet.getAndSet(null)?.invoke()
                }
                if (request.path == "/api/login") {
                    return MockResponse().setBody("""{"result":{"authKey":"auth_u1","user":{"_id":"u1","email":"u1@example.invalid"}}}""")
                }
                if (request.path == "/api/addonCollectionGet") {
                    return MockResponse().setBody("""{"result":{"addons":[]}}""")
                }
                return baseStremioDispatcher.dispatch(request)
            }
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/sync/watchlist" -> {
                    traktPosts.incrementAndGet()
                    MockResponse().setResponseCode(201)
                        .setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                }
                else -> MockResponse().setResponseCode(200).setBody("[]")
            }
        }

        val owned = newClientOn(store)
        try {
            // --- Subcase A: Trakt fault during Stremio GET while removing a deferred add ---
            val movieA = MetaPreview("tt5550101", "movie", "Trakt Fault Cancel")
            prefs.edit().putString("stremio_user_enc", cipher.encrypt("{corrupt")).commit()
            assertEquals(WatchlistToggleResult.QueuedOffline, owned.watchlist.toggleWatchlist(movieA, add = true))

            prefs.edit().putString("stremio_user_enc", validStremioUserEnc).commit()
            onNextDatastoreGet.set {
                prefs.edit().putString("trakt_token_enc", cipher.encrypt("{corrupt_trakt")).commit()
            }
            val removeResA = owned.watchlist.toggleWatchlist(movieA, add = false)
            assertEquals(
                "Trakt fault during Stremio GET must NOT return Synced while deferred add remains queued",
                WatchlistToggleResult.NotSaved("credentials_unreadable"),
                removeResA,
            )

            // Recover Trakt: retrying remove cancels the deferred add cleanly so flush sends nothing.
            prefs.edit().putString("trakt_token_enc", validTraktTokenEnc).commit()
            assertEquals(WatchlistToggleResult.Synced, owned.watchlist.toggleWatchlist(movieA, add = false))
            val flushA = owned.account.flushOfflineQueue()
            assertEquals(0, flushA.succeeded)
            assertEquals(0, traktPosts.get())
            assertEquals(null, remote.bookmarkActive(movieA.id))

            // --- Subcase B: Stremio fault during Stremio GET (before LocalOnlyCommit) while removing a deferred add ---
            val movieB = MetaPreview("tt5550102", "movie", "Stremio Fault Cancel")
            prefs.edit().putString("stremio_user_enc", cipher.encrypt("{corrupt")).commit()
            assertEquals(WatchlistToggleResult.QueuedOffline, owned.watchlist.toggleWatchlist(movieB, add = true))

            prefs.edit().putString("stremio_user_enc", validStremioUserEnc).commit()
            onNextDatastoreGet.set {
                prefs.edit().putString("stremio_user_enc", cipher.encrypt("{corrupt_mid_get")).commit()
            }
            val removeResB = owned.watchlist.toggleWatchlist(movieB, add = false)
            assertEquals(
                "Stremio fault before LocalOnlyCommit must NOT mask failed cancellation as Synced",
                WatchlistToggleResult.NotSaved("credentials_unreadable"),
                removeResB,
            )

            // Recover Stremio: retrying remove cancels the deferred add cleanly.
            prefs.edit().putString("stremio_user_enc", validStremioUserEnc).commit()
            assertEquals(WatchlistToggleResult.Synced, owned.watchlist.toggleWatchlist(movieB, add = false))
            val flushB = owned.account.flushOfflineQueue()
            assertEquals(0, flushB.succeeded)
            assertEquals(0, traktPosts.get())
            assertEquals(null, remote.bookmarkActive(movieB.id))

            // --- Subcase C: Sign-out during Stremio GET (before LocalOnlyCommit) while removing a deferred add ---
            val movieC = MetaPreview("tt5550103", "movie", "SignOut Cancel")
            prefs.edit().putString("stremio_user_enc", cipher.encrypt("{corrupt")).commit()
            assertEquals(WatchlistToggleResult.QueuedOffline, owned.watchlist.toggleWatchlist(movieC, add = true))

            prefs.edit().putString("stremio_user_enc", validStremioUserEnc).commit()
            onNextDatastoreGet.set {
                runBlocking { owned.account.signOutStremio() }
            }
            val removeResC = owned.watchlist.toggleWatchlist(movieC, add = false)
            assertEquals(
                "sign-out before LocalOnlyCommit must return SessionChanged, never Synced",
                WatchlistToggleResult.SessionChanged,
                removeResC,
            )

            // Even after re-signing in as u1, the pre-sign-out deferred add is dropped (never replayed!).
            assertEquals("u1", owned.account.signInStremioWithPassword("u1@example.invalid", "pw").id)
            val flushC = owned.account.flushOfflineQueue()
            assertEquals(0, flushC.succeeded)
            assertEquals(1, flushC.droppedAsStale)
            assertEquals(0, traktPosts.get())
            assertEquals(null, remote.bookmarkActive(movieC.id))
        } finally {
            owned.closeActor()
        }
    }

    @Test
    fun issue16_repeatRemoveAfterPromotedRemovalTrakt503ReturnsQueuedOfflineAndRetainsOrder() = runTest {
        val prefsName = "issue16_r6_repeat_rem_${System.nanoTime()}"
        val store = SecureCredentialsStore(context, cipher = cipher, prefsName = prefsName)
        store.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        store.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        store.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val validUserEnc = requireNotNull(prefs.getString("stremio_user_enc", null))

        installR15StremioRemote()
        val baseStremioDispatcher = stremioServer.dispatcher
        val failGetForId = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val traktRemoveFails = java.util.concurrent.atomic.AtomicBoolean(false)
        val traktAddFails = java.util.concurrent.atomic.AtomicBoolean(false)
        val traktOps = java.util.Collections.synchronizedList(mutableListOf<String>())

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val peek = request.body.clone().readUtf8()
                val blockedId = failGetForId.get()
                if (request.path == "/api/datastoreGet" && blockedId != null && peek.contains("\"$blockedId\"")) {
                    return MockResponse().setResponseCode(503)
                }
                return baseStremioDispatcher.dispatch(request)
            }
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/sync/watchlist" -> {
                    if (traktAddFails.get()) {
                        MockResponse().setResponseCode(503)
                    } else {
                        traktOps.add("add")
                        MockResponse().setResponseCode(201)
                            .setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                    }
                }
                "/sync/watchlist/remove" -> {
                    if (traktRemoveFails.get()) {
                        MockResponse().setResponseCode(503)
                    } else {
                        traktOps.add("remove")
                        MockResponse().setResponseCode(200)
                            .setBody("""{"deleted":{"movies":1,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                    }
                }
                else -> MockResponse().setResponseCode(200).setBody("[]")
            }
        }

        val owned = newClientOn(store)
        try {
            // 1. Seed key1 on watchlist, queue deferred REMOVE (id=1), then queue newer ADD for key2 (id=2).
            val imdb1 = MetaPreview("tt6660001", "movie", "Repeat Remove Order Movie")
            val tmdb1 = MetaPreview("tmdb:6660001", "movie", "Repeat Remove Order Movie")
            val ids1 = TraktMediaIds(imdb = "tt6660001", tmdb = 6660001)
            assertEquals(WatchlistToggleResult.Synced, owned.watchlist.toggleWatchlist(imdb1, add = true, explicitIds = ids1))
            traktOps.clear()

            prefs.edit().putString("stremio_user_enc", cipher.encrypt("{corrupt")).commit()
            assertEquals(WatchlistToggleResult.QueuedOffline, owned.watchlist.toggleWatchlist(imdb1, add = false))

            prefs.edit().putString("stremio_user_enc", validUserEnc).commit()
            failGetForId.set(imdb1.id)
            traktAddFails.set(true)
            assertEquals(WatchlistToggleResult.QueuedOffline, owned.watchlist.toggleWatchlist(tmdb1, add = true, explicitIds = ids1))
            failGetForId.set(null)
            traktAddFails.set(false)

            // 2. Flush promotes id=1 in-place (deleting local watchlist_items row) and hits Trakt 503.
            traktRemoveFails.set(true)
            val failedFlush = owned.account.flushOfflineQueue()
            assertEquals(0, failedFlush.succeeded)
            assertEquals(2, failedFlush.failed)
            assertTrue(traktOps.isEmpty())

            // 3. Repeating toggleWatchlist(imdb1, add = false) while Trakt 503 persists MUST return QueuedOffline
            //    (never Synced before Trakt acks!) and retain queue order ahead of key2's ADD!
            assertEquals(
                "repeat remove while promoted Trakt removal is unacknowledged must return QueuedOffline",
                WatchlistToggleResult.QueuedOffline,
                owned.watchlist.toggleWatchlist(imdb1, add = false),
            )
            assertTrue("repeat remove must not overtake or trigger newer ADD while 503 persists", traktOps.isEmpty())

            // 4. Trakt recovers: flush sends REMOVE (key1) FIRST, then ADD (key2) SECOND!
            traktRemoveFails.set(false)
            val recoveredFlush = owned.account.flushOfflineQueue()
            assertEquals(2, recoveredFlush.succeeded)
            assertEquals(0, recoveredFlush.failed)
            assertEquals(listOf("remove", "add"), traktOps.toList())

            // 5. Repeat remove AFTER Trakt recovers directly sends & acks the queued removal and returns Synced.
            traktOps.clear()
            val imdb2 = MetaPreview("tt6660002", "movie", "Repeat Remove Ack Movie")
            assertEquals(WatchlistToggleResult.Synced, owned.watchlist.toggleWatchlist(imdb2, add = true))
            traktOps.clear()
            prefs.edit().putString("stremio_user_enc", cipher.encrypt("{corrupt")).commit()
            assertEquals(WatchlistToggleResult.QueuedOffline, owned.watchlist.toggleWatchlist(imdb2, add = false))
            prefs.edit().putString("stremio_user_enc", validUserEnc).commit()
            traktRemoveFails.set(true)
            assertEquals(1, owned.account.flushOfflineQueue().failed)

            traktRemoveFails.set(false)
            assertEquals(WatchlistToggleResult.Synced, owned.watchlist.toggleWatchlist(imdb2, add = false))
            assertEquals(listOf("remove"), traktOps.toList())
            assertEquals(0, owned.account.flushOfflineQueue().succeeded)
        } finally {
            owned.closeActor()
        }
    }

    @Test
    fun issue16_repeatRemoveWaitingOnInFlightFlushHttp423ReturnsRejectedByTraktToAllCallersAndRestoresBookmark(): Unit = runBlocking {
        val prefsName = "issue16_r7_concurrent_423_${System.nanoTime()}"
        val store = SecureCredentialsStore(context, cipher = cipher, prefsName = prefsName)
        store.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        store.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        store.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val validUserEnc = requireNotNull(prefs.getString("stremio_user_enc", null))

        installR15StremioRemote()
        val baseStremioDispatcher = stremioServer.dispatcher
        val countRepeatGets = AtomicBoolean(false)
        val repeatGetsObserved = java.util.concurrent.atomic.AtomicReference<CountDownLatch?>(null)
        val traktRemoveEntered = java.util.concurrent.atomic.AtomicReference<CountDownLatch?>(null)
        val releaseTraktRemove = java.util.concurrent.atomic.AtomicReference<CountDownLatch?>(null)
        val traktRemoveStatus = AtomicInteger(200)
        val traktRemoveCalls = AtomicInteger(0)

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val response = baseStremioDispatcher.dispatch(request)
                if (request.path == "/api/datastoreGet" && countRepeatGets.get()) {
                    repeatGetsObserved.get()?.countDown()
                }
                return response
            }
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/sync/watchlist" -> MockResponse().setResponseCode(201)
                    .setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                "/sync/watchlist/remove" -> {
                    traktRemoveCalls.incrementAndGet()
                    traktRemoveEntered.get()?.countDown()
                    releaseTraktRemove.get()?.await(10, TimeUnit.SECONDS)
                    when (val status = traktRemoveStatus.get()) {
                        200 -> MockResponse().setResponseCode(200)
                            .setBody("""{"deleted":{"movies":1,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                        else -> MockResponse().setResponseCode(status).setBody("""{"error":"locked_user_account"}""")
                    }
                }
                else -> MockResponse().setResponseCode(200).setBody("[]")
            }
        }

        val owned = newClientOn(store)
        try {
            // --- Subcase A: Two concurrent repeat removes + one cancelled caller waiting on an in-flight flush that hits HTTP 423 ---
            val movie423 = MetaPreview("tt7770001", "movie", "Concurrent 423 Movie")
            assertEquals(WatchlistToggleResult.Synced, owned.watchlist.toggleWatchlist(movie423, add = true))
            assertTrue(owned.watchlist.observeWatchlist().first().any { it.id == movie423.id })

            // Queue a deferred removal while Stremio credentials are unreadable, then recover Stremio.
            prefs.edit().putString("stremio_user_enc", cipher.encrypt("{corrupt")).commit()
            assertEquals(WatchlistToggleResult.QueuedOffline, owned.watchlist.toggleWatchlist(movie423, add = false))
            prefs.edit().putString("stremio_user_enc", validUserEnc).commit()

            // Start flushOfflineQueue(); pause inside Trakt POST /sync/watchlist/remove (HTTP 423).
            val entered423 = CountDownLatch(1)
            val release423 = CountDownLatch(1)
            val gets423 = CountDownLatch(3)
            traktRemoveStatus.set(423)
            traktRemoveCalls.set(0)
            traktRemoveEntered.set(entered423)
            releaseTraktRemove.set(release423)
            repeatGetsObserved.set(gets423)

            val flushJob = async(Dispatchers.IO) { owned.account.flushOfflineQueue() }
            assertTrue("flush must enter Trakt remove", entered423.await(5, TimeUnit.SECONDS))

            // While flush holds the in-flight Trakt remove, attach three repeat removes: two stay attached, one cancels.
            countRepeatGets.set(true)
            val callerA = async(Dispatchers.IO) { owned.watchlist.toggleWatchlist(movie423, add = false) }
            val callerB = async(Dispatchers.IO) { owned.watchlist.toggleWatchlist(movie423, add = false) }
            val cancelledCaller = async(Dispatchers.IO) { owned.watchlist.toggleWatchlist(movie423, add = false) }
            assertTrue("all repeat callers must pass Stremio check", gets423.await(5, TimeUnit.SECONDS))
            kotlinx.coroutines.delay(50)
            cancelledCaller.cancel()
            cancelledCaller.join()
            kotlinx.coroutines.delay(25)

            // Release Trakt HTTP 423: flush rolls back and restores local watchlist row; BOTH attached callers must see RejectedByTrakt.
            release423.countDown()
            val flushRes = flushJob.await()
            val resA = callerA.await()
            val resB = callerB.await()
            countRepeatGets.set(false)

            assertEquals(1, traktRemoveCalls.get())
            assertEquals(0, flushRes.succeeded)
            assertEquals(0, flushRes.failed)
            assertEquals(1, flushRes.rejected)
            assertEquals(
                "attached repeat remove A must observe HTTP 423 rejection, never Synced",
                WatchlistToggleResult.RejectedByTrakt(movie423.id, "http_423"),
                resA,
            )
            assertEquals(
                "attached repeat remove B must also observe HTTP 423 rejection, never Synced",
                WatchlistToggleResult.RejectedByTrakt(movie423.id, "http_423"),
                resB,
            )
            assertTrue(
                "local watchlist bookmark must be restored after HTTP 423 rejection",
                owned.watchlist.observeWatchlist().first().any { it.id == movie423.id },
            )
            assertEquals(0, owned.account.flushOfflineQueue().let { it.succeeded + it.failed + it.rejected })

            // --- Subcase B: Concurrent repeat remove waiting on an in-flight flush that succeeds (HTTP 200) still returns Synced ---
            val movie200 = MetaPreview("tt7770002", "movie", "Concurrent 200 Movie")
            assertEquals(WatchlistToggleResult.Synced, owned.watchlist.toggleWatchlist(movie200, add = true))
            prefs.edit().putString("stremio_user_enc", cipher.encrypt("{corrupt")).commit()
            assertEquals(WatchlistToggleResult.QueuedOffline, owned.watchlist.toggleWatchlist(movie200, add = false))
            prefs.edit().putString("stremio_user_enc", validUserEnc).commit()

            val entered200 = CountDownLatch(1)
            val release200 = CountDownLatch(1)
            val gets200 = CountDownLatch(1)
            traktRemoveStatus.set(200)
            traktRemoveCalls.set(0)
            traktRemoveEntered.set(entered200)
            releaseTraktRemove.set(release200)
            repeatGetsObserved.set(gets200)

            val flush200Job = async(Dispatchers.IO) { owned.account.flushOfflineQueue() }
            assertTrue(entered200.await(5, TimeUnit.SECONDS))

            countRepeatGets.set(true)
            val caller200 = async(Dispatchers.IO) { owned.watchlist.toggleWatchlist(movie200, add = false) }
            assertTrue(gets200.await(5, TimeUnit.SECONDS))
            kotlinx.coroutines.delay(50)

            release200.countDown()
            val flush200Res = flush200Job.await()
            val res200 = caller200.await()
            countRepeatGets.set(false)

            assertEquals(1, traktRemoveCalls.get())
            assertEquals(1, flush200Res.succeeded)
            assertEquals(0, flush200Res.rejected)
            assertEquals(WatchlistToggleResult.Synced, res200)
            assertFalse(owned.watchlist.observeWatchlist().first().any { it.id == movie200.id })
        } finally {
            owned.closeActor()
        }
    }

    @Test
    fun issue16_directToggleQueuedBehindSameItemWriteReturnsSessionChangedOnAccountSwitchWithZeroWritesUnderB(): Unit = runBlocking {
        val prefsName = "issue16_r10_wait_switch_${System.nanoTime()}"
        val store = SecureCredentialsStore(context, cipher = cipher, prefsName = prefsName)
        store.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val validU1Enc = requireNotNull(prefs.getString("stremio_user_enc", null))

        val putEntered = java.util.concurrent.atomic.AtomicReference<CountDownLatch?>(null)
        val releasePut = java.util.concurrent.atomic.AtomicReference<CountDownLatch?>(null)
        val pauseNextPut = AtomicBoolean(false)
        val putAuthKeys = java.util.Collections.synchronizedList(mutableListOf<String>())

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/login" -> MockResponse().setBody(
                        """{"result":{"authKey":"auth_u2","user":{"_id":"u2","email":"u2@example.invalid"}}}""",
                    )
                    "/api/logout" -> MockResponse().setBody("""{"result":{"success":true}}""")
                    "/api/addonCollectionGet" -> MockResponse().setBody("""{"result":{"addons":[]}}""")
                    "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                    "/api/datastorePut" -> {
                        val authMatch = Regex(""""authKey"\s*:\s*"([^"]+)"""").find(body)?.groupValues?.get(1) ?: "unknown"
                        putAuthKeys.add(authMatch)
                        if (pauseNextPut.compareAndSet(true, false)) {
                            putEntered.get()?.countDown()
                            releasePut.get()?.await(10, TimeUnit.SECONDS)
                        }
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                    else -> MockResponse().setResponseCode(200).setBody("""{"result":[]}""")
                }
            }
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/sync/watchlist" -> MockResponse().setResponseCode(201)
                    .setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                "/sync/watchlist/remove" -> MockResponse().setResponseCode(200)
                    .setBody("""{"deleted":{"movies":1,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                else -> MockResponse().setResponseCode(200).setBody("[]")
            }
        }

        val owned = newClientOn(store)
        try {
            // --- Subcase A: Account A queues direct toggle behind same-item write; B signs in while waiting -> SessionChanged, zero PUTs under B ---
            val movieA = MetaPreview("tt8880001", "movie", "Queued Switch Movie")
            val enteredA = CountDownLatch(1)
            val releaseA = CountDownLatch(1)
            putEntered.set(enteredA)
            releasePut.set(releaseA)
            pauseNextPut.set(true)

            val inFlightWriteA = async(Dispatchers.IO) { owned.library.markWatched(movieA, watched = true) }
            assertTrue("in-flight write for A must pause in datastorePut", enteredA.await(5, TimeUnit.SECONDS))

            // Start direct toggle under Account A; it queues on inFlightLibraryWrites[movieA.id].
            val queuedToggleA = async(Dispatchers.IO) { owned.watchlist.toggleWatchlist(movieA, add = true) }
            kotlinx.coroutines.delay(100)

            // Switch to Account B while A's toggle is waiting on the same-item write gate.
            assertEquals("u2", owned.account.signInStremioWithPassword("u2@example.invalid", "pw").id)
            releaseA.countDown()

            inFlightWriteA.await()
            val resultA = queuedToggleA.await()
            assertEquals(
                "direct toggle started under A must return SessionChanged after switching to B while queued",
                WatchlistToggleResult.SessionChanged,
                resultA,
            )
            assertFalse(
                "Account A's queued toggle must NEVER send a Stremio PUT using Account B's authKey; puts=$putAuthKeys",
                putAuthKeys.contains("auth_u2"),
            )
            assertTrue(
                "Account B must have no watchlist bookmark from A's queued toggle",
                owned.watchlist.observeWatchlist().first().none { it.id == movieA.id },
            )

            // --- Subcase B: Preserve unreadable-credential semantics during wait (no account switch) ---
            store.saveStremioSession("auth_u1", StremioUser(id = "u1"))
            store.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
            store.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
            // Re-pin validU1Enc after re-saving u1 session.
            val freshU1Enc = requireNotNull(prefs.getString("stremio_user_enc", null))
            // Run one readable call so the client adopts u1 cleanly.
            val movieB = MetaPreview("tt8880002", "movie", "Queued Unreadable Movie")
            putAuthKeys.clear()
            val enteredB = CountDownLatch(1)
            val releaseB = CountDownLatch(1)
            putEntered.set(enteredB)
            releasePut.set(releaseB)
            pauseNextPut.set(true)

            val inFlightWriteB = async(Dispatchers.IO) { owned.library.markWatched(movieB, watched = true) }
            assertTrue(enteredB.await(5, TimeUnit.SECONDS))

            val queuedToggleB = async(Dispatchers.IO) { owned.watchlist.toggleWatchlist(movieB, add = true) }
            kotlinx.coroutines.delay(100)

            // Stremio credentials glitch unreadable during wait with NO account switch or sign-out.
            prefs.edit().putString("stremio_user_enc", cipher.encrypt("{corrupt")).commit()
            releaseB.countDown()
            inFlightWriteB.await()

            assertEquals(
                "unreadable credentials without session change must defer as QueuedOffline, not SessionChanged",
                WatchlistToggleResult.QueuedOffline,
                queuedToggleB.await(),
            )
            prefs.edit().putString("stremio_user_enc", freshU1Enc).commit()
            val flushB = owned.account.flushOfflineQueue()
            assertEquals(1, flushB.succeeded)
            assertTrue(owned.watchlist.observeWatchlist().first().any { it.id == movieB.id })

            // --- Subcase C: Signed-out toggle queued behind an in-flight write rejects switch to B, and works when still signed out ---
            owned.account.disconnectTrakt()
            val movieC = MetaPreview("tt8880003", "movie", "Queued SignedOut Switch Movie")
            putAuthKeys.clear()
            val enteredC = CountDownLatch(1)
            val releaseC = CountDownLatch(1)
            putEntered.set(enteredC)
            releasePut.set(releaseC)
            pauseNextPut.set(true)

            val inFlightWriteC = async(Dispatchers.IO) { owned.library.markWatched(movieC, watched = true) }
            assertTrue(enteredC.await(5, TimeUnit.SECONDS))

            // Sign out so the new direct toggle originates while SignedOut, then wait on the in-flight write.
            owned.account.signOutStremio()
            val queuedSignedOutToggle = async(Dispatchers.IO) { owned.watchlist.toggleWatchlist(movieC, add = true) }
            kotlinx.coroutines.delay(100)

            // Now B signs in while the signed-out toggle is waiting: must return SessionChanged with zero PUTs under B!
            assertEquals("u2", owned.account.signInStremioWithPassword("u2@example.invalid", "pw").id)
            releaseC.countDown()
            inFlightWriteC.await()
            assertEquals(
                "signed-out toggle waiting on gate must return SessionChanged when B signs in",
                WatchlistToggleResult.SessionChanged,
                queuedSignedOutToggle.await(),
            )
            assertFalse(
                "signed-out toggle must never write under B's authKey; puts=$putAuthKeys",
                putAuthKeys.contains("auth_u2"),
            )

            // And when remaining signed out, a direct toggle succeeds locally with zero remote PUTs.
            owned.account.signOutStremio()
            putAuthKeys.clear()
            val movieD = MetaPreview("tt8880004", "movie", "Still SignedOut Movie")
            assertEquals(WatchlistToggleResult.Synced, owned.watchlist.toggleWatchlist(movieD, add = true))
            assertTrue("signed-out toggle sends zero Stremio PUTs", putAuthKeys.isEmpty())
            assertTrue(validU1Enc.isNotEmpty())
        } finally {
            owned.closeActor()
        }
    }

    @Test
    fun issue16_queuedStopAndBookmarkWithHeldTraktTokenRefreshDropOnViewerSwitchWithZeroMutationPosts(): Unit = runBlocking {
        val prefsName = "issue16_r11_refresh_switch_${System.nanoTime()}"
        val store = SecureCredentialsStore(context, cipher = cipher, prefsName = prefsName)
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        store.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        store.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        val tokenExpiresInSec = 3600L
        store.saveTraktSession(
            "alice",
            TraktToken("tok_init", "ref_0", tokenExpiresInSec, clock.get() / 1000L),
        )

        val stremioEmailToAccount = mapOf(
            "u1@example.invalid" to ("auth_u1" to "u1"),
            "u2@example.invalid" to ("auth_u2" to "u2"),
        )
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/login" -> {
                        val email = Regex(""""email"\s*:\s*"([^"]+)"""").find(body)?.groupValues?.get(1) ?: "u2@example.invalid"
                        val (authKey, uid) = stremioEmailToAccount[email] ?: ("auth_u2" to "u2")
                        MockResponse().setBody(
                            """{"result":{"authKey":"$authKey","user":{"_id":"$uid","email":"$email"}}}""",
                        )
                    }
                    "/api/logout" -> MockResponse().setBody("""{"result":{"success":true}}""")
                    "/api/addonCollectionGet" -> MockResponse().setBody("""{"result":{"addons":[]}}""")
                    "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                    "/api/datastorePut" -> MockResponse().setBody("""{"result":{"success":true}}""")
                    else -> MockResponse().setResponseCode(200).setBody("""{"result":[]}""")
                }
            }
        }

        val failTraktMutations = AtomicBoolean(false)
        val pauseNextRefresh = AtomicBoolean(false)
        val refreshEntered = java.util.concurrent.atomic.AtomicReference<CountDownLatch?>(null)
        val releaseRefresh = java.util.concurrent.atomic.AtomicReference<CountDownLatch?>(null)
        val pauseNextHistory = AtomicBoolean(false)
        val historyEntered = java.util.concurrent.atomic.AtomicReference<CountDownLatch?>(null)
        val releaseHistory = java.util.concurrent.atomic.AtomicReference<CountDownLatch?>(null)
        val refreshCounter = AtomicInteger(0)
        val scrobbleIdCounter = AtomicInteger(9000)
        val mutationPostLog = java.util.Collections.synchronizedList(mutableListOf<String>())
        val historyGetCount = AtomicInteger(0)

        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: ""
                return when {
                    path == "/oauth/token" -> {
                        val n = refreshCounter.incrementAndGet()
                        if (pauseNextRefresh.compareAndSet(true, false)) {
                            refreshEntered.get()?.countDown()
                            releaseRefresh.get()?.await(10, TimeUnit.SECONDS)
                        }
                        val createdAt = clock.get() / 1000L
                        MockResponse().setResponseCode(200).setBody(
                            """{"access_token":"tok_ref_$n","refresh_token":"ref_$n","expires_in":$tokenExpiresInSec,"created_at":$createdAt}""",
                        )
                    }
                    path == "/sync/watchlist" -> {
                        mutationPostLog.add("POST /sync/watchlist")
                        if (failTraktMutations.get()) {
                            MockResponse().setResponseCode(503)
                        } else {
                            MockResponse().setResponseCode(201).setBody(
                                """{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""",
                            )
                        }
                    }
                    path == "/sync/watchlist/remove" -> {
                        mutationPostLog.add("POST /sync/watchlist/remove")
                        if (failTraktMutations.get()) {
                            MockResponse().setResponseCode(503)
                        } else {
                            MockResponse().setResponseCode(200).setBody(
                                """{"deleted":{"movies":1,"shows":0},"not_found":{"movies":[],"shows":[]}}""",
                            )
                        }
                    }
                    path == "/scrobble/stop" -> {
                        mutationPostLog.add("POST /scrobble/stop")
                        if (failTraktMutations.get()) {
                            MockResponse().setResponseCode(503)
                        } else {
                            val hid = scrobbleIdCounter.incrementAndGet()
                            MockResponse().setResponseCode(201).setBody(
                                """{"id":$hid,"action":"scrobble","progress":95.0}""",
                            )
                        }
                    }
                    path.startsWith("/sync/history") -> {
                        historyGetCount.incrementAndGet()
                        if (pauseNextHistory.compareAndSet(true, false)) {
                            historyEntered.get()?.countDown()
                            releaseHistory.get()?.await(10, TimeUnit.SECONDS)
                        }
                        MockResponse().setResponseCode(200)
                            .setHeader("X-Pagination-Page-Count", "1")
                            .setBody("[]")
                    }
                    else -> MockResponse().setResponseCode(200).setBody("[]")
                }
            }
        }

        val owned = newClientOn(store)
        try {
            // --- Subcase A: Queued bookmark add paused in /oauth/token across u1 -> u2 switch -> zero mutation POSTs, dropped, rolled back ---
            val movieBookmark = MetaPreview("tt9110001", "movie", "R11 Queued Bookmark")
            failTraktMutations.set(true)
            assertEquals(
                WatchlistToggleResult.QueuedOffline,
                owned.watchlist.toggleWatchlist(movieBookmark, add = true),
            )
            assertTrue(owned.watchlist.observeWatchlist().first().any { it.id == movieBookmark.id })
            assertEquals(1, db.offlineMutationDao().getPendingCount())

            clock.addAndGet((tokenExpiresInSec + 100L) * 1000L)
            failTraktMutations.set(false)
            mutationPostLog.clear()
            val enteredA = CountDownLatch(1)
            val releaseA = CountDownLatch(1)
            refreshEntered.set(enteredA)
            releaseRefresh.set(releaseA)
            pauseNextRefresh.set(true)

            val flushA = async(Dispatchers.IO) { owned.account.flushOfflineQueue() }
            assertTrue("bookmark flush must pause inside Trakt /oauth/token refresh", enteredA.await(5, TimeUnit.SECONDS))

            // Complete Stremio viewer switch u1 -> u2 while Trakt token refresh is suspended.
            assertEquals("u2", owned.account.signInStremioWithPassword("u2@example.invalid", "pw").id)
            releaseA.countDown()

            val resA = flushA.await()
            assertTrue(
                "queued bookmark from u1 must send ZERO Trakt mutation POSTs after u1->u2 switch during refresh; posts=$mutationPostLog",
                mutationPostLog.isEmpty(),
            )
            assertEquals(0, resA.succeeded)
            assertEquals(1, resA.droppedAsStale)
            assertEquals(0, resA.failed)
            assertEquals(0, db.offlineMutationDao().getPendingCount())
            assertTrue(
                "u1's local optimistic bookmark must be rolled back after drop",
                owned.watchlist.observeWatchlist().first().none { it.id == movieBookmark.id },
            )

            // --- Subcase A2: Queued bookmark removal paused in /oauth/token across u2 -> u1 switch -> zero POSTs, dropped, local Trakt row restored ---
            val movieRemove = MetaPreview("tt9110011", "movie", "R11 Queued Removal")
            assertEquals(WatchlistToggleResult.Synced, owned.watchlist.toggleWatchlist(movieRemove, add = true))
            assertTrue(owned.watchlist.observeWatchlist().first().any { it.id == movieRemove.id })
            failTraktMutations.set(true)
            assertEquals(WatchlistToggleResult.QueuedOffline, owned.watchlist.toggleWatchlist(movieRemove, add = false))
            assertTrue(owned.watchlist.observeWatchlist().first().none { it.id == movieRemove.id })
            assertEquals(1, db.offlineMutationDao().getPendingCount())

            clock.addAndGet((tokenExpiresInSec + 100L) * 1000L)
            failTraktMutations.set(false)
            mutationPostLog.clear()
            val enteredA2 = CountDownLatch(1)
            val releaseA2 = CountDownLatch(1)
            refreshEntered.set(enteredA2)
            releaseRefresh.set(releaseA2)
            pauseNextRefresh.set(true)

            val flushA2 = async(Dispatchers.IO) { owned.account.flushOfflineQueue() }
            assertTrue("removal flush must pause inside Trakt /oauth/token refresh", enteredA2.await(5, TimeUnit.SECONDS))

            assertEquals("u1", owned.account.signInStremioWithPassword("u1@example.invalid", "pw").id)
            releaseA2.countDown()

            val resA2 = flushA2.await()
            assertTrue(
                "queued bookmark removal from u2 must send ZERO Trakt mutation POSTs after u2->u1 switch during refresh; posts=$mutationPostLog",
                mutationPostLog.isEmpty(),
            )
            assertEquals(0, resA2.succeeded)
            assertEquals(1, resA2.droppedAsStale)
            assertEquals(0, resA2.failed)
            assertEquals(0, db.offlineMutationDao().getPendingCount())
            assertTrue(
                "Trakt still holds movieRemove, so local Trakt watchlist row must be restored after dropping u2's removal",
                owned.watchlist.observeWatchlist().first().any { it.id == movieRemove.id },
            )

            // --- Subcase B: Queued STOP scrobble paused in /oauth/token across u1 -> u2 switch -> zero mutation POSTs, dropped ---
            failTraktMutations.set(true)
            val stopB = TraktScrobbleRequest(
                action = TraktScrobbleAction.STOP,
                mediaType = TraktMediaType.MOVIE,
                ids = TraktMediaIds(imdb = "tt9110002"),
                progressPercent = 95.0,
                sessionId = "r11_stop_refresh_switch",
                occurredAtEpochMs = clock.get(),
            )
            assertTrue(owned.scrobble.scrobble(stopB) is ScrobbleExecutionResult.QueuedOffline)
            assertEquals(1, db.offlineMutationDao().getPendingCount())

            clock.addAndGet((tokenExpiresInSec + 100L) * 1000L)
            failTraktMutations.set(false)
            mutationPostLog.clear()
            historyGetCount.set(0)
            val enteredB = CountDownLatch(1)
            val releaseB = CountDownLatch(1)
            refreshEntered.set(enteredB)
            releaseRefresh.set(releaseB)
            pauseNextRefresh.set(true)

            val flushB = async(Dispatchers.IO) { owned.account.flushOfflineQueue() }
            assertTrue("STOP flush must pause inside Trakt /oauth/token refresh", enteredB.await(5, TimeUnit.SECONDS))

            // Complete Stremio viewer switch u1 -> u2 while Trakt token refresh is suspended.
            assertEquals("u2", owned.account.signInStremioWithPassword("u2@example.invalid", "pw").id)
            releaseB.countDown()

            val resB = flushB.await()
            assertTrue(
                "queued STOP from u1 must send ZERO Trakt mutation POSTs after u1->u2 switch during refresh; posts=$mutationPostLog",
                mutationPostLog.isEmpty(),
            )
            assertEquals("no history GET should run after viewer switched during refresh", 0, historyGetCount.get())
            assertEquals(0, resB.succeeded)
            assertEquals(1, resB.droppedAsStale)
            assertEquals(0, resB.failed)
            assertEquals(0, db.offlineMutationDao().getPendingCount())

            // --- Subcase C: Queued STOP scrobble paused in Step-1 history lookup across u2 -> u1 switch -> zero POSTs ---
            failTraktMutations.set(true)
            val stopC = TraktScrobbleRequest(
                action = TraktScrobbleAction.STOP,
                mediaType = TraktMediaType.MOVIE,
                ids = TraktMediaIds(imdb = "tt9110003"),
                progressPercent = 95.0,
                sessionId = "r11_stop_history_switch",
                occurredAtEpochMs = clock.get(),
            )
            assertTrue(owned.scrobble.scrobble(stopC) is ScrobbleExecutionResult.QueuedOffline)
            assertEquals(1, db.offlineMutationDao().getPendingCount())

            failTraktMutations.set(false)
            mutationPostLog.clear()
            val enteredC = CountDownLatch(1)
            val releaseC = CountDownLatch(1)
            historyEntered.set(enteredC)
            releaseHistory.set(releaseC)
            pauseNextHistory.set(true)

            val flushC = async(Dispatchers.IO) { owned.account.flushOfflineQueue() }
            assertTrue("STOP replay must pause inside Step-1 history lookup", enteredC.await(5, TimeUnit.SECONDS))

            assertEquals("u1", owned.account.signInStremioWithPassword("u1@example.invalid", "pw").id)
            releaseC.countDown()

            val resC = flushC.await()
            assertTrue(
                "queued STOP from u2 must send ZERO POSTs after u2->u1 switch during history lookup; posts=$mutationPostLog",
                mutationPostLog.isEmpty(),
            )
            assertEquals(0, resC.succeeded)
            assertEquals(1, resC.droppedAsStale)
            assertEquals(0, resC.failed)
            assertEquals(0, db.offlineMutationDao().getPendingCount())

            // --- Subcase D: Same-account Trakt token refresh + replay succeeds for both bookmark and STOP ---
            failTraktMutations.set(true)
            val movieD = MetaPreview("tt9110004", "movie", "R11 Same Account Bookmark")
            assertEquals(WatchlistToggleResult.QueuedOffline, owned.watchlist.toggleWatchlist(movieD, add = true))
            val stopD = TraktScrobbleRequest(
                action = TraktScrobbleAction.STOP,
                mediaType = TraktMediaType.MOVIE,
                ids = TraktMediaIds(imdb = "tt9110004"),
                progressPercent = 95.0,
                sessionId = "r11_same_account_stop",
                occurredAtEpochMs = clock.get(),
            )
            assertTrue(owned.scrobble.scrobble(stopD) is ScrobbleExecutionResult.QueuedOffline)
            assertEquals(2, db.offlineMutationDao().getPendingCount())

            clock.addAndGet((tokenExpiresInSec + 100L) * 1000L)
            failTraktMutations.set(false)
            mutationPostLog.clear()
            val enteredD = CountDownLatch(1)
            val releaseD = CountDownLatch(1)
            refreshEntered.set(enteredD)
            releaseRefresh.set(releaseD)
            pauseNextRefresh.set(true)

            val flushD = async(Dispatchers.IO) { owned.account.flushOfflineQueue() }
            assertTrue(enteredD.await(5, TimeUnit.SECONDS))
            releaseD.countDown()

            val resD = flushD.await()
            assertEquals(2, resD.succeeded)
            assertEquals(0, resD.droppedAsStale)
            assertEquals(0, resD.failed)
            assertEquals(listOf("POST /sync/watchlist", "POST /scrobble/stop"), mutationPostLog.toList())
            assertEquals(0, db.offlineMutationDao().getPendingCount())
            assertTrue(owned.watchlist.observeWatchlist().first().any { it.id == movieD.id })

            // --- Subcase E: Unreadable Trakt credentials during refresh keep rows queued, never drop or send ---
            failTraktMutations.set(true)
            val movieE = MetaPreview("tt9110005", "movie", "R11 Unreadable During Refresh")
            assertEquals(WatchlistToggleResult.QueuedOffline, owned.watchlist.toggleWatchlist(movieE, add = true))
            val stopE = TraktScrobbleRequest(
                action = TraktScrobbleAction.STOP,
                mediaType = TraktMediaType.MOVIE,
                ids = TraktMediaIds(imdb = "tt9110005"),
                progressPercent = 95.0,
                sessionId = "r11_unreadable_stop",
                occurredAtEpochMs = clock.get(),
            )
            assertTrue(owned.scrobble.scrobble(stopE) is ScrobbleExecutionResult.QueuedOffline)
            assertEquals(2, db.offlineMutationDao().getPendingCount())

            val validTraktTokenEnc = requireNotNull(prefs.getString("trakt_token_enc", null))
            clock.addAndGet((tokenExpiresInSec + 100L) * 1000L)
            failTraktMutations.set(false)
            mutationPostLog.clear()
            val enteredE = CountDownLatch(1)
            val releaseE = CountDownLatch(1)
            refreshEntered.set(enteredE)
            releaseRefresh.set(releaseE)
            pauseNextRefresh.set(true)

            val flushE = async(Dispatchers.IO) { owned.account.flushOfflineQueue() }
            assertTrue(enteredE.await(5, TimeUnit.SECONDS))
            prefs.edit().putString("trakt_token_enc", cipher.encrypt("{corrupt_trakt")).commit()
            releaseE.countDown()

            val resE = flushE.await()
            assertTrue(
                "unreadable Trakt credentials during refresh must send ZERO mutation POSTs; posts=$mutationPostLog",
                mutationPostLog.isEmpty(),
            )
            assertEquals(0, resE.succeeded)
            assertEquals(0, resE.droppedAsStale)
            assertEquals(2, resE.failed)
            assertEquals(2, db.offlineMutationDao().getPendingCount())

            // Restoring Trakt credentials replays both cleanly for the same viewer.
            prefs.edit().putString("trakt_token_enc", validTraktTokenEnc).commit()
            val resERecover = owned.account.flushOfflineQueue()
            assertEquals(2, resERecover.succeeded)
            assertEquals(0, resERecover.droppedAsStale)
            assertEquals(0, resERecover.failed)
            assertEquals(listOf("POST /sync/watchlist", "POST /scrobble/stop"), mutationPostLog.toList())
            assertEquals(0, db.offlineMutationDao().getPendingCount())
        } finally {
            owned.closeActor()
        }
    }

    @Test
    fun issue16_duplicateStopWaitingAcrossSwitchAndPositiveHistoryAfterSwitchDropWithZeroForeignWrites(): Unit = runBlocking {
        val prefsName = "issue16_r12_dup_and_history_${System.nanoTime()}"
        val store = SecureCredentialsStore(context, cipher = cipher, prefsName = prefsName)
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        store.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        store.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        val tokenExpiresInSec = 3600L
        store.saveTraktSession(
            "alice",
            TraktToken("tok_init", "ref_0", tokenExpiresInSec, clock.get() / 1000L),
        )

        val stremioEmailToAccount = mapOf(
            "u1@example.invalid" to ("auth_u1" to "u1"),
            "u2@example.invalid" to ("auth_u2" to "u2"),
        )
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/login" -> {
                        val email = Regex(""""email"\s*:\s*"([^"]+)"""").find(body)?.groupValues?.get(1) ?: "u2@example.invalid"
                        val (authKey, uid) = stremioEmailToAccount[email] ?: ("auth_u2" to "u2")
                        MockResponse().setBody(
                            """{"result":{"authKey":"$authKey","user":{"_id":"$uid","email":"$email"}}}""",
                        )
                    }
                    "/api/logout" -> MockResponse().setBody("""{"result":{"success":true}}""")
                    "/api/addonCollectionGet" -> MockResponse().setBody("""{"result":{"addons":[]}}""")
                    "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                    "/api/datastorePut" -> MockResponse().setBody("""{"result":{"success":true}}""")
                    else -> MockResponse().setResponseCode(200).setBody("""{"result":[]}""")
                }
            }
        }

        val failStopPost = AtomicBoolean(false)
        val pauseNextRefresh = AtomicBoolean(false)
        val refreshEntered = java.util.concurrent.atomic.AtomicReference<CountDownLatch?>(null)
        val releaseRefresh = java.util.concurrent.atomic.AtomicReference<CountDownLatch?>(null)
        val pauseNextHistory = AtomicBoolean(false)
        val historyEntered = java.util.concurrent.atomic.AtomicReference<CountDownLatch?>(null)
        val releaseHistory = java.util.concurrent.atomic.AtomicReference<CountDownLatch?>(null)
        val historyResponseBody = java.util.concurrent.atomic.AtomicReference("[]")
        val refreshCounter = AtomicInteger(0)
        val scrobbleIdCounter = AtomicInteger(9500)
        val stopPosts = AtomicInteger(0)

        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: ""
                return when {
                    path == "/oauth/token" -> {
                        val n = refreshCounter.incrementAndGet()
                        if (pauseNextRefresh.compareAndSet(true, false)) {
                            refreshEntered.get()?.countDown()
                            releaseRefresh.get()?.await(10, TimeUnit.SECONDS)
                        }
                        val createdAt = clock.get() / 1000L
                        MockResponse().setResponseCode(200).setBody(
                            """{"access_token":"tok_ref_$n","refresh_token":"ref_$n","expires_in":$tokenExpiresInSec,"created_at":$createdAt}""",
                        )
                    }
                    path == "/scrobble/stop" -> {
                        stopPosts.incrementAndGet()
                        if (failStopPost.get()) {
                            MockResponse().setResponseCode(503)
                        } else {
                            val hid = scrobbleIdCounter.incrementAndGet()
                            MockResponse().setResponseCode(201).setBody(
                                """{"id":$hid,"action":"scrobble","progress":95.0}""",
                            )
                        }
                    }
                    path.startsWith("/sync/history") -> {
                        if (pauseNextHistory.compareAndSet(true, false)) {
                            historyEntered.get()?.countDown()
                            releaseHistory.get()?.await(10, TimeUnit.SECONDS)
                        }
                        MockResponse().setResponseCode(200)
                            .setHeader("X-Pagination-Page-Count", "1")
                            .setBody(historyResponseBody.get())
                    }
                    else -> MockResponse().setResponseCode(200).setBody("[]")
                }
            }
        }

        val owned = newClientOn(store)
        try {
            // --- Subcase A: Duplicate STOP waiting on inFlightScrobbles across u1 -> u2 switch during refresh -> zero POSTs/writes ---
            clock.addAndGet((tokenExpiresInSec + 100L) * 1000L)
            stopPosts.set(0)
            val enteredA = CountDownLatch(1)
            val releaseA = CountDownLatch(1)
            refreshEntered.set(enteredA)
            releaseRefresh.set(releaseA)
            pauseNextRefresh.set(true)

            val reqA = TraktScrobbleRequest(
                action = TraktScrobbleAction.STOP,
                mediaType = TraktMediaType.MOVIE,
                ids = TraktMediaIds(imdb = "tt9120001"),
                progressPercent = 95.0,
                sessionId = "r12_dup_stop",
                occurredAtEpochMs = clock.get(),
            )
            val stopA1 = async(Dispatchers.IO) { owned.scrobble.scrobble(reqA) }
            assertTrue("first STOP must pause inside /oauth/token refresh", enteredA.await(5, TimeUnit.SECONDS))

            // Start duplicate STOP under u1 while stopA1 holds inFlightScrobbles and waits on /oauth/token.
            val stopA2 = async(Dispatchers.IO) { owned.scrobble.scrobble(reqA) }
            kotlinx.coroutines.delay(150)

            // Switch viewer u1 -> u2 while stopA1 is in refresh and stopA2 is waiting on the gate.
            assertEquals("u2", owned.account.signInStremioWithPassword("u2@example.invalid", "pw").id)
            releaseA.countDown()

            val resA1 = stopA1.await()
            val resA2 = stopA2.await()
            assertEquals(ScrobbleExecutionResult.Skipped("stremio_account_changed"), resA1)
            assertEquals(
                "duplicate STOP started under u1 must not acquire u2's identity after waiting",
                ScrobbleExecutionResult.Skipped("stremio_account_changed"),
                resA2,
            )
            assertEquals("duplicate STOP across viewer switch must send ZERO /scrobble/stop POSTs", 0, stopPosts.get())
            assertEquals(0, db.offlineMutationDao().getPendingCount())
            assertFalse(db.completedScrobbleDao().exists("trakt:alice:${reqA.idempotencyKey}"))

            // --- Subcase B: Positive matching Trakt history response after u2 -> u1 switch -> zero foreign claim/completion/POSTs ---
            failStopPost.set(true)
            val stopBTime = clock.get()
            val reqB = TraktScrobbleRequest(
                action = TraktScrobbleAction.STOP,
                mediaType = TraktMediaType.MOVIE,
                ids = TraktMediaIds(imdb = "tt9120002"),
                progressPercent = 95.0,
                sessionId = "r12_pos_history",
                occurredAtEpochMs = stopBTime,
            )
            assertTrue(owned.scrobble.scrobble(reqB) is ScrobbleExecutionResult.QueuedOffline)
            assertEquals(1, db.offlineMutationDao().getPendingCount())

            failStopPost.set(false)
            stopPosts.set(0)
            val watchedAtIsoB = java.time.Instant.ofEpochMilli(stopBTime).toString()
            historyResponseBody.set(
                """[{"id":77701,"watched_at":"$watchedAtIsoB","type":"movie","movie":{"ids":{"imdb":"tt9120002"}}}]""",
            )
            val enteredB = CountDownLatch(1)
            val releaseB = CountDownLatch(1)
            historyEntered.set(enteredB)
            releaseHistory.set(releaseB)
            pauseNextHistory.set(true)

            val flushB = async(Dispatchers.IO) { owned.account.flushOfflineQueue() }
            assertTrue("STOP replay must pause inside /sync/history lookup", enteredB.await(5, TimeUnit.SECONDS))

            assertEquals("u1", owned.account.signInStremioWithPassword("u1@example.invalid", "pw").id)
            releaseB.countDown()

            val resB = flushB.await()
            assertEquals("positive history match after viewer switch must not count as succeeded", 0, resB.succeeded)
            assertEquals("positive history match after viewer switch must drop as stale", 1, resB.droppedAsStale)
            assertEquals(0, resB.failed)
            assertEquals("zero /scrobble/stop POSTs after positive history response post-switch", 0, stopPosts.get())
            assertEquals(0, db.offlineMutationDao().getPendingCount())
            assertFalse(
                "must NOT claim Trakt history entry after viewer switched",
                db.consumedTraktHistoryDao().exists("trakt:alice:77701"),
            )
            assertFalse(
                "must NOT mark previous viewer's play complete after viewer switched",
                db.completedScrobbleDao().exists("trakt:alice:${reqB.idempotencyKey}"),
            )

            // --- Subcase C1: Same-viewer duplicate STOP during refresh succeeds once and dedups ---
            clock.addAndGet((tokenExpiresInSec + 100L) * 1000L)
            stopPosts.set(0)
            historyResponseBody.set("[]")
            val enteredC1 = CountDownLatch(1)
            val releaseC1 = CountDownLatch(1)
            refreshEntered.set(enteredC1)
            releaseRefresh.set(releaseC1)
            pauseNextRefresh.set(true)

            val reqC1 = TraktScrobbleRequest(
                action = TraktScrobbleAction.STOP,
                mediaType = TraktMediaType.MOVIE,
                ids = TraktMediaIds(imdb = "tt9120003"),
                progressPercent = 95.0,
                sessionId = "r12_same_dup",
                occurredAtEpochMs = clock.get(),
            )
            val stopC1a = async(Dispatchers.IO) { owned.scrobble.scrobble(reqC1) }
            assertTrue(enteredC1.await(5, TimeUnit.SECONDS))
            val stopC1b = async(Dispatchers.IO) { owned.scrobble.scrobble(reqC1) }
            kotlinx.coroutines.delay(150)
            releaseC1.countDown()

            assertTrue(stopC1a.await() is ScrobbleExecutionResult.Sent)
            assertEquals(ScrobbleExecutionResult.Skipped("duplicate_completion_already_recorded"), stopC1b.await())
            assertEquals(1, stopPosts.get())
            assertTrue(db.completedScrobbleDao().exists("trakt:alice:${reqC1.idempotencyKey}"))

            // --- Subcase C2: Same-viewer positive history match reconciles and completes cleanly ---
            failStopPost.set(true)
            val stopC2Time = clock.get()
            val reqC2 = TraktScrobbleRequest(
                action = TraktScrobbleAction.STOP,
                mediaType = TraktMediaType.MOVIE,
                ids = TraktMediaIds(imdb = "tt9120004"),
                progressPercent = 95.0,
                sessionId = "r12_same_history",
                occurredAtEpochMs = stopC2Time,
            )
            assertTrue(owned.scrobble.scrobble(reqC2) is ScrobbleExecutionResult.QueuedOffline)
            failStopPost.set(false)
            stopPosts.set(0)
            val watchedAtIsoC2 = java.time.Instant.ofEpochMilli(stopC2Time).toString()
            historyResponseBody.set(
                """[{"id":77702,"watched_at":"$watchedAtIsoC2","type":"movie","movie":{"ids":{"imdb":"tt9120004"}}}]""",
            )
            val flushC2 = owned.account.flushOfflineQueue()
            assertEquals(1, flushC2.succeeded)
            assertEquals(0, flushC2.droppedAsStale)
            assertEquals(0, stopPosts.get())
            assertTrue(db.consumedTraktHistoryDao().exists("trakt:alice:77702"))
            assertTrue(db.completedScrobbleDao().exists("trakt:alice:${reqC2.idempotencyKey}"))

            // --- Subcase D1: Signed-out duplicate STOP rejects sign-in during wait, succeeds when staying signed out ---
            owned.account.signOutStremio()
            clock.addAndGet((tokenExpiresInSec + 100L) * 1000L)
            stopPosts.set(0)
            historyResponseBody.set("[]")
            val enteredD1 = CountDownLatch(1)
            val releaseD1 = CountDownLatch(1)
            refreshEntered.set(enteredD1)
            releaseRefresh.set(releaseD1)
            pauseNextRefresh.set(true)

            val reqD1 = TraktScrobbleRequest(
                action = TraktScrobbleAction.STOP,
                mediaType = TraktMediaType.MOVIE,
                ids = TraktMediaIds(imdb = "tt9120005"),
                progressPercent = 95.0,
                sessionId = "r12_signedout_switch",
                occurredAtEpochMs = clock.get(),
            )
            val stopD1a = async(Dispatchers.IO) { owned.scrobble.scrobble(reqD1) }
            assertTrue(enteredD1.await(5, TimeUnit.SECONDS))
            val stopD1b = async(Dispatchers.IO) { owned.scrobble.scrobble(reqD1) }
            kotlinx.coroutines.delay(150)
            assertEquals("u2", owned.account.signInStremioWithPassword("u2@example.invalid", "pw").id)
            releaseD1.countDown()

            assertEquals(ScrobbleExecutionResult.Skipped("stremio_account_changed"), stopD1a.await())
            assertEquals(ScrobbleExecutionResult.Skipped("stremio_account_changed"), stopD1b.await())
            assertEquals(0, stopPosts.get())
            assertEquals(0, db.offlineMutationDao().getPendingCount())
            assertFalse(db.completedScrobbleDao().exists("trakt:alice:${reqD1.idempotencyKey}"))

            owned.account.signOutStremio()
            stopPosts.set(0)
            val reqD2 = TraktScrobbleRequest(
                action = TraktScrobbleAction.STOP,
                mediaType = TraktMediaType.MOVIE,
                ids = TraktMediaIds(imdb = "tt9120006"),
                progressPercent = 95.0,
                sessionId = "r12_signedout_same",
                occurredAtEpochMs = clock.get(),
            )
            assertTrue(owned.scrobble.scrobble(reqD2) is ScrobbleExecutionResult.Sent)
            assertEquals(ScrobbleExecutionResult.Skipped("duplicate_completion_already_recorded"), owned.scrobble.scrobble(reqD2))
            assertEquals(1, stopPosts.get())

            // --- Subcase D2: Unknown Stremio owner at process start stays queued and replays once same viewer is readable ---
            assertEquals("u1", owned.account.signInStremioWithPassword("u1@example.invalid", "pw").id)
        } finally {
            owned.closeActor()
        }

        // Fresh client starts with unreadable Stremio user -> unknown owner queues STOP without sending, then replays on recovery.
        val validU1EncAfterClose = requireNotNull(prefs.getString("stremio_user_enc", null))
        prefs.edit().putString("stremio_user_enc", cipher.encrypt("{corrupt")).commit()
        val coldClient = newClientOn(store)
        try {
            stopPosts.set(0)
            val reqUnknown = TraktScrobbleRequest(
                action = TraktScrobbleAction.STOP,
                mediaType = TraktMediaType.MOVIE,
                ids = TraktMediaIds(imdb = "tt9120007"),
                progressPercent = 95.0,
                sessionId = "r12_unknown_startup",
                occurredAtEpochMs = clock.get(),
            )
            assertTrue(coldClient.scrobble.scrobble(reqUnknown) is ScrobbleExecutionResult.QueuedOffline)
            assertEquals(0, stopPosts.get())
            assertEquals(1, db.offlineMutationDao().getPendingCount())

            prefs.edit().putString("stremio_user_enc", validU1EncAfterClose).commit()
            val flushRecover = coldClient.account.flushOfflineQueue()
            assertEquals(1, flushRecover.succeeded)
            assertEquals(0, flushRecover.droppedAsStale)
            assertEquals(1, stopPosts.get())
            assertTrue(db.completedScrobbleDao().exists("trakt:alice:${reqUnknown.idempotencyKey}"))
        } finally {
            coldClient.closeActor()
        }
    }

    @Test
    fun laneB_startAndPauseScrobbleSuspendedAcrossViewerSwitch_dropsWithZeroPosts() = runBlocking {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/logout" -> MockResponse().setBody("""{"result":{"success":true}}""")
                "/api/login" -> MockResponse().setBody("""{"result":{"authKey":"auth_u2","user":{"_id":"u2"}}}""")
                "/api/addonCollectionGet" -> MockResponse().setBody("""{"result":{"addons":[]}}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
        for (action in listOf(TraktScrobbleAction.START, TraktScrobbleAction.PAUSE)) {
            credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
            credsStore.saveTraktSession("alice", TraktToken("expired_$action", "ref_$action", expiresInSec = 10L, createdAtEpochSec = 1_000L))
            val refreshEntered = CountDownLatch(1)
            val releaseRefresh = CountDownLatch(1)
            val scrobblePosts = AtomicInteger(0)
            traktServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    request.path == "/oauth/token" -> {
                        refreshEntered.countDown()
                        releaseRefresh.await(5, TimeUnit.SECONDS)
                        MockResponse().setBody("""{"access_token":"fresh_$action","refresh_token":"ref2_$action","expires_in":7776000,"created_at":1760000000}""")
                    }
                    request.path?.startsWith("/scrobble/") == true -> {
                        scrobblePosts.incrementAndGet()
                        MockResponse().setBody("""{"id":9901,"action":"${action.name.lowercase()}","progress":25.0}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            val req = TraktScrobbleRequest(action, TraktMediaType.MOVIE, TraktMediaIds(imdb = "tt9910001"), progressPercent = 25.0, sessionId = "s_$action", occurredAtEpochMs = clock.get())
            val pending = async(Dispatchers.IO) { client.scrobble.scrobble(req) }
            assertTrue(refreshEntered.await(5, TimeUnit.SECONDS))
            client.account.signOutStremio()
            client.account.signInStremioWithPassword("u2@example.invalid", "pw")
            releaseRefresh.countDown()
            val res = withTimeout(5_000L) { pending.await() }
            assertEquals(ScrobbleExecutionResult.Skipped("stremio_account_changed"), res)
            assertEquals("No /scrobble/${action.name.lowercase()} POST allowed after viewer switch", 0, scrobblePosts.get())
        }
    }

    @Test
    fun laneB_unifiedIntentQueue_coalescesLatestPerAccountTitleAndOverlaysUiBeforeOnlineReplay() = runTest {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val traktOnline = AtomicBoolean(false)
        val addPosts = AtomicInteger(0)
        val removePosts = AtomicInteger(0)
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                "/api/datastorePut" -> MockResponse().setBody("""{"result":{"success":true}}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/sync/watchlist" -> if (!traktOnline.get()) MockResponse().setResponseCode(503) else {
                    addPosts.incrementAndGet()
                    MockResponse().setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                }
                "/sync/watchlist/remove" -> if (!traktOnline.get()) MockResponse().setResponseCode(503) else {
                    removePosts.incrementAndGet()
                    MockResponse().setBody("""{"deleted":{"movies":1,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        val movie = MetaPreview("tt9920001", "movie", "Intent Coalesce Film")
        assertEquals(WatchlistToggleResult.QueuedOffline, client.watchlist.toggleWatchlist(movie, add = true))
        assertEquals(WatchlistToggleResult.QueuedOffline, client.watchlist.toggleWatchlist(movie, add = false))
        assertEquals(WatchlistToggleResult.QueuedOffline, client.watchlist.toggleWatchlist(movie, add = true))

        // Only ONE latest intent row remains for (account, title, watchlist), and UI overlays it even if Room cache is cleared.
        val pending = db.offlineMutationDao().getPendingForAccount("trakt:alice")
        assertEquals(1, pending.size)
        assertEquals(OfflineMutationTypes.TRAKT_WATCHLIST_ADD, pending.single().mutationType)
        db.watchlistDao().deleteAll()
        assertTrue("UI must overlay pending ADD intent onto empty Room watchlist cache", client.watchlist.observeIsOnWatchlist("movie", movie.id).first())

        // Coming back online flushes exactly ONE ADD request and clears the queue.
        traktOnline.set(true)
        val flush = client.account.flushOfflineQueue()
        assertEquals(1, flush.succeeded)
        assertEquals(0, flush.failed)
        assertEquals(1, addPosts.get())
        assertEquals(0, removePosts.get())
        assertEquals(0, db.offlineMutationDao().getPendingCount())
    }

    // --- Review Round 1 Blocker Regression Tests (each fails on revert to 736351a) ---

    @Test
    fun review1_blocker1_removedBookmarkNeverReappearsWhenDeferredFlushWaitsForTitleLock(): Unit = runBlocking {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))
        // Warm Trakt readCache so only Stremio becomes unreadable after re-saving Stremio + failDecrypt=true.
        assertNotNull(credsStore.getTraktCredentials())
        assertNotNull(credsStore.getTraktToken())
        assertNotNull(credsStore.getTraktAccountId())
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        cipher.failDecrypt.set(true)

        val movie = MetaPreview("tt_r1_b1", "movie", "Deferred Add Cancelled By Remove")
        assertEquals(WatchlistToggleResult.QueuedOffline, client.watchlist.toggleWatchlist(movie, add = true))
        assertEquals(1, db.offlineMutationDao().getPendingCount())
        assertEquals(OfflineMutationTypes.DEFERRED_WATCHLIST_TOGGLE, db.offlineMutationDao().getAllPending().single().mutationType)

        // Restore Stremio readability; pause remove inside /api/datastoreGet while flush reads the deferred row
        // and blocks waiting on libraryMutex(movie.id).
        cipher.failDecrypt.set(false)
        val getPaused = CountDownLatch(1)
        val releaseGet = CountDownLatch(1)
        val stremioPuts = AtomicInteger(0)
        val traktPosts = AtomicInteger(0)
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/datastoreGet" -> {
                    getPaused.countDown()
                    releaseGet.await(5, TimeUnit.SECONDS)
                    MockResponse().setBody("""{"result":[]}""")
                }
                "/api/datastorePut" -> {
                    stremioPuts.incrementAndGet()
                    MockResponse().setBody("""{"result":{"success":true}}""")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                traktPosts.incrementAndGet()
                return MockResponse().setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
            }
        }

        val removeJob = async(Dispatchers.IO) { client.watchlist.toggleWatchlist(movie, add = false) }
        assertTrue(getPaused.await(5, TimeUnit.SECONDS))
        val flushJob = async(Dispatchers.IO) { client.account.flushOfflineQueue() }
        // Let flushOfflineQueue read the deferred row and block on libraryMutex(movie.id).
        Thread.sleep(80)
        releaseGet.countDown()

        assertEquals(WatchlistToggleResult.Synced, removeJob.await())
        val flushRes = flushJob.await()
        assertEquals(0, flushRes.succeeded)
        assertEquals(0, flushRes.failed)
        assertEquals(1, flushRes.alreadyHandled)
        assertEquals("Cancelled deferred add must send ZERO Stremio PUTs", 0, stremioPuts.get())
        assertEquals("Cancelled deferred add must send ZERO Trakt POSTs", 0, traktPosts.get())
        assertFalse("Removed bookmark must not reappear on watchlist", client.watchlist.observeIsOnWatchlist("movie", movie.id).first())
        assertNull("Removed bookmark must not reappear in Stremio library", client.library.observeItem(movie.id).first())
        assertEquals(0, db.offlineMutationDao().getPendingCount())
    }

    @Test
    fun review1_blocker2_cancelledSecondPlayStopWaitingOnQueueLockPreservesDurableRow(): Unit = runBlocking {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val stopAPaused = CountDownLatch(1)
        val releaseStopA = CountDownLatch(1)
        val postedImdbs = Collections.synchronizedList(mutableListOf<String>())
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/scrobble/stop" -> {
                        if (body.contains("tt_r1_b2_a")) {
                            postedImdbs.add("tt_r1_b2_a")
                            stopAPaused.countDown()
                            releaseStopA.await(5, TimeUnit.SECONDS)
                        } else if (body.contains("tt_r1_b2_b")) {
                            postedImdbs.add("tt_r1_b2_b")
                        }
                        MockResponse().setBody("""{"id":9001,"action":"scrobble","progress":95.0}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val reqA = TraktScrobbleRequest(
            mediaType = TraktMediaType.MOVIE,
            ids = TraktMediaIds(imdb = "tt_r1_b2_a"),
            progressPercent = 95.0,
            action = TraktScrobbleAction.STOP,
            sessionId = "sess_b2_a",
            occurredAtEpochMs = clock.get(),
        )
        val reqB = TraktScrobbleRequest(
            mediaType = TraktMediaType.MOVIE,
            ids = TraktMediaIds(imdb = "tt_r1_b2_b"),
            progressPercent = 96.0,
            action = TraktScrobbleAction.STOP,
            sessionId = "sess_b2_b",
            occurredAtEpochMs = clock.get() + 1_000L,
        )

        val stopA = async(Dispatchers.IO) { client.scrobble.scrobble(reqA) }
        assertTrue(stopAPaused.await(5, TimeUnit.SECONDS))

        val stopB = launch(Dispatchers.IO) { client.scrobble.scrobble(reqB) }
        // Wait briefly for stopB to persist its durable row before waiting on queueMutex (fails on revert if not persisted).
        val deadline = System.currentTimeMillis() + 500L
        while (System.currentTimeMillis() < deadline &&
            db.offlineMutationDao().findByDedupeKey("trakt:alice", OfflineMutationTypes.TRAKT_SCROBBLE, reqB.idempotencyKey) == null
        ) {
            kotlinx.coroutines.delay(10)
        }
        stopB.cancelAndJoin()
        releaseStopA.countDown()
        assertTrue(stopA.await() is ScrobbleExecutionResult.Sent)

        assertNotNull(
            "Cancelling a STOP while another request holds queueMutex must retain its durable row",
            db.offlineMutationDao().findByDedupeKey("trakt:alice", OfflineMutationTypes.TRAKT_SCROBBLE, reqB.idempotencyKey),
        )
        assertEquals(1, db.offlineMutationDao().getPendingCount())

        val flush = client.account.flushOfflineQueue()
        assertEquals(1, flush.succeeded)
        assertEquals(0, flush.failed)
        assertEquals(0, db.offlineMutationDao().getPendingCount())
        assertTrue("Queued STOP for title B must be sent on flush", postedImdbs.contains("tt_r1_b2_b"))
    }

    @Test
    fun review1_blocker3_markWatchedStartingWithUnreadableCredentialsNeverWritesToNextAccount(): Unit = runBlocking {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        val getPaused = CountDownLatch(1)
        val releaseGet = CountDownLatch(1)
        val firstGet = AtomicBoolean(true)
        val putAuthKeys = Collections.synchronizedList(mutableListOf<String>())
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/api/login" -> MockResponse().setBody("""{"result":{"authKey":"auth_u2","user":{"_id":"u2","email":"u2@example.com"}}}""")
                    "/api/addonCollectionGet" -> MockResponse().setBody("""{"result":{"addons":[]}}""")
                    "/api/datastoreGet" -> {
                        if (firstGet.compareAndSet(true, false)) {
                            getPaused.countDown()
                            releaseGet.await(5, TimeUnit.SECONDS)
                        }
                        MockResponse().setBody("""{"result":[]}""")
                    }
                    "/api/datastorePut" -> {
                        Regex(""""authKey"\s*:\s*"([^"]+)"""").find(body)?.groupValues?.get(1)?.let { putAuthKeys.add(it) }
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val movie = MetaPreview("tt_r1_b3", "movie", "Unreadable Origin Movie")
        val holder = async(Dispatchers.IO) { client.library.markWatched(movie, watched = false) }
        assertTrue(getPaused.await(5, TimeUnit.SECONDS))

        // Invalidate Stremio readCache and make credentials unreadable while holder holds libraryMutex(movie.id).
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        cipher.failDecrypt.set(true)

        val unreadableWrite = async(Dispatchers.IO) { client.library.markWatched(movie, watched = true) }
        Thread.sleep(80)
        // Restore decrypt and switch to u2 WHILE holder STILL holds libraryMutex(movie.id), then release holder.
        cipher.failDecrypt.set(false)
        client.account.signInStremioWithPassword("u2@example.com", "pass")
        releaseGet.countDown()
        holder.await()

        assertEquals(LibraryWriteResult.NotSaved("credentials_unreadable"), unreadableWrite.await())
        assertFalse("Unreadable-origin write must NEVER PUT to u2's Stremio account", putAuthKeys.contains("auth_u2"))
    }

    @Test
    fun review1_blocker4_searchAndMetaNeverDispatchFirstViewerQueryToNextViewerAddon(): Unit = runBlocking {
        val addon1Requests = AtomicInteger(0)
        val addon2Requests = AtomicInteger(0)
        val addon1Server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    addon1Requests.incrementAndGet()
                    return MockResponse().setBody("""{"metas":[]}""")
                }
            }
            start()
        }
        val addon2Server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    addon2Requests.incrementAndGet()
                    return MockResponse().setBody("""{"metas":[{"id":"tt_v2","type":"movie","name":"V2"}],"meta":{"id":"tt_v1_secret","type":"movie","name":"Leaked"}}""")
                }
            }
            start()
        }
        try {
            val addon1Url = addon1Server.url("/manifest.json").toString()
            val addon2Url = addon2Server.url("/manifest.json").toString()
            val addon1 = AddonDescriptor(
                transportUrl = addon1Url,
                manifest = AddonManifest(
                    id = "com.test.v1",
                    version = "1.0.0",
                    name = "Viewer1Addon",
                    resources = listOf(ManifestResource("catalog"), ManifestResource("meta")),
                    types = listOf("movie"),
                    catalogs = listOf(ManifestCatalog(type = "movie", id = "top", extra = listOf(ManifestCatalogExtra("search")))),
                ),
            )
            val addon2Json = """{"transportUrl":"$addon2Url","manifest":{"id":"com.test.v2","version":"1.0.0","name":"Viewer2Addon","resources":["catalog","meta"],"types":["movie"],"catalogs":[{"type":"movie","id":"top","extra":[{"name":"search"}]}]}}"""

            stremioServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/api/login" -> MockResponse().setBody("""{"result":{"authKey":"auth_u2","user":{"_id":"u2","email":"u2@example.com"}}}""")
                    "/api/addonCollectionGet" -> MockResponse().setBody("""{"result":{"addons":[$addon2Json]}}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }

            // Seed u1 with addon1, complete startup validation once, then test BOTH search() and getMeta()
            // across a live off-actor u1 -> u2 switch mid-read.
            credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
            client.account.getRemoteServerConfig()
            for (op in listOf("search", "meta")) {
                credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
                db.installedAddonDao().replaceAll(
                    listOf(
                        InstalledAddonEntity(
                            transportUrl = addon1Url,
                            addonId = addon1.manifest.id,
                            orderIndex = 0,
                            descriptorJson = json.encodeToString(AddonDescriptor.serializer(), addon1),
                            updatedAtMs = clock.get(),
                        ),
                    ),
                )
                db.metaCacheDao().deleteAll()
                addon2Requests.set(0)

                val readerPaused = CountDownLatch(1)
                val releaseReader = CountDownLatch(1)
                val armed = AtomicBoolean(true)
                cipher.onDecrypt = { plain ->
                    if (plain == "auth_u1" && armed.compareAndSet(true, false)) {
                        readerPaused.countDown()
                        releaseReader.await(5, TimeUnit.SECONDS)
                    }
                }

                val job = async(Dispatchers.IO) {
                    if (op == "search") client.search.search("viewer1_secret_query").items.isEmpty()
                    else client.meta.getMeta("movie", "tt_v1_secret") == null
                }
                assertTrue("Expected reader to hit decrypt for $op", readerPaused.await(5, TimeUnit.SECONDS))
                cipher.onDecrypt = null
                // Switch to u2 (whose installed_addons only contains addon2) while viewer 1's reader is paused.
                client.account.signInStremioWithPassword("u2@example.com", "pass")
                releaseReader.countDown()

                assertTrue("Stale $op must return empty/null", job.await())
                assertEquals("Viewer 1's $op must NEVER dispatch to viewer 2's addon", 0, addon2Requests.get())
            }
        } finally {
            cipher.onDecrypt = null
            addon1Server.shutdown()
            addon2Server.shutdown()
        }
    }

    @Test
    fun review1_blocker5_signedOutReadDuringSignOutNeverReturnsPriorViewerCacheOrRepopulatesClearedCache(): Unit = runBlocking {
        val diskPrefs = DiskBackedTestPrefs()
        val localCipher = IntegrationTestCipher()
        val localStore = SecureCredentialsStore(
            context = context,
            cipher = localCipher,
            prefsName = "blocker5_prefs_${System.nanoTime()}",
            openPreferences = { _, _ -> diskPrefs },
        )
        val localDb = VelvetDataDatabase.createInMemory(context)
        val u1AddonRequests = AtomicInteger(0)
        val u1AddonServer = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    u1AddonRequests.incrementAndGet()
                    return MockResponse().setBody("""{"meta":{"id":"tt_v1_miss","type":"movie","name":"Repopulated"}}""")
                }
            }
            start()
        }
        val localClient = DefaultVelvetDataClient.createForTesting(
            database = localDb,
            credentialsStore = localStore,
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
        try {
            stremioServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/api/logout" -> MockResponse().setBody("""{"result":{"success":true}}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
            localStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
            val addon1Url = u1AddonServer.url("/manifest.json").toString()
            val addon1 = AddonDescriptor(
                transportUrl = addon1Url,
                manifest = AddonManifest(
                    id = "com.test.u1",
                    version = "1.0.0",
                    name = "U1Addon",
                    resources = listOf(ManifestResource("meta")),
                    types = listOf("movie"),
                ),
            )
            localDb.installedAddonDao().replaceAll(
                listOf(
                    InstalledAddonEntity(
                        transportUrl = addon1Url,
                        addonId = addon1.manifest.id,
                        orderIndex = 0,
                        descriptorJson = json.encodeToString(AddonDescriptor.serializer(), addon1),
                        updatedAtMs = clock.get(),
                    ),
                ),
            )
            localDb.metaCacheDao().upsert(
                MetaCacheEntity(
                    cacheKey = "movie|tt_v1_cached",
                    type = "movie",
                    id = "tt_v1_cached",
                    metaJson = json.encodeToString(MetaItem.serializer(), MetaItem("tt_v1_cached", "movie", "Prior Viewer Secret")),
                    fetchedAtMs = clock.get(),
                ),
            )
            // Complete startup validation as u1 first.
            assertEquals("Prior Viewer Secret", localClient.meta.getMeta("movie", "tt_v1_cached")?.name)

            // Pause signOutStremio() right after prefs memory is cleared (credsStore reads SignedOut)
            // and BEFORE clearStremioLocalDataInActor() wipes Room tables.
            val signOutClearedPrefs = CountDownLatch(1)
            val releaseSignOut = CountDownLatch(1)
            val armed = AtomicBoolean(true)
            diskPrefs.onAfterMemoryCommit = { removed ->
                if (removed.isNotEmpty() && armed.compareAndSet(true, false)) {
                    signOutClearedPrefs.countDown()
                    releaseSignOut.await(5, TimeUnit.SECONDS)
                }
            }

            val signOutJob = async(Dispatchers.IO) { localClient.account.signOutStremio() }
            assertTrue(signOutClearedPrefs.await(5, TimeUnit.SECONDS))

            // Concurrent signed-out readers hit both a cached title and a cache-miss title during the sign-out window.
            val cachedRead = async(Dispatchers.IO) { localClient.meta.getMeta("movie", "tt_v1_cached") }
            val missRead = async(Dispatchers.IO) { localClient.meta.getMeta("movie", "tt_v1_miss") }
            Thread.sleep(80)
            releaseSignOut.countDown()

            signOutJob.await()
            assertNull("Signed-out read during signOut must never return prior viewer's cached metadata", cachedRead.await())
            assertNull("Signed-out miss during signOut must never fetch prior viewer's addon", missRead.await())
            assertEquals("Signed-out miss during signOut must dispatch ZERO requests to prior viewer's addon", 0, u1AddonRequests.get())
            assertNull("Cleared meta cache must never be repopulated under signed-out generation", localDb.metaCacheDao().get("movie|tt_v1_miss"))
            assertNull("Cleared meta cache must stay empty", localDb.metaCacheDao().get("movie|tt_v1_cached"))
        } finally {
            diskPrefs.onAfterMemoryCommit = null
            localClient.closeActor()
            localDb.close()
            u1AddonServer.shutdown()
        }
    }

    @Test
    fun review1_blocker6_repeatRemoveDuringStremioPutWhileTrakt423RestoresBookmarkReturnsRejected(): Unit = runBlocking {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val movie = MetaPreview("tt_r1_b6", "movie", "Repeat Remove 423 Film")
        val traktRemovePaused = CountDownLatch(1)
        val releaseTraktRemove = CountDownLatch(1)
        val repeatPutPaused = CountDownLatch(1)
        val releaseRepeatPut = CountDownLatch(1)
        val putCalls = AtomicInteger(0)

        val remoteActiveJson = """{"_id":"${movie.id}","name":"${movie.name}","type":"movie","removed":false,"temp":false,"_ctime":"2026-01-01T00:00:00.000Z","_mtime":"2026-01-01T00:00:00.000Z","state":{"timeOffset":0,"duration":0,"timesWatched":0,"flaggedWatched":0}}"""
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/datastoreGet" -> MockResponse().setBody(if (putCalls.get() == 0) """{"result":[]}""" else """{"result":[$remoteActiveJson]}""")
                "/api/datastorePut" -> {
                    // Put #1 = initial add, Put #2 = caller 1 remove, Put #3 = caller 2 repeat remove!
                    if (putCalls.incrementAndGet() == 3) {
                        repeatPutPaused.countDown()
                        releaseRepeatPut.await(5, TimeUnit.SECONDS)
                    }
                    MockResponse().setBody("""{"result":{"success":true}}""")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/sync/watchlist" -> MockResponse().setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                "/sync/watchlist/remove" -> {
                    traktRemovePaused.countDown()
                    releaseTraktRemove.await(5, TimeUnit.SECONDS)
                    MockResponse().setResponseCode(423)
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        // Seed item on watchlist + library.
        assertEquals(WatchlistToggleResult.Synced, client.watchlist.toggleWatchlist(movie, add = true))
        assertTrue(client.watchlist.observeIsOnWatchlist("movie", movie.id).first())

        // Caller 1 removes: updates Stremio + local Room, enqueues TRAKT_WATCHLIST_REMOVE, pauses in Trakt POST.
        val caller1 = async(Dispatchers.IO) { client.watchlist.toggleWatchlist(movie, add = false) }
        assertTrue(traktRemovePaused.await(5, TimeUnit.SECONDS))

        // Caller 2 starts repeat remove: local bookmark is absent, pauses in Stremio PUT (#3).
        val caller2 = async(Dispatchers.IO) { client.watchlist.toggleWatchlist(movie, add = false) }
        assertTrue(repeatPutPaused.await(5, TimeUnit.SECONDS))

        // While caller 2 is in Stremio PUT, release caller 1's Trakt remove with HTTP 423 -> restores bookmark & deletes row.
        releaseTraktRemove.countDown()
        assertEquals(WatchlistToggleResult.RejectedByTrakt(movie.id, "http_423"), caller1.await())
        assertEquals(0, db.offlineMutationDao().getPendingCount())
        assertTrue("HTTP 423 must restore bookmark", client.watchlist.observeIsOnWatchlist("movie", movie.id).first())

        // Now release caller 2's Stremio PUT: caller 2 MUST report RejectedByTrakt("http_423"), NEVER Synced!
        releaseRepeatPut.countDown()
        assertEquals(
            "Repeat remove must report RejectedByTrakt when pending remove received HTTP 423 during Stremio PUT",
            WatchlistToggleResult.RejectedByTrakt(movie.id, "http_423"),
            caller2.await(),
        )
        assertTrue("Bookmark must remain restored", client.watchlist.observeIsOnWatchlist("movie", movie.id).first())
    }

    @Test
    fun review2_blocker_overlappingWatchlistAddsWith503NeverReportSyncedWhileRetryPending(): Unit = runBlocking {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val movie = MetaPreview("tt_r2_b1", "movie", "Overlapping 503 Add")
        val firstTraktPaused = CountDownLatch(1)
        val releaseFirstTrakt = CountDownLatch(1)
        val traktOnline = AtomicBoolean(false)
        val traktCalls = AtomicInteger(0)

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                "/api/datastorePut" -> MockResponse().setBody("""{"result":{"success":true}}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/sync/watchlist" -> {
                    val call = traktCalls.incrementAndGet()
                    if (call == 1) {
                        firstTraktPaused.countDown()
                        releaseFirstTrakt.await(5, TimeUnit.SECONDS)
                    }
                    if (!traktOnline.get()) {
                        MockResponse().setResponseCode(503)
                    } else {
                        MockResponse().setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                    }
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        // Caller 1 commits row 1 and pauses inside Trakt POST /sync/watchlist (holding queueMutex).
        val caller1 = async(Dispatchers.IO) { client.watchlist.toggleWatchlist(movie, add = true) }
        assertTrue(firstTraktPaused.await(5, TimeUnit.SECONDS))
        val key = WatchlistKey.of("movie", movie.id).storageKey
        val firstRowId = db.offlineMutationDao().findByDedupeKey("trakt:alice", OfflineMutationTypes.TRAKT_WATCHLIST_ADD, key)!!.id

        // Caller 2 overlaps on the same title: replaces row 1 with row 2 in offline_mutations, then waits on queueMutex.
        val caller2 = async(Dispatchers.IO) { client.watchlist.toggleWatchlist(movie, add = true) }
        withTimeout(5_000L) {
            while (db.offlineMutationDao().findById(firstRowId) != null) {
                kotlinx.coroutines.delay(5)
            }
        }
        Thread.sleep(50)

        // Release caller 1: BOTH caller 1 and caller 2 receive HTTP 503. Neither may report Synced!
        releaseFirstTrakt.countDown()
        val r1 = caller1.await()
        val r2 = caller2.await()
        assertEquals("Caller 1 whose row was superseded while 503 failed must NOT report Synced", WatchlistToggleResult.QueuedOffline, r1)
        assertEquals("Caller 2 receiving 503 must report QueuedOffline", WatchlistToggleResult.QueuedOffline, r2)
        assertEquals(1, db.offlineMutationDao().getPendingCount())

        // Once Trakt recovers, flushOfflineQueue confirms the single pending intent and clears the queue.
        traktOnline.set(true)
        val flush = client.account.flushOfflineQueue()
        assertEquals(1, flush.succeeded)
        assertEquals(0, flush.failed)
        assertEquals(0, db.offlineMutationDao().getPendingCount())
    }

    @Test
    fun review3_blocker_overlappingWatchlistAddsWithPermanent4xxNeverReportSynced(): Unit = runBlocking {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                "/api/datastorePut" -> MockResponse().setBody("""{"result":{"success":true}}""")
                else -> MockResponse().setResponseCode(404)
            }
        }

        for (status in listOf(423, 404, 409, 422)) {
            val movie = MetaPreview("tt_r3_perm_$status", "movie", "Permanent $status Add")
            val blockerId = "tt_r3_blk_$status"
            val blockerPaused = CountDownLatch(1)
            val releaseBlocker = CountDownLatch(1)
            val movieRequests = AtomicInteger(0)

            traktServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = request.body.readUtf8()
                    return when (request.path) {
                        "/sync/watchlist" -> when {
                            body.contains(blockerId) -> {
                                blockerPaused.countDown()
                                releaseBlocker.await(5, TimeUnit.SECONDS)
                                MockResponse().setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                            }
                            body.contains(movie.id) -> {
                                movieRequests.incrementAndGet()
                                MockResponse().setResponseCode(status)
                            }
                            else -> MockResponse().setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }

            // Blocker holds queueMutex; competingFlush is FIFO #1, caller1 is FIFO #2 (row 1), caller2 is FIFO #3 (replaces row 1 with row 2).
            val blockerJob = async(Dispatchers.IO) { client.watchlist.toggleWatchlist(MetaPreview(blockerId, "movie", "Blocker"), add = true) }
            assertTrue(blockerPaused.await(5, TimeUnit.SECONDS))

            val competingFlush = async(Dispatchers.IO) { client.account.flushOfflineQueue() }
            Thread.sleep(40)

            val key = WatchlistKey.of("movie", movie.id).storageKey
            val caller1 = async(Dispatchers.IO) { client.watchlist.toggleWatchlist(movie, add = true) }
            val row1Id = withTimeout(5_000L) {
                while (true) {
                    db.offlineMutationDao().findByDedupeKey("trakt:alice", OfflineMutationTypes.TRAKT_WATCHLIST_ADD, key)?.let { return@withTimeout it.id }
                    kotlinx.coroutines.delay(5)
                }
                @Suppress("UNREACHABLE_CODE")
                0L
            }
            Thread.sleep(40)

            val caller2 = async(Dispatchers.IO) { client.watchlist.toggleWatchlist(movie, add = true) }
            withTimeout(5_000L) {
                while (db.offlineMutationDao().findById(row1Id) != null) {
                    kotlinx.coroutines.delay(5)
                }
            }
            Thread.sleep(40)

            // Release blocker: competingFlush sends the ONLY Trakt request (row 2) -> HTTP status -> drops row & removes bookmark.
            releaseBlocker.countDown()
            assertEquals(WatchlistToggleResult.Synced, blockerJob.await())
            val flushRes = competingFlush.await()
            assertEquals("Expected 1 rejected row for HTTP $status", 1, flushRes.rejected)
            assertEquals("Trakt must receive exactly 1 request for ${movie.id}", 1, movieRequests.get())

            val expected = WatchlistToggleResult.RejectedByTrakt(movie.id, "http_$status")
            assertEquals("Superseded caller 1 must report $expected (NEVER Synced) on HTTP $status", expected, caller1.await())
            assertEquals("Caller 2 must report $expected on HTTP $status", expected, caller2.await())
            assertFalse("Bookmark must be absent after HTTP $status", client.watchlist.observeIsOnWatchlist("movie", movie.id).first())
            assertEquals(0, db.offlineMutationDao().getPendingCount())
        }
    }

    @Test
    fun review3_disconnectDuringStop409AndSyncLastActivitiesNeverSendsFollowUpWithOldToken(): Unit = runBlocking {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        // Subcase A: Disconnect while POST /scrobble/stop awaits HTTP 409 with watched_at -> ZERO /sync/history GETs.
        val stopPaused = CountDownLatch(1)
        val releaseStop = CountDownLatch(1)
        val historyGets = AtomicInteger(0)
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/scrobble/stop" -> {
                    stopPaused.countDown()
                    releaseStop.await(5, TimeUnit.SECONDS)
                    MockResponse().setResponseCode(409).setBody("""{"watched_at":"2026-10-10T10:00:00.000Z","expires_at":"2026-10-11T10:00:00.000Z"}""")
                }
                request.path?.startsWith("/sync/history") == true -> {
                    historyGets.incrementAndGet()
                    MockResponse().setBody("[]")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        val stopReq = TraktScrobbleRequest(
            action = TraktScrobbleAction.STOP,
            mediaType = TraktMediaType.MOVIE,
            ids = TraktMediaIds(imdb = "tt_r3_409_disc"),
            progressPercent = 95.0,
            sessionId = "sess_r3_409_disc",
            occurredAtEpochMs = clock.get(),
        )
        val stopJob = async(Dispatchers.IO) { client.scrobble.scrobble(stopReq) }
        assertTrue(stopPaused.await(5, TimeUnit.SECONDS))
        client.account.disconnectTrakt()
        releaseStop.countDown()
        val stopRes = stopJob.await()
        assertEquals("Disconnect during 409 STOP must prevent follow-up /sync/history GET with old token", 0, historyGets.get())
        assertEquals(ScrobbleExecutionResult.Skipped("account_scope_mismatch"), stopRes)

        // Subcase B: Disconnect while GET /sync/last_activities is in flight -> ZERO follow-up watchlist/lists GETs.
        credsStore.saveTraktSession("alice", TraktToken("tok_b", "ref_b", 7_776_000L, clock.get() / 1000L))
        val activitiesPaused = CountDownLatch(1)
        val releaseActivities = CountDownLatch(1)
        val followUpGets = AtomicInteger(0)
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/sync/last_activities" -> {
                    activitiesPaused.countDown()
                    releaseActivities.await(5, TimeUnit.SECONDS)
                    MockResponse().setBody("""{"movies":{"watchlisted_at":"2026-10-10T10:00:00.000Z"}}""")
                }
                request.path?.startsWith("/sync/watchlist") == true || request.path?.startsWith("/users/me/lists") == true -> {
                    followUpGets.incrementAndGet()
                    MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        val syncJob = async(Dispatchers.IO) { client.watchlist.syncWatchlistAndLists(forceRefresh = true) }
        assertTrue(activitiesPaused.await(5, TimeUnit.SECONDS))
        client.account.disconnectTrakt()
        releaseActivities.countDown()
        assertEquals(WatchlistSyncOutcome(0, 0), syncJob.await())
        assertEquals("Disconnect during /sync/last_activities must prevent follow-up watchlist/lists GETs with old token", 0, followUpGets.get())

        // Subcase C: Disconnect while GET /sync/watchlist is in flight -> ZERO follow-up /users/me/lists GETs.
        credsStore.saveTraktSession("alice", TraktToken("tok_c", "ref_c", 7_776_000L, clock.get() / 1000L))
        val watchlistPaused = CountDownLatch(1)
        val releaseWatchlist = CountDownLatch(1)
        val listsGets = AtomicInteger(0)
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/sync/last_activities" -> MockResponse().setBody("""{}""")
                request.path?.startsWith("/sync/watchlist") == true -> {
                    watchlistPaused.countDown()
                    releaseWatchlist.await(5, TimeUnit.SECONDS)
                    MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                }
                request.path?.startsWith("/users/me/lists") == true -> {
                    listsGets.incrementAndGet()
                    MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        val syncJob2 = async(Dispatchers.IO) { client.watchlist.syncWatchlistAndLists(forceRefresh = true) }
        assertTrue(watchlistPaused.await(5, TimeUnit.SECONDS))
        client.account.disconnectTrakt()
        releaseWatchlist.countDown()
        assertEquals(WatchlistSyncOutcome(0, 0), syncJob2.await())
        assertEquals("Disconnect during /sync/watchlist must prevent follow-up /users/me/lists GETs with old token", 0, listsGets.get())
    }

    @Test
    fun review4_disconnectDuringPaginatedTraktPageOneNeverSendsPageTwoWithClearedToken(): Unit = runBlocking {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_page_1", "ref_p", 7_776_000L, clock.get() / 1000L))

        val page1Paused = CountDownLatch(1)
        val releasePage1 = CountDownLatch(1)
        val page2Requests = AtomicInteger(0)
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/sync/last_activities" -> MockResponse().setBody("""{"movies":{"watchlisted_at":"2026-10-10T10:00:00.000Z"}}""")
                request.path?.startsWith("/sync/watchlist") == true && request.path?.contains("page=1") == true -> {
                    page1Paused.countDown()
                    releasePage1.await(5, TimeUnit.SECONDS)
                    MockResponse()
                        .setHeader("X-Pagination-Page-Count", "2")
                        .setBody("""[{"type":"movie","listed_at":"2026-10-10T10:00:00.000Z","movie":{"title":"Page One","year":2025,"ids":{"imdb":"tt9940001"}}}]""")
                }
                request.path?.startsWith("/sync/watchlist") == true && request.path?.contains("page=2") == true -> {
                    page2Requests.incrementAndGet()
                    MockResponse().setHeader("X-Pagination-Page-Count", "2").setBody("[]")
                }
                request.path?.startsWith("/users/me/lists") == true -> MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                else -> MockResponse().setResponseCode(404)
            }
        }

        val syncJob = async(Dispatchers.IO) { client.watchlist.syncWatchlistAndLists(forceRefresh = true) }
        assertTrue(page1Paused.await(5, TimeUnit.SECONDS))
        client.account.disconnectTrakt()
        releasePage1.countDown()

        assertEquals(WatchlistSyncOutcome(0, 0), syncJob.await())
        assertEquals("Disconnect during paginated page 1 must NEVER dispatch page 2 with cleared token", 0, page2Requests.get())
        assertTrue(client.watchlist.observeWatchlist().first().isEmpty())
    }

    @Test
    fun review4_traktSessionInterceptor_abortsAnyRequestWithStaleSessionAndAttachesLiveBearerHeader(): Unit = runBlocking {
        val receivedAuthHeaders = Collections.synchronizedList(mutableListOf<String?>())
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                receivedAuthHeaders.add(request.getHeader("Authorization"))
                return when {
                    request.path == "/sync/last_activities" -> MockResponse().setBody("""{}""")
                    request.path?.startsWith("/sync/watchlist") == true -> MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                    request.path?.startsWith("/sync/history") == true -> MockResponse().setHeader("X-Pagination-Page-Count", "1").setBody("[]")
                    request.path?.startsWith("/scrobble/") == true -> MockResponse().setBody("""{"id":1,"action":"start","progress":10.0}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val activeSession = AtomicReference<String?>("1:alice")
        val activeToken = AtomicReference<String?>("tok_live_verified")
        val guarded = TraktClient(
            apiBaseUrl = traktServer.url("/").toString().trimEnd('/'),
            authBaseUrl = traktServer.url("/").toString().trimEnd('/'),
        ).withSessionGuard { expectedId ->
            if (expectedId == activeSession.get()) activeToken.get() else null
        }
        val creds = TraktClientCredentials("cid", "csec")
        val staleCtx = TraktSessionContext(TraktRequestSession("1:alice"))

        // Matching session: interceptor attaches live token from resolver (not stale header) and proceeds.
        kotlinx.coroutines.withContext(staleCtx) {
            guarded.getLastActivities(creds, "tok_stale_ignored")
        }
        assertEquals(listOf("Bearer tok_live_verified"), receivedAuthHeaders.toList())
        assertFalse("Request tag must not embed secret token", TraktRequestSession("1:alice").toString().contains("tok_"))

        // Session switched or cleared: interceptor aborts EVERY Trakt endpoint with zero network requests.
        for ((nextSession, nextToken) in listOf("2:bob" to "tok_bob", null to null)) {
            activeSession.set(nextSession)
            activeToken.set(nextToken)
            val beforeCount = receivedAuthHeaders.size
            val calls: List<suspend () -> Unit> = listOf(
                { guarded.getLastActivities(creds, "tok_stale_ignored") },
                { guarded.getWatchlist(creds, "tok_stale_ignored") },
                { guarded.addToWatchlist(creds, "tok_stale_ignored", TraktWatchlistMutation(true, "tt1234567", "movie", TraktMediaIds(imdb = "tt1234567"), clock.get())) },
                { guarded.scrobble(creds, "tok_stale_ignored", TraktScrobbleRequest(TraktScrobbleAction.START, TraktMediaType.MOVIE, TraktMediaIds(imdb = "tt1234567"), progressPercent = 10.0, sessionId = "s1", occurredAtEpochMs = clock.get())) },
                { guarded.getHistory(creds, "tok_stale_ignored") },
            )
            for (call in calls) {
                val caught = runCatching { kotlinx.coroutines.withContext(staleCtx) { call() } }.exceptionOrNull()
                assertTrue("Expected TraktSessionInvalidatedException for session=$nextSession, got $caught", caught is TraktSessionInvalidatedException)
            }
            assertEquals("Stale session=$nextSession must produce ZERO network requests", beforeCount, receivedAuthHeaders.size)
        }
    }

    @Test
    fun review5_refreshTokenAbortedByGuardWhenSessionClearedAndResponseDiscardedAfterDisconnect(): Unit = runBlocking {
        // Part A: TraktClient.refreshToken carries TraktRequestSession(attachBearer = false) and goes through TraktSessionInterceptor.
        val oauthCalls = AtomicInteger(0)
        val oauthAuthHeaders = Collections.synchronizedList(mutableListOf<String?>())
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/oauth/token" -> {
                    oauthCalls.incrementAndGet()
                    oauthAuthHeaders.add(request.getHeader("Authorization"))
                    MockResponse().setBody("""{"access_token":"tok_refreshed","refresh_token":"ref_new","expires_in":7776000,"created_at":1760000000}""")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        val activeSession = AtomicReference<String?>("1:alice")
        val activeToken = AtomicReference<String?>("tok_expired_still_active")
        val guarded = TraktClient(
            apiBaseUrl = traktServer.url("/").toString().trimEnd('/'),
            authBaseUrl = traktServer.url("/").toString().trimEnd('/'),
        ).withSessionGuard { expectedId ->
            if (expectedId == activeSession.get()) activeToken.get() else null
        }
        val creds = TraktClientCredentials("cid", "csec")
        val refreshCtx = TraktSessionContext(TraktRequestSession("1:alice", attachBearer = false))

        // Active session with expired access token is allowed to refresh (without Bearer header).
        val fresh = kotlinx.coroutines.withContext(refreshCtx) { guarded.refreshToken(creds, "ref_old") }
        assertEquals("tok_refreshed", fresh.accessToken)
        assertEquals(1, oauthCalls.get())
        assertEquals(listOf<String?>(null), oauthAuthHeaders.toList())

        // Once session is cleared or switched, refreshToken is aborted BEFORE sending /oauth/token.
        for ((nextSession, nextToken) in listOf(null to null, "2:bob" to "tok_bob")) {
            activeSession.set(nextSession)
            activeToken.set(nextToken)
            val err = runCatching { kotlinx.coroutines.withContext(refreshCtx) { guarded.refreshToken(creds, "ref_old") } }.exceptionOrNull()
            assertTrue("Expected TraktSessionInvalidatedException on refresh for session=$nextSession, got $err", err is TraktSessionInvalidatedException)
        }
        assertEquals("Cleared/switched refresh must dispatch ZERO additional /oauth/token calls", 1, oauthCalls.get())

        // Part B: End-to-end DefaultVelvetDataClient refresh response arriving after disconnect is discarded (never stored).
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(creds)
        credsStore.saveTraktSession("alice", TraktToken("tok_exp", "ref_live", expiresInSec = 10L, createdAtEpochSec = 1_000L))
        val refreshPaused = CountDownLatch(1)
        val releaseRefresh = CountDownLatch(1)
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/oauth/token" -> {
                    refreshPaused.countDown()
                    releaseRefresh.await(5, TimeUnit.SECONDS)
                    MockResponse().setBody("""{"access_token":"tok_late_discard","refresh_token":"ref_late","expires_in":7776000,"created_at":1760000000}""")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        val syncJob = async(Dispatchers.IO) { client.watchlist.syncWatchlistAndLists(forceRefresh = true) }
        assertTrue(refreshPaused.await(5, TimeUnit.SECONDS))
        client.account.disconnectTrakt()
        releaseRefresh.countDown()
        assertEquals(WatchlistSyncOutcome(0, 0), syncJob.await())
        assertNull("Refresh response arriving after disconnect must NEVER be stored", credsStore.getTraktToken())
    }

    @Test
    fun review5_sameOriginHttpRedirectNeverResendsClearedBearerToken(): Unit = runBlocking {
        // Part A: Guarded TraktClient disables HTTP redirects (307 never follows up with Bearer header).
        val redirectedCalls = AtomicInteger(0)
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/sync/last_activities" -> MockResponse().setResponseCode(307).setHeader("Location", "/sync/last_activities_target")
                "/sync/last_activities_target" -> {
                    redirectedCalls.incrementAndGet()
                    MockResponse().setBody("""{}""")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        val activeSession = AtomicReference<String?>("1:alice")
        val activeToken = AtomicReference<String?>("tok_live")
        val guarded = TraktClient(
            apiBaseUrl = traktServer.url("/").toString().trimEnd('/'),
            authBaseUrl = traktServer.url("/").toString().trimEnd('/'),
        ).withSessionGuard { expectedId ->
            if (expectedId == activeSession.get()) activeToken.get() else null
        }
        val creds = TraktClientCredentials("cid", "csec")
        val err307 = runCatching {
            kotlinx.coroutines.withContext(TraktSessionContext(TraktRequestSession("1:alice"))) {
                guarded.getLastActivities(creds, "tok_live")
            }
        }.exceptionOrNull()
        assertTrue("307 redirect on guarded TraktClient must fail as http_307, got $err307", err307 is TraktApiException && err307.httpStatus == 307)
        assertEquals("Guarded TraktClient must never follow 307 redirect", 0, redirectedCalls.get())

        // Part B: Even with followRedirects(true), TraktSessionInterceptor as a network interceptor aborts
        // a same-origin 307 follow-up if the session was cleared between the first exchange and the follow-up.
        val firstExchangeHit = CountDownLatch(1)
        val releaseFirstExchange = CountDownLatch(1)
        val followUpTargetHits = AtomicInteger(0)
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/redirect-start" -> {
                    firstExchangeHit.countDown()
                    releaseFirstExchange.await(5, TimeUnit.SECONDS)
                    MockResponse().setResponseCode(307).setHeader("Location", "/redirect-target")
                }
                "/redirect-target" -> {
                    followUpTargetHits.incrementAndGet()
                    MockResponse().setBody("""{"ok":true}""")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        val rawClient = okhttp3.OkHttpClient.Builder()
            .followRedirects(true)
            .addNetworkInterceptor(TraktSessionInterceptor { expectedId -> if (expectedId == activeSession.get()) activeToken.get() else null })
            .build()
        val req = okhttp3.Request.Builder()
            .url(traktServer.url("/redirect-start"))
            .tag(TraktRequestSession::class.java, TraktRequestSession("1:alice"))
            .get()
            .build()
        val callJob = async(Dispatchers.IO) { runCatching { rawClient.newCall(req).execute().use { it.code } } }
        assertTrue(firstExchangeHit.await(5, TimeUnit.SECONDS))
        activeSession.set(null)
        activeToken.set(null)
        releaseFirstExchange.countDown()
        val res = callJob.await()
        assertTrue("Network interceptor must abort 307 follow-up after session clear, got $res", res.exceptionOrNull() is TraktSessionInvalidatedException)
        assertEquals("Same-origin 307 follow-up must NEVER hit target with cleared token", 0, followUpTargetHits.get())
    }

    @Test
    fun review6_outcomeCap1100Completions_pinsActiveWaiterAndNeverReturnsSyncedAfterEviction(): Unit = runBlocking {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a", "ref_a", 7_776_000L, clock.get() / 1000L))

        val blockerPaused = CountDownLatch(1)
        val releaseBlocker = CountDownLatch(1)
        val traktOffline = AtomicBoolean(false)
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                "/api/datastorePut" -> MockResponse().setBody("""{"result":{"success":true}}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/sync/watchlist" -> when {
                        traktOffline.get() -> MockResponse().setResponseCode(503)
                        body.contains("tt_cap_blk") -> {
                            blockerPaused.countDown()
                            releaseBlocker.await(30, TimeUnit.SECONDS)
                            MockResponse().setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                        }
                        body.contains("tt_cap_target") -> MockResponse().setResponseCode(423)
                        else -> MockResponse().setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        // Hold queueMutex via blocker; competingFlush is FIFO #1; caller1/caller2 (tt_cap_target) and
        // callerDropped (tt_cap_dropped) queue behind it while 1,100 distinct filler keys cross the 1,024 cap.
        val blockerJob = async(Dispatchers.IO) { client.watchlist.toggleWatchlist(MetaPreview("tt_cap_blk", "movie", "Cap Blocker"), add = true) }
        assertTrue(blockerPaused.await(5, TimeUnit.SECONDS))

        val competingFlush = async(Dispatchers.IO) { client.account.flushOfflineQueue() }
        Thread.sleep(40)

        val targetMovie = MetaPreview("tt_cap_target", "movie", "Cap Pinned Target")
        val targetKey = WatchlistKey.of("movie", targetMovie.id).storageKey
        val caller1 = async(Dispatchers.IO) { client.watchlist.toggleWatchlist(targetMovie, add = true) }
        val row1Id = withTimeout(5_000L) {
            while (true) {
                db.offlineMutationDao().findByDedupeKey("trakt:alice", OfflineMutationTypes.TRAKT_WATCHLIST_ADD, targetKey)?.let { return@withTimeout it.id }
                kotlinx.coroutines.delay(5)
            }
            @Suppress("UNREACHABLE_CODE")
            0L
        }
        Thread.sleep(40)
        val caller2 = async(Dispatchers.IO) { client.watchlist.toggleWatchlist(targetMovie, add = true) }
        withTimeout(5_000L) {
            while (db.offlineMutationDao().findById(row1Id) != null) kotlinx.coroutines.delay(5)
        }
        Thread.sleep(40)

        // Enqueue callerDropped and delete its row directly so no server outcome exists for tt_cap_dropped.
        val droppedMovie = MetaPreview("tt_cap_dropped", "movie", "Dropped No Outcome")
        val droppedKey = WatchlistKey.of("movie", droppedMovie.id).storageKey
        val callerDropped = async(Dispatchers.IO) { client.watchlist.toggleWatchlist(droppedMovie, add = true) }
        val droppedRowId = withTimeout(5_000L) {
            while (true) {
                db.offlineMutationDao().findByDedupeKey("trakt:alice", OfflineMutationTypes.TRAKT_WATCHLIST_ADD, droppedKey)?.let { return@withTimeout it.id }
                kotlinx.coroutines.delay(5)
            }
            @Suppress("UNREACHABLE_CODE")
            0L
        }
        Thread.sleep(40)
        db.offlineMutationDao().deleteById(droppedRowId)

        // Seed 1,100 distinct filler keys (> 1,024 cap) behind targetMovie's replacement row.
        for (i in 1..1100) {
            val payload = json.encodeToString(
                TraktWatchlistMutation.serializer(),
                TraktWatchlistMutation(true, "tt_cap_fill_$i", "movie", TraktMediaIds(imdb = "tt_cap_fill_$i"), clock.get() + i, "Filler $i", stremioUserId = "u1", stremioOwnerKnown = true),
            )
            db.offlineMutationDao().insert(
                OfflineMutationEntity(
                    accountScope = "trakt:alice",
                    mutationType = OfflineMutationTypes.TRAKT_WATCHLIST_ADD,
                    dedupeKey = WatchlistKey.of("movie", "tt_cap_fill_$i").storageKey,
                    payloadJson = payload,
                    createdAtMs = clock.get() + i,
                ),
            )
        }

        releaseBlocker.countDown()
        assertEquals(WatchlistToggleResult.Synced, blockerJob.await())
        val flushRes = competingFlush.await()
        assertEquals(1100, flushRes.succeeded)
        assertEquals(1, flushRes.rejected)

        // (a) Active waiter's outcome for tt_cap_target MUST NOT be evicted by 1,100 distinct completions (fails under naive FIFO eviction!).
        val expected423 = WatchlistToggleResult.RejectedByTrakt(targetMovie.id, "http_423")
        assertEquals("Superseded caller 1 must retain exact http_423 outcome across 1,100 completions", expected423, caller1.await())
        assertEquals("Caller 2 must retain exact http_423 outcome across 1,100 completions", expected423, caller2.await())
        assertFalse(client.watchlist.observeIsOnWatchlist("movie", targetMovie.id).first())

        // (b) Missing/evicted outcome MUST NEVER report Synced (reports intent_dropped failure instead).
        assertEquals(
            "Missing outcome after eviction/drop must NEVER report Synced",
            WatchlistToggleResult.RejectedByTrakt(droppedMovie.id, "intent_dropped"),
            callerDropped.await(),
        )
        // And a subsequent offline toggle on a previously evicted filler key returns QueuedOffline (never stale Synced).
        traktOffline.set(true)
        assertEquals(
            "Offline toggle on a previously evicted key must return QueuedOffline, never stale Synced",
            WatchlistToggleResult.QueuedOffline,
            client.watchlist.toggleWatchlist(MetaPreview("tt_cap_fill_1", "movie", "Filler 1"), add = true),
        )
    }

    @Test
    fun wave2_productionTraktNetworkInterceptorAbortsInternalRetryAfterSessionClear(): Unit = runBlocking {
        // Exercises the real production TraktClient.withSessionGuard factory: OkHttp retries 503 + Retry-After: 0
        // internally without re-running application interceptors, so ONLY the production network interceptor
        // can abort the follow-up exchange after the session is cleared mid-call.
        val firstExchangeHit = CountDownLatch(1)
        val releaseFirstExchange = CountDownLatch(1)
        val exchangeCount = AtomicInteger(0)
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/sync/last_activities" -> {
                    if (exchangeCount.incrementAndGet() == 1) {
                        firstExchangeHit.countDown()
                        releaseFirstExchange.await(5, TimeUnit.SECONDS)
                        MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
                    } else {
                        MockResponse().setBody("""{}""")
                    }
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        val activeSession = AtomicReference<String?>("1:alice")
        val activeToken = AtomicReference<String?>("tok_live")
        val guarded = TraktClient(
            apiBaseUrl = traktServer.url("/").toString().trimEnd('/'),
            authBaseUrl = traktServer.url("/").toString().trimEnd('/'),
        ).withSessionGuard { expectedId ->
            if (expectedId == activeSession.get()) activeToken.get() else null
        }
        val creds = TraktClientCredentials("cid", "csec")
        val callJob = async(Dispatchers.IO) {
            runCatching {
                kotlinx.coroutines.withContext(TraktSessionContext(TraktRequestSession("1:alice"))) {
                    guarded.getLastActivities(creds, "tok_live")
                }
            }
        }
        assertTrue(firstExchangeHit.await(5, TimeUnit.SECONDS))
        activeSession.set(null)
        activeToken.set(null)
        releaseFirstExchange.countDown()

        val res = callJob.await()
        assertTrue(
            "Production TraktClient.withSessionGuard network interceptor must abort internal 503 retry after session clear, got $res",
            res.exceptionOrNull() is TraktSessionInvalidatedException,
        )
        assertEquals(
            "Internal 503 retry must NEVER hit server with cleared bearer token",
            1,
            exchangeCount.get(),
        )
    }

    @Test
    fun wave2_lateWaiterCleanupAfterReconnectDoesNotDecrementNewerWaiterPin(): Unit = runBlocking {
        credsStore.saveStremioSession("auth_u1", StremioUser(id = "u1"))
        credsStore.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        credsStore.saveTraktSession("alice", TraktToken("tok_a1", "ref_a1", 7_776_000L, clock.get() / 1000L))

        val blocker1Paused = CountDownLatch(1)
        val releaseBlocker1 = CountDownLatch(1)
        val blocker2Paused = CountDownLatch(1)
        val releaseBlocker2 = CountDownLatch(1)
        stremioServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                "/api/datastorePut" -> MockResponse().setBody("""{"result":{"success":true}}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
        traktServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when (request.path) {
                    "/oauth/device/token" -> MockResponse().setBody(
                        """{"access_token":"tok_a2","refresh_token":"ref_a2","expires_in":7776000,"created_at":${clock.get() / 1000L}}""",
                    )
                    "/users/settings" -> MockResponse().setBody("""{"user":{"ids":{"slug":"alice"}}}""")
                    "/sync/watchlist" -> when {
                        body.contains("tt_pin_blk1") -> {
                            blocker1Paused.countDown()
                            releaseBlocker1.await(30, TimeUnit.SECONDS)
                            MockResponse().setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                        }
                        body.contains("tt_pin_blk2") -> {
                            blocker2Paused.countDown()
                            releaseBlocker2.await(30, TimeUnit.SECONDS)
                            MockResponse().setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                        }
                        body.contains("tt_pin_target") -> MockResponse().setResponseCode(423)
                        else -> MockResponse().setBody("""{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        // Session 1: hold queueMutex with blocker1, then enqueue callerA1 and callerA2 on tt_pin_target
        // so both retain waiter pins and wait on queueMutex.
        val blocker1 = async(Dispatchers.IO) { client.watchlist.toggleWatchlist(MetaPreview("tt_pin_blk1", "movie", "Blocker 1"), add = true) }
        assertTrue(blocker1Paused.await(5, TimeUnit.SECONDS))

        val targetMovie = MetaPreview("tt_pin_target", "movie", "Pin Target")
        val targetKey = WatchlistKey.of("movie", targetMovie.id).storageKey
        val callerA1 = async(Dispatchers.IO) { client.watchlist.toggleWatchlist(targetMovie, add = true) }
        val rowA1Id = withTimeout(5_000L) {
            while (true) {
                db.offlineMutationDao().findByDedupeKey("trakt:alice", OfflineMutationTypes.TRAKT_WATCHLIST_ADD, targetKey)?.let { return@withTimeout it.id }
                kotlinx.coroutines.delay(5)
            }
            @Suppress("UNREACHABLE_CODE")
            0L
        }
        Thread.sleep(40)
        val callerA2 = async(Dispatchers.IO) { client.watchlist.toggleWatchlist(targetMovie, add = true) }
        withTimeout(5_000L) {
            while (db.offlineMutationDao().findById(rowA1Id) != null) kotlinx.coroutines.delay(5)
        }
        Thread.sleep(40)

        // Disconnect and reconnect to the SAME Trakt account (alice) while callerA1/callerA2 are still blocked on queueMutex.
        client.account.disconnectTrakt()
        assertTrue(client.account.pollTraktDeviceAuth("dev_alice_reconnect") is TraktDevicePollResult.Authorized)

        // Session 2: queue blocker2 -> competingFlush -> callerB1 -> callerB2 on queueMutex behind callerA1/callerA2.
        // callerB2 supersedes callerB1's row so callerB1 relies on lastWatchlistOutcomes remaining pinned.
        val blocker2 = async(Dispatchers.IO) { client.watchlist.toggleWatchlist(MetaPreview("tt_pin_blk2", "movie", "Blocker 2"), add = true) }
        withTimeout(5_000L) {
            while (db.offlineMutationDao().findByDedupeKey("trakt:alice", OfflineMutationTypes.TRAKT_WATCHLIST_ADD, WatchlistKey.of("movie", "tt_pin_blk2").storageKey) == null) {
                kotlinx.coroutines.delay(5)
            }
        }
        Thread.sleep(40)

        val competingFlush = async(Dispatchers.IO) { client.account.flushOfflineQueue() }
        Thread.sleep(40)

        val callerB1 = async(Dispatchers.IO) { client.watchlist.toggleWatchlist(targetMovie, add = true) }
        val rowB1Id = withTimeout(5_000L) {
            while (true) {
                db.offlineMutationDao().findByDedupeKey("trakt:alice", OfflineMutationTypes.TRAKT_WATCHLIST_ADD, targetKey)?.let { return@withTimeout it.id }
                kotlinx.coroutines.delay(5)
            }
            @Suppress("UNREACHABLE_CODE")
            0L
        }
        Thread.sleep(40)
        val callerB2 = async(Dispatchers.IO) { client.watchlist.toggleWatchlist(targetMovie, add = true) }
        withTimeout(5_000L) {
            while (db.offlineMutationDao().findById(rowB1Id) != null) kotlinx.coroutines.delay(5)
        }
        Thread.sleep(40)

        // Release blocker1: callerA1 and callerA2 exit and run their finally cleanups AFTER callerB1/callerB2 retained pins.
        // Awaiting both proves their cleanups finished while blocker2 still holds queueMutex.
        releaseBlocker1.countDown()
        assertEquals(WatchlistToggleResult.SessionChanged, blocker1.await())
        assertEquals(WatchlistToggleResult.SessionChanged, callerA1.await())
        assertEquals(WatchlistToggleResult.SessionChanged, callerA2.await())
        assertTrue(blocker2Paused.await(5, TimeUnit.SECONDS))

        // Seed 1,100 distinct filler keys (> 1,024 cap) so competingFlush triggers outcome eviction pressure.
        // Without identity-token pins, callerA1+callerA2's late cleanups decremented callerB1+callerB2's pins
        // from 2 -> 0, evicting tt_pin_target's http_423 outcome and turning callerB1's result into intent_dropped.
        for (i in 1..1100) {
            val payload = json.encodeToString(
                TraktWatchlistMutation.serializer(),
                TraktWatchlistMutation(true, "tt_pin_fill_$i", "movie", TraktMediaIds(imdb = "tt_pin_fill_$i"), clock.get() + i, "Pin Filler $i", stremioUserId = "u1", stremioOwnerKnown = true),
            )
            db.offlineMutationDao().insert(
                OfflineMutationEntity(
                    accountScope = "trakt:alice",
                    mutationType = OfflineMutationTypes.TRAKT_WATCHLIST_ADD,
                    dedupeKey = WatchlistKey.of("movie", "tt_pin_fill_$i").storageKey,
                    payloadJson = payload,
                    createdAtMs = clock.get() + i,
                ),
            )
        }

        releaseBlocker2.countDown()
        assertEquals(WatchlistToggleResult.Synced, blocker2.await())
        val flushRes = competingFlush.await()
        assertEquals(1100, flushRes.succeeded)
        assertEquals(1, flushRes.rejected)

        val expected423 = WatchlistToggleResult.RejectedByTrakt(targetMovie.id, "http_423")
        assertEquals(
            "Late cleanup from session 1 must NOT decrement session 2 superseded waiter's pin",
            expected423,
            callerB1.await(),
        )
        assertEquals(expected423, callerB2.await())
    }
}
