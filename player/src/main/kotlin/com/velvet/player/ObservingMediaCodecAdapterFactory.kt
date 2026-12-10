package com.velvet.player

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.DefaultMediaCodecAdapterFactory
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

fun interface VideoFrameRenderObserver {
    fun onVideoFrameRendered(presentationTimeUs: Long, renderTimeNs: Long)
}

/**
 * Wraps Media3's video [MediaCodecAdapter] to observe real `MediaCodec.OnFrameRenderedListener`
 * timestamps and optionally inject one known >= 150 ms presentation gap for the on-TV self-check.
 */
@OptIn(UnstableApi::class)
class ObservingMediaCodecAdapterFactory(
    context: Context,
    private val observer: VideoFrameRenderObserver,
    private val selfCheckInjectGapMs: Int = 0,
    private val onSelfCheckGapInjected: () -> Unit = {},
) : MediaCodecAdapter.Factory {
    private val delegateFactory = DefaultMediaCodecAdapterFactory(context)
    private val callbackThread = HandlerThread("velvet-frame-rendered").apply { start() }
    private val callbackHandler = Handler(callbackThread.looper)

    override fun createAdapter(configuration: MediaCodecAdapter.Configuration): MediaCodecAdapter {
        val adapter = delegateFactory.createAdapter(configuration)
        if (!configuration.format.sampleMimeType.orEmpty().startsWith("video/")) return adapter
        return ObservingMediaCodecAdapter(adapter, callbackHandler, observer, selfCheckInjectGapMs, onSelfCheckGapInjected)
    }

    fun release() {
        callbackThread.quitSafely()
    }

    private class ObservingMediaCodecAdapter(
        private val delegate: MediaCodecAdapter,
        private val callbackHandler: Handler,
        private val observer: VideoFrameRenderObserver,
        private val selfCheckInjectGapMs: Int,
        private val onSelfCheckGapInjected: () -> Unit,
    ) : MediaCodecAdapter by delegate {
        @Volatile private var upstreamListener: MediaCodecAdapter.OnFrameRenderedListener? = null
        @Volatile private var upstreamHandler: Handler? = null
        private val releasedFrameCount = AtomicLong(0L)
        private val gapInjected = AtomicBoolean(false)

        init {
            delegate.setOnFrameRenderedListener(
                { codec, presentationTimeUs, nanoTime ->
                    observer.onVideoFrameRendered(presentationTimeUs, nanoTime)
                    val target = upstreamListener ?: return@setOnFrameRenderedListener
                    val targetHandler = upstreamHandler
                    if (targetHandler != null && targetHandler.looper != callbackHandler.looper) {
                        targetHandler.post { target.onFrameRendered(codec, presentationTimeUs, nanoTime) }
                    } else {
                        target.onFrameRendered(codec, presentationTimeUs, nanoTime)
                    }
                },
                callbackHandler,
            )
        }

        // Explicitly forward Java default methods (Kotlin `by delegate` does not forward them).
        override fun useInputBuffer(runnable: Runnable) = delegate.useInputBuffer(runnable)

        override fun registerOnBufferAvailableListener(listener: MediaCodecAdapter.OnBufferAvailableListener): Boolean =
            delegate.registerOnBufferAvailableListener(listener)

        override fun releaseOutputBuffer(index: Int, render: Boolean) {
            if (render) maybeInjectSelfCheckGap()
            delegate.releaseOutputBuffer(index, render)
        }

        override fun releaseOutputBuffer(index: Int, renderTimeStampNs: Long) {
            val timestamp = if (maybeInjectSelfCheckGap()) System.nanoTime() else renderTimeStampNs
            delegate.releaseOutputBuffer(index, timestamp)
        }

        override fun setOnFrameRenderedListener(listener: MediaCodecAdapter.OnFrameRenderedListener, handler: Handler) {
            upstreamListener = listener
            upstreamHandler = handler
        }

        private fun maybeInjectSelfCheckGap(): Boolean {
            if (selfCheckInjectGapMs > 0 && releasedFrameCount.incrementAndGet() >= SELF_CHECK_TRIGGER_FRAME &&
                gapInjected.compareAndSet(false, true)
            ) {
                runCatching { Thread.sleep(selfCheckInjectGapMs.toLong()) }
                onSelfCheckGapInjected()
                return true
            }
            return false
        }

        private companion object {
            const val SELF_CHECK_TRIGGER_FRAME = 100L
        }
    }
}
