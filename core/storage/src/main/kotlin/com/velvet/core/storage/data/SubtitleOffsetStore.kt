package com.velvet.core.storage.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.velvet.core.model.subtitles.SubtitleOffsetKey

/** Subtitle timing adjustment for one [SubtitleOffsetKey]; positive shows subtitles later. */
@Entity(tableName = "subtitle_offset", primaryKeys = ["titleId", "videoId", "sourceKey", "trackKey"])
data class SubtitleOffsetEntity(
    val titleId: String,
    val videoId: String,
    val sourceKey: String,
    val trackKey: String,
    val offsetMs: Long,
    val updatedAtMs: Long,
)

@Dao
interface SubtitleOffsetDao {
    @Query("SELECT offsetMs FROM subtitle_offset WHERE titleId = :titleId AND videoId = :videoId AND sourceKey = :sourceKey AND trackKey = :trackKey LIMIT 1")
    suspend fun get(titleId: String, videoId: String, sourceKey: String, trackKey: String): Long?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: SubtitleOffsetEntity)

    @Query(
        "DELETE FROM subtitle_offset WHERE titleId = :titleId AND videoId = :videoId AND sourceKey = :sourceKey " +
            "AND trackKey = :trackKey",
    )
    suspend fun delete(titleId: String, videoId: String, sourceKey: String, trackKey: String)

    @Query("DELETE FROM subtitle_offset")
    suspend fun deleteAll()
}

/** Reads and writes subtitle offsets; zero means no adjustment and is stored as no row. */
class SubtitleOffsetStore(
    private val dao: SubtitleOffsetDao,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    suspend fun get(key: SubtitleOffsetKey): Long = dao.get(key.titleId, key.videoId, key.sourceKey, key.trackKey) ?: 0L

    suspend fun set(key: SubtitleOffsetKey, offsetMs: Long) {
        if (offsetMs == 0L) {
            dao.delete(key.titleId, key.videoId, key.sourceKey, key.trackKey)
        } else {
            dao.upsert(SubtitleOffsetEntity(key.titleId, key.videoId, key.sourceKey, key.trackKey, offsetMs, nowMs()))
        }
    }

    suspend fun clear() = dao.deleteAll()
}
