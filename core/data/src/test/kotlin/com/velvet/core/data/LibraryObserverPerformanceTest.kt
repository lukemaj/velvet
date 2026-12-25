package com.velvet.core.data

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.LibraryItemState
import com.velvet.core.model.StremioLibraryItem
import com.velvet.core.model.StremioUser
import com.velvet.core.model.TraktClientCredentials
import com.velvet.core.model.TraktToken
import com.velvet.core.model.WatchlistItem
import com.velvet.core.model.WatchlistSource
import com.velvet.core.storage.data.LibraryItemEntity
import com.velvet.core.storage.data.SecretCipher
import com.velvet.core.storage.data.SecureCredentialsStore
import com.velvet.core.storage.data.VelvetDataDatabase
import com.velvet.core.storage.data.WatchlistItemEntity
import com.velvet.core.stremio.StremioAccountClient
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Counts the SQL the library observers cause, and proves sharing one decode keeps accounts and writes coherent. */
@RunWith(RobolectricTestRunner::class)
class LibraryObserverPerformanceTest {
    private object PlainCipher : SecretCipher {
        override fun encrypt(plaintext: String): String = plaintext
        override fun decrypt(ciphertext: String): String = ciphertext
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val libraryReads = AtomicInteger(0)
    private val fullLibraryReads = AtomicInteger(0)
    @Volatile private var holdLibraryReads: CountDownLatch? = null
    private lateinit var db: VelvetDataDatabase
    private lateinit var store: SecureCredentialsStore
    private lateinit var server: MockWebServer
    private lateinit var client: DefaultVelvetDataClient
    private var clock = 1_760_000_000_000L

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, VelvetDataDatabase::class.java).allowMainThreadQueries()
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (sql.startsWith("SELECT * FROM library_items")) {
                        holdLibraryReads?.await(10, TimeUnit.SECONDS)
                        libraryReads.incrementAndGet()
                        if (!sql.contains("WHERE")) fullLibraryReads.incrementAndGet()
                    }
                },
                Runnable::run,
            ).build()
        store = SecureCredentialsStore(context, cipher = PlainCipher, prefsName = "library_observers_${System.nanoTime()}")
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    request.path.orEmpty().endsWith("/login") -> {
                        val user = Regex("(user_[a-z]+)@").find(request.body.readUtf8())!!.groupValues[1]
                        MockResponse().setBody("""{"result":{"authKey":"auth_$user","user":{"_id":"$user","email":"$user@example.invalid"}}}""")
                    }
                    request.path.orEmpty().endsWith("/addonCollectionGet") -> MockResponse().setBody("""{"result":{"addons":[]}}""")
                    else -> MockResponse().setBody("""{"result":{"success":true}}""")
                }
            }
            start()
        }
        store.saveStremioSession("auth_user_alice", StremioUser(id = "user_alice"))
        client = DefaultVelvetDataClient.createForTesting(
            database = db,
            credentialsStore = store,
            accountClient = StremioAccountClient(apiBaseUrl = server.url("/api").toString().trimEnd('/')),
        )
    }

    @After
    fun tearDown() {
        client.closeActor()
        db.close()
        server.shutdown()
    }

    private fun row(id: String, positionMs: Long = 0L): LibraryItemEntity {
        val now = ++clock
        val item = StremioLibraryItem(
            id, "Title $id", "movie", mtimeEpochMs = now, state = LibraryItemState(timeOffsetMs = positionMs, durationMs = 100_000L),
        )
        return LibraryItemEntity(
            id, "movie", item.name, null, removed = false, temp = false, mtimeEpochMs = now, lastWatchedEpochMs = null,
            timeOffsetMs = positionMs, durationMs = 100_000L, timesWatched = 0, velvetAddedMirror = false,
            itemJson = json.encodeToString(StremioLibraryItem.serializer(), item),
        )
    }

    private class Watcher<T>(val seen: CopyOnWriteArrayList<T>, private val job: Job) {
        suspend fun await(what: (T) -> Boolean): T = withTimeout(10_000L) {
            while (seen.lastOrNull()?.let(what) != true) delay(2L)
            seen.last()
        }
        suspend fun stop() = job.cancelAndJoin()
    }

    private fun <T> CoroutineScope.watch(flow: Flow<T>): Watcher<T> {
        val seen = CopyOnWriteArrayList<T>()
        return Watcher(seen, launch(Dispatchers.IO) { flow.collect { seen += it } })
    }

    /** Lets Room's invalidation finish: no library read for 300 ms. */
    private suspend fun settle() {
        var before = -1
        while (before != libraryReads.get()) { before = libraryReads.get(); delay(300L) }
    }

    @Test
    fun oneProgressSaveReadsAndDecodesTheLibraryOnceForEveryObserver() = runBlocking {
        db.libraryItemDao().upsertAll((1..1_000).map { row("tt$it", if (it <= 20) 1_000L else 0L) })
        // What RealData collects on the Library screen with Trakt disconnected.
        val libraries = List(3) { watch(client.library.observeLibrary()) }
        val continueWatching = List(2) { watch(client.library.observeContinueWatching()) }
        val watchlist = watch(client.watchlist.observeWatchlist())
        libraries.forEach { w -> w.await { it.size == 1_000 } }
        continueWatching.forEach { w -> w.await { it.size == 20 } }
        watchlist.await { it.size == 1_000 }
        settle()
        libraryReads.set(0); fullLibraryReads.set(0)

        val started = System.nanoTime()
        db.libraryItemDao().upsert(row("tt1", 42_000L))
        val decoded = libraries.map { w -> w.await { it.first().state.timeOffsetMs == 42_000L }.first() }
        continueWatching.forEach { w -> w.await { it.first().state.timeOffsetMs == 42_000L } }
        watchlist.await { it.first().id == "tt1" }
        val ms = (System.nanoTime() - started) / 1_000_000.0
        settle()
        println("BENCH library_tick_1000_rows full_reads=${fullLibraryReads.get()} library_reads=${libraryReads.get()} ms=$ms")

        assertEquals("one full library read per save", 1, fullLibraryReads.get())
        assertEquals("plus one indexed read per Continue Watching observer", 3, libraryReads.get())
        decoded.forEach { assertSame("every observer gets the one decoded item", decoded.first(), it) }
        (libraries + continueWatching + watchlist).forEach { it.stop() }
    }

    @Test
    fun connectedTraktWatchlistIgnoresLibrarySaves() = runBlocking {
        store.saveTraktCredentials(TraktClientCredentials("cid", "csec"))
        store.saveTraktSession("alice", TraktToken("tok", "ref", 7_776_000L, System.currentTimeMillis() / 1000L))
        fun listed(id: String) = WatchlistItemEntity(
            id, "movie", id, null, null, ++clock, WatchlistSource.TRAKT.name,
            json.encodeToString(WatchlistItem.serializer(), WatchlistItem(id, "movie", id, source = WatchlistSource.TRAKT)),
        )
        db.watchlistDao().upsert(listed("tt_listed"))
        val watchlist = watch(client.watchlist.observeWatchlist())
        watchlist.await { it.map(WatchlistItem::id) == listOf("tt_listed") }
        settle()
        val emissions = watchlist.seen.size
        libraryReads.set(0)

        db.libraryItemDao().upsert(row("tt1", 1_000L))
        settle()
        assertEquals("library reads", 0, libraryReads.get())
        assertEquals("watchlist emissions", emissions, watchlist.seen.size)

        db.watchlistDao().upsert(listed("tt_listed_later"))
        watchlist.await { it.size == 2 }

        // Disconnecting moves the same observer to the Stremio library, and library saves reach it again.
        client.account.disconnectTrakt()
        watchlist.await { it.map(WatchlistItem::id) == listOf("tt1") }
        db.libraryItemDao().upsert(row("tt2"))
        watchlist.await { it.size == 2 }
        watchlist.stop()
    }

    @Test
    fun aReadAfterASaveSeesTheSaveWhileTheSharedLibraryIsActive() = runBlocking {
        db.libraryItemDao().upsertAll((1..300).map { row("tt$it") })
        val screen = watch(client.library.observeLibrary())
        screen.await { it.size == 300 }
        repeat(100) { i ->
            db.libraryItemDao().upsert(row("tt7", 1_000L + i))
            assertEquals("save $i", 1_000L + i, client.library.observeLibrary().first().first { it.id == "tt7" }.state.timeOffsetMs)
            assertEquals("save $i", 1_000L + i, client.library.observeContinueWatching().first().single().state.timeOffsetMs)
            assertEquals("save $i", "tt7", client.watchlist.observeWatchlist().first().first().id)
        }
        screen.stop()
    }

    @Test
    fun anAccountSwitchNeverServesThePreviousAccountsSharedRows() = runBlocking {
        db.libraryItemDao().upsertAll((1..300).map { row("tt_alice_$it", 1_000L) })
        val lists = listOf(
            watch(client.library.observeLibrary().map { items -> items.map { it.id } }),
            watch(client.library.observeContinueWatching().map { items -> items.map { it.id } }),
            watch(client.watchlist.observeWatchlist().map { items -> items.map { it.id } }),
            watch(client.library.observeItem("tt_alice_1").map { listOfNotNull(it?.id) }),
        )
        lists.forEachIndexed { i, w -> w.await { it.size == if (i == 3) 1 else 300 } }
        settle()
        val seenByAlice = lists.map { it.seen.size }

        // Hold every library read from the switch on, so the only rows an observer could serve are Alice's old ones.
        val gate = CountDownLatch(1)
        holdLibraryReads = gate
        try {
            client.account.signInStremioWithPassword("user_bob@example.invalid", "pw")
            val joined = watch(client.library.observeLibrary().map { items -> items.map { it.id } })
            delay(500L)
            assertEquals("a new observer is served nothing of Alice's", emptyList<String>(), joined.seen.flatten())
            lists.forEachIndexed { i, w -> assertEquals("observer $i", emptyList<String>(), w.seen.drop(seenByAlice[i]).flatten()) }
            joined.stop()
        } finally {
            holdLibraryReads = null
            gate.countDown()
        }

        lists.forEach { w -> w.await { it.isEmpty() } }
        db.libraryItemDao().upsert(row("tt_bob", 5_000L))
        lists.take(3).forEach { w -> w.await { it == listOf("tt_bob") } }
        lists.forEachIndexed { i, w ->
            assertTrue("observer $i", w.seen.drop(seenByAlice[i]).flatten().none { it.startsWith("tt_alice") })
            w.stop()
        }
    }
}
