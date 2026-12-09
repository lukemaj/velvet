package com.velvet.core.storage.data

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Adds the viewer's per-title track memory ([TitleTrackMemoryEntity]) and per-stream subtitle
 * timing ([SubtitleOffsetEntity]); every other table is untouched.
 */
val MIGRATION_2_3: Migration = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `title_track_memory` (" +
                "`titleId` TEXT NOT NULL, `audioLanguage` TEXT, `audioCodec` TEXT, `audioChannels` INTEGER, " +
                "`audioLabel` TEXT, `audioRole` TEXT, `audioOrdinal` INTEGER, `subtitleState` TEXT, " +
                "`subtitleLanguage` TEXT, `subtitleForced` INTEGER NOT NULL, " +
                "`subtitleHearingImpaired` INTEGER NOT NULL, `subtitleLabel` TEXT, " +
                "`subtitleExternal` INTEGER NOT NULL, `subtitleCommentary` INTEGER NOT NULL, " +
                "`subtitleOrdinal` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL, PRIMARY KEY(`titleId`))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `subtitle_offset` (" +
                "`titleId` TEXT NOT NULL, `videoId` TEXT NOT NULL, `sourceKey` TEXT NOT NULL, " +
                "`trackKey` TEXT NOT NULL, `offsetMs` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL, " +
                "PRIMARY KEY(`titleId`, `videoId`, `sourceKey`, `trackKey`))",
        )
    }
}

/**
 * Adds [TitleTrackMemoryEntity.subtitleExternalIdentity] so remembered addon subtitle picks
 * match by addon identity hash (`addonId|id|url`) rather than arrival/list order.
 */
val MIGRATION_3_4: Migration = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `title_track_memory` ADD COLUMN `subtitleExternalIdentity` TEXT")
    }
}

/**
 * Adds [KitsuMalCacheEntity] (`kitsu_mal_cache`) so Kitsu-to-MyAnimeList id mappings are cached
 * across playback sessions without touching viewer track memory or subtitle offsets.
 */
val MIGRATION_4_5: Migration = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `kitsu_mal_cache` (" +
                "`kitsuId` INTEGER NOT NULL, `malId` INTEGER, `updatedAtMs` INTEGER NOT NULL, " +
                "PRIMARY KEY(`kitsuId`))",
        )
    }
}
