package com.velvet.core.storage.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import com.velvet.core.model.skip.KitsuMalCache
import com.velvet.core.model.skip.KitsuMalCacheEntry

/** Cached Kitsu anime id to MyAnimeList anime id lookup; null [malId] records a confirmed absence. */
@Entity(tableName = "kitsu_mal_cache")
data class KitsuMalCacheEntity(
    @PrimaryKey val kitsuId: Long,
    val malId: Long?,
    val updatedAtMs: Long,
)

@Dao
interface KitsuMalCacheDao {
    @Query("SELECT * FROM kitsu_mal_cache WHERE kitsuId = :kitsuId LIMIT 1")
    suspend fun get(kitsuId: Long): KitsuMalCacheEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: KitsuMalCacheEntity)

    @Query("DELETE FROM kitsu_mal_cache")
    suspend fun deleteAll()
}

/** Room-backed [KitsuMalCache] so each Kitsu series is mapped to MyAnimeList at most once. */
class KitsuMalCacheStore(
    private val dao: KitsuMalCacheDao,
) : KitsuMalCache {
    override suspend fun get(kitsuId: Long): KitsuMalCacheEntry? =
        dao.get(kitsuId)?.let { KitsuMalCacheEntry(malId = it.malId, updatedAtMs = it.updatedAtMs) }

    override suspend fun put(kitsuId: Long, malId: Long?, updatedAtMs: Long) {
        dao.upsert(KitsuMalCacheEntity(kitsuId = kitsuId, malId = malId, updatedAtMs = updatedAtMs))
    }

    suspend fun clear() = dao.deleteAll()
}
