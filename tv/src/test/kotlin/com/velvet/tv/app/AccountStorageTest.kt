package com.velvet.tv.app

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.tvprovider.media.tv.TvContractCompat
import com.velvet.core.model.AccountState
import com.velvet.core.model.PlaybackResumeRecord
import com.velvet.core.model.StreamSource
import com.velvet.core.model.subtitles.SubtitleOffsetKey
import com.velvet.core.model.tracks.AudioMemory
import com.velvet.core.model.tracks.AudioRole
import com.velvet.core.model.tracks.SubtitleMemory
import com.velvet.core.storage.PlaybackResumeStore
import com.velvet.core.storage.VelvetDatabase
import com.velvet.core.storage.data.SubtitleOffsetStore
import com.velvet.core.storage.data.TitleTrackMemoryStore
import com.velvet.core.storage.data.VelvetDataDatabase
import com.velvet.feature.api.ContinueItem
import com.velvet.feature.api.SourcePick
import com.velvet.feature.api.Title
import com.velvet.feature.api.TitleKind
import com.velvet.feature.api.WatchProgress
import com.velvet.tv.app.data.AccountOwner
import com.velvet.tv.app.data.Fixture
import com.velvet.tv.app.data.Fixture.Companion.noUser
import com.velvet.tv.app.data.Fixture.Companion.signedInAs
import com.velvet.core.storage.PlaybackResumeEntity
import com.velvet.tv.app.data.ResumeStorage
import com.velvet.tv.app.data.ResumeTables
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What is on the TV across an account boundary, on the real storage: the Room
 * resume table, the stored source picks and the launcher's Watch Next table
 * behind a content provider, wired to the adapter the way [AppGraph] wires them.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AccountStorageTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val database = Room.inMemoryDatabaseBuilder(context, VelvetDatabase::class.java).allowMainThreadQueries().build()

    /** The table itself, as a build without any cleaning wrote to it and as a test reads what is really in it. */
    private val rawTable = PlaybackResumeStore(dao = database.playbackResumeDao())
    private val resume = ResumeStorage(database)
    private lateinit var launcher: WatchNextProviderTest.LauncherTable
    private val publisher = WatchNextPublisher(context)

    @Before
    fun setUp() {
        launcher = Robolectric.buildContentProvider(WatchNextProviderTest.LauncherTable::class.java).create(TvContractCompat.AUTHORITY).get()
    }

    @After
    fun close() = database.close()

    private suspend fun seedRow(key: String) = rawTable.save(
        PlaybackResumeRecord(
            contentKey = key,
            source = StreamSource.DirectHttp(url = "https://media.invalid/film.mkv?token=SECRET-TOKEN", requestHeaders = mapOf("Authorization" to "Bearer SECRET-HEADER")),
            positionMs = 61_000L, durationMs = 7_200_000L, updatedAtMs = 5L, lastResolvedUrl = "http://server.invalid:11470/SECRET-RESOLVED/0",
        ),
    )

    // Rows as three generations of the app keyed them: by title, under an account, under "none".
    private val rowKeys = listOf("movie:x|source|server", "a1b2c3d4|movie:y|source|server", "none|movie:z|source|server")

    private fun card(id: String) = ContinueItem(Title(id, "Fixture $id", TitleKind.Movie), WatchProgress(fraction = 0.5f, remainingMinutes = 30))

    private class App(val adapter: Fixture, val picks: StoredSourcePicks, val tables: ResumeTables, private val running: Job) {
        /** The app is killed: nothing of this instance runs any more, its retries included. */
        suspend fun stop() = running.cancelAndJoin()
    }

    /** The adapter over the real stores, as the app starts it. Called again, it is the app starting again. */
    private fun TestScope.app(startAs: AccountState = signedInAs("user-a")): App {
        lateinit var fixture: Fixture
        val picks = StoredSourcePicks(context, open = { fixture.real.localStoresOpen }, session = { fixture.real.sessionNumber })
        val tables = ResumeTables(resume.rows, open = { fixture.real.localStoresOpen }, session = { fixture.real.sessionNumber })
        val running = Job(backgroundScope.coroutineContext[Job])
        fixture = Fixture(
            CoroutineScope(backgroundScope.coroutineContext + running), UnconfinedTestDispatcher(testScheduler),
            local = { wipeLocalData(picks, tables, resume, publisher) },
            owner = StoredAccountOwner(context), startAs = startAs,
        )
        return App(fixture, picks, tables, running)
    }

    /** Fills the TV as a signed-in account leaves it: positions, a remembered choice, launcher cards. */
    private suspend fun fill(app: App) {
        rowKeys.forEach { seedRow(it) }
        app.picks.remember("movie:x", SourcePick("ab12", "group"))
        publisher.sync(listOf(card("movie:one"), card("movie:two")))
        // One title twice, as an earlier fault could leave it.
        launcher.rows.values.first().let { launcher.insert(TvContractCompat.WatchNextPrograms.CONTENT_URI, it) }
        assertEquals(3, launcher.rows.size)
        assertNotNull(app.picks.pickFor("movie:x"))
    }

    /** The wipe at start runs on real disk threads; the adapter waits for it, and so does the test. */
    private suspend fun until(what: String, met: () -> Boolean) = withContext(Dispatchers.Default) {
        withTimeoutOrNull(10_000L) { while (!met()) delay(10L) } ?: error("never happened: $what")
    }

    private suspend fun rowsLeft() = rowKeys.filter { rawTable.get(it) != null }
    private fun picksLeft() = context.getSharedPreferences("source_picks", Context.MODE_PRIVATE).all.size

    @Test
    fun startUpCleansEveryRowAnEarlierBuildLeftNotOnlyTheNewest() = runTest {
        seedRow("older")
        seedRow("newer")
        // The seed really is what an earlier build left behind.
        assertNotNull(rawTable.get("older")?.lastResolvedUrl)

        resume.cleanAll()

        for (key in listOf("older", "newer")) {
            val row = database.playbackResumeDao().getByContentKey(key)!!
            assertFalse(row.toString(), row.toString().contains("SECRET"))
            assertNull(row.lastResolvedUrl)
            assertEquals("the position is kept", 61_000L, row.positionMs)
        }
    }

    @Test
    fun signingOutLeavesNothingOnTheTv() = runTest {
        val app = app()
        fill(app)

        app.adapter.real.signOut()

        // All of it is gone the moment sign-out returns: there is nothing left to wait for.
        assertEquals("resume rows, however they were keyed", emptyList<String>(), rowsLeft())
        assertEquals("remembered source choices", 0, picksLeft())
        assertEquals("launcher cards, repeats included", emptyList<String>(), launcher.titles())
        assertNull(StoredAccountOwner(context).scope)
    }

    @Test
    fun theSameAccountSigningInAgainFindsNothingOld() = runTest {
        val app = app()
        fill(app)
        app.adapter.real.signOut()

        app.adapter.account.value = signedInAs("user-a")

        assertTrue(app.adapter.real.accountKnown)
        assertNull(app.picks.pickFor("movie:x"))
        assertEquals(emptyList<String>(), rowsLeft())
        assertEquals(emptyList<String>(), launcher.titles())
    }

    @Test
    fun anAccountThatCannotBeReadForAWhileKeepsWhatIsStoredButNothingIsHandedOut() = runTest {
        val app = app()
        fill(app)

        // No user is reported, though nobody signed out.
        app.adapter.account.value = noUser
        assertNull("its source choices are not handed out", app.picks.pickFor("movie:x"))
        app.picks.remember("movie:q", SourcePick("ee55", "other"))
        assertEquals("and none is stored for whoever is using the TV now", 1, picksLeft())
        assertNull("nor is a stored position handed to a player", app.tables.forEngine().getByContentKey(rowKeys.first()))

        // The same user is back.
        app.adapter.account.value = signedInAs("user-a")
        assertEquals(rowKeys, rowsLeft())
        assertEquals(SourcePick("ab12", "group"), app.picks.pickFor("movie:x"))
    }

    @Test
    fun aDifferentUserFoundAtStartGetsACleanTv() = runTest {
        val first = app()
        fill(first)

        // The app starts again and finds another user signed in. No sign-out was ever seen.
        first.stop()
        val restarted = app(startAs = signedInAs("user-b"))
        until("the new user is let in") { restarted.adapter.real.accountKnown }

        assertEquals(emptyList<String>(), rowsLeft())
        assertEquals(0, picksLeft())
        assertEquals(emptyList<String>(), launcher.titles())
        assertEquals("the TV is on record as the new user's", false, StoredAccountOwner(context).scope in setOf(null, AccountOwner.WIPE_DUE))
    }

    @Test
    fun aWatchNextClearThatFailedIsRetriedAtTheNextStart() = runTest {
        val app = app()
        fill(app)
        // The launcher's provider refuses the delete.
        launcher.deletesFail = true

        app.adapter.real.signOut()

        assertTrue("the cards are still there", launcher.titles().isNotEmpty())
        assertEquals("so the TV is not recorded as clean", AccountOwner.WIPE_DUE, StoredAccountOwner(context).scope)

        // The app starts again; the provider works again. Nobody is signed in.
        app.stop()
        launcher.deletesFail = false
        app(startAs = noUser)
        until("the TV is recorded as clean") { StoredAccountOwner(context).scope == null }

        assertEquals(emptyList<String>(), launcher.titles())
        assertNull(StoredAccountOwner(context).scope)
    }

    private fun entity(key: String) = PlaybackResumeEntity(key, "{}", 42_000L, 7_200_000L, 9L, null)

    @Test
    fun aPlayerSavingItsLastPositionAfterTheSignOutPutsNothingBack() = runTest {
        val app = app()
        // A film is playing: its engine holds the table it was handed.
        val engine = app.tables.forEngine()
        engine.upsert(entity("movie:x|source|server"))
        assertNotNull(rawTable.get("movie:x|source|server"))

        app.adapter.real.signOut()
        // The closing player writes where the viewer stopped, a moment too late.
        engine.upsert(entity("movie:x|source|server"))

        assertNull(rawTable.get("movie:x|source|server"))
    }

    @Test
    fun whileAWipeCannotBeFinishedTheNextAccountUsesNothingStoredAndStoresNothing() = runTest {
        val first = app()
        fill(first)
        // The launcher will not let its cards go, so the wipe cannot be completed.
        launcher.deletesFail = true
        first.adapter.account.value = signedInAs("user-b")
        until("B is let in") { first.adapter.real.accountKnown }

        assertFalse(first.adapter.real.localStoresOpen)
        assertEquals(AccountOwner.WIPE_DUE, StoredAccountOwner(context).scope)
        // B picks a source and plays something.
        first.picks.remember("movie:b", SourcePick("cd34", "group-b"))
        first.tables.forEngine().upsert(entity("movie:b|source|server"))
        assertEquals("B's choice is not stored", 0, picksLeft())
        assertNull("nor B's position", rawTable.get("movie:b|source|server"))
        assertEquals("B still gets its own choice back while the app runs", SourcePick("cd34", "group-b"), first.picks.pickFor("movie:b"))

        // The launcher recovers. Within minutes the wipe is finished and the stores open for B.
        launcher.deletesFail = false
        advanceTimeBy(5 * 60_000L + 1_000L)
        until("the stores open") { first.adapter.real.localStoresOpen }
        assertEquals(emptyList<String>(), launcher.titles())
        first.tables.forEngine().upsert(entity("movie:b|source|server"))
        assertNotNull(rawTable.get("movie:b|source|server"))
    }

    @Test
    fun choicesKeptInMemoryForOneAccountAreNotThereForTheNext() = runTest {
        val app = app()
        // The launcher will not let its cards go: from the first boundary on, the stores stay shut.
        launcher.deletesFail = true
        app.adapter.account.value = signedInAs("user-b")
        until("B is let in") { app.adapter.real.accountKnown }
        assertFalse(app.adapter.real.localStoresOpen)
        app.picks.remember("movie:x", SourcePick("bb22", "group-b"))
        assertEquals(SourcePick("bb22", "group-b"), app.picks.pickFor("movie:x"))

        // B signs out; the wipe still cannot be finished. C signs in.
        app.adapter.real.signOut()
        app.adapter.account.value = signedInAs("user-c")
        until("C is let in") { app.adapter.real.accountKnown }

        assertFalse(app.adapter.real.localStoresOpen)
        assertNull("C does not get B's choice", app.picks.pickFor("movie:x"))
    }

    @Test
    fun aRecordTheDiskTookIsReadBackAfterARestart() = runTest {
        val owner = StoredAccountOwner(context)
        assertTrue(owner.record(AccountOwner.SIGN_OUT_DUE))
        assertEquals(AccountOwner.SIGN_OUT_DUE, StoredAccountOwner(context).scope)
        assertTrue(owner.record(null))
        assertNull(StoredAccountOwner(context).scope)
    }

    @Test
    fun pendingSubtitleOffsetWritesAreDroppedAcrossAccountBoundary() = runTest {
        val dataDb = VelvetDataDatabase.createInMemory(context)
        try {
            val store = SubtitleOffsetStore(dataDb.subtitleOffsetDao())
            val ioDispatcher = StandardTestDispatcher(testScheduler)
            var localStoresOpen = true
            var session = 1
            val guarded = GuardedSubtitleOffsetRepository(
                stored = store,
                open = { localStoresOpen },
                session = { session },
                io = ioDispatcher,
            )
            val keyExisting = SubtitleOffsetKey.of(
                titleId = "movie:tt1111111",
                videoId = "tt1111111",
                source = StreamSource.DirectHttp("https://cdn.invalid/movie.mkv"),
                trackKey = "embedded:0",
            )
            val keyA = keyExisting.copy(trackKey = "embedded:1")
            val keyB = keyExisting.copy(trackKey = "embedded:2")

            // 0. Sanity check: a normal direct write in session 1 persists (not unconditionally discarded).
            val liveWrite = launch { guarded.set(keyExisting, 250L) }
            runCurrent()
            liveWrite.join()
            assertEquals("direct write in active session must persist", 250L, store.get(keyExisting))

            // 1. Account A opens a player (scoped handle) and starts a direct write in session 1,
            //    capturing session 1 eagerly via UNDISPATCHED and pausing before IO touches Room.
            val accountAHandle = guarded.scoped()
            val pendingDirectWrite = launch(start = CoroutineStart.UNDISPATCHED) { guarded.set(keyA, 500L) }

            // 2. Account A signs out, storage is wiped, and Account B is active BEFORE pendingDirectWrite resumes.
            localStoresOpen = false
            session = 2
            store.clear()
            localStoresOpen = true
            runCurrent()
            pendingDirectWrite.join()

            // 3. Stale scoped handle from Account A also attempts a delayed write after Account B is active.
            accountAHandle.set(keyB, -400L)
            runCurrent()

            assertEquals("pending direct write from Account A must not land in Account B", 0L, store.get(keyA))
            assertEquals("stale scoped handle write from Account A must not land in Account B", 0L, store.get(keyB))

            // 4. wipe() holds the mutex so a concurrent session-2 write waits until wipe completes.
            val wipeEntered = CompletableDeferred<Unit>()
            val releaseWipe = CompletableDeferred<Unit>()
            val wipeJob = launch {
                guarded.wipe {
                    wipeEntered.complete(Unit)
                    releaseWipe.await()
                    store.clear()
                }
            }
            val accountBHandle = guarded.scoped()
            val bWrite = launch { accountBHandle.set(keyA, 300L) }
            runCurrent()
            assertTrue("wipe must hold the mutex before B's write runs", wipeEntered.isCompleted)
            assertEquals("B's write must wait for wipe mutex", 0L, store.get(keyA))
            releaseWipe.complete(Unit)
            runCurrent()
            wipeJob.join()
            bWrite.join()
            assertEquals(300L, store.get(keyA))
        } finally {
            dataDb.close()
        }
    }

    @Test
    fun pendingTrackMemoryWritesAreDroppedAcrossAccountBoundary() = runTest {
        val dataDb = VelvetDataDatabase.createInMemory(context)
        try {
            val store = TitleTrackMemoryStore(dataDb.titleTrackMemoryDao())
            val ioDispatcher = StandardTestDispatcher(testScheduler)
            var localStoresOpen = true
            var session = 1
            val guarded = GuardedTrackMemoryRepository(
                stored = store,
                open = { localStoresOpen },
                session = { session },
                io = ioDispatcher,
            )
            val audioA = AudioMemory(language = "ja", codec = "audio/eac3", channelCount = 6, label = "Japanese", role = AudioRole.STANDARD, ordinal = 0)
            val subA = SubtitleMemory.Track(language = "pl", forced = false, hearingImpaired = false, label = "Polish", ordinal = 1)
            val audioB = AudioMemory(language = "en", codec = "audio/true-hd", channelCount = 8, label = "English", role = AudioRole.STANDARD, ordinal = 0)

            // 0. Sanity check: a normal direct write in session 1 persists.
            val liveWrite = launch { guarded.rememberAudio("movie:existing", audioA) }
            runCurrent()
            liveWrite.join()
            assertEquals("direct write in active session must persist", audioA, store.get("movie:existing")?.audio)

            // 1. Account A opens a player (scoped handle) and starts direct writes in session 1,
            //    pausing before IO touches Room.
            val accountAHandle = guarded.scoped()
            val pendingAudioWrite = launch(start = CoroutineStart.UNDISPATCHED) { guarded.rememberAudio("movie:a", audioA) }
            val pendingSubWrite = launch(start = CoroutineStart.UNDISPATCHED) { guarded.rememberSubtitle("movie:a", subA) }

            // 2. Account A signs out, storage is wiped, and Account B is active BEFORE pending writes resume.
            localStoresOpen = false
            session = 2
            store.clear()
            localStoresOpen = true
            runCurrent()
            pendingAudioWrite.join()
            pendingSubWrite.join()

            // 3. Stale scoped handle from Account A attempts delayed writes after Account B is active.
            accountAHandle.rememberAudio("movie:b", audioA)
            accountAHandle.rememberSubtitle("movie:b", subA)
            runCurrent()

            assertNull("pending direct track memory from Account A must not land in Account B", store.get("movie:a"))
            assertNull("stale scoped handle track memory from Account A must not land in Account B", store.get("movie:b"))

            // 4. wipe() holds the mutex so a concurrent session-2 write waits until wipe completes.
            val wipeEntered = CompletableDeferred<Unit>()
            val releaseWipe = CompletableDeferred<Unit>()
            val wipeJob = launch {
                guarded.wipe {
                    wipeEntered.complete(Unit)
                    releaseWipe.await()
                    store.clear()
                }
            }
            val accountBHandle = guarded.scoped()
            val bWrite = launch { accountBHandle.rememberAudio("movie:b", audioB) }
            runCurrent()
            assertTrue("wipe must hold the mutex before B's write runs", wipeEntered.isCompleted)
            assertNull("B's write must wait for wipe mutex", store.get("movie:b"))
            releaseWipe.complete(Unit)
            runCurrent()
            wipeJob.join()
            bWrite.join()
            assertEquals(audioB, store.get("movie:b")?.audio)
        } finally {
            dataDb.close()
        }
    }

    @Test
    fun wipeLocalDataStillClearsWatchNextWhenResumeDatabaseFails() = runTest {
        val brokenDb = Room.inMemoryDatabaseBuilder(context, VelvetDatabase::class.java).allowMainThreadQueries().build()
        try {
            val brokenResume = ResumeStorage(brokenDb)
            val picks = StoredSourcePicks(context, open = { true }, session = { 1 })
            val tables = ResumeTables(brokenResume.rows, open = { true }, session = { 1 })
            publisher.sync(listOf(card("movie:prev-viewer")))
            assertEquals(1, launcher.rows.size)

            // Simulate resume database failure while launcher Watch Next is available.
            brokenDb.openHelper.writableDatabase.execSQL("DROP TABLE playback_resume")
            val wiped = wipeLocalData(picks, tables, brokenResume, publisher)

            assertFalse("failed resume wipe keeps wipe pending", wiped)
            assertTrue("Watch Next cards must still be cleared when resume DB fails", launcher.rows.isEmpty())
        } finally {
            brokenDb.close()
        }
    }
}
