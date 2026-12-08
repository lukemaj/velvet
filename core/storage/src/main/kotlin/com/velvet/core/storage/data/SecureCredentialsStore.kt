package com.velvet.core.storage.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.StremioUser
import com.velvet.core.model.TraktClientCredentials
import com.velvet.core.model.TraktToken
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json

interface SecretCipher {
    fun encrypt(plaintext: String): String
    fun decrypt(ciphertext: String): String?
}

/**
 * Hardware/OS-backed AES-256-GCM encryption via AndroidKeyStore (minSdk = 28).
 */
class AndroidKeystoreSecretCipher(
    private val alias: String = DEFAULT_KEY_ALIAS,
) : SecretCipher {
    override fun encrypt(plaintext: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val encrypted = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(1 + iv.size + encrypted.size)
        combined[0] = iv.size.toByte()
        System.arraycopy(iv, 0, combined, 1, iv.size)
        System.arraycopy(encrypted, 0, combined, 1 + iv.size, encrypted.size)
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    override fun decrypt(ciphertext: String): String? = runCatching {
        val combined = Base64.decode(ciphertext, Base64.NO_WRAP)
        if (combined.size < 2) return null
        val ivLen = combined[0].toInt() and 0xFF
        if (combined.size <= 1 + ivLen) return null
        val iv = combined.copyOfRange(1, 1 + ivLen)
        val encrypted = combined.copyOfRange(1 + ivLen, combined.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        String(cipher.doFinal(encrypted), Charsets.UTF_8)
    }.getOrNull()

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(alias, null) as? SecretKey
        if (existing != null) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val DEFAULT_KEY_ALIAS = "velvet_secure_prefs_aes256_gcm"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_TAG_BITS = 128
    }
}

/**
 * Pure-JVM AES-256-GCM cipher for Robolectric/JVM unit tests where AndroidKeyStore is absent.
 */
class SoftwareAesGcmSecretCipher(
    keyBytes: ByteArray = ByteArray(32) { (it * 7 + 13).toByte() },
) : SecretCipher {
    private val secretKey = SecretKeySpec(keyBytes, "AES")
    private val random = SecureRandom()

    override fun encrypt(plaintext: String): String {
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
        val encrypted = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(1 + iv.size + encrypted.size)
        combined[0] = iv.size.toByte()
        System.arraycopy(iv, 0, combined, 1, iv.size)
        System.arraycopy(encrypted, 0, combined, 1 + iv.size, encrypted.size)
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    override fun decrypt(ciphertext: String): String? = runCatching {
        val combined = Base64.decode(ciphertext, Base64.NO_WRAP)
        if (combined.size < 2) return null
        val ivLen = combined[0].toInt() and 0xFF
        val iv = combined.copyOfRange(1, 1 + ivLen)
        val encrypted = combined.copyOfRange(1 + ivLen, combined.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
        String(cipher.doFinal(encrypted), Charsets.UTF_8)
    }.getOrNull()
}

/**
 * Encrypted local store for runtime-only Stremio authKey, Trakt credentials/tokens,
 * remote server URL, and scrobble override preference. Never contains embedded defaults.
 */
class SecureCredentialsStore(
    context: Context,
    private val cipher: SecretCipher = defaultCipher(),
    private val json: Json = Json { ignoreUnknownKeys = true },
    prefsName: String = DEFAULT_PREFS_NAME,
) {
    private val prefs = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    fun saveStremioAuthKey(authKey: String) {
        putEncrypted(KEY_STREMIO_AUTH_KEY, authKey)
    }

    fun getStremioAuthKey(): String? = getDecrypted(KEY_STREMIO_AUTH_KEY)

    fun clearStremioSession() {
        prefs.edit()
            .remove(KEY_STREMIO_AUTH_KEY)
            .remove(KEY_STREMIO_USER_JSON)
            .apply()
    }

    fun saveStremioUser(user: StremioUser) {
        putEncrypted(KEY_STREMIO_USER_JSON, json.encodeToString(StremioUser.serializer(), user))
    }

    fun getStremioUser(): StremioUser? {
        val raw = getDecrypted(KEY_STREMIO_USER_JSON) ?: return null
        return runCatching { json.decodeFromString(StremioUser.serializer(), raw) }.getOrNull()
    }

    fun saveTraktCredentials(credentials: TraktClientCredentials) {
        putEncrypted(
            KEY_TRAKT_CREDENTIALS,
            json.encodeToString(TraktClientCredentials.serializer(), credentials),
        )
    }

    fun getTraktCredentials(): TraktClientCredentials? {
        val raw = getDecrypted(KEY_TRAKT_CREDENTIALS) ?: return null
        return runCatching { json.decodeFromString(TraktClientCredentials.serializer(), raw) }.getOrNull()
    }

    fun saveTraktToken(token: TraktToken) {
        putEncrypted(KEY_TRAKT_TOKEN, json.encodeToString(TraktToken.serializer(), token))
    }

    fun getTraktToken(): TraktToken? {
        val raw = getDecrypted(KEY_TRAKT_TOKEN) ?: return null
        return runCatching { json.decodeFromString(TraktToken.serializer(), raw) }.getOrNull()
    }

    fun clearTraktToken() {
        prefs.edit().remove(KEY_TRAKT_TOKEN).apply()
    }

    fun saveRemoteServerConfig(config: RemoteServerConfig) {
        putEncrypted(KEY_REMOTE_SERVER_URL, config.baseUrl)
    }

    fun getRemoteServerConfig(): RemoteServerConfig? {
        val raw = getDecrypted(KEY_REMOTE_SERVER_URL) ?: return null
        return RemoteServerConfig.parse(raw).getOrNull()
    }

    fun setOverrideDirectScrobbleWhenStremioLinked(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_OVERRIDE_DIRECT_SCROBBLE, enabled).apply()
    }

    fun isOverrideDirectScrobbleWhenStremioLinked(): Boolean =
        prefs.getBoolean(KEY_OVERRIDE_DIRECT_SCROBBLE, false)

    private fun putEncrypted(key: String, value: String) {
        prefs.edit().putString(key, cipher.encrypt(value)).apply()
    }

    private fun getDecrypted(key: String): String? {
        val raw = prefs.getString(key, null) ?: return null
        return cipher.decrypt(raw)
    }

    companion object {
        const val DEFAULT_PREFS_NAME = "velvet_secure_credentials"
        private const val KEY_STREMIO_AUTH_KEY = "stremio_auth_key_enc"
        private const val KEY_STREMIO_USER_JSON = "stremio_user_enc"
        private const val KEY_TRAKT_CREDENTIALS = "trakt_credentials_enc"
        private const val KEY_TRAKT_TOKEN = "trakt_token_enc"
        private const val KEY_REMOTE_SERVER_URL = "remote_server_url_enc"
        private const val KEY_OVERRIDE_DIRECT_SCROBBLE = "override_direct_scrobble"

        private fun defaultCipher(): SecretCipher =
            runCatching {
                KeyStore.getInstance("AndroidKeyStore")
                AndroidKeystoreSecretCipher()
            }.getOrElse {
                SoftwareAesGcmSecretCipher()
            }
    }
}
