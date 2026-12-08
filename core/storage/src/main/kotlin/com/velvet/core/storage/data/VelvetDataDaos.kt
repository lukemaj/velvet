package com.velvet.core.storage.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface InstalledAddonDao {
    @Query("SELECT * FROM installed_addons ORDER BY orderIndex ASC")
    fun observeAll(): Flow<List<InstalledAddonEntity>>

    @Query("SELECT * FROM installed_addons ORDER BY orderIndex ASC")
    suspend fun getAll(): List<InstalledAddonEntity>

    @Query("DELETE FROM installed_addons")
    suspend fun deleteAll()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(addons: List<InstalledAddonEntity>)

    @Transaction
    suspend fun replaceAll(addons: List<InstalledAddonEntity>) {
        deleteAll()
        if (addons.isNotEmpty()) {
            insertAll(addons)
        }
    }
}

@Dao
interface CatalogCacheDao {
    @Query("SELECT * FROM catalog_cache WHERE cacheKey = :cacheKey LIMIT 1")
    suspend fun get(cacheKey: String): CatalogCacheEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: CatalogCacheEntity)

    @Query("DELETE FROM catalog_cache WHERE fetchedAtMs < :olderThanMs")
    suspend fun pruneOlderThan(olderThanMs: Long)

    @Query("DELETE FROM catalog_cache")
    suspend fun deleteAll()
}

@Dao
interface MetaCacheDao {
    @Query("SELECT * FROM meta_cache WHERE cacheKey = :cacheKey LIMIT 1")
    suspend fun get(cacheKey: String): MetaCacheEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: MetaCacheEntity)

    @Query("DELETE FROM meta_cache")
    suspend fun deleteAll()
}

@Dao
interface LibraryItemDao {
    @Query("SELECT * FROM library_items ORDER BY mtimeEpochMs DESC")
    fun observeAll(): Flow<List<LibraryItemEntity>>

    @Query("SELECT * FROM library_items")
    suspend fun getAll(): List<LibraryItemEntity>

    @Query("SELECT * FROM library_items WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): LibraryItemEntity?

    @Query("SELECT id FROM library_items WHERE velvetAddedMirror = 1")
    suspend fun getVelvetAddedMirrorIds(): List<String>

    @Query("SELECT * FROM library_items WHERE velvetAddedMirror = 1 AND mirrorTraktAccountScope = :traktAccountScope")
    suspend fun getVelvetAddedMirrorsForAccount(traktAccountScope: String): List<LibraryItemEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: LibraryItemEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<LibraryItemEntity>)

    @Query("UPDATE library_items SET velvetAddedMirror = :isMirror, mirrorTraktAccountScope = :traktAccountScope, mirrorMatchedIdsJson = :matchedIdsJson WHERE id = :id")
    suspend fun setVelvetAddedMirror(
        id: String,
        isMirror: Boolean,
        traktAccountScope: String? = null,
        matchedIdsJson: String? = null,
    )

    @Query("DELETE FROM library_items")
    suspend fun deleteAll()
}

@Dao
interface WatchlistDao {
    @Query("SELECT * FROM watchlist_items ORDER BY listedAtEpochMs DESC")
    fun observeAll(): Flow<List<WatchlistItemEntity>>

    @Query("SELECT * FROM watchlist_items ORDER BY listedAtEpochMs DESC")
    suspend fun getAll(): List<WatchlistItemEntity>

    @Query("SELECT * FROM watchlist_items WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): WatchlistItemEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: WatchlistItemEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(entities: List<WatchlistItemEntity>)

    @Query("DELETE FROM watchlist_items WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM watchlist_items")
    suspend fun deleteAll()

    @Transaction
    suspend fun replaceAll(entities: List<WatchlistItemEntity>) {
        deleteAll()
        if (entities.isNotEmpty()) {
            insertAll(entities)
        }
    }
}

@Dao
interface PersonalListDao {
    @Query("SELECT * FROM personal_lists ORDER BY name ASC")
    fun observeLists(): Flow<List<PersonalListEntity>>

