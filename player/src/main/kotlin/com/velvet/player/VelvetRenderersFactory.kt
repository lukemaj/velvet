package com.velvet.player

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter

@OptIn(UnstableApi::class)
class VelvetRenderersFactory(
    context: Context,
    private val codecAdapterFactory: ObservingMediaCodecAdapterFactory,
    private val forcePcmFallback: Boolean = false,
) : DefaultRenderersFactory(context) {
    init {
        setExtensionRendererMode(
            if (forcePcmFallback) EXTENSION_RENDERER_MODE_PREFER else EXTENSION_RENDERER_MODE_ON,
        )
        setEnableDecoderFallback(true)
    }

    override fun getCodecAdapterFactory(): MediaCodecAdapter.Factory = codecAdapterFactory

    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink? {
        if (!forcePcmFallback) {
            return super.buildAudioSink(context, enableFloatOutput, enableAudioTrackPlaybackParams)
        }
        val pcmOnlyCapabilities = AudioCapabilities(intArrayOf(C.ENCODING_PCM_16BIT), 8)
        return DefaultAudioSink.Builder(context)
            .setAudioCapabilities(pcmOnlyCapabilities)
            .setEnableFloatOutput(false)
            .setEnableAudioTrackPlaybackParams(false)
            .build()
    }
}
