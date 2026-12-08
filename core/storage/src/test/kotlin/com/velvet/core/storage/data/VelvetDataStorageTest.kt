package com.velvet.core.storage.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.StremioUser
import com.velvet.core.model.TraktClientCredentials
import com.velvet.core.model.TraktToken
import kotlinx.coroutines.test.runTest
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
                accountScope = "stremio:u1",
                mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
                dedupeKey = "tt5551234",
                payloadJson = """{"step":1}""",
                createdAtMs = 100L,
            ),
        )
        db1.offlineMutationDao().enqueueReplacingDedupe(
            OfflineMutationEntity(
                accountScope = "stremio:u1",
                mutationType = OfflineMutationTypes.STREMIO_LIBRARY_PUT,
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
        assertEquals("stremio:u1", pending.single().accountScope)
        assertEquals("""{"step":2}""", pending.single().payloadJson)
        assertTrue(db2.completedScrobbleDao().exists("STOP:MOVIE:tt5551234:s1"))
        db2.close()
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
}
