package com.velvet.core.storage

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.PlaybackResumeRecord
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.SeriesInfo
import com.velvet.core.model.StreamSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlaybackResumeStoreTest {
    private lateinit var db: VelvetDatabase
    private lateinit var store: PlaybackResumeStore

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        db = Room.inMemoryDatabaseBuilder(context, VelvetDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        store = PlaybackResumeStore(db.playbackResumeDao())
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun savesUpdatesAndRestoresRemoteTorrentAndDirectHttpRecords() = runTest {
        val torrentRecord = PlaybackResumeRecord(
            contentKey = "fixture_pass_a1",
            source = StreamSource.RemoteTorrent(
                infoHash = "0123456789abcdef0123456789abcdef01234567",
                fileIdx = 0,
                sources = listOf("tracker:udp://tracker.example:80/announce"),
                seriesInfo = SeriesInfo(season = 1, episode = 2),
            ),
            positionMs = 123_456L,
            durationMs = 5_400_000L,
            updatedAtMs = 1_000L,
            lastResolvedUrl = "http://192.0.2.10:11470/0123456789abcdef0123456789abcdef01234567/0",
        )
        store.save(torrentRecord)

        val loaded = store.get("fixture_pass_a1")
        assertNotNull(loaded)
        assertEquals(torrentRecord, loaded)

        val updated = torrentRecord.copy(positionMs = 245_000L, updatedAtMs = 2_000L)
        store.save(updated)
        assertEquals(245_000L, store.get("fixture_pass_a1")?.positionMs)
        assertEquals("fixture_pass_a1", store.getMostRecent()?.contentKey)

        store.clear("fixture_pass_a1")
        assertNull(store.get("fixture_pass_a1"))
    }

    @Test
    fun fileBackedRoomDatabaseSurvivesCloseAndReopenLikeProcessDeath() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dbName = "velvet_process_death_test.db"
        context.deleteDatabase(dbName)

        val firstDb = Room.databaseBuilder(context, VelvetDatabase::class.java, dbName)
            .allowMainThreadQueries()
            .build()
        val firstStore = PlaybackResumeStore(firstDb.playbackResumeDao())
        val record = PlaybackResumeRecord(
            contentKey = "fixture_resume_kill",
            source = StreamSource.RemoteTorrent(
                infoHash = "abcdef0123456789abcdef0123456789abcdef01",
                fileIdx = 1,
            ),
            positionMs = 95_200L,
            durationMs = 3_600_000L,
            updatedAtMs = 5_000L,
            lastResolvedUrl = "http://192.0.2.10:11470/expired-endpoint",
        )
        firstStore.save(record)
        firstDb.close()

        val reopenedDb = Room.databaseBuilder(context, VelvetDatabase::class.java, dbName)
            .allowMainThreadQueries()
            .build()
        val reopenedStore = PlaybackResumeStore(reopenedDb.playbackResumeDao())
        val recovered = reopenedStore.get("fixture_resume_kill")
        assertEquals(record, recovered)
        reopenedDb.close()
        context.deleteDatabase(dbName)
    }

    @Test
    fun debugConfigStoreStartsEmptyAndPersistsValidServerUrl() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val configStore = DebugConfigStore(context)
        assertNull(configStore.getServerConfig())

        val cfg = RemoteServerConfig.requireValid("http://192.0.2.10:11470/")
        configStore.saveServerConfig(cfg)
        assertEquals("http://192.0.2.10:11470", configStore.getServerConfig()?.baseUrl)
    }

    @Test
    fun savesAndRestoresNullDurationAndNormalizesZeroToNull() = runTest {
        val unknown = PlaybackResumeRecord(
            contentKey = "first_play_unknown_duration",
            source = StreamSource.DirectHttp("https://example.invalid/stream.mp4"),
            positionMs = 42_000L,
            durationMs = null,
            updatedAtMs = 10_000L,
        )
        store.save(unknown)
        assertEquals(unknown, store.get("first_play_unknown_duration"))

        store.save(unknown.copy(contentKey = "zero_duration", durationMs = 0L))
        assertNull(store.get("zero_duration")?.durationMs)
        assertEquals(42_000L, store.get("zero_duration")?.positionMs)
    }

    @Test
    fun version1DatabaseMigratesToVersion2KeepingExistingRowsAndAllowingNullDuration() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dbName = "velvet_resume_migration_1_2_test.db"
        context.deleteDatabase(dbName)

        val src = StreamSource.DirectHttp("https://example.invalid/v1.mp4")
        val srcJson = Json.encodeToString(StreamSource.serializer(), src)
        // Create a real v1 SQLite database matching VelvetDatabase version 1 (durationMs INTEGER NOT NULL).
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).apply {
            execSQL(
                "CREATE TABLE `playback_resume` (" +
                    "`contentKey` TEXT NOT NULL, `streamSourceJson` TEXT NOT NULL, " +
                    "`positionMs` INTEGER NOT NULL, `durationMs` INTEGER NOT NULL, " +
                    "`updatedAtMs` INTEGER NOT NULL, `lastResolvedUrl` TEXT, " +
                    "PRIMARY KEY(`contentKey`))",
            )
            execSQL(
                "INSERT INTO `playback_resume` VALUES (?, ?, ?, ?, ?, ?)",
                arrayOf<Any?>("v1_known", srcJson, 123_000L, 5_400_000L, 1_000L, "http://192.0.2.10:11470/legacy"),
            )
            execSQL(
                "INSERT INTO `playback_resume` VALUES (?, ?, ?, ?, ?, ?)",
                arrayOf<Any?>("v1_zero", srcJson, 15_000L, 0L, 2_000L, null),
            )
            version = 1
            close()
        }

        // Open without destructive fallback so Room validates MIGRATION_1_2 against PlaybackResumeEntity.
        val migrated = Room.databaseBuilder(context, VelvetDatabase::class.java, dbName)
            .addMigrations(*VelvetDatabase.MIGRATIONS)
            .build()
        try {
            withContext(Dispatchers.IO) {
                val migratedStore = PlaybackResumeStore(migrated.playbackResumeDao())
                assertEquals(
                    PlaybackResumeRecord(
                        contentKey = "v1_known",
                        source = src,
                        positionMs = 123_000L,
                        durationMs = 5_400_000L,
                        updatedAtMs = 1_000L,
                        lastResolvedUrl = "http://192.0.2.10:11470/legacy",
                    ),
                    migratedStore.get("v1_known"),
                )
                val zeroRow = migratedStore.get("v1_zero")
                assertNotNull(zeroRow)
                assertEquals(15_000L, zeroRow?.positionMs)
                assertNull("legacy durationMs=0 normalizes to null on migration", zeroRow?.durationMs)

                val nullRow = PlaybackResumeRecord("v2_null", src, positionMs = 7_500L, durationMs = null, updatedAtMs = 3_000L)
                migratedStore.save(nullRow)
                assertEquals(nullRow, migratedStore.get("v2_null"))
            }
            assertEquals(2, migrated.openHelper.readableDatabase.version)
        } finally {
            migrated.close()
            context.deleteDatabase(dbName)
        }
    }
}
