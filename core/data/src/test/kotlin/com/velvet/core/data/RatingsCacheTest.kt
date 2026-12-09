package com.velvet.core.data

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.AddonDescriptor
import com.velvet.core.model.AddonManifest
import com.velvet.core.model.ManifestResource
import com.velvet.core.model.TraktClientCredentials
import com.velvet.core.storage.data.InstalledAddonEntity
import com.velvet.core.storage.data.SecretCipher
import com.velvet.core.storage.data.SecureCredentialsStore
import com.velvet.core.storage.data.VelvetDataDatabase
import com.velvet.core.stremio.StremioAccountClient
import com.velvet.core.stremio.StremioAddonClient
import com.velvet.core.stremio.TraktClient
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RatingsCacheTest {
    private lateinit var addonServer: MockWebServer
    private lateinit var traktServer: MockWebServer
    private lateinit var db: VelvetDataDatabase
    private lateinit var creds: SecureCredentialsStore
    private lateinit var client: DefaultVelvetDataClient
    private val clock = AtomicLong(1_760_000_000_000L)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val testCipher = object : SecretCipher {
        override fun encrypt(plaintext: String): String =
            Base64.encodeToString(plaintext.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

        override fun decrypt(ciphertext: String): String =
            String(Base64.decode(ciphertext, Base64.NO_WRAP), Charsets.UTF_8)
    }

    @Before
    fun setUp() {
        addonServer = MockWebServer().apply { start() }
        traktServer = MockWebServer().apply { start() }
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = VelvetDataDatabase.createInMemory(context)
        val prefsName = "ratings_cache_test_${System.nanoTime()}"
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit().clear().commit()
        creds = SecureCredentialsStore(context, cipher = testCipher, prefsName = prefsName)
        client = DefaultVelvetDataClient.createForTesting(
            database = db,
            credentialsStore = creds,
            addonClient = StremioAddonClient(),
            accountClient = StremioAccountClient(),
            traktClient = TraktClient(
                apiBaseUrl = traktServer.url("/").toString().trimEnd('/'),
                authBaseUrl = traktServer.url("/").toString().trimEnd('/'),
            ),
            clockMs = { clock.get() },
        )
    }

    @After
    fun tearDown() {
        db.close()
        addonServer.shutdown()
        traktServer.shutdown()
    }

    private suspend fun installMetaAddon() {
        val descriptor = AddonDescriptor(
            transportUrl = addonServer.url("/manifest.json").toString(),
            manifest = AddonManifest(
                id = "cinemeta.test",
                version = "1.0.0",
                name = "Cinemeta Test",
                types = listOf("movie", "series"),
                resources = listOf(ManifestResource("meta")),
            ),
        )
        db.installedAddonDao().replaceAll(
            listOf(
                InstalledAddonEntity(
                    transportUrl = descriptor.transportUrl,
                    addonId = descriptor.manifest.id,
                    orderIndex = 0,
                    descriptorJson = json.encodeToString(AddonDescriptor.serializer(), descriptor),
                    updatedAtMs = clock.get(),
                ),
            ),
        )
    }

    @Test
    fun traktRatingMakesZeroRequestsWhenClientIdIsNotConfigured() = runTest {
        installMetaAddon()
        addonServer.enqueue(
            MockResponse().setBody(
                """{"meta":{"id":"tt1234567","type":"movie","name":"Orbit","imdbRating":"9.3"}}""",
            ),
        )

        val meta = client.meta.getMeta("movie", "tt1234567")
        assertEquals("9.3", meta?.imdbRating)
        assertNull(meta?.traktRating)

        val rating = client.meta.getTraktRating("movie", "tt1234567")
        assertNull("Trakt rating stays hidden when client id is unconfigured", rating)
        assertEquals("no Trakt HTTP request when client id is not configured", 0, traktServer.requestCount)
    }

    @Test
    fun traktRatingFetchesOnceWhenConfiguredAndCachesWithMetaInRoom() = runTest {
        installMetaAddon()
        client.account.configureTraktCredentials(TraktClientCredentials(clientId = "trakt-id", clientSecret = "trakt-secret"))

        addonServer.enqueue(
            MockResponse().setBody(
                """{"meta":{"id":"tt1234567","type":"movie","name":"Orbit","imdbRating":"9.3"}}""",
            ),
        )
        traktServer.enqueue(MockResponse().setBody("""{"rating":8.74,"votes":12345}"""))

        val initialMeta = client.meta.getMeta("movie", "tt1234567")
        assertEquals("9.3", initialMeta?.imdbRating)
        assertNull(initialMeta?.traktRating)

        val firstFetch = client.meta.getTraktRating("movie", "tt1234567")
        assertNotNull(firstFetch)
        assertEquals(8.74, firstFetch!!.rating, 0.0001)
        assertEquals(12345, firstFetch.votes)
        assertEquals(1, traktServer.requestCount)

        // Cached in Room on the MetaCacheEntity row: a fresh client reading the same DB makes zero Trakt calls.
        val secondClient = DefaultVelvetDataClient.createForTesting(
            database = db,
            credentialsStore = creds,
            addonClient = StremioAddonClient(),
            accountClient = StremioAccountClient(),
            traktClient = TraktClient(
                apiBaseUrl = traktServer.url("/").toString().trimEnd('/'),
                authBaseUrl = traktServer.url("/").toString().trimEnd('/'),
            ),
            clockMs = { clock.get() },
        )
        val cachedMeta = secondClient.meta.getMeta("movie", "tt1234567")
        assertEquals("9.3", cachedMeta?.imdbRating)
        assertEquals(8.74, cachedMeta?.traktRating ?: 0.0, 0.0001)
        assertEquals(12345, cachedMeta?.traktVotes)

        val cachedRating = secondClient.meta.getTraktRating("movie", "tt1234567")
        assertEquals(firstFetch, cachedRating)
        assertEquals("Room meta cache serves Trakt rating without another HTTP call", 1, traktServer.requestCount)
    }
}
