package com.velvet.core.storage.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.tracks.SeriesTrackMemory
import com.velvet.core.model.tracks.SubtitleMemory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SeriesTrackMemoryStoreTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun audioAndSubtitleChoicesAreRememberedIndependently() = runBlocking {
        val db = VelvetDataDatabase.createInMemory(context)
        try {
            var clock = 1_000L
            val store = SeriesTrackMemoryStore(db.seriesTrackMemoryDao()) { clock }
            assertNull(store.get("tt0000001"))

            store.rememberAudio("tt0000001", "ja")
            assertEquals(SeriesTrackMemory(audioLanguage = "ja"), store.get("tt0000001"))

            clock = 2_000L
            val full = SubtitleMemory.Track("en", forced = false, hearingImpaired = true, label = "English SDH")
            store.rememberSubtitle("tt0000001", full)
            assertEquals(SeriesTrackMemory("ja", full), store.get("tt0000001"))

            store.rememberSubtitle("tt0000001", SubtitleMemory.Off)
            assertEquals(SeriesTrackMemory("ja", SubtitleMemory.Off), store.get("tt0000001"))

            store.rememberAudio("tt0000001", "en")
            assertEquals(SeriesTrackMemory("en", SubtitleMemory.Off), store.get("tt0000001"))
            assertEquals(2_000L, db.seriesTrackMemoryDao().get("tt0000001")?.updatedAtMs)

            store.rememberSubtitle("kitsu:1", SubtitleMemory.Track(null, forced = true, hearingImpaired = false, label = null))
            assertEquals(
                SeriesTrackMemory(null, SubtitleMemory.Track(null, true, false, null)),
                store.get("kitsu:1"),
            )
            assertEquals(SeriesTrackMemory("en", SubtitleMemory.Off), store.get("tt0000001"))

            store.forget("tt0000001")
            assertNull(store.get("tt0000001"))
        } finally {
            db.close()
        }
    }

    @Test
    fun version2DatabaseMigratesKeepingItsRowsAndGainsTheMemoryTable() = runBlocking {
        val name = "velvet_data_migration_2_3_test.db"
        context.deleteDatabase(name)
        // Build the current schema, then turn the file back into version 2: no memory table, user_version 2.
        Room.databaseBuilder(context, VelvetDataDatabase::class.java, name).build().apply {
            withContext(Dispatchers.IO) {
                syncMetadataDao().upsert(SyncMetadataEntity("kept_across_migration", "v2", 500L))
            }
            close()
        }
        SQLiteDatabase.openDatabase(context.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READWRITE).apply {
            execSQL("DROP TABLE series_track_memory")
            version = 2
            close()
        }

        // No destructive fallback: opening succeeds only through MIGRATION_2_3, and Room checks the
        // migrated table against the entity.
        val migrated = Room.databaseBuilder(context, VelvetDataDatabase::class.java, name)
            .addMigrations(*VelvetDataDatabase.MIGRATIONS)
            .build()
        try {
            withContext(Dispatchers.IO) {
                assertEquals("v2", migrated.syncMetadataDao().get("kept_across_migration")?.value)
                val store = SeriesTrackMemoryStore(migrated.seriesTrackMemoryDao())
                store.rememberAudio("tt0000002", "de")
                assertEquals(SeriesTrackMemory(audioLanguage = "de"), store.get("tt0000002"))
            }
            assertEquals(3, migrated.openHelper.readableDatabase.version)
        } finally {
            migrated.close()
            context.deleteDatabase(name)
        }
    }
}