    @Query("SELECT * FROM personal_lists ORDER BY name ASC")
    suspend fun getLists(): List<PersonalListEntity>

    @Query("SELECT * FROM personal_lists WHERE enabledOnHome = 1 ORDER BY name ASC")
    fun observeHomeLists(): Flow<List<PersonalListEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertLists(lists: List<PersonalListEntity>)

    @Query("UPDATE personal_lists SET enabledOnHome = :enabled WHERE id = :listId")
    suspend fun setEnabledOnHome(listId: String, enabled: Boolean)

    @Query("DELETE FROM personal_lists WHERE id NOT IN (:keepIds)")
    suspend fun deleteListsNotIn(keepIds: List<String>)

    @Query("DELETE FROM personal_lists")
    suspend fun deleteAllLists()

    @Query("SELECT * FROM personal_list_items WHERE listId = :listId ORDER BY rank ASC")
    fun observeItems(listId: String): Flow<List<PersonalListItemEntity>>

    @Query("SELECT * FROM personal_list_items WHERE listId = :listId ORDER BY rank ASC")
    suspend fun getItems(listId: String): List<PersonalListItemEntity>

    @Query("DELETE FROM personal_list_items WHERE listId = :listId")
    suspend fun deleteItemsForList(listId: String)

    @Query("DELETE FROM personal_list_items")
    suspend fun deleteAllItems()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertItems(items: List<PersonalListItemEntity>)

    @Transaction
    suspend fun replaceItemsForList(listId: String, items: List<PersonalListItemEntity>) {
        deleteItemsForList(listId)
        if (items.isNotEmpty()) {
            insertItems(items)
        }
    }
}

@Dao
interface OfflineMutationDao {
    @Query("SELECT * FROM offline_mutations ORDER BY createdAtMs ASC, id ASC")
    suspend fun getAllPending(): List<OfflineMutationEntity>

    @Query("SELECT * FROM offline_mutations WHERE accountScope = :accountScope ORDER BY createdAtMs ASC, id ASC")
    suspend fun getPendingForAccount(accountScope: String): List<OfflineMutationEntity>

    @Query("SELECT COUNT(*) FROM offline_mutations")
    fun observePendingCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM offline_mutations")
    suspend fun getPendingCount(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: OfflineMutationEntity): Long

    @Query(
        "SELECT * FROM offline_mutations WHERE accountScope = :accountScope AND mutationType = :mutationType AND dedupeKey = :dedupeKey ORDER BY id DESC LIMIT 1",
    )
    suspend fun findByDedupeKey(
        accountScope: String,
        mutationType: String,
        dedupeKey: String,
    ): OfflineMutationEntity?

    @Query(
        "SELECT * FROM offline_mutations WHERE accountScope = :accountScope AND mutationType IN (:mutationTypes) AND dedupeKey = :dedupeKey ORDER BY id DESC LIMIT 1",
    )
    suspend fun findLatestForDedupeKey(
        accountScope: String,
        mutationTypes: List<String>,
        dedupeKey: String,
    ): OfflineMutationEntity?

    @Query("SELECT * FROM offline_mutations WHERE id = :id LIMIT 1")
    suspend fun findById(id: Long): OfflineMutationEntity?

    @Query("UPDATE offline_mutations SET payloadJson = :payloadJson, attemptCount = :attemptCount WHERE id = :id")
    suspend fun updatePayloadAndAttempt(id: Long, payloadJson: String, attemptCount: Int)

    @Query(
        "DELETE FROM offline_mutations WHERE accountScope = :accountScope AND mutationType = :mutationType AND dedupeKey = :dedupeKey",
    )
    suspend fun deleteByDedupeKey(accountScope: String, mutationType: String, dedupeKey: String)

