package com.velvet.core.storage.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration

/**
 * Cache-first Room database for Milestone 2 (addons, catalogs, meta, library, watchlist,
 * personal lists, offline write queue, completed scrobbles, and sync timestamps).
 * Kept separate from Milestone 1's frozen `VelvetDatabase` (`velvet.db`).
 *
 * Schema versioning policy: pre-release versions without a path in [MIGRATIONS] fall back to
 * [RoomDatabase.Builder.fallbackToDestructiveMigration], because those tables hold only caches and
 * queues (credentials live in [SecureCredentialsStore]). Version 3 adds the per-title track memory
 * and per-stream subtitle offsets, which are the viewer's own choices, so they arrive through
 * [MIGRATION_2_3]. Every version bump from 3 on needs an explicit [Migration] from the version
 * before, even one that only touches a cache: without a path the destructive fallback wipes those
 * tables too. Room schema
 * export (`ksp { arg("room.schemaLocation", ...) }`) will be enabled in `:core:storage/build.gradle.kts`
 * once Milestone 1 unfreezes existing build files.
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
        ConsumedTraktHistoryEntity::class,
        SyncMetadataEntity::class,
        TitleTrackMemoryEntity::class,
        SubtitleOffsetEntity::class,
        KitsuMalCacheEntity::class,
    ],
    version = 5,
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
    abstract fun consumedTraktHistoryDao(): ConsumedTraktHistoryDao
    abstract fun syncMetadataDao(): SyncMetadataDao
    abstract fun titleTrackMemoryDao(): TitleTrackMemoryDao
    abstract fun subtitleOffsetDao(): SubtitleOffsetDao
    abstract fun kitsuMalCacheDao(): KitsuMalCacheDao

    companion object {
        const val DB_NAME = "velvet_data.db"
        val MIGRATIONS: Array<Migration> = arrayOf(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)

        fun create(context: Context): VelvetDataDatabase =
            Room.databaseBuilder(
                context.applicationContext,
                VelvetDataDatabase::class.java,
                DB_NAME,
            )
                .addMigrations(*MIGRATIONS)
                // Pre-release only: real schema migrations start at the first release.
                .fallbackToDestructiveMigration()
                .build()

        fun createInMemory(context: Context): VelvetDataDatabase =
            Room.inMemoryDatabaseBuilder(
                context.applicationContext,
                VelvetDataDatabase::class.java,
            ).allowMainThreadQueries().build()
    }
}
