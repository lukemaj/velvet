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
import com.velvet.fake.GeneratedArtFetcher

class VelvetApp : Application(), SingletonImageLoader.Factory {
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
