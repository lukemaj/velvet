package com.velvet.tv.app.data

import com.velvet.core.storage.PlaybackResumeDao
import com.velvet.core.storage.PlaybackResumeEntity
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

class TemporaryResumeRows : PlaybackResumeDao {
    private val rows = ConcurrentHashMap<String, PlaybackResumeEntity>()
    override suspend fun upsert(entity: PlaybackResumeEntity) { rows[entity.contentKey] = entity }
    override suspend fun getByContentKey(contentKey: String): PlaybackResumeEntity? = rows[contentKey]
    override suspend fun getMostRecent(): PlaybackResumeEntity? = rows.values.maxByOrNull { it.updatedAtMs }
    override suspend fun deleteByContentKey(contentKey: String) { rows.remove(contentKey) }
    fun clear() = rows.clear()
}

class ResumeTables(
    private val stored: PlaybackResumeDao,
    private val open: () -> Boolean,
    private val session: () -> Int,
) {
    private val temporary = TemporaryResumeRows()
    private var temporaryIsOf = Int.MIN_VALUE
    private val gate = Mutex()

    @Synchronized
    fun forEngine(): PlaybackResumeDao {
        val now = session()
        if (now != temporaryIsOf) { temporary.clear(); temporaryIsOf = now }
        return Bound(if (open()) stored else temporary, now)
    }

    suspend fun wipe(deleteStored: suspend () -> Unit) = gate.withLock { deleteStored() }

    private inner class Bound(private val rows: PlaybackResumeDao, private val handedOutIn: Int) : PlaybackResumeDao {
        private val current get() = handedOutIn == session()
        override suspend fun upsert(entity: PlaybackResumeEntity) = gate.withLock { if (current) rows.upsert(entity) }
        override suspend fun getByContentKey(contentKey: String): PlaybackResumeEntity? = if (current) rows.getByContentKey(contentKey) else null
        override suspend fun getMostRecent(): PlaybackResumeEntity? = if (current) rows.getMostRecent() else null
        override suspend fun deleteByContentKey(contentKey: String) = gate.withLock { if (current) rows.deleteByContentKey(contentKey) }
    }
}
