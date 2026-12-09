package com.velvet.core.storage.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.tracks.TitleTrackMemory
import com.velvet.core.model.tracks.AudioMemory
import com.velvet.core.model.tracks.AudioRole
import com.velvet.core.model.tracks.SubtitleMemory
import com.velvet.core.model.subtitles.SubtitleOffsetKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TitleTrackMemoryStoreTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val offsetKey = SubtitleOffsetKey("tt0000002", "tt0000002:1:1", "torrent:" + "0".repeat(64), "embedded:3")
    private val japanese = AudioMemory("ja", "audio/ac3", 2, "Audio description", role = AudioRole.DESCRIPTION, ordinal = 1)
    private val english = AudioMemory("en", "audio/true-hd", 8, null, role = AudioRole.STANDARD, ordinal = 0)

    @Test
    fun audioAndSubtitleChoicesAreRememberedIndependently() = runBlocking {
        val db = VelvetDataDatabase.createInMemory(context)
        try {
            var clock = 1_000L
            val store = TitleTrackMemoryStore(db.titleTrackMemoryDao()) { clock }
            assertNull(store.get("tt0000001"))

            store.rememberAudio("tt0000001", japanese)
            assertEquals(TitleTrackMemory(audio = japanese), store.get("tt0000001"))

            clock = 2_000L
            val full = SubtitleMemory.Track("en", forced = false, hearingImpaired = true, label = "English SDH", external = true, commentary = true, ordinal = 3)
            store.rememberSubtitle("tt0000001", full)
            assertEquals(TitleTrackMemory(japanese, full), store.get("tt0000001"))

            store.rememberSubtitle("tt0000001", SubtitleMemory.Off)
            assertEquals(TitleTrackMemory(japanese, SubtitleMemory.Off), store.get("tt0000001"))

            store.rememberAudio("tt0000001", english)
            assertEquals(TitleTrackMemory(english, SubtitleMemory.Off), store.get("tt0000001"))
            assertEquals(2_000L, db.titleTrackMemoryDao().get("tt0000001")?.updatedAtMs)

            store.rememberSubtitle("kitsu:1", SubtitleMemory.Track(null, forced = true, hearingImpaired = false, label = null))
            assertEquals(
                TitleTrackMemory(null, SubtitleMemory.Track(null, true, false, null)),
                store.get("kitsu:1"),
            )
            assertEquals(TitleTrackMemory(english, SubtitleMemory.Off), store.get("tt0000001"))

            store.forget("tt0000001")
            assertNull(store.get("tt0000001"))
        } finally {
            db.close()
        }
    }

    @Test
    fun subtitleOffsetsAreKeptPerTitleVideoSourceAndTrack() = runBlocking {
        val db = VelvetDataDatabase.createInMemory(context)
        try {
            val store = SubtitleOffsetStore(db.subtitleOffsetDao()) { 1_000L }
            val otherRelease = offsetKey.copy(sourceKey = "http:" + "1".repeat(64))
            val otherEpisode = offsetKey.copy(videoId = "tt0000002:1:2")
            val addonTrack = offsetKey.copy(trackKey = SubtitleOffsetKey.addonTrack("https://subs.example.invalid/1.srt"))
            val cases = listOf(
                offsetKey to 250L,
                otherRelease to -1_500L,
                otherEpisode to 0L,
                addonTrack to 1_200L,
            )
            cases.forEach { (key, offset) -> store.set(key, offset) }
            cases.forEach { (key, offset) -> assertEquals("offset for $key", offset, store.get(key)) }

            store.set(offsetKey, 500)
            assertEquals(500L, store.get(offsetKey))
            assertEquals(-1_500L, store.get(otherRelease))
            assertEquals(1_200L, store.get(addonTrack))

            // Back to zero removes the row.
            store.set(offsetKey, 0)
            assertEquals(0L, store.get(offsetKey))
            assertNull(db.subtitleOffsetDao().get(offsetKey.titleId, offsetKey.videoId, offsetKey.sourceKey, offsetKey.trackKey))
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
            execSQL("DROP TABLE title_track_memory")
            execSQL("DROP TABLE subtitle_offset")
            execSQL("DROP TABLE kitsu_mal_cache")
            version = 2
            close()
        }

        // No destructive fallback: opening succeeds only through MIGRATION_2_3 -> 3_4 -> 4_5, and
        // Room checks the migrated tables against the entities.
        val migrated = Room.databaseBuilder(context, VelvetDataDatabase::class.java, name)
            .addMigrations(*VelvetDataDatabase.MIGRATIONS)
            .build()
        try {
            withContext(Dispatchers.IO) {
                assertEquals("v2", migrated.syncMetadataDao().get("kept_across_migration")?.value)
                val store = TitleTrackMemoryStore(migrated.titleTrackMemoryDao())
                store.rememberAudio("tt0000002", english)
                assertEquals(TitleTrackMemory(audio = english), store.get("tt0000002"))
                val offsets = SubtitleOffsetStore(migrated.subtitleOffsetDao())
                offsets.set(offsetKey, -750)
                assertEquals(-750L, offsets.get(offsetKey))
            }
            assertEquals(5, migrated.openHelper.readableDatabase.version)
        } finally {
            migrated.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun version3DatabaseMigratesToVersion4AndPersistsAddonSubtitleIdentity() = runBlocking {
        val name = "velvet_data_migration_3_4_test.db"
        context.deleteDatabase(name)
        val identity = SubtitleOffsetKey.addonTrack("opensubs|sub-42|https://subs.invalid/42.srt")
        Room.databaseBuilder(context, VelvetDataDatabase::class.java, name).build().apply {
            withContext(Dispatchers.IO) { openHelper.writableDatabase }
            close()
        }
        SQLiteDatabase.openDatabase(context.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READWRITE).apply {
            execSQL("DROP TABLE title_track_memory")
            execSQL("DROP TABLE kitsu_mal_cache")
            execSQL(
                "CREATE TABLE `title_track_memory` (" +
                    "`titleId` TEXT NOT NULL, `audioLanguage` TEXT, `audioCodec` TEXT, `audioChannels` INTEGER, " +
                    "`audioLabel` TEXT, `audioRole` TEXT, `audioOrdinal` INTEGER, `subtitleState` TEXT, " +
                    "`subtitleLanguage` TEXT, `subtitleForced` INTEGER NOT NULL, " +
                    "`subtitleHearingImpaired` INTEGER NOT NULL, `subtitleLabel` TEXT, " +
                    "`subtitleExternal` INTEGER NOT NULL, `subtitleCommentary` INTEGER NOT NULL, " +
                    "`subtitleOrdinal` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL, PRIMARY KEY(`titleId`))",
            )
            execSQL(
                "INSERT INTO title_track_memory VALUES " +
                    "('tt_v3_row', 'en', NULL, 6, NULL, 'STANDARD', 0, 'track', 'pl', 0, 0, 'Polish', 0, 0, 1, 1000)",
            )
            version = 3
            close()
        }

        val migrated = Room.databaseBuilder(context, VelvetDataDatabase::class.java, name)
            .addMigrations(*VelvetDataDatabase.MIGRATIONS)
            .build()
        try {
            withContext(Dispatchers.IO) {
                val store = TitleTrackMemoryStore(migrated.titleTrackMemoryDao())
                val preserved = store.get("tt_v3_row")
                assertEquals("pl", (preserved?.subtitle as? SubtitleMemory.Track)?.language)
                assertNull((preserved?.subtitle as? SubtitleMemory.Track)?.externalIdentity)

                val addonPick = SubtitleMemory.Track(
                    language = "en",
                    forced = false,
                    hearingImpaired = false,
                    label = "English",
                    external = true,
                    commentary = false,
                    ordinal = 2,
                    externalIdentity = identity,
                )
                store.rememberSubtitle("tt_v4_addon", addonPick)
                assertEquals(addonPick, store.get("tt_v4_addon")?.subtitle)
            }
            assertEquals(5, migrated.openHelper.readableDatabase.version)
        } finally {
            migrated.close()
            context.deleteDatabase(name)
        }
    }
}
