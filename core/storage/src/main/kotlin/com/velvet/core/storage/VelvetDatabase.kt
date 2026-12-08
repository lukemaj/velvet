package com.velvet.core.storage

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [PlaybackResumeEntity::class],
    version = 1,
    exportSchema = false,
)
abstract class VelvetDatabase : RoomDatabase() {
    abstract fun playbackResumeDao(): PlaybackResumeDao

    companion object {
        const val DB_NAME = "velvet.db"

        fun create(context: Context): VelvetDatabase =
            Room.databaseBuilder(
                context.applicationContext,
                VelvetDatabase::class.java,
                DB_NAME,
            ).build()
    }
}
