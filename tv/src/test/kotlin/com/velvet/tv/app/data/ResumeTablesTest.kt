package com.velvet.tv.app.data

import com.velvet.core.storage.PlaybackResumeDao
import com.velvet.core.storage.PlaybackResumeEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Which resume table a player engine is handed, and what becomes of what it writes. */
@OptIn(ExperimentalCoroutinesApi::class)
class ResumeTablesTest {
    private val stored = TemporaryResumeRows()
    private var open = true
    private var session = 1
    private val tables = ResumeTables(stored, open = { open }, session = { session })

    private fun row(key: String, positionMs: Long = 61_000L) = PlaybackResumeEntity(key, "{}", positionMs, 7_200_000L, 5L, null)

    @Test
    fun whileTheStoresAreOpenAnEngineReadsAndWritesTheStoredTable() = runTest {
        stored.upsert(row("movie:x"))
        val engine = tables.forEngine()
        assertEquals(61_000L, engine.getByContentKey("movie:x")?.positionMs)
        engine.upsert(row("movie:y", 5_000L))
        assertEquals(5_000L, stored.getByContentKey("movie:y")?.positionMs)
    }

    @Test
    fun whileTheStoresAreShutAnEngineSeesNothingStoredAndAddsNothingToIt() = runTest {
        stored.upsert(row("movie:x"))
        // Nobody is known to be signed in, or a wipe is outstanding.
        open = false
        val engine = tables.forEngine()

        assertNull("the position stored for an account is not handed out", engine.getByContentKey("movie:x"))
        assertNull(engine.getMostRecent())
        engine.upsert(row("movie:y", 5_000L))
        assertNull("and nothing is put beside it", stored.getByContentKey("movie:y"))
        // What it wrote it can read back for as long as the stores stay shut, and so can the next engine.
        assertEquals(5_000L, tables.forEngine().getByContentKey("movie:y")?.positionMs)

        // The next account session starts from nothing.
        session = 2
        assertNull(tables.forEngine().getByContentKey("movie:y"))
    }

    @Test
    fun whatAnEngineWritesAfterItsAccountLeftIsDropped() = runTest {
        val engine = tables.forEngine()
        engine.upsert(row("movie:x"))
        assertEquals(61_000L, stored.getByContentKey("movie:x")?.positionMs)

        // The account signs out: the session moves on, and the table is wiped.
        session = 2
        tables.wipe { stored.clear() }

        // The player that was still closing saves its last position now.
        engine.upsert(row("movie:x", 99_000L))
        assertNull("the wiped table stays empty", stored.getByContentKey("movie:x"))
        assertNull(engine.getByContentKey("movie:x"))

        // An engine of the new session writes as usual.
        tables.forEngine().upsert(row("movie:z", 1_000L))
        assertEquals(1_000L, stored.getByContentKey("movie:z")?.positionMs)
    }

    @Test
    fun theWipeWaitsForAWriteThatIsUnderWayAndNeverRunsThroughIt() = runTest {
        // A table whose write takes as long as the test lets it.
        val writeMayFinish = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val slow = object : PlaybackResumeDao by TemporaryResumeRows() {
            override suspend fun upsert(entity: PlaybackResumeEntity) {
                events += "write begins"
                writeMayFinish.await()
                events += "write ends"
            }
        }
        val slowTables = ResumeTables(slow, open = { true }, session = { 1 })
        val write = launch { slowTables.forEngine().upsert(row("movie:x")) }
        runCurrent()
        val wipe = launch { slowTables.wipe { events += "rows deleted" } }
        runCurrent()

        assertEquals("the delete does not cut into the write", listOf("write begins"), events)
        writeMayFinish.complete(Unit)
        write.join()
        wipe.join()
        // Deleted after the write, so the row it wrote is gone too.
        assertEquals(listOf("write begins", "write ends", "rows deleted"), events)
    }
}
