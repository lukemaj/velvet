package com.velvet.core.data.fake

import android.content.Context
import com.velvet.core.data.CatalogRepository
import com.velvet.core.data.DefaultVelvetDataClient
import com.velvet.core.model.AddonDescriptor
import com.velvet.core.storage.data.InstalledAddonEntity
import com.velvet.core.storage.data.SecretCipher
import com.velvet.core.storage.data.SecureCredentialsStore
import com.velvet.core.storage.data.VelvetDataDatabase
import com.velvet.core.stremio.StremioAddonClient
import kotlinx.serialization.json.Json

/** The app's own catalog repository, real cache and HTTP included, over the addons served at [manifestUrls]. */
class RealCatalogs private constructor(private val database: VelvetDataDatabase, private val client: DefaultVelvetDataClient) : AutoCloseable {
    val repository: CatalogRepository get() = client.catalogs

    override fun close() {
        client.closeActor()
        database.close()
    }

    companion object {
        suspend fun of(context: Context, manifestUrls: List<String>, clockMs: () -> Long): RealCatalogs {
            val database = VelvetDataDatabase.createInMemory(context)
            val addonClient = StremioAddonClient()
            val installed = manifestUrls.mapIndexed { i, url ->
                val addon = AddonDescriptor(transportUrl = url, manifest = addonClient.fetchManifest(url))
                InstalledAddonEntity(addon.transportUrl, addon.manifest.id, i, Json.encodeToString(AddonDescriptor.serializer(), addon), clockMs())
            }
            database.installedAddonDao().insertAll(installed)
            val plain = object : SecretCipher {
                override fun encrypt(plaintext: String) = plaintext
                override fun decrypt(ciphertext: String) = ciphertext
            }
            val credentials = SecureCredentialsStore(context, cipher = plain, prefsName = "real_catalogs_${System.nanoTime()}")
            return RealCatalogs(database, DefaultVelvetDataClient.createForTesting(database, credentials, addonClient, clockMs = clockMs))
        }
    }
}
