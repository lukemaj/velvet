package com.velvet.core.storage

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface PlaybackResumeDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: PlaybackResumeEntity)

    @Query("SELECT * FROM playback_resume WHERE contentKey = :contentKey LIMIT 1")
    suspend fun getByContentKey(contentKey: String): PlaybackResumeEntity?

    @Query("SELECT * FROM playback_resume ORDER BY updatedAtMs DESC LIMIT 1")
    suspend fun getMostRecent(): PlaybackResumeEntity?

    @Query("DELETE FROM playback_resume WHERE contentKey = :contentKey")
    suspend fun deleteByContentKey(contentKey: String)
}