    @Query(
        "DELETE FROM offline_mutations WHERE accountScope = :accountScope AND mutationType = :mutationType AND dedupeKey = :dedupeKey AND id <= :maxId",
    )
    suspend fun deleteByDedupeKeyUpToId(
        accountScope: String,
        mutationType: String,
        dedupeKey: String,
        maxId: Long,
    )

    @Query("DELETE FROM offline_mutations WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM offline_mutations WHERE mutationType IN (:types)")
    suspend fun deleteByMutationTypes(types: List<String>)

    @Query("DELETE FROM offline_mutations WHERE accountScope = :accountScope")
    suspend fun deleteByAccountScope(accountScope: String)

    @Query("UPDATE offline_mutations SET attemptCount = attemptCount + 1, lastError = :error WHERE id = :id")
    suspend fun recordFailure(id: Long, error: String)

    @Query("DELETE FROM offline_mutations")
    suspend fun deleteAll()

    @Transaction
    suspend fun enqueueReplacingDedupe(entity: OfflineMutationEntity): Long {
        deleteByDedupeKey(entity.accountScope, entity.mutationType, entity.dedupeKey)
        return insert(entity)
    }
}

@Dao
interface CompletedScrobbleDao {
    @Query("SELECT idempotencyKey FROM completed_scrobbles")
    suspend fun getAllKeys(): List<String>

    @Query("SELECT EXISTS(SELECT 1 FROM completed_scrobbles WHERE idempotencyKey = :key)")
    suspend fun exists(key: String): Boolean

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(entity: CompletedScrobbleEntity)

    @Query("DELETE FROM completed_scrobbles")
    suspend fun deleteAll()
}

@Dao
interface ConsumedTraktHistoryDao {
    @Query("SELECT historyKey FROM consumed_trakt_history WHERE accountScope = :accountScope")
    suspend fun getKeysForAccount(accountScope: String): List<String>

    @Query("SELECT EXISTS(SELECT 1 FROM consumed_trakt_history WHERE historyKey = :historyKey)")
    suspend fun exists(historyKey: String): Boolean

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(entity: ConsumedTraktHistoryEntity)

    @Query("DELETE FROM consumed_trakt_history")
    suspend fun deleteAll()
}

@Dao
interface PendingEpisodeWatchIntentDao {
    @Query("SELECT * FROM pending_episode_watch_intents WHERE accountScope = :accountScope AND itemId = :itemId ORDER BY updatedAtMs ASC")
    suspend fun getForItem(accountScope: String, itemId: String): List<PendingEpisodeWatchIntentEntity>

    @Query("SELECT * FROM pending_episode_watch_intents WHERE accountScope = :accountScope ORDER BY updatedAtMs ASC")
    suspend fun getForAccount(accountScope: String): List<PendingEpisodeWatchIntentEntity>

    @Query("SELECT * FROM pending_episode_watch_intents ORDER BY updatedAtMs ASC")
    suspend fun getAll(): List<PendingEpisodeWatchIntentEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: PendingEpisodeWatchIntentEntity)

    @Query("DELETE FROM pending_episode_watch_intents WHERE compositeKey = :compositeKey")
    suspend fun deleteByKey(compositeKey: String)

    @Query("DELETE FROM pending_episode_watch_intents WHERE accountScope = :accountScope AND itemId = :itemId")
    suspend fun deleteForItem(accountScope: String, itemId: String)

    @Query("DELETE FROM pending_episode_watch_intents")
    suspend fun deleteAll()
}

@Dao
interface SyncMetadataDao {
    @Query("SELECT * FROM sync_metadata WHERE `key` = :key LIMIT 1")
    suspend fun get(key: String): SyncMetadataEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: SyncMetadataEntity)

    @Query("DELETE FROM sync_metadata WHERE `key` = :key")
    suspend fun deleteByKey(key: String)

    @Query("DELETE FROM sync_metadata")
    suspend fun deleteAll()
}
