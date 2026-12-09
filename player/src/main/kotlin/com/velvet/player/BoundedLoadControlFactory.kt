package com.velvet.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.upstream.DefaultAllocator
import kotlin.math.min

data class LoadControlConfig(
    val minBufferMs: Int = 10_000,
    val maxBufferMs: Int = 30_000,
    val bufferForPlaybackMs: Int = 1_500,
    val bufferForPlaybackAfterRebufferMs: Int = 2_500,
    val backBufferMs: Int = 2_000,
    val targetBufferBytes: Int = defaultTargetBufferBytes(),
    val individualAllocationSize: Int = C.DEFAULT_BUFFER_SEGMENT_SIZE,
    val prioritizeTimeOverSizeThresholds: Boolean = false,
) {
    companion object {
        private const val DEFAULT_CAP_BYTES = 64 * 1024 * 1024L

        fun defaultTargetBufferBytes(maxHeapBytes: Long = Runtime.getRuntime().maxMemory()): Int {
            val thirtyFivePercent = (maxHeapBytes * 0.35).toLong()
            return min(DEFAULT_CAP_BYTES, thirtyFivePercent)
                .coerceAtLeast(8 * 1024 * 1024L)
                .toInt()
        }
    }
}

@OptIn(UnstableApi::class)
object BoundedLoadControlFactory {
    fun create(config: LoadControlConfig = LoadControlConfig()): LoadControl {
        val allocator = DefaultAllocator(true, config.individualAllocationSize)
        return DefaultLoadControl.Builder()
            .setAllocator(allocator)
            .setBufferDurationsMs(
                config.minBufferMs,
                config.maxBufferMs,
                config.bufferForPlaybackMs,
                config.bufferForPlaybackAfterRebufferMs,
            )
            .setBackBuffer(config.backBufferMs, false)
            .setTargetBufferBytes(config.targetBufferBytes)
            .setPrioritizeTimeOverSizeThresholds(config.prioritizeTimeOverSizeThresholds)
            .build()
    }
}
