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

    /** Tests supply the process store. */
    @Synchronized
    internal fun useForTest(context: Context, resumeStore: PlaybackResumeStore) {
        owner = context.applicationContext
        store = resumeStore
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
