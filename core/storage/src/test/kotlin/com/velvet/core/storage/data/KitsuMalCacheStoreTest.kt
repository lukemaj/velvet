package com.velvet.core.storage.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.skip.KitsuMalCacheEntry
import com.velvet.core.model.tracks.AudioMemory
import com.velvet.core.model.tracks.AudioRole
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class KitsuMalCacheStoreTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun storesPositiveAndNegativeMappingsAndOverwritesOnUpdate() = runBlocking {
        val db = VelvetDataDatabase.createInMemory(context)
        try {
            val store = KitsuMalCacheStore(db.kitsuMalCacheDao())
            assertNull(store.get(12L))

            store.put(12L, 21L, updatedAtMs = 1_000L)
            assertEquals(KitsuMalCacheEntry(malId = 21L, updatedAtMs = 1_000L), store.get(12L))

            store.put(99L, null, updatedAtMs = 2_000L)
            assertEquals(KitsuMalCacheEntry(malId = null, updatedAtMs = 2_000L), store.get(99L))

            // Updating a previously unmapped Kitsu entry replaces the negative row with the new MAL id.
            store.put(99L, 500L, updatedAtMs = 3_000L)
            assertEquals(KitsuMalCacheEntry(malId = 500L, updatedAtMs = 3_000L), store.get(99L))

            store.clear()
            assertNull(store.get(12L))
            assertNull(store.get(99L))
        } finally {
            db.close()
        }
    }

    @Test
    fun version4DatabaseMigratesToVersion5PreservingTrackMemoryAndAddingKitsuMalCache() = runBlocking {
        val name = "velvet_data_migration_4_5_test.db"
        context.deleteDatabase(name)
        val audio = AudioMemory("ja", "audio/eac3", 6, "Japanese", AudioRole.STANDARD, ordinal = 0)
        Room.databaseBuilder(context, VelvetDataDatabase::class.java, name).build().apply {
            withContext(Dispatchers.IO) {
                TitleTrackMemoryStore(titleTrackMemoryDao()) { 500L }.rememberAudio("kitsu:12", audio)
            }
            close()
        }
        SQLiteDatabase.openDatabase(context.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READWRITE).apply {
            execSQL("DROP TABLE kitsu_mal_cache")
            version = 4
            close()
        }

        val migrated = Room.databaseBuilder(context, VelvetDataDatabase::class.java, name)
            .addMigrations(*VelvetDataDatabase.MIGRATIONS)
            .build()
        try {
            withContext(Dispatchers.IO) {
                val trackMemory = TitleTrackMemoryStore(migrated.titleTrackMemoryDao())
                assertEquals(audio, trackMemory.get("kitsu:12")?.audio)

                val cache = KitsuMalCacheStore(migrated.kitsuMalCacheDao())
                cache.put(12L, 21L, updatedAtMs = 9_000L)
                assertEquals(KitsuMalCacheEntry(malId = 21L, updatedAtMs = 9_000L), cache.get(12L))
            }
            assertEquals(5, migrated.openHelper.readableDatabase.version)
        } finally {
            migrated.close()
            context.deleteDatabase(name)
        }
    }
}
