package com.velvet.core.storage

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.PlaybackResumeRecord
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.SeriesInfo
import com.velvet.core.model.StreamSource
import kotlinx.coroutines.test.runTest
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
}
