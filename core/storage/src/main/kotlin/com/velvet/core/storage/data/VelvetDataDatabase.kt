package com.velvet.core.storage.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

/**
 * Cache-first Room database for Milestone 2 (addons, catalogs, meta, library, watchlist,
 * personal lists, offline write queue, completed scrobbles, and sync timestamps).
 * Kept separate from Milestone 1's frozen `VelvetDatabase` (`velvet.db`).
 */
@Database(
    entities = [
        InstalledAddonEntity::class,
        CatalogCacheEntity::class,
        MetaCacheEntity::class,
        LibraryItemEntity::class,
        WatchlistItemEntity::class,
        PersonalListEntity::class,
        PersonalListItemEntity::class,
        OfflineMutationEntity::class,
        CompletedScrobbleEntity::class,
        SyncMetadataEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
abstract class VelvetDataDatabase : RoomDatabase() {
    abstract fun installedAddonDao(): InstalledAddonDao
    abstract fun catalogCacheDao(): CatalogCacheDao
    abstract fun metaCacheDao(): MetaCacheDao
    abstract fun libraryItemDao(): LibraryItemDao
    abstract fun watchlistDao(): WatchlistDao
    abstract fun personalListDao(): PersonalListDao
    abstract fun offlineMutationDao(): OfflineMutationDao
    abstract fun completedScrobbleDao(): CompletedScrobbleDao
    abstract fun syncMetadataDao(): SyncMetadataDao

    companion object {
        const val DB_NAME = "velvet_data.db"

        fun create(context: Context): VelvetDataDatabase =
            Room.databaseBuilder(
                context.applicationContext,
                VelvetDataDatabase::class.java,
                DB_NAME,
            ).build()

        fun createInMemory(context: Context): VelvetDataDatabase =
            Room.inMemoryDatabaseBuilder(
                context.applicationContext,
                VelvetDataDatabase::class.java,
            ).allowMainThreadQueries().build()
    }
}
