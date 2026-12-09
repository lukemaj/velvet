package com.velvet.core.storage.data

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Adds the viewer's per-series track memory ([SeriesTrackMemoryEntity]) and per-stream subtitle
 * timing ([SubtitleOffsetEntity]); every other table is untouched.
 */
val MIGRATION_2_3: Migration = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `series_track_memory` (" +
                "`seriesId` TEXT NOT NULL, `audioLanguage` TEXT, `subtitleState` TEXT, " +
                "`subtitleLanguage` TEXT, `subtitleForced` INTEGER NOT NULL, " +
                "`subtitleHearingImpaired` INTEGER NOT NULL, `subtitleLabel` TEXT, " +
                "`updatedAtMs` INTEGER NOT NULL, PRIMARY KEY(`seriesId`))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `subtitle_offset` (" +
                "`titleId` TEXT NOT NULL, `videoId` TEXT NOT NULL, `sourceKey` TEXT NOT NULL, " +
                "`offsetMs` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL, " +
                "PRIMARY KEY(`titleId`, `videoId`, `sourceKey`))",
        )
    }
}
