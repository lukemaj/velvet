package com.velvet.core.storage.data

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.StremioUser
import com.velvet.core.model.TraktClientCredentials
import com.velvet.core.model.TraktToken
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.json.Json

interface SecretCipher {
    fun encrypt(plaintext: String): String
    fun decrypt(ciphertext: String): String?
}

/**
 * Distinguishes absent credentials ([Missing]) from transient or Keystore decryption failures
 * ([Unreadable]) so startup validation never wipes valid local data or Trakt queues on a read error.
 */
sealed interface SecretReadResult<out T> {
    data class Present<T>(val value: T) : SecretReadResult<T>
    data object Missing : SecretReadResult<Nothing>
    data class Unreadable(val reason: String) : SecretReadResult<Nothing>
}

/**
 * Hardware/OS-backed AES-256-GCM encryption via AndroidKeyStore (minSdk = 28).
 * Fails closed when AndroidKeyStore is unavailable; never falls back to an embedded or shared key.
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
 * Encrypted local store for runtime-only Stremio authKey, Trakt credentials/tokens,
 * and remote server URL. Never contains embedded defaults or a fallback key.
 *
 * [openPreferences] opens the backing preferences; tests substitute one whose `commit()` fails.
 */
class SecureCredentialsStore(
    context: Context,
    private val cipher: SecretCipher = AndroidKeystoreSecretCipher(),
    private val json: Json = Json { ignoreUnknownKeys = true },
    prefsName: String = DEFAULT_PREFS_NAME,
    private val openPreferences: (Context, String) -> SharedPreferences = { ctx, name ->
        ctx.getSharedPreferences(name, Context.MODE_PRIVATE)
    },
) {
    val storeIdentity: String = prefsName
    private val appContext = context.applicationContext
    // Lazy SharedPreferences avoids main-thread disk I/O during cold client construction (StrictMode).
    private val prefs by lazy { openPreferences(appContext, prefsName) }

    fun saveStremioAuthKey(authKey: String) {
        putEncrypted(KEY_STREMIO_AUTH_KEY, authKey)
    }

    fun getStremioAuthKey(): String? = (readStremioAuthKeyResult() as? SecretReadResult.Present)?.value

    fun readStremioAuthKeyResult(): SecretReadResult<String> = getDecryptedResult(KEY_STREMIO_AUTH_KEY)

    /**
     * Atomically persists both Stremio `authKey` and `user` in a single synchronous `commit()`
     * so a crash or restart can never observe torn Stremio credentials.
     */
    fun saveStremioSession(authKey: String, user: StremioUser) {
        val encKey = cipher.encrypt(authKey)
        val encUser = cipher.encrypt(json.encodeToString(StremioUser.serializer(), user))
        prefs.edit()
            .putString(KEY_STREMIO_AUTH_KEY, encKey)
            .putString(KEY_STREMIO_USER_JSON, encUser)
            .commit()
    }

    /**
     * Removes the Stremio `authKey` and `user` in one synchronous `commit()`. Returns `false` when
     * the removal was not persisted; the stored values then stay in place (in memory and on disk),
     * so the session survives exactly as a restart would see it.
     */
    fun clearStremioSession(): Boolean = removeDurably(KEY_STREMIO_AUTH_KEY, KEY_STREMIO_USER_JSON)

    fun saveStremioUser(user: StremioUser) {
        putEncrypted(KEY_STREMIO_USER_JSON, json.encodeToString(StremioUser.serializer(), user))
    }

    fun getStremioUser(): StremioUser? = (readStremioUserResult() as? SecretReadResult.Present)?.value

    fun readStremioUserResult(): SecretReadResult<StremioUser> =
        when (val res = getDecryptedResult(KEY_STREMIO_USER_JSON)) {
            is SecretReadResult.Present -> runCatching {
                SecretReadResult.Present(json.decodeFromString(StremioUser.serializer(), res.value))
            }.getOrElse { SecretReadResult.Unreadable("corrupt_stremio_user") }
            SecretReadResult.Missing -> SecretReadResult.Missing
            is SecretReadResult.Unreadable -> res
        }

    fun saveTraktCredentials(credentials: TraktClientCredentials) {
        putEncrypted(
            KEY_TRAKT_CREDENTIALS,
            json.encodeToString(TraktClientCredentials.serializer(), credentials),
        )
    }

    fun getTraktCredentials(): TraktClientCredentials? =
        (readTraktCredentialsResult() as? SecretReadResult.Present)?.value

    fun readTraktCredentialsResult(): SecretReadResult<TraktClientCredentials> =
        when (val res = getDecryptedResult(KEY_TRAKT_CREDENTIALS)) {
            is SecretReadResult.Present -> runCatching {
                SecretReadResult.Present(json.decodeFromString(TraktClientCredentials.serializer(), res.value))
            }.getOrElse { SecretReadResult.Unreadable("corrupt_trakt_credentials") }
            SecretReadResult.Missing -> SecretReadResult.Missing
            is SecretReadResult.Unreadable -> res
        }

    fun saveTraktToken(token: TraktToken) {
        putEncrypted(KEY_TRAKT_TOKEN, json.encodeToString(TraktToken.serializer(), token))
    }

    fun getTraktToken(): TraktToken? = (readTraktTokenResult() as? SecretReadResult.Present)?.value

    fun readTraktTokenResult(): SecretReadResult<TraktToken> =
        when (val res = getDecryptedResult(KEY_TRAKT_TOKEN)) {
            is SecretReadResult.Present -> runCatching {
                SecretReadResult.Present(json.decodeFromString(TraktToken.serializer(), res.value))
            }.getOrElse { SecretReadResult.Unreadable("corrupt_trakt_token") }
            SecretReadResult.Missing -> SecretReadResult.Missing
            is SecretReadResult.Unreadable -> res
        }

    fun saveTraktAccountId(accountId: String) {
        putEncrypted(KEY_TRAKT_ACCOUNT_ID, accountId)
    }

    fun getTraktAccountId(): String? = (readTraktAccountIdResult() as? SecretReadResult.Present)?.value

    fun readTraktAccountIdResult(): SecretReadResult<String> = getDecryptedResult(KEY_TRAKT_ACCOUNT_ID)

    /**
     * Atomically persists both Trakt `accountId` (slug) and `token` in a single synchronous `commit()`
     * so a crash or restart can never observe torn Trakt credentials.
     */
    fun saveTraktSession(accountId: String, token: TraktToken) {
        val encId = cipher.encrypt(accountId)
        val encToken = cipher.encrypt(json.encodeToString(TraktToken.serializer(), token))
        prefs.edit()
            .putString(KEY_TRAKT_ACCOUNT_ID, encId)
            .putString(KEY_TRAKT_TOKEN, encToken)
            .commit()
    }

    /**
     * Removes the Trakt token and account id in one synchronous `commit()`. Returns `false` when
     * the removal was not persisted; the stored values then stay in place (in memory and on disk),
     * so the connection survives exactly as a restart would see it.
     */
    fun clearTraktToken(): Boolean = removeDurably(KEY_TRAKT_TOKEN, KEY_TRAKT_ACCOUNT_ID)

    fun saveRemoteServerConfig(config: RemoteServerConfig) {
        putEncrypted(KEY_REMOTE_SERVER_URL, config.baseUrl)
    }

    fun getRemoteServerConfig(): RemoteServerConfig? {
        val raw = getDecrypted(KEY_REMOTE_SERVER_URL) ?: return null
        return RemoteServerConfig.parse(raw).getOrNull()
    }

    /**
     * `SharedPreferences.commit()` updates memory before writing to disk and only reports the disk
     * failure, so on failure the previous values are put back to keep memory equal to disk.
     */
    private fun removeDurably(vararg keys: String): Boolean {
        val previous = keys.associateWith { prefs.getString(it, null) }
        val editor = prefs.edit()
        keys.forEach { editor.remove(it) }
        if (editor.commit()) return true
        val restore = prefs.edit()
        previous.forEach { (key, value) -> if (value != null) restore.putString(key, value) else restore.remove(key) }
        restore.commit()
        return false
    }

    private fun putEncrypted(key: String, value: String) {
        prefs.edit().putString(key, cipher.encrypt(value)).apply()
    }

    private fun getDecrypted(key: String): String? =
        (getDecryptedResult(key) as? SecretReadResult.Present)?.value

    private fun getDecryptedResult(key: String): SecretReadResult<String> {
        if (!prefs.contains(key)) return SecretReadResult.Missing
        val raw = prefs.getString(key, null) ?: return SecretReadResult.Missing
        val decrypted = try {
            cipher.decrypt(raw)
        } catch (_: Exception) {
            return SecretReadResult.Unreadable("cipher_exception")
        }
        return if (decrypted != null) {
            SecretReadResult.Present(decrypted)
        } else {
            SecretReadResult.Unreadable("decrypt_returned_null")
        }
    }

    companion object {
        const val DEFAULT_PREFS_NAME = "velvet_secure_credentials"
        private const val KEY_STREMIO_AUTH_KEY = "stremio_auth_key_enc"
        private const val KEY_STREMIO_USER_JSON = "stremio_user_enc"
        private const val KEY_TRAKT_CREDENTIALS = "trakt_credentials_enc"
        private const val KEY_TRAKT_TOKEN = "trakt_token_enc"
        private const val KEY_TRAKT_ACCOUNT_ID = "trakt_account_id_enc"
        private const val KEY_REMOTE_SERVER_URL = "remote_server_url_enc"
    }
}
