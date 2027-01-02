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
import java.security.InvalidKeyException
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.KSerializer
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
 * Caches the loaded [SecretKey] so repeated calls avoid `KeyStore.load(null)` IPC overhead,
 * while failing closed whenever AndroidKeyStore is unavailable.
 */
class AndroidKeystoreSecretCipher internal constructor(
    private val alias: String = DEFAULT_KEY_ALIAS,
    private val keyLoader: (String) -> SecretKey,
) : SecretCipher {
    constructor(alias: String = DEFAULT_KEY_ALIAS) : this(alias, ::loadOrCreateAndroidKey)

    private val keyLock = Any()
    @Volatile private var cachedKey: SecretKey? = null

    override fun encrypt(plaintext: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        try {
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        } catch (e: InvalidKeyException) {
            clearCachedKey()
            throw e
        }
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
        try {
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        } catch (e: InvalidKeyException) {
            clearCachedKey()
            throw e
        }
        String(cipher.doFinal(encrypted), Charsets.UTF_8)
    }.getOrNull()

    private fun getOrCreateKey(): SecretKey {
        cachedKey?.let { return it }
        return synchronized(keyLock) {
            cachedKey ?: keyLoader(alias).also { cachedKey = it }
        }
    }

    private fun clearCachedKey() {
        synchronized(keyLock) { cachedKey = null }
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val DEFAULT_KEY_ALIAS = "velvet_secure_prefs_aes256_gcm"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_TAG_BITS = 128

        fun loadOrCreateAndroidKey(alias: String): SecretKey {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            (keyStore.getKey(alias, null) as? SecretKey)?.let { return it }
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
    }
}

/**
 * Encrypted local store for runtime-only Stremio authKey, Trakt credentials/tokens,
 * and remote server URL, with an in-memory read-through cache keyed by stored ciphertext and
 * invalidated on every write, clear, or unreadable transition.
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
    private data class CachedEntry(val ciphertext: String, val value: Any)

    val storeIdentity: String = prefsName
    private val appContext = context.applicationContext
    private val prefs by lazy { openPreferences(appContext, prefsName) }
    private val readCache = ConcurrentHashMap<String, CachedEntry>()

    fun saveStremioAuthKey(authKey: String) = putEncrypted(KEY_STREMIO_AUTH_KEY, authKey)
    fun getStremioAuthKey(): String? = (readStremioAuthKeyResult() as? SecretReadResult.Present)?.value
    fun readStremioAuthKeyResult(): SecretReadResult<String> = readCachedString(KEY_STREMIO_AUTH_KEY)
    fun saveStremioSession(authKey: String, user: StremioUser) = putEncryptedPair(KEY_STREMIO_AUTH_KEY, authKey, KEY_STREMIO_USER_JSON, json.encodeToString(StremioUser.serializer(), user))
    fun clearStremioSession(): Boolean = removeDurably(KEY_STREMIO_AUTH_KEY, KEY_STREMIO_USER_JSON)
    fun saveStremioUser(user: StremioUser) = putEncrypted(KEY_STREMIO_USER_JSON, json.encodeToString(StremioUser.serializer(), user))
    fun getStremioUser(): StremioUser? = (readStremioUserResult() as? SecretReadResult.Present)?.value
    fun readStremioUserResult(): SecretReadResult<StremioUser> = readCachedJson(KEY_STREMIO_USER_JSON, StremioUser.serializer(), "corrupt_stremio_user")
    fun saveTraktCredentials(credentials: TraktClientCredentials) = putEncrypted(KEY_TRAKT_CREDENTIALS, json.encodeToString(TraktClientCredentials.serializer(), credentials))
    fun getTraktCredentials(): TraktClientCredentials? = (readTraktCredentialsResult() as? SecretReadResult.Present)?.value
    fun readTraktCredentialsResult(): SecretReadResult<TraktClientCredentials> = readCachedJson(KEY_TRAKT_CREDENTIALS, TraktClientCredentials.serializer(), "corrupt_trakt_credentials")
    fun saveTraktToken(token: TraktToken) = putEncrypted(KEY_TRAKT_TOKEN, json.encodeToString(TraktToken.serializer(), token))
    fun getTraktToken(): TraktToken? = (readTraktTokenResult() as? SecretReadResult.Present)?.value
    fun readTraktTokenResult(): SecretReadResult<TraktToken> = readCachedJson(KEY_TRAKT_TOKEN, TraktToken.serializer(), "corrupt_trakt_token")
    fun saveTraktAccountId(accountId: String) = putEncrypted(KEY_TRAKT_ACCOUNT_ID, accountId)
    fun getTraktAccountId(): String? = (readTraktAccountIdResult() as? SecretReadResult.Present)?.value
    fun readTraktAccountIdResult(): SecretReadResult<String> = readCachedString(KEY_TRAKT_ACCOUNT_ID)
    fun saveTraktSession(accountId: String, token: TraktToken) = putEncryptedPair(KEY_TRAKT_ACCOUNT_ID, accountId, KEY_TRAKT_TOKEN, json.encodeToString(TraktToken.serializer(), token))
    /** Retains the account owner so a reconnect can recover its local Trakt data. */
    fun clearRejectedTraktToken(): Boolean = removeDurably(KEY_TRAKT_TOKEN)
    fun clearTraktToken(): Boolean = removeDurably(KEY_TRAKT_TOKEN, KEY_TRAKT_ACCOUNT_ID)
    fun saveTmdbApiKey(key: String) = putEncrypted(KEY_TMDB_API_KEY, key)
    fun getTmdbApiKey(): String? = (readCachedString(KEY_TMDB_API_KEY) as? SecretReadResult.Present)?.value?.trim()?.takeIf { it.isNotEmpty() }
    fun clearTmdbApiKey(): Boolean = removeDurably(KEY_TMDB_API_KEY)
    fun saveRemoteServerConfig(config: RemoteServerConfig) = putEncrypted(KEY_REMOTE_SERVER_URL, config.baseUrl)
    fun getRemoteServerConfig(): RemoteServerConfig? = (readCachedString(KEY_REMOTE_SERVER_URL) as? SecretReadResult.Present)?.value?.let { RemoteServerConfig.parse(it).getOrNull() }

    private fun putEncryptedPair(k1: String, v1: String, k2: String, v2: String) {
        val e1 = cipher.encrypt(v1); val e2 = cipher.encrypt(v2)
        readCache.remove(k1); readCache.remove(k2)
        prefs.edit().putString(k1, e1).putString(k2, e2).commit()
    }

    private fun removeDurably(vararg keys: String): Boolean {
        val previous = keys.associateWith { prefs.getString(it, null) }
        keys.forEach { readCache.remove(it) }
        val editor = prefs.edit()
        keys.forEach { editor.remove(it) }
        if (editor.commit()) return true
        val restore = prefs.edit()
        previous.forEach { (key, value) -> if (value != null) restore.putString(key, value) else restore.remove(key) }
        restore.commit()
        keys.forEach { readCache.remove(it) }
        return false
    }

    private fun putEncrypted(key: String, value: String) {
        readCache.remove(key)
        prefs.edit().putString(key, cipher.encrypt(value)).apply()
    }

    private fun readCachedString(key: String): SecretReadResult<String> = readCached(key, "decrypt_returned_null") { it }

    private fun <T : Any> readCachedJson(key: String, serializer: KSerializer<T>, corruptReason: String): SecretReadResult<T> =
        readCached(key, corruptReason) { json.decodeFromString(serializer, it) }

    private inline fun <T : Any> readCached(
        key: String,
        corruptReason: String,
        decode: (String) -> T,
    ): SecretReadResult<T> {
        val raw = prefs.getString(key, null)
        if (raw == null) {
            readCache.remove(key)
            return SecretReadResult.Missing
        }
        val cached = readCache[key]
        if (cached != null && cached.ciphertext == raw) {
            @Suppress("UNCHECKED_CAST")
            return SecretReadResult.Present(cached.value as T)
        }
        val decrypted = try {
            cipher.decrypt(raw)
        } catch (_: Exception) {
            readCache.remove(key)
            return SecretReadResult.Unreadable("cipher_exception")
        } ?: run {
            readCache.remove(key)
            return SecretReadResult.Unreadable("decrypt_returned_null")
        }
        val parsed = try {
            decode(decrypted)
        } catch (_: Exception) {
            readCache.remove(key)
            return SecretReadResult.Unreadable(corruptReason)
        }
        readCache[key] = CachedEntry(raw, parsed)
        return SecretReadResult.Present(parsed)
    }

    companion object {
        const val DEFAULT_PREFS_NAME = "velvet_secure_credentials"
        private const val KEY_STREMIO_AUTH_KEY = "stremio_auth_key_enc"
        private const val KEY_STREMIO_USER_JSON = "stremio_user_enc"
        private const val KEY_TRAKT_CREDENTIALS = "trakt_credentials_enc"
        private const val KEY_TRAKT_TOKEN = "trakt_token_enc"
        private const val KEY_TRAKT_ACCOUNT_ID = "trakt_account_id_enc"
        private const val KEY_REMOTE_SERVER_URL = "remote_server_url_enc"
        private const val KEY_TMDB_API_KEY = "tmdb_api_key_enc"
    }
}
