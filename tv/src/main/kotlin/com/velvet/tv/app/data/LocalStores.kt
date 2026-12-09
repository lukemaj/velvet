package com.velvet.tv.app.data

import com.velvet.core.storage.PlaybackResumeDao
import com.velvet.core.storage.PlaybackResumeEntity
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/** A resume table that lives in memory and is gone with the process, or sooner. */
class TemporaryResumeRows : PlaybackResumeDao {
    private val rows = ConcurrentHashMap<String, PlaybackResumeEntity>()
    override suspend fun upsert(entity: PlaybackResumeEntity) {
        rows[entity.contentKey] = entity
    }
    override suspend fun getByContentKey(contentKey: String): PlaybackResumeEntity? = rows[contentKey]
    override suspend fun getMostRecent(): PlaybackResumeEntity? = rows.values.maxByOrNull { it.updatedAtMs }
    override suspend fun deleteByContentKey(contentKey: String) {
        rows.remove(contentKey)
    }
    fun clear() = rows.clear()
}

/**
 * Hands each player engine the resume table it may use, and guards the wipe.
 *
 * While the stored table may be used ([open]) an engine gets that one.
 * Otherwise (nobody is known to be signed in, or a wipe is outstanding) it
 * gets a throwaway table: nothing stored is read and nothing is added to it.
 * The throwaway table lasts one account session and starts empty in the next.
 *
 * Either way the table an engine gets belongs to the account session it was
 * handed out in ([session]). Once the session has changed, whatever that
 * engine still writes is dropped: a player that saves its last position a
 * moment after a sign-out cannot put a row back into a table that was just wiped.
 */
class ResumeTables(
    private val stored: PlaybackResumeDao,
    private val open: () -> Boolean,
    private val session: () -> Int,
) {
    private val temporary = TemporaryResumeRows()
    private var temporaryIsOf = Int.MIN_VALUE

    // A write and the wipe never interleave: a write is either finished before the wipe deletes, or dropped.
    private val gate = Mutex()

    /** The table for an engine starting now. */
    @Synchronized
    fun forEngine(): PlaybackResumeDao {
        val now = session()
        if (now != temporaryIsOf) {
            temporary.clear()
            temporaryIsOf = now
        }
        return Bound(if (open()) stored else temporary, now)
    }

    /** Deletes the stored rows with [deleteStored], under the same lock every write takes. */
    suspend fun wipe(deleteStored: suspend () -> Unit) = gate.withLock { deleteStored() }

    private inner class Bound(private val rows: PlaybackResumeDao, private val handedOutIn: Int) : PlaybackResumeDao {
        private val current get() = handedOutIn == session()

        override suspend fun upsert(entity: PlaybackResumeEntity) = gate.withLock { if (current) rows.upsert(entity) }
        override suspend fun getByContentKey(contentKey: String): PlaybackResumeEntity? = if (current) rows.getByContentKey(contentKey) else null
        override suspend fun getMostRecent(): PlaybackResumeEntity? = if (current) rows.getMostRecent() else null
        override suspend fun deleteByContentKey(contentKey: String) = gate.withLock { if (current) rows.deleteByContentKey(contentKey) }
    }
}
