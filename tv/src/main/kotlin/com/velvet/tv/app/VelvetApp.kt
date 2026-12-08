package com.velvet.tv.app

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.allowHardware
import com.velvet.core.data.DefaultVelvetDataClient
import com.velvet.core.storage.PlaybackResumeStore
import com.velvet.fake.GeneratedArtFetcher
import com.velvet.feature.api.SourcePicks
import com.velvet.feature.player.withoutCredentials
import com.velvet.tv.app.data.RealData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * What lives as long as the process: one data client, one adapter over it and
 * one resume store. An activity that is recreated gets the same instances, so
 * there is never a second database connection or a second sync running.
 */
class AppGraph(context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** For short clean-up work that must finish after a screen has gone. */
    val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val resumeStore: PlaybackResumeStore by lazy {
        PlaybackResumeStore.create(context).also { store ->
            // A process that died mid-film left its source's address in the newest resume
            // record. Only the position may stay.
            background.launch {
                runCatching { store.getMostRecent()?.let { store.save(it.copy(source = withoutCredentials(it.source), lastResolvedUrl = null)) } }
            }
        }
    }
    val client: DefaultVelvetDataClient by lazy { DefaultVelvetDataClient.create(context) }
    val real: RealData by lazy {
        RealData(client, scope, StoredSourcePicks(context)).also { real ->
            // The launcher's Watch Next row is brought up to date when the account has synced
            // and whenever playback pauses or ends, not on every progress write in between.
            val publisher = WatchNextPublisher(context)
            scope.launch { real.watchNextDue.collect { publisher.sync(real.continueWatching.first()) } }
        }
    }
}

/**
 * The viewer's manual source choices, kept in app-private storage so they
 * survive a restart. One short entry per title the viewer chose a source for.
 */
class StoredSourcePicks(context: Context) : SourcePicks {
    private val prefs = context.getSharedPreferences("source_picks", Context.MODE_PRIVATE)
    override fun pickFor(titleId: String): String? = prefs.getString(titleId, null)
    override fun remember(titleId: String, pickKey: String) = prefs.edit().putString(titleId, pickKey).apply()
}

class VelvetApp : Application(), SingletonImageLoader.Factory {
    val graph: AppGraph by lazy { AppGraph(applicationContext) }

    /**
     * One image loader for the app. Its memory cache is capped at 32 MB, or
     * 24 MB on a low-RAM TV: a Home screen holds about 12 MB of artwork, so the
     * cap leaves room for the next screen without letting artwork grow with use.
     * Bitmaps are hardware bitmaps, decoded at the size they are drawn.
     */
    override fun newImageLoader(context: PlatformContext): ImageLoader {
        val lowRam = (getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).isLowRamDevice
        val capBytes = (if (lowRam) IMAGE_CACHE_LOW_RAM_MB else IMAGE_CACHE_MB) * 1024L * 1024L
        return ImageLoader.Builder(context)
            .memoryCache { MemoryCache.Builder().maxSizeBytes(capBytes).build() }
            .allowHardware(true)
            .components {
                add(GeneratedArtFetcher.Factory())
                add(OkHttpNetworkFetcherFactory())
            }
            .build()
    }

    companion object {
        const val IMAGE_CACHE_MB = 32
        const val IMAGE_CACHE_LOW_RAM_MB = 24
    }
}
