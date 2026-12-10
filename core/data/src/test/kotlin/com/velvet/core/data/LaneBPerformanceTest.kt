package com.velvet.core.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.AddonDescriptor
import com.velvet.core.model.AddonManifest
import com.velvet.core.model.CatalogRef
import com.velvet.core.model.ManifestCatalog
import com.velvet.core.model.ManifestResource
import com.velvet.core.model.MetaPreview
import com.velvet.core.model.StremioUser
import com.velvet.core.storage.data.CatalogCacheEntity
import com.velvet.core.storage.data.InstalledAddonEntity
import com.velvet.core.storage.data.SecretCipher
import com.velvet.core.storage.data.SecureCredentialsStore
import com.velvet.core.storage.data.VelvetDataDatabase
import com.velvet.core.stremio.StremioAddonClient
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.system.measureNanoTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LaneBPerformanceTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private class CountingAesCipher(private val simulatedKeystoreDelayMs: Long = 0L) : SecretCipher {
        private val key = SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "AES")
        val decryptCalls = AtomicInteger(0)

        override fun encrypt(plaintext: String): String {
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
            val iv = c.iv
            val enc = c.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            return android.util.Base64.encodeToString(byteArrayOf(iv.size.toByte()) + iv + enc, android.util.Base64.NO_WRAP)
        }

        override fun decrypt(ciphertext: String): String? {
            decryptCalls.incrementAndGet()
            if (simulatedKeystoreDelayMs > 0L) Thread.sleep(simulatedKeystoreDelayMs)
            return runCatching {
                val all = android.util.Base64.decode(ciphertext, android.util.Base64.NO_WRAP)
                val ivLen = all[0].toInt() and 0xFF
                val c = Cipher.getInstance("AES/GCM/NoPadding").apply {
                    init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, all.copyOfRange(1, 1 + ivLen)))
                }
                String(c.doFinal(all.copyOfRange(1 + ivLen, all.size)), Charsets.UTF_8)
            }.getOrNull()
        }
    }

    @Test
    fun benchmarkLaneBHotPaths() = runBlocking {
        // 1. fetchMetaParallel: 1 fast addon (50ms) + 1 dead addon (8s timeout)
        val fast = MockWebServer().apply { start() }
        val dead = MockWebServer().apply { start() }
        val releaseDead = java.util.concurrent.CountDownLatch(1)
        try {
            fast.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse()
                        .setBodyDelay(50, TimeUnit.MILLISECONDS)
                        .setBody("""{"meta":{"id":"tt1111111","type":"movie","name":"Fast Hit"}}""")
            }
            dead.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    releaseDead.await(15, TimeUnit.SECONDS)
                    return MockResponse().setBody("""{"meta":{"id":"tt1111111","type":"movie","name":"Dead Slow"}}""")
                }
            }
            val addons = listOf(
                AddonDescriptor(
                    transportUrl = fast.url("/manifest.json").toString(),
                    manifest = AddonManifest("fast.meta", "1.0.0", "Fast", types = listOf("movie"), resources = listOf(ManifestResource("meta"))),
                ),
                AddonDescriptor(
                    transportUrl = dead.url("/manifest.json").toString(),
                    manifest = AddonManifest("dead.meta", "1.0.0", "Dead", types = listOf("movie"), resources = listOf(ManifestResource("meta"))),
                ),
            )
            val addonClient = StremioAddonClient()
            var metaHitName: String? = null
            val metaNs = measureNanoTime {
                metaHitName = addonClient.fetchMetaParallel(addons, "movie", "tt1111111", perAddonTimeoutMs = 8_000L)?.name
            }
            assertEquals("Fast Hit", metaHitName)
            val metaMs = metaNs / 1_000_000.0
            println("BENCH fetchMetaParallel_ms=$metaMs")
            assertTrue("Expected fast cancel well under 8s timeout, took ${metaMs}ms", metaMs < 2_000.0)
        } finally {
            releaseDead.countDown()
            fast.shutdown()
            dead.shutdown()
        }

        // 2. SecureCredentialsStore repeated reads (real AES-GCM, 500 reads + simulated 10ms Keystore IPC, 20 reads)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val realCipher = CountingAesCipher(0L)
        val realStore = SecureCredentialsStore(context, cipher = realCipher, prefsName = "bench_creds_real_${System.nanoTime()}")
        realStore.saveStremioSession("auth_bench_token", StremioUser(id = "u_bench", email = "bench@example.invalid"))
        realStore.readStremioUserResult() // warm
        realCipher.decryptCalls.set(0)
        val credsRealNs = measureNanoTime {
            repeat(500) { assertNotNull(realStore.readStremioUserResult()) }
        }
        println("BENCH creds_500_real_aes_ms=${credsRealNs / 1_000_000.0} per_read_ms=${credsRealNs / 500_000_000.0} decrypt_calls=${realCipher.decryptCalls.get()}")
        assertEquals(0, realCipher.decryptCalls.get())

        val slowCipher = CountingAesCipher(10L)
        val slowStore = SecureCredentialsStore(context, cipher = slowCipher, prefsName = "bench_creds_ipc_${System.nanoTime()}")
        slowStore.saveStremioSession("auth_bench_token", StremioUser(id = "u_bench", email = "bench@example.invalid"))
        slowStore.readStremioUserResult() // warm
        slowCipher.decryptCalls.set(0)
        val credsIpcNs = measureNanoTime {
            repeat(20) { assertNotNull(slowStore.readStremioUserResult()) }
        }
        println("BENCH creds_20_10ms_ipc_ms=${credsIpcNs / 1_000_000.0} per_read_ms=${credsIpcNs / 20_000_000.0} decrypt_calls=${slowCipher.decryptCalls.get()}")
        assertEquals(0, slowCipher.decryptCalls.get())

        // 3. 10-catalog cached Home load (each 50 items, parallel Dispatchers.IO, with real AES-GCM and with 10ms Keystore IPC)
        suspend fun runHomeLoad(keystoreDelayMs: Long, label: String) {
            val db = VelvetDataDatabase.createInMemory(context)
            val c = CountingAesCipher(keystoreDelayMs)
            val store = SecureCredentialsStore(context, cipher = c, prefsName = "bench_home_${label}_${System.nanoTime()}")
            val now = AtomicLong(1_760_000_000_000L)
            store.saveStremioSession("auth_home", StremioUser(id = "u_home"))
            val transportUrl = "https://example.invalid/cinemeta/manifest.json"
            val catalogs = (1..10).map { i -> ManifestCatalog(type = "movie", id = "cat_$i", name = "Row $i") }
            val addon = AddonDescriptor(
                transportUrl = transportUrl,
                manifest = AddonManifest("cinemeta", "1.0.0", "Cinemeta", types = listOf("movie"), resources = listOf(ManifestResource("catalog")), catalogs = catalogs),
            )
            db.installedAddonDao().replaceAll(
                listOf(InstalledAddonEntity(transportUrl, "cinemeta", 0, json.encodeToString(AddonDescriptor.serializer(), addon), now.get())),
            )
            val instanceHash = MessageDigest.getInstance("SHA-256").digest(transportUrl.toByteArray()).joinToString("") { "%02x".format(it) }
            val refs = (1..10).map { i ->
                val items = (1..50).map { j ->
                    MetaPreview("tt${i}0000$j", "movie", "Title $i-$j", poster = "https://example.invalid/p/$i/$j.jpg", description = "Synthetic catalog description $i $j for JSON decode benchmark.", genres = listOf("Drama", "Sci-Fi"))
                }
                val cacheKey = "$instanceHash|cinemeta|movie|cat_$i|"
                db.catalogCacheDao().upsert(
                    CatalogCacheEntity(cacheKey, "cinemeta", "movie", "cat_$i", json.encodeToString(ListSerializer(MetaPreview.serializer()), items), now.get()),
                )
                CatalogRef("cinemeta", "Cinemeta", transportUrl, "movie", "cat_$i", "Row $i")
            }
            val client = DefaultVelvetDataClient.createForTesting(database = db, credentialsStore = store, clockMs = { now.get() })
            try {
                // Warm startup validation once
                assertEquals(50, client.catalogs.loadCatalogPage(refs.first()).items.size)
                c.decryptCalls.set(0)
                val ns = measureNanoTime {
                    val pages = refs.map { ref -> async(Dispatchers.IO) { client.catalogs.loadCatalogPage(ref) } }.awaitAll()
                    assertEquals(10, pages.size)
                    pages.forEach { assertEquals(50, it.items.size) }
                }
                println("BENCH home_10_catalogs_${label}_ms=${ns / 1_000_000.0} decrypt_calls=${c.decryptCalls.get()}")
                assertEquals(0, c.decryptCalls.get())
            } finally {
                client.closeActor()
                db.close()
            }
        }
        runHomeLoad(0L, "real_aes")
        runHomeLoad(10L, "10ms_ipc")
    }
}
