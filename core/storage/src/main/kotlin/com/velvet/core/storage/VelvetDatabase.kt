package com.velvet.core.storage

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [PlaybackResumeEntity::class],
    version = 2,
    exportSchema = false,
)
abstract class VelvetDatabase : RoomDatabase() {
    abstract fun playbackResumeDao(): PlaybackResumeDao

    companion object {
        const val DB_NAME = "velvet.db"

        /**
         * Makes `playback_resume.durationMs` nullable so viewer-initiated saves before duration is
         * known are persisted with NULL instead of skipped or written as 0. Existing rows stay.
         */
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE `playback_resume_new` (" +
                        "`contentKey` TEXT NOT NULL, `streamSourceJson` TEXT NOT NULL, " +
                        "`positionMs` INTEGER NOT NULL, `durationMs` INTEGER, " +
                        "`updatedAtMs` INTEGER NOT NULL, `lastResolvedUrl` TEXT, " +
                        "PRIMARY KEY(`contentKey`))",
                )
                db.execSQL(
                    "INSERT INTO `playback_resume_new` " +
                        "(`contentKey`, `streamSourceJson`, `positionMs`, `durationMs`, `updatedAtMs`, `lastResolvedUrl`) " +
                        "SELECT `contentKey`, `streamSourceJson`, `positionMs`, " +
                        "CASE WHEN `durationMs` > 0 THEN `durationMs` ELSE NULL END, " +
                        "`updatedAtMs`, `lastResolvedUrl` FROM `playback_resume`",
                )
                db.execSQL("DROP TABLE `playback_resume`")
                db.execSQL("ALTER TABLE `playback_resume_new` RENAME TO `playback_resume`")
            }
        }

        val MIGRATIONS: Array<Migration> = arrayOf(MIGRATION_1_2)

        fun create(context: Context): VelvetDatabase =
            Room.databaseBuilder(
                context.applicationContext,
                VelvetDatabase::class.java,
                DB_NAME,
            ).addMigrations(*MIGRATIONS).build()
    }
}
