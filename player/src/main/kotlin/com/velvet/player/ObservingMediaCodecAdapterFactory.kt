package com.velvet.player

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.PersistableBundle
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.CryptoInfo
import androidx.media3.exoplayer.mediacodec.DefaultMediaCodecAdapterFactory
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

fun interface VideoFrameRenderObserver {
    fun onVideoFrameRendered(presentationTimeUs: Long, renderTimeNs: Long)
}

/**
 * Wraps Media3's video MediaCodecAdapter to observe real MediaCodec.OnFrameRenderedListener
 * timestamps (never release-time approximations) and optionally inject one known >= 150 ms
 * presentation gap during the on-TV observability self-check.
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
        val mime = configuration.format.sampleMimeType.orEmpty()
        if (!mime.startsWith("video/")) {
            return adapter
        }
        return ObservingMediaCodecAdapter(
            delegate = adapter,
            callbackHandler = callbackHandler,
            observer = observer,
            selfCheckInjectGapMs = selfCheckInjectGapMs,
            onSelfCheckGapInjected = onSelfCheckGapInjected,
        )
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
    ) : MediaCodecAdapter {
        @Volatile
        private var upstreamListener: MediaCodecAdapter.OnFrameRenderedListener? = null

        @Volatile
        private var upstreamHandler: Handler? = null

        private val releasedFrameCount = AtomicLong(0L)
        private val gapInjected = AtomicBoolean(false)

        init {
            delegate.setOnFrameRenderedListener(
                { codec, presentationTimeUs, nanoTime ->
                    observer.onVideoFrameRendered(presentationTimeUs, nanoTime)
                    val target = upstreamListener
                    val targetHandler = upstreamHandler
                    if (target != null) {
                        if (targetHandler != null && targetHandler.looper != callbackHandler.looper) {
                            targetHandler.post { target.onFrameRendered(codec, presentationTimeUs, nanoTime) }
                        } else {
                            target.onFrameRendered(codec, presentationTimeUs, nanoTime)
                        }
                    }
                },
                callbackHandler,
            )
        }

        override fun dequeueInputBufferIndex(): Int = delegate.dequeueInputBufferIndex()

        override fun dequeueOutputBufferIndex(bufferInfo: MediaCodec.BufferInfo): Int =
            delegate.dequeueOutputBufferIndex(bufferInfo)

        override fun getOutputFormat(): MediaFormat = delegate.getOutputFormat()

        override fun getInputBuffer(index: Int): ByteBuffer? = delegate.getInputBuffer(index)

        override fun useInputBuffer(runnable: Runnable) {
            delegate.useInputBuffer(runnable)
        }

        override fun getOutputBuffer(index: Int): ByteBuffer? = delegate.getOutputBuffer(index)

        override fun queueInputBuffer(
            index: Int,
            offset: Int,
            size: Int,
            presentationTimeUs: Long,
            flags: Int,
        ) {
            delegate.queueInputBuffer(index, offset, size, presentationTimeUs, flags)
        }

        override fun queueSecureInputBuffer(
            index: Int,
            offset: Int,
            info: CryptoInfo,
            presentationTimeUs: Long,
            flags: Int,
        ) {
            delegate.queueSecureInputBuffer(index, offset, info, presentationTimeUs, flags)
        }

        override fun releaseOutputBuffer(index: Int, render: Boolean) {
            if (render) {
                maybeInjectSelfCheckGap()
            }
            delegate.releaseOutputBuffer(index, render)
        }

        override fun releaseOutputBuffer(index: Int, renderTimeStampNs: Long) {
            val injected = maybeInjectSelfCheckGap()
            val timestamp = if (injected) System.nanoTime() else renderTimeStampNs
            delegate.releaseOutputBuffer(index, timestamp)
        }

        private fun maybeInjectSelfCheckGap(): Boolean {
            val count = releasedFrameCount.incrementAndGet()
            if (selfCheckInjectGapMs > 0 && count >= SELF_CHECK_TRIGGER_FRAME && gapInjected.compareAndSet(false, true)) {
                runCatching { Thread.sleep(selfCheckInjectGapMs.toLong()) }
                onSelfCheckGapInjected()
                return true
            }
            return false
        }

        override fun flush() = delegate.flush()

        override fun release() = delegate.release()

        override fun setOnFrameRenderedListener(
            listener: MediaCodecAdapter.OnFrameRenderedListener,
            handler: Handler,
        ) {
            // Preserve our observer while forwarding to any listener Media3 registers.
            upstreamListener = listener
            upstreamHandler = handler
        }

        override fun registerOnBufferAvailableListener(
            listener: MediaCodecAdapter.OnBufferAvailableListener,
        ): Boolean = delegate.registerOnBufferAvailableListener(listener)

        override fun setOutputSurface(surface: Surface) = delegate.setOutputSurface(surface)

        override fun detachOutputSurface() = delegate.detachOutputSurface()

        override fun setParameters(params: Bundle) = delegate.setParameters(params)

        override fun setVideoScalingMode(scalingMode: Int) = delegate.setVideoScalingMode(scalingMode)

        override fun needsReconfiguration(): Boolean = delegate.needsReconfiguration()

        override fun getMetrics(): PersistableBundle = delegate.getMetrics()

        override fun subscribeToVendorParameters(names: MutableList<String>) =
            delegate.subscribeToVendorParameters(names)

        override fun unsubscribeFromVendorParameters(names: MutableList<String>) =
            delegate.unsubscribeFromVendorParameters(names)

        private companion object {
            const val SELF_CHECK_TRIGGER_FRAME = 100L
        }
    }
}
