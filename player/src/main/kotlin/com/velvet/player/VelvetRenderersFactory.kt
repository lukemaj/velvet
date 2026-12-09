package com.velvet.player

import android.content.Context
import android.media.AudioAttributes as PlatformAudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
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
        val base = super.buildAudioSink(
            context,
            if (forcePcmFallback) false else enableFloatOutput,
            if (forcePcmFallback) false else enableAudioTrackPlaybackParams,
        ) ?: return null

        if (forcePcmFallback) {
            return PassthroughFilteringAudioSink(base) { format ->
                format.sampleMimeType == MimeTypes.AUDIO_RAW && Util.isEncodingLinearPcm(format.pcmEncoding)
            }
        }

        // On internal TV speakers (no external HDMI/eARC AVR), MediaTek's DTS-HD offload
        // pipeline returns -22 and enters a multi-second AudioTrack underrun loop. Rejecting
        // DTS-HD passthrough here routes DTS-HD MA cleanly to Jellyfin FfmpegAudioRenderer PCM
        // (with the visible PCM badge) while preserving full Dolby (AC3, E-AC-3, E-AC-3 JOC
        // Atmos, TrueHD) passthrough and external AVR DTS-HD passthrough.
        if (isRoutedStrictlyToBuiltinSpeaker(context)) {
            return PassthroughFilteringAudioSink(base) { format ->
                val mime = format.sampleMimeType
                mime != MimeTypes.AUDIO_DTS_HD && mime != MimeTypes.AUDIO_DTS_X
            }
        }

        return base
    }

    private fun isRoutedStrictlyToBuiltinSpeaker(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        val audioManager = context.getSystemService(AudioManager::class.java) ?: return false
        val attrs = PlatformAudioAttributes.Builder()
            .setUsage(PlatformAudioAttributes.USAGE_MEDIA)
            .setContentType(PlatformAudioAttributes.CONTENT_TYPE_MOVIE)
            .build()
        val devices = runCatching { audioManager.getAudioDevicesForAttributes(attrs) }.getOrNull()
        return !devices.isNullOrEmpty() && devices.all { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
    }
}

@OptIn(UnstableApi::class)
private class PassthroughFilteringAudioSink(
    private val delegate: AudioSink,
    private val allowFormat: (Format) -> Boolean,
) : AudioSink by delegate {

    override fun supportsFormat(format: Format): Boolean =
        allowFormat(format) && delegate.supportsFormat(format)

    override fun getFormatSupport(format: Format): Int =
        if (allowFormat(format)) delegate.getFormatSupport(format) else AudioSink.SINK_FORMAT_UNSUPPORTED
}
