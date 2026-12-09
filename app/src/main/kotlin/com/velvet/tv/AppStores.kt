package com.velvet.tv

import android.content.Context
import com.velvet.core.storage.PlaybackResumeStore

/**
 * One resume store per process. Resume saves are queued past an activity's destroy, so the store
 * they write to must not close with the activity.
 */
internal object AppStores {
    private var owner: Context? = null
    private var store: PlaybackResumeStore? = null

    private var savedOwner: Context? = null
    private var savedStore: PlaybackResumeStore? = null
    private var testStore: PlaybackResumeStore? = null

    /** Tests supply the process store; [restoreAfterTest] closes it and puts the previous one back. */
    @Synchronized
    internal fun useForTest(context: Context, resumeStore: PlaybackResumeStore) {
        if (testStore == null) {
            savedOwner = owner
            savedStore = store
        } else if (testStore !== resumeStore) {
            testStore?.close() // a replaced test store must not leak
        }
        testStore = resumeStore
        owner = context.applicationContext
        store = resumeStore
    }

    @Synchronized
    internal fun restoreAfterTest() {
        if (testStore == null) return // idempotent
        testStore?.close()
        testStore = null
        owner = savedOwner
        store = savedStore
        savedOwner = null
        savedStore = null
    }

    @Synchronized
    fun resumeStore(context: Context): PlaybackResumeStore {
        val app = context.applicationContext
        store?.takeIf { owner === app }?.let { return it }
        return PlaybackResumeStore.create(app).also {
            owner = app
            store = it
        }
    }
}
