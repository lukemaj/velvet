package com.velvet.tv.app

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.PlaybackResumeRecord
import com.velvet.core.model.StreamSource
import com.velvet.core.storage.PlaybackResumeStore
import com.velvet.core.storage.VelvetDatabase
import com.velvet.feature.api.SourcePick
import com.velvet.tv.app.data.Fixture
import com.velvet.tv.app.data.Fixture.Companion.noUser
import com.velvet.tv.app.data.Fixture.Companion.signedInAs
import com.velvet.tv.app.data.ResumeStorage
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What the app keeps on the TV for an account, on the real storage: the Room
 * resume table and the stored source picks, wired to the adapter the way
 * [AppGraph] wires them.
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
    private val background = CoroutineScope(Dispatchers.IO)

    @After
    fun close() = database.close()

    private suspend fun seedLegacyRow(key: String) = rawTable.save(
        PlaybackResumeRecord(
            contentKey = key,
            source = StreamSource.DirectHttp(url = "https://media.invalid/film.mkv?token=SECRET-TOKEN", requestHeaders = mapOf("Authorization" to "Bearer SECRET-HEADER")),
            positionMs = 61_000L, durationMs = 7_200_000L, updatedAtMs = 5L, lastResolvedUrl = "http://server.invalid:11470/SECRET-RESOLVED/0",
        ),
    )

    @Test
    fun startUpCleansEveryRowAnEarlierBuildLeftNotOnlyTheNewest() = runTest {
        seedLegacyRow("older")
        seedLegacyRow("newer")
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

    /** Holds back whatever is launched on it until the test lets it go. */
    private class HeldDispatcher : CoroutineDispatcher() {
        private val waiting = ArrayList<Runnable>()
        private var released = false

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            synchronized(waiting) {
                if (!released) {
                    waiting += block
                    return
                }
            }
            Dispatchers.IO.dispatch(context, block)
        }

        fun release() {
            val go = synchronized(waiting) {
                released = true
                waiting.toList().also { waiting.clear() }
            }
            go.forEach { Dispatchers.IO.dispatch(EmptyCoroutineContext, it) }
        }
    }

    private class Stored(val picks: StoredSourcePicks, val jobs: MutableList<Job> = mutableListOf())

    /** The adapter with the app's own clean-up behind it. */
    private fun kotlinx.coroutines.test.TestScope.app(
        startAs: com.velvet.core.model.AccountState = signedInAs("user-a"),
        background: CoroutineScope = this@AccountStorageTest.background,
    ): Pair<Fixture, Stored> {
        lateinit var fixture: Fixture
        val stored = Stored(StoredSourcePicks(context) { fixture.real.accountScope })
        fixture = Fixture(
            backgroundScope, UnconfinedTestDispatcher(testScheduler),
            onAccountGone = { departing -> stored.jobs += accountGone(departing, stored.picks, resume, background) },
            owner = StoredAccountOwner(context), startAs = startAs,
        )
        return fixture to stored
    }

    /** A resume key as the player builds it: the account's scope comes first. */
    private fun keyOf(f: Fixture, title: String) = "${f.real.accountScope}|$title|source|server"

    @Test
    fun signingOutDeletesResumeRowsAndRememberedPicks() = runTest {
        val (f, stored) = app()
        val keys = listOf(keyOf(f, "movie:x"), keyOf(f, "movie:y"))
        keys.forEach { seedLegacyRow(it) }
        stored.picks.remember("movie:x", SourcePick("ab12", "group"))
        assertNotNull(stored.picks.pickFor("movie:x"))

        f.account.value = noUser
        f.real.signedOut()
        stored.jobs.joinAll()

        assertEquals(emptyList<String>(), keys.filter { rawTable.get(it) != null })
        // Read as the account that stored it, to see the entry itself is gone.
        f.account.value = signedInAs("user-a")
        assertNull(stored.picks.pickFor("movie:x"))
    }

    @Test
    fun anAccountThatCannotBeReadForAWhileKeepsItsRowsAndPicks() = runTest {
        val (f, stored) = app()
        val keys = listOf(keyOf(f, "movie:x"), keyOf(f, "movie:y"))
        keys.forEach { seedLegacyRow(it) }
        stored.picks.remember("movie:x", SourcePick("ab12", "group"))

        // No user is reported, though nobody signed out; then the same user is back.
        f.account.value = noUser
        assertNull("while unknown, the account's picks are out of reach", stored.picks.pickFor("movie:x"))
        f.account.value = signedInAs("user-a")
        stored.jobs.joinAll()

        assertEquals(keys, keys.filter { rawTable.get(it) != null })
        assertEquals(SourcePick("ab12", "group"), stored.picks.pickFor("movie:x"))
    }

    @Test
    fun aDifferentUserAfterARestartFindsNothingOfTheLastOne() = runTest {
        val (first, stored) = app()
        val keyOfA = keyOf(first, "movie:x")
        seedLegacyRow(keyOfA)
        stored.picks.remember("movie:x", SourcePick("ab12", "group"))
        assertEquals("the TV knows whose data it holds", first.real.accountScope, StoredAccountOwner(context).scope)

        // The app starts again and finds another user signed in. No sign-out was ever seen.
        val (_, afterRestart) = app(startAs = signedInAs("user-b"))
        afterRestart.jobs.joinAll()

        assertNull(rawTable.get(keyOfA))
        assertEquals(0, context.getSharedPreferences("source_picks", Context.MODE_PRIVATE).all.size)
    }

    @Test
    fun aCleanUpThatRunsLateDeletesOnlyTheAccountThatLeft() = runTest {
        // The app's clean-up work is held back, as on a TV whose disk is busy.
        val held = HeldDispatcher()
        val (f, stored) = app(background = CoroutineScope(held))
        val keyOfA = keyOf(f, "movie:x")
        seedLegacyRow(keyOfA)
        stored.picks.remember("movie:x", SourcePick("ab12", "group-a"))

        // B takes A's place. The adapter asks for A's data to be deleted; that is queued.
        f.account.value = signedInAs("user-b")
        assertEquals(1, stored.jobs.size)
        // Before it runs, B plays something and picks a source.
        val keyOfB = keyOf(f, "movie:x")
        seedLegacyRow(keyOfB)
        stored.picks.remember("movie:x", SourcePick("cd34", "group-b"))
        assertNotNull("the clean-up really has not run", rawTable.get(keyOfA))

        held.release()
        stored.jobs.joinAll()

        assertNull("A's position is gone", rawTable.get(keyOfA))
        assertNotNull("B's position survives", rawTable.get(keyOfB))
        assertEquals("and so does B's pick", SourcePick("cd34", "group-b"), stored.picks.pickFor("movie:x"))
        assertEquals("A's pick is gone", 1, context.getSharedPreferences("source_picks", Context.MODE_PRIVATE).all.size)
    }
}
