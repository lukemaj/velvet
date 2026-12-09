package com.velvet.player

import android.os.Handler
import android.os.Looper
import android.os.Message
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.extractor.text.CueDecoder
import com.velvet.core.model.subtitles.ShiftedCueTimeline

/**
 * Velvet's text renderer: shows subtitle cues shifted by the viewer's timing adjustment.
 *
 * Media3 parses every text track it can during extraction (embedded SRT, SSA/ASS, tx3g, PGS,
 * WebVTT and addon subtitle files alike) into [MimeTypes.APPLICATION_MEDIA3_CUES] samples; this
 * renderer reads those, keeps them in a [ShiftedCueTimeline] and at each position outputs the
 * cues active at `position - offset`. Positive offsets show subtitles later, negative earlier.
 * Samples are read as soon as they are buffered, so cues ahead of the playhead are already there
 * when a negative offset needs them. A new offset ([setSubtitleOffsetMs]) re-renders at once,
 * paused or playing, and applies to the cue on screen and every later one, also after seeks.
 *
 * Stremio's web player shifts only addon subtitles (its delay control is disabled for embedded
 * tracks); Velvet shifts embedded tracks too, since remuxed releases are often mistimed as well and
 * one control for every track is simpler on a remote.
 *
 * Limits: formats Media3 still decodes in the renderer (CEA-608/708 captions) stay with the stock
 * `TextRenderer` without an offset. After a seek to a part never buffered and more than
 * [RETAIN_PAST_US] from anything read, a positive offset cannot bring back a cue that ended before
 * the seek position, because the source does not deliver it again.
 */
@OptIn(UnstableApi::class)
class ShiftedTextRenderer(
    private val output: TextOutput,
    outputLooper: Looper?,
) : BaseRenderer(C.TRACK_TYPE_TEXT), Handler.Callback {

    private val outputHandler: Handler? = outputLooper?.let { Util.createHandler(it, this) }
    private val cueDecoder = CueDecoder()
    private val inputBuffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
    private val formatHolder = FormatHolder()
    private val timeline = ShiftedCueTimeline<Cue>()

    private var offsetUs = 0L
    private var inputEnded = false
    private var lastOutput: List<ShiftedCueTimeline.Entry<Cue>> = emptyList()
    private var lastPositionUs = C.TIME_UNSET

    override fun getName(): String = NAME

    override fun supportsFormat(format: Format): Int = RendererCapabilities.create(
        when {
            format.sampleMimeType == MimeTypes.APPLICATION_MEDIA3_CUES ->
                if (format.cryptoType == C.CRYPTO_TYPE_NONE) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_DRM
            MimeTypes.isText(format.sampleMimeType) -> C.FORMAT_UNSUPPORTED_SUBTYPE
            else -> C.FORMAT_UNSUPPORTED_TYPE
        },
    )

    override fun handleMessage(messageType: Int, message: Any?) {
        if (messageType == MSG_SET_SUBTITLE_OFFSET_MS) {
            offsetUs = (message as Long) * 1000
        } else {
            super.handleMessage(messageType, message)
        }
    }

    override fun onStreamChanged(
        formats: Array<out Format>,
        startPositionUs: Long,
        offsetUs: Long,
        mediaPeriodId: MediaSource.MediaPeriodId,
    ) {
        timeline.clear()
        timeline.mode = if (formats[0].cueReplacementBehavior == Format.CUE_REPLACEMENT_BEHAVIOR_MERGE) {
            ShiftedCueTimeline.Mode.MERGE
        } else {
            ShiftedCueTimeline.Mode.REPLACE
        }
    }

    // The timeline is kept across seeks (same stream, same time base): cues read before a seek can
    // still be needed when a positive offset holds them on screen past the seek position, and the
    // source does not deliver again a cue that ended before it. Re-delivered cues are ignored.
    override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamIsResetToKeyFrame: Boolean) {
        inputEnded = false
        lastPositionUs = positionUs
        output(emptyList(), positionUs)
    }

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        readBufferedSamples()
        val active = timeline.activeAt(positionUs, offsetUs)
        if (active != lastOutput) output(active, active.maxOfOrNull { it.startUs + offsetUs } ?: positionUs)
        timeline.discardEndedBefore(positionUs, offsetUs, RETAIN_PAST_US)
        lastPositionUs = positionUs
    }

    override fun isReady(): Boolean = true

    override fun isEnded(): Boolean =
        inputEnded && lastPositionUs != C.TIME_UNSET && !timeline.hasCuesAtOrAfter(lastPositionUs, offsetUs)

    override fun onDisabled() {
        timeline.clear()
        inputEnded = false
        output(emptyList(), lastPositionUs.takeIf { it != C.TIME_UNSET } ?: 0L)
        lastPositionUs = C.TIME_UNSET
    }

    override fun handleMessage(msg: Message): Boolean {
        deliver(msg.obj as CueGroup)
        return true
    }

    private fun readBufferedSamples() {
        var reads = 0
        while (!inputEnded && reads++ < MAX_READS_PER_RENDER) {
            when (readSource(formatHolder, inputBuffer, 0)) {
                C.RESULT_BUFFER_READ -> {
                    if (inputBuffer.isEndOfStream) {
                        inputEnded = true
                    } else {
                        inputBuffer.flip()
                        val data = inputBuffer.data!!
                        val cues = cueDecoder.decode(inputBuffer.timeUs, data.array(), data.arrayOffset(), data.limit())
                        timeline.add(cues.startTimeUs, cues.durationUs.takeIf { it != C.TIME_UNSET }, cues.cues)
                    }
                    inputBuffer.clear()
                }
                C.RESULT_FORMAT_READ -> Unit
                else -> return
            }
        }
    }

    private fun output(active: List<ShiftedCueTimeline.Entry<Cue>>, rendererTimeUs: Long) {
        lastOutput = active
        val group = CueGroup(active.flatMap { it.cues }, rendererTimeUs - streamOffsetUs)
        val handler = outputHandler
        if (handler != null) handler.obtainMessage(0, group).sendToTarget() else deliver(group)
    }

    @Suppress("DEPRECATION")
    private fun deliver(group: CueGroup) {
        output.onCues(group.cues)
        output.onCues(group)
    }

    companion object {
        const val NAME = "ShiftedTextRenderer"

        /** Renderer message carrying the offset in milliseconds as a [Long]. */
        const val MSG_SET_SUBTITLE_OFFSET_MS = Renderer.MSG_CUSTOM_BASE + 1

        /** Past cues kept so that raising the offset by up to this much brings them back on screen. */
        const val RETAIN_PAST_US = 10_000_000L

        private const val MAX_READS_PER_RENDER = 64

        /** Sets the subtitle timing adjustment on every [ShiftedTextRenderer] of [player]. */
        fun setSubtitleOffsetMs(player: ExoPlayer, offsetMs: Long) {
            for (i in 0 until player.rendererCount) {
                val renderer = player.getRenderer(i)
                if (renderer is ShiftedTextRenderer) {
                    player.createMessage(renderer)
                        .setType(MSG_SET_SUBTITLE_OFFSET_MS)
                        .setPayload(offsetMs)
                        .send()
                }
            }
        }
    }
}
