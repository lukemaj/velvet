package com.velvet.core.storage

import android.content.Context
import com.velvet.core.model.RemoteServerConfig

/**
 * Stores runtime-only debug server configuration in app-private SharedPreferences.
 * Never ships default hosts, LAN IPs, or infoHashes.
 */
class DebugConfigStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun saveServerConfig(config: RemoteServerConfig) {
        prefs.edit().putString(KEY_SERVER_URL, config.baseUrl).apply()
    }

    fun getServerConfig(): RemoteServerConfig? {
        val raw = prefs.getString(KEY_SERVER_URL, null) ?: return null
        return RemoteServerConfig.parse(raw).getOrNull()
    }

    fun saveLastContentKey(contentKey: String) {
        prefs.edit().putString(KEY_LAST_CONTENT_KEY, contentKey).apply()
    }

    fun getLastContentKey(): String? = prefs.getString(KEY_LAST_CONTENT_KEY, null)

    fun setDeveloperTelemetryEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_DEV_TELEMETRY, enabled).apply()
    }

    fun isDeveloperTelemetryEnabled(defaultValue: Boolean): Boolean =
        prefs.getBoolean(KEY_DEV_TELEMETRY, defaultValue)

    private companion object {
        const val PREFS_NAME = "velvet_debug_config"
        const val KEY_SERVER_URL = "server_url"
        const val KEY_LAST_CONTENT_KEY = "last_content_key"
        const val KEY_DEV_TELEMETRY = "dev_telemetry_enabled"
    }
}
