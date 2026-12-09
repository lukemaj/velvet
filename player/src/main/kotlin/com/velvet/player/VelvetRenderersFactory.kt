package com.velvet.player

import android.content.Context
import android.media.AudioAttributes as PlatformAudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Clock
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.audio.AudioOffloadSupport
import androidx.media3.exoplayer.audio.AudioOutputProvider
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

    // Velvet's renderer comes first so it takes every merge-mode text track (SRT, WebVTT, SSA/ASS)
    // and applies the subtitle timing adjustment; the stock one after it plays replace-mode tracks
    // (tx3g, PGS, VobSub, DVB) and CEA-608/708 captions as Media3 does, without an offset.
    override fun buildTextRenderers(
        context: Context,
        output: TextOutput,
        outputLooper: Looper,
        extensionRendererMode: Int,
        out: ArrayList<Renderer>,
    ) {
        out.add(ShiftedTextRenderer(output, outputLooper))
        super.buildTextRenderers(context, output, outputLooper, extensionRendererMode, out)
    }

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
        // Atmos, TrueHD) passthrough and external AVR DTS-HD passthrough. The route is read on
        // every format query so a later switch between speaker and AVR applies the right policy.
        return PassthroughFilteringAudioSink(base) { format ->
            val mime = format.sampleMimeType
            val dtsHd = mime == MimeTypes.AUDIO_DTS_HD || mime == MimeTypes.AUDIO_DTS_X
            !(dtsHd && isRoutedStrictlyToBuiltinSpeaker(context))
        }
    }

    private fun isRoutedStrictlyToBuiltinSpeaker(context: Context): Boolean =
        com.velvet.player.isRoutedStrictlyToBuiltinSpeaker(context)
}

internal fun isRoutedStrictlyToBuiltinSpeaker(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
    val audioManager = context.getSystemService(AudioManager::class.java) ?: return false
    val attrs = PlatformAudioAttributes.Builder()
        .setUsage(PlatformAudioAttributes.USAGE_MEDIA)
        .setContentType(PlatformAudioAttributes.CONTENT_TYPE_MOVIE)
        .build()
    val devices = runCatching { audioManager.getAudioDevicesForAttributes(attrs) }.getOrNull()
    return !devices.isNullOrEmpty() && devices.all { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
}

/**
 * Rejects formats that [allowFormat] refuses and forwards everything else to [delegate].
 *
 * Kotlin interface delegation (`by delegate`) does not forward Java default methods, so every
 * default method of [AudioSink] is overridden explicitly. Without that, calls such as
 * `release()` and `setOutputStreamOffsetUs()` would hit the interface's no-op bodies.
 */
@OptIn(UnstableApi::class)
internal class PassthroughFilteringAudioSink(
    private val delegate: AudioSink,
    private val allowFormat: (Format) -> Boolean,
) : AudioSink by delegate {

    override fun supportsFormat(format: Format): Boolean =
        allowFormat(format) && delegate.supportsFormat(format)

    override fun getFormatSupport(format: Format): Int =
        if (allowFormat(format)) delegate.getFormatSupport(format) else AudioSink.SINK_FORMAT_UNSUPPORTED

    override fun getFormatOffloadSupport(format: Format): AudioOffloadSupport =
        if (allowFormat(format)) delegate.getFormatOffloadSupport(format) else AudioOffloadSupport.DEFAULT_UNSUPPORTED

    override fun setPlayerId(playerId: PlayerId?) = delegate.setPlayerId(playerId)

    override fun setClock(clock: Clock) = delegate.setClock(clock)

    override fun setPreferredDevice(audioDeviceInfo: AudioDeviceInfo?) = delegate.setPreferredDevice(audioDeviceInfo)

    override fun setVirtualDeviceId(virtualDeviceId: Int) = delegate.setVirtualDeviceId(virtualDeviceId)

    override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) = delegate.setOutputStreamOffsetUs(outputStreamOffsetUs)

    override fun setOffloadMode(offloadMode: Int) = delegate.setOffloadMode(offloadMode)

    override fun setOffloadDelayPadding(delayInFrames: Int, paddingInFrames: Int) =
        delegate.setOffloadDelayPadding(delayInFrames, paddingInFrames)

    override fun setAudioOutputProvider(audioOutputProvider: AudioOutputProvider) =
        delegate.setAudioOutputProvider(audioOutputProvider)

    override fun release() = delegate.release()
}
