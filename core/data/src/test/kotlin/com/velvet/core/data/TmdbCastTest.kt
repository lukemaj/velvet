package com.velvet.core.data

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.TmdbCastMember
import com.velvet.core.storage.data.SecretCipher
import com.velvet.core.storage.data.SecureCredentialsStore
import com.velvet.core.storage.data.VelvetDataDatabase
import com.velvet.core.stremio.TmdbClient
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The viewer's TMDB key: stored encrypted, reported in account state, and the only thing that unlocks TMDB calls. */
@RunWith(RobolectricTestRunner::class)
class TmdbCastTest {
    private lateinit var tmdbServer: MockWebServer
    private lateinit var db: VelvetDataDatabase
    private lateinit var creds: SecureCredentialsStore

    private val testCipher = object : SecretCipher {
        override fun encrypt(plaintext: String): String = Base64.encodeToString(plaintext.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        override fun decrypt(ciphertext: String): String = String(Base64.decode(ciphertext, Base64.NO_WRAP), Charsets.UTF_8)
    }

    @Before
    fun setUp() {
        tmdbServer = MockWebServer().apply { start() }
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = VelvetDataDatabase.createInMemory(context)
        val prefsName = "tmdb_cast_test_${System.nanoTime()}"
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit().clear().commit()
        creds = SecureCredentialsStore(context, cipher = testCipher, prefsName = prefsName)
    }

    @After
    fun tearDown() {
        db.close()
        tmdbServer.shutdown()
    }

    private fun client() = DefaultVelvetDataClient.createForTesting(
        database = db, credentialsStore = creds, tmdbClient = TmdbClient(apiBaseUrl = tmdbServer.url("/").toString()),
    )

    @Test
    fun noKeyMeansNoTmdbRequestAndKeyLifecycleShowsInAccountState() = runTest {
        val client = client()
        assertFalse(client.account.observeAccountState().first().tmdbKeyConfigured)
        assertNull(client.meta.getTmdbCast("series", "tt7654321", 1, 2))
        assertEquals("no TMDB request without the viewer's key", 0, tmdbServer.requestCount)

        client.account.setTmdbApiKey("  0123456789abcdef0123456789abcdef  ")
        assertTrue(client.account.observeAccountState().first().tmdbKeyConfigured)
        tmdbServer.enqueue(MockResponse().setBody("""{ "tv_results": [ { "id": 4242 } ] }"""))
        tmdbServer.enqueue(MockResponse().setBody("""{ "cast": [ { "name": "Ines Vey" } ], "guest_stars": [ { "name": "Mara Solano" } ] }"""))
        val cast = client.meta.getTmdbCast("series", "tt7654321", 1, 2)
        assertEquals(listOf(TmdbCastMember("Ines Vey"), TmdbCastMember("Mara Solano", guest = true)), cast)
        assertEquals("trimmed key sent", "0123456789abcdef0123456789abcdef", tmdbServer.takeRequest().requestUrl!!.queryParameter("api_key"))
        tmdbServer.takeRequest()

        assertEquals("cached per episode", cast, client.meta.getTmdbCast("series", "tt7654321", 1, 2))
        assertEquals(2, tmdbServer.requestCount)

        client.account.setTmdbApiKey("eyJreplacement.token")
        tmdbServer.enqueue(MockResponse().setBody("""{ "tv_results": [ { "id": 4242 } ] }"""))
        tmdbServer.enqueue(MockResponse().setBody("""{ "cast": [ { "name": "Arlo Hale" } ] }"""))
        assertEquals("a new key never reuses the old key's answer", listOf(TmdbCastMember("Arlo Hale")), client.meta.getTmdbCast("series", "tt7654321", 1, 2))
        assertEquals("Bearer eyJreplacement.token", tmdbServer.takeRequest().getHeader("Authorization"))
        tmdbServer.takeRequest()

        val blank = runCatching { client.account.setTmdbApiKey("   ") }
        assertTrue("a blank key is refused", blank.exceptionOrNull() is IllegalArgumentException)
        assertTrue("and the saved key stays", client.account.observeAccountState().first().tmdbKeyConfigured)

        client.account.clearTmdbApiKey()
        assertFalse(client.account.observeAccountState().first().tmdbKeyConfigured)
        assertNull("removed key stops TMDB use", client.meta.getTmdbCast("series", "tt7654321", 1, 2))
        assertEquals(4, tmdbServer.requestCount)
    }

    @Test
    fun tmdbCastMemoryCacheEvictsLeastRecentlyUsedEntries() = runTest {
        val client = DefaultVelvetDataClient.createForTesting(
            database = db,
            credentialsStore = creds,
            tmdbClient = TmdbClient(apiBaseUrl = tmdbServer.url("/").toString()),
            tmdbCastCacheMax = 2,
        )
        try {
            client.account.setTmdbApiKey("0123456789abcdef0123456789abcdef")
            fun enqueueCast(tmdbId: Int, actor: String) {
                tmdbServer.enqueue(MockResponse().setBody("""{ "movie_results": [ { "id": $tmdbId } ] }"""))
                tmdbServer.enqueue(MockResponse().setBody("""{ "cast": [ { "name": "$actor" } ] }"""))
            }

            enqueueCast(1, "Actor One")
            enqueueCast(2, "Actor Two")
            assertEquals(listOf(TmdbCastMember("Actor One")), client.meta.getTmdbCast("movie", "tt0000001", null, null))
            assertEquals(listOf(TmdbCastMember("Actor Two")), client.meta.getTmdbCast("movie", "tt0000002", null, null))
            assertEquals(4, tmdbServer.requestCount)

            // Touch tt0000001 so it becomes MRU; inserting tt0000003 evicts LRU tt0000002.
            assertEquals(listOf(TmdbCastMember("Actor One")), client.meta.getTmdbCast("movie", "tt0000001", null, null))
            assertEquals(4, tmdbServer.requestCount)

            enqueueCast(3, "Actor Three")
            assertEquals(listOf(TmdbCastMember("Actor Three")), client.meta.getTmdbCast("movie", "tt0000003", null, null))
            assertEquals(6, tmdbServer.requestCount)

            // MRU tt0000001 remains cached; evicted tt0000002 refetches.
            assertEquals(listOf(TmdbCastMember("Actor One")), client.meta.getTmdbCast("movie", "tt0000001", null, null))
            assertEquals(6, tmdbServer.requestCount)

            enqueueCast(2, "Actor Two Refetched")
            assertEquals(listOf(TmdbCastMember("Actor Two Refetched")), client.meta.getTmdbCast("movie", "tt0000002", null, null))
            assertEquals(8, tmdbServer.requestCount)
        } finally {
            client.closeActor()
        }
    }
}
