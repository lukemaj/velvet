package com.velvet.core.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.StremioUser
import com.velvet.core.model.TraktClientCredentials
import com.velvet.core.model.TraktToken
import com.velvet.core.storage.data.AndroidKeystoreSecretCipher
import com.velvet.core.storage.data.SecureCredentialsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * Instrumented test exercising real AndroidKeyStore AES-256-GCM encryption across a fresh
 * [SecureCredentialsStore] instance (simulating app restart) on the Google TV emulator.
 */
class SecureCredentialsStoreInstrumentedTest {
    @Test
    fun androidKeystoreEncryptsAndDecryptsAcrossStoreReinstantiation() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefsName = "velvet_keystore_instr_test"
        val keyAlias = "velvet_keystore_instr_alias"
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit().clear().commit()

        val firstStore = SecureCredentialsStore(
            context = context,
            cipher = AndroidKeystoreSecretCipher(alias = keyAlias),
            prefsName = prefsName,
        )
        firstStore.saveStremioAuthKey("instr_auth_key_value")
        firstStore.saveStremioUser(StremioUser(id = "u_instr", traktLinked = true))
        firstStore.saveTraktCredentials(TraktClientCredentials("instr_cid", "instr_csec"))
        firstStore.saveTraktToken(TraktToken("instr_acc", "instr_ref", 3600L, 1_760_000_000L))
        firstStore.saveRemoteServerConfig(RemoteServerConfig.parse("https://server.example.invalid:11470").getOrThrow())

        val rawDump = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).all.toString()
        assertFalse(rawDump.contains("instr_auth_key_value"))
        assertFalse(rawDump.contains("instr_csec"))
        assertFalse(rawDump.contains("instr_acc"))
        assertFalse(rawDump.contains("server.example.invalid"))

        // Re-instantiate store & cipher cleanly (simulates cold restart re-loading key from AndroidKeyStore).
        val restartedStore = SecureCredentialsStore(
            context = context,
            cipher = AndroidKeystoreSecretCipher(alias = keyAlias),
            prefsName = prefsName,
        )
        assertEquals("instr_auth_key_value", restartedStore.getStremioAuthKey())
        assertEquals("u_instr", restartedStore.getStremioUser()?.id)
        assertEquals("instr_cid", restartedStore.getTraktCredentials()?.clientId)
        assertEquals("instr_acc", restartedStore.getTraktToken()?.accessToken)
        assertNotNull(restartedStore.getRemoteServerConfig())
        assertEquals("https://server.example.invalid:11470", restartedStore.getRemoteServerConfig()?.baseUrl)
    }
}
