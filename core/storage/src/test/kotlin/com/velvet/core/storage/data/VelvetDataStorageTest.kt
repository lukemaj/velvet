package com.velvet.core.storage.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.StremioUser
import com.velvet.core.model.TraktClientCredentials
import com.velvet.core.model.TraktToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class VelvetDataStorageTest {

    @Test
    fun libraryObserversFilterInSqlAndUseIndexes() = runTest {
        val db = VelvetDataDatabase.createInMemory(ApplicationProvider.getApplicationContext())
        val dao = db.libraryItemDao()
        fun row(id: String, mtime: Long, offset: Long, removed: Boolean = false, temp: Boolean = false, type: String = "movie") =
            LibraryItemEntity(id, type, id, null, removed, temp, mtime, null, offset, 100L, 0, false, "{}")
        try {
            assertEquals(LibraryFingerprint(0, 0L), dao.getFingerprint())
            val rows = listOf(
                row("bookmarked", 1L, 10L),
                row("played-only", 2L, 10L, removed = true, temp = true),
                row("removed", 3L, 10L, removed = true),
                row("unstarted", 4L, 0L),
                row("other", 5L, 10L, type = "other"),
            )
            dao.upsertAll(rows)
            assertEquals(listOf("played-only", "bookmarked"), dao.observeContinueWatchingCandidates().first().map { it.id })
            assertEquals(rows[3], dao.observeById("unstarted").first())
            assertEquals(null, dao.observeById("absent").first())
            assertEquals(LibraryFingerprint(5, 15L), dao.getFingerprint())
            assertEquals(dao.getFingerprint(), dao.observeAll().first().fingerprint())

            fun plan(sql: String) = db.openHelper.readableDatabase.query("EXPLAIN QUERY PLAN $sql").use { c ->
                buildString { while (c.moveToNext()) appendLine(c.getString(c.getColumnIndexOrThrow("detail"))) }
            }
            val candidates = plan(
                "SELECT * FROM library_items WHERE removed IN (0, 1) AND timeOffsetMs > 0 " +
                    "AND (removed = 0 OR temp = 1) AND type != 'other' ORDER BY mtimeEpochMs DESC",
            )
            assertTrue(candidates, candidates.contains("index_library_items_removed_timeOffsetMs (removed=? AND timeOffsetMs>?)"))
            val fingerprint = plan("SELECT COUNT(*), SUM(mtimeEpochMs) FROM library_items")
            assertTrue(fingerprint, fingerprint.contains("COVERING INDEX index_library_items_mtimeEpochMs"))
        } finally {
            db.close()
        }
    }

    @Test
    fun databasePersistsLibraryAndScopedOfflineQueueAcrossReopen() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.deleteDatabase("velvet_data_reopen_test.db")

        val db1 = androidx.room.Room.databaseBuilder(
            context,
            VelvetDataDatabase::class.java,
            "velvet_data_reopen_test.db",
        ).allowMainThreadQueries().build()

        db1.libraryItemDao().upsert(
            LibraryItemEntity(
                id = "tt5551234",
                type = "movie",
                name = "Persisted Movie",
                poster = null,
                removed = false,
                temp = false,
                mtimeEpochMs = 1_760_000_000_000L,
                lastWatchedEpochMs = 1_760_000_000_000L,
                timeOffsetMs = 450_000L,
                durationMs = 5_400_000L,
                timesWatched = 0,
                velvetAddedMirror = true,
                itemJson = "{}",
            ),
        )
        db1.offlineMutationDao().enqueueReplacingDedupe(
            OfflineMutationEntity(
                accountScope = "trakt:u1",
                mutationType = OfflineMutationTypes.TRAKT_WATCHLIST_ADD,
                dedupeKey = "tt5551234",
                payloadJson = """{"step":1}""",
                createdAtMs = 100L,
            ),
        )
        db1.offlineMutationDao().enqueueReplacingDedupe(
            OfflineMutationEntity(
                accountScope = "trakt:u1",
                mutationType = OfflineMutationTypes.TRAKT_WATCHLIST_ADD,
                dedupeKey = "tt5551234",
                payloadJson = """{"step":2}""",
                createdAtMs = 200L,
            ),
        )
        db1.completedScrobbleDao().insert(CompletedScrobbleEntity("STOP:MOVIE:tt5551234:s1", 300L))
        db1.close()

        val db2 = androidx.room.Room.databaseBuilder(
            context,
            VelvetDataDatabase::class.java,
            "velvet_data_reopen_test.db",
        ).allowMainThreadQueries().build()

        val item = db2.libraryItemDao().getById("tt5551234")
        assertNotNull(item)
        assertEquals(450_000L, item!!.timeOffsetMs)
        assertTrue(item.velvetAddedMirror)

        val pending = db2.offlineMutationDao().getAllPending()
        assertEquals(1, pending.size)
        assertEquals("trakt:u1", pending.single().accountScope)
        assertEquals("""{"step":2}""", pending.single().payloadJson)
        assertTrue(db2.completedScrobbleDao().exists("STOP:MOVIE:tt5551234:s1"))
        db2.close()
    }

    @Test
    fun openingVersion1DatabaseFileWithDroppedTableDoesNotCrash() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.deleteDatabase(VelvetDataDatabase.DB_NAME)
        val dbFile = context.getDatabasePath(VelvetDataDatabase.DB_NAME)
        dbFile.parentFile?.mkdirs()

        // Seed a realistic pre-release version-1 SQLite file containing the dropped table and old identity hash.
        val legacyDb = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        try {
            legacyDb.execSQL(
                "CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)",
            )
            legacyDb.execSQL(
                "INSERT OR REPLACE INTO room_master_table (id, identity_hash) VALUES (42, 'legacy_v1_identity_hash')",
            )
            legacyDb.execSQL(
                "CREATE TABLE IF NOT EXISTS pending_episode_watch_intents (compositeKey TEXT NOT NULL PRIMARY KEY, accountScope TEXT NOT NULL, itemId TEXT NOT NULL, itemType TEXT NOT NULL, itemName TEXT NOT NULL, videoId TEXT NOT NULL, watched INTEGER NOT NULL, updatedAtMs INTEGER NOT NULL)",
            )
            legacyDb.execSQL(
                "INSERT INTO pending_episode_watch_intents VALUES ('stremio:u1|tt1|tt1:1:1', 'stremio:u1', 'tt1', 'series', 'Legacy', 'tt1:1:1', 1, 1000)",
            )
            legacyDb.execSQL(
                "CREATE TABLE IF NOT EXISTS sync_metadata (`key` TEXT NOT NULL PRIMARY KEY, value TEXT NOT NULL, updatedAtMs INTEGER NOT NULL)",
            )
            legacyDb.execSQL(
                "INSERT INTO sync_metadata VALUES ('legacy_v1_key', 'old', 500)",
            )
            legacyDb.version = 1
        } finally {
            legacyDb.close()
        }

        // Opening via production VelvetDataDatabase.create(context) must upgrade cleanly without crashing!
        val upgraded = VelvetDataDatabase.create(context)
        try {
            withContext(Dispatchers.IO) {
                // Pre-release destructive migration resets v1 tables and recreates the current schema cleanly.
                assertEquals(null, upgraded.syncMetadataDao().get("legacy_v1_key"))
                upgraded.syncMetadataDao().upsert(SyncMetadataEntity("upgrade_check", "ok", 1234L))
                assertEquals("ok", upgraded.syncMetadataDao().get("upgrade_check")?.value)
                assertTrue(upgraded.libraryItemDao().getAll().isEmpty())
                assertTrue(upgraded.offlineMutationDao().getAllPending().isEmpty())
            }
            assertEquals(5, upgraded.openHelper.readableDatabase.version)
        } finally {
            upgraded.close()
            context.deleteDatabase(VelvetDataDatabase.DB_NAME)
        }
    }

    @Test
    fun secureCredentialsStoreEncryptsSecretsAndFailsClosedWithoutAndroidKeyStore() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefsName = "velvet_secure_test_prefs"
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit().clear().commit()

        val store = SecureCredentialsStore(
            context = context,
            cipher = TestAesGcmSecretCipher(),
            prefsName = prefsName,
        )

        store.saveStremioAuthKey("super_secret_stremio_auth_key_9876")
        store.saveStremioUser(StremioUser(id = "u_1", email = "private@example.invalid", traktLinked = true))
        store.saveTraktCredentials(TraktClientCredentials("trakt_cid_111", "trakt_csec_222"))
        store.saveTraktToken(TraktToken("trakt_acc_333", "trakt_ref_444", 7_776_000L, 1_760_000_000L))
        store.saveRemoteServerConfig(RemoteServerConfig.parse("https://server.example.invalid:11470").getOrThrow())

        val rawDump = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).all.toString()
        assertFalse(rawDump.contains("super_secret_stremio_auth_key_9876"))
        assertFalse(rawDump.contains("private@example.invalid"))
        assertFalse(rawDump.contains("trakt_csec_222"))
        assertFalse(rawDump.contains("trakt_acc_333"))
        assertFalse(rawDump.contains("server.example.invalid"))

        assertEquals("super_secret_stremio_auth_key_9876", store.getStremioAuthKey())
        assertTrue(store.getStremioUser()!!.traktLinked)
        assertEquals("trakt_cid_111", store.getTraktCredentials()!!.clientId)
        assertEquals("trakt_acc_333", store.getTraktToken()!!.accessToken)
        assertEquals("https://server.example.invalid:11470", store.getRemoteServerConfig()!!.baseUrl)

        // Default production store must fail closed (no shared software fallback key) when AndroidKeyStore is absent.
        val failClosedStore = SecureCredentialsStore(context = context, prefsName = "velvet_fail_closed_test")
        try {
            failClosedStore.saveStremioAuthKey("must_not_fallback")
            fail("Expected AndroidKeystoreSecretCipher to fail closed in Robolectric JVM without AndroidKeyStore")
        } catch (_: Exception) {
            // Expected fail-closed behavior.
        }
    }

    @Test
    fun androidKeystoreSecretCipherCachesKeyAndStoreCachesDecryptedReadsWithInvalidation() {
        val keyLoads = java.util.concurrent.atomic.AtomicInteger(0)
        val generated = javax.crypto.spec.SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES")
        val cachingCipher = AndroidKeystoreSecretCipher(alias = "test_cached_alias") {
            keyLoads.incrementAndGet()
            generated
        }
        val ct = cachingCipher.encrypt("secret_payload")
        repeat(25) {
            assertEquals("secret_payload", cachingCipher.decrypt(ct))
        }
        assertEquals("Keystore key loader must run once across N encrypt/decrypt calls", 1, keyLoads.get())

        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefsName = "velvet_read_cache_${System.nanoTime()}"
        val decryptCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val countingCipher = object : SecretCipher {
            override fun encrypt(plaintext: String): String = cachingCipher.encrypt(plaintext)
            override fun decrypt(ciphertext: String): String? {
                decryptCalls.incrementAndGet()
                return cachingCipher.decrypt(ciphertext)
            }
        }
        val store = SecureCredentialsStore(context, cipher = countingCipher, prefsName = prefsName)
        store.saveStremioSession("auth_1", StremioUser(id = "u1"))
        repeat(20) {
            assertEquals("u1", store.getStremioUser()?.id)
            assertEquals("auth_1", store.getStremioAuthKey())
        }
        assertEquals("Decrypted session values must be cached after first read", 2, decryptCalls.get())

        // Write invalidates cache; next read decrypts the new value once.
        store.saveStremioSession("auth_2", StremioUser(id = "u2"))
        repeat(10) {
            assertEquals("u2", store.getStremioUser()?.id)
            assertEquals("auth_2", store.getStremioAuthKey())
        }
        assertEquals(4, decryptCalls.get())

        // Corrupting ciphertext directly invalidates cache and returns Unreadable without caching failure.
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val validUserEnc = prefs.getString("stremio_user_enc", null)!!
        prefs.edit().putString("stremio_user_enc", countingCipher.encrypt("{corrupt")).commit()
        assertTrue(store.readStremioUserResult() is SecretReadResult.Unreadable)
        prefs.edit().putString("stremio_user_enc", validUserEnc).commit()
        assertEquals("u2", store.getStremioUser()?.id)

        // Clear invalidates cache.
        assertTrue(store.clearStremioSession())
        assertEquals(SecretReadResult.Missing, store.readStremioUserResult())
        assertEquals(SecretReadResult.Missing, store.readStremioAuthKeyResult())
    }
}
