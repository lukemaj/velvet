package com.velvet.tv.app

import android.content.SharedPreferences
import com.velvet.tv.app.data.AccountOwner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The record of whose data the TV holds, over preferences whose disk can fail. */
class StoredAccountOwnerTest {
    /**
     * Preferences as Android implements them: an edit goes into memory first,
     * then to disk, and `commit()` says whether the disk took it. When it did
     * not, memory already holds the new value.
     */
    private class Prefs : SharedPreferences {
        val memory = HashMap<String, String?>()
        val disk = HashMap<String, String?>()
        var diskFails = false

        override fun getString(key: String, defValue: String?): String? = memory[key] ?: defValue
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = HashMap<String, String?>()
            override fun putString(key: String, value: String?) = apply { pending[key] = value }
            override fun commit(): Boolean {
                memory.putAll(pending)
                if (diskFails) return false
                disk.putAll(pending)
                return true
            }
            override fun apply() {
                commit()
            }
            override fun remove(key: String) = apply { pending[key] = null }
            override fun clear() = this
            override fun putStringSet(key: String, values: MutableSet<String>?) = this
            override fun putInt(key: String, value: Int) = this
            override fun putLong(key: String, value: Long) = this
            override fun putFloat(key: String, value: Float) = this
            override fun putBoolean(key: String, value: Boolean) = this
        }
        override fun getAll(): MutableMap<String, *> = memory
        override fun getStringSet(key: String, defValues: MutableSet<String>?) = defValues
        override fun getInt(key: String, defValue: Int) = defValue
        override fun getLong(key: String, defValue: Long) = defValue
        override fun getFloat(key: String, defValue: Float) = defValue
        override fun getBoolean(key: String, defValue: Boolean) = defValue
        override fun contains(key: String) = memory.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit
    }

    @Test
    fun aMarkerTheDiskDidNotTakeIsNotReportedAsWritten() {
        val prefs = Prefs()
        val owner = StoredAccountOwner(prefs)
        assertTrue(owner.record("scope-of-user-a"))

        // The sign-out marker cannot be written.
        prefs.diskFails = true
        assertFalse(owner.record(AccountOwner.SIGN_OUT_DUE))

        // Asked again, as a retry does, the record still names what is on disk: the old owner.
        // The preferences' own memory says otherwise, which is why it is not what is read.
        assertEquals(AccountOwner.SIGN_OUT_DUE, prefs.getString("scope", null))
        assertEquals("scope-of-user-a", owner.scope)

        // After a kill and restart the TV knows exactly what the record said: no marker.
        assertEquals("scope-of-user-a", StoredAccountOwner(Prefs().apply { memory.putAll(prefs.disk) }).scope)

        // Once the disk works the marker is written and reported.
        prefs.diskFails = false
        assertTrue(owner.record(AccountOwner.SIGN_OUT_DUE))
        assertEquals(AccountOwner.SIGN_OUT_DUE, owner.scope)
        assertEquals(AccountOwner.SIGN_OUT_DUE, prefs.disk["scope"])
    }

    @Test
    fun browsingDuringWipePersistsAcrossRestartsAndClearsOnBoundaryTransition() {
        val prefs = Prefs()
        val owner = StoredAccountOwner(prefs)
        assertTrue(owner.record(AccountOwner.WIPE_DUE))
        assertTrue(owner.recordBrowsingDuringWipe("scope-of-user-b"))

        // Fresh StoredAccountOwner reading persisted disk state restores both WIPE_DUE and viewer B.
        val restarted = StoredAccountOwner(Prefs().apply { memory.putAll(prefs.disk); disk.putAll(prefs.disk) })
        assertEquals(AccountOwner.WIPE_DUE, restarted.scope)
        assertEquals("scope-of-user-b", restarted.browsingDuringWipe)

        // Transitioning to TRAKT_DUE or a real owner clears browsingDuringWipe atomically.
        assertTrue(restarted.record(AccountOwner.TRAKT_DUE))
        assertEquals(null, restarted.browsingDuringWipe)
        assertEquals(AccountOwner.WipeViewer.None, restarted.wipeViewer)
    }

    @Test
    fun legacyWipeDueWithoutWipeViewerKeyReadsAsUnknownWhileNewWipeDueReadsAsNone() {
        val legacyPrefs = Prefs().apply {
            memory["scope"] = AccountOwner.WIPE_DUE
            disk["scope"] = AccountOwner.WIPE_DUE
        }
        val legacy = StoredAccountOwner(legacyPrefs)
        assertEquals(AccountOwner.WIPE_DUE, legacy.scope)
        assertEquals(AccountOwner.WipeViewer.Unknown, legacy.wipeViewer)

        val freshPrefs = Prefs()
        val fresh = StoredAccountOwner(freshPrefs)
        assertTrue(fresh.record(AccountOwner.WIPE_DUE))
        val reloaded = StoredAccountOwner(Prefs().apply { memory.putAll(freshPrefs.disk); disk.putAll(freshPrefs.disk) })
        assertEquals(AccountOwner.WIPE_DUE, reloaded.scope)
        assertEquals(AccountOwner.WipeViewer.None, reloaded.wipeViewer)
    }
}
