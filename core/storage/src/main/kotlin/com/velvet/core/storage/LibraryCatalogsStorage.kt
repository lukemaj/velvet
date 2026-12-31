package com.velvet.core.storage

import android.content.Context
import android.content.SharedPreferences

/**
 * Keeps which addon catalogs the viewer chose for Library, in app-private [SharedPreferences].
 * The keys identify an addon by a hash of its address, never by the address itself, which can hold credentials.
 */
class LibraryCatalogsStorage(private val prefs: SharedPreferences) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
    )

    fun read(): Set<String> = prefs.getStringSet(KEY_CHOSEN, null)?.toSet().orEmpty()
    fun write(keys: Set<String>) = prefs.edit().putStringSet(KEY_CHOSEN, keys.toSet()).apply()
    fun clear(): Boolean = prefs.edit().clear().commit()

    companion object {
        const val PREFS_NAME = "library_catalogs"
        private const val KEY_CHOSEN = "chosen"
    }
}
