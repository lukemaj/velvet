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
 * Every sample read is kept, encoded as Media3 stored it (PGS bitmaps stay PNG-compressed), per text
 * track of the current media item: seeks, track switches and offset changes of any size, paused or
 * playing, re-derive the screen from the full timeline. A track's cues are decoded only while they
 * are on screen. Tracks other than the current one are dropped oldest first beyond
 * [MAX_OTHER_TRACKS_BYTES].
 *
 * Limit: formats Media3 still decodes in the renderer (CEA-608/708 captions) stay with the stock
 * `TextRenderer` without an offset.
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

    /** One read sample, kept encoded; equal bytes mean the same sample delivered again. */
    private class EncodedCues(val bytes: ByteArray, val timeUs: Long) {
        var decoded: List<Cue>? = null
        override fun equals(other: Any?) = other is EncodedCues && other.timeUs == timeUs && other.bytes.contentEquals(bytes)
        override fun hashCode() = bytes.contentHashCode() * 31 + timeUs.hashCode()
    }

    private class TrackTimeline(val timeline: ShiftedCueTimeline<EncodedCues>) {
        var bytes = 0L
    }

    /** Timelines of the current media item's text tracks, least recently used first. */
    private val timelines = LinkedHashMap<String, TrackTimeline>(4, 0.75f, true)
    private var periodUid: Any? = null
    private var current: TrackTimeline? = null

    private var offsetUs = 0L
    private var inputEnded = false
    private var lastOutput: List<ShiftedCueTimeline.Entry<EncodedCues>> = emptyList()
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
        if (mediaPeriodId.periodUid != periodUid) {
            // Another media item: its times and track ids are unrelated to the ones kept.
            timelines.clear()
            periodUid = mediaPeriodId.periodUid
        }
        val format = formats[0]
        val key = "${format.id}|${format.language}|${format.label}"
        val mode = if (format.cueReplacementBehavior == Format.CUE_REPLACEMENT_BEHAVIOR_MERGE) {
            ShiftedCueTimeline.Mode.MERGE
        } else {
            ShiftedCueTimeline.Mode.REPLACE
        }
        current = timelines.getOrPut(key) { TrackTimeline(ShiftedCueTimeline(mode)) }
        inputEnded = false
        trimOtherTracks()
    }

    // Seeks keep the timeline: cues read before a seek stay available to any offset, and the
    // source does not deliver again a cue that ended before the seek position. Re-delivered cues
    // are ignored.
    override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamIsResetToKeyFrame: Boolean) {
        inputEnded = false
        lastPositionUs = positionUs
        output(emptyList(), positionUs)
    }

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        readBufferedSamples()
        val timeline = current?.timeline ?: return
        val active = timeline.activeAt(positionUs, offsetUs)
        if (active != lastOutput) output(active, active.maxOfOrNull { it.startUs + offsetUs } ?: positionUs)
        lastPositionUs = positionUs
    }

    override fun isReady(): Boolean = true

    // Ended once the stream is read to its end and nothing on screen will change again, as Media3's
    // TextRenderer does: an open-ended last cue (often an empty clear) does not hold playback.
    override fun isEnded(): Boolean {
        val timeline = current?.timeline ?: return inputEnded
        return inputEnded && lastPositionUs != C.TIME_UNSET && timeline.nextChangeAfter(lastPositionUs, offsetUs) == null
    }

    // Disabled when subtitles are turned off or the player stops; the timelines stay for this media
    // item so turning a track back on shows its earlier cues at once.
    override fun onDisabled() {
        inputEnded = false
        output(emptyList(), lastPositionUs.takeIf { it != C.TIME_UNSET } ?: 0L)
        lastPositionUs = C.TIME_UNSET
        current = null
    }

    override fun onReset() {
        timelines.clear()
        periodUid = null
    }

    override fun handleMessage(msg: Message): Boolean {
        deliver(msg.obj as CueGroup)
        return true
    }

    private fun readBufferedSamples() {
        val track = current ?: return
        var reads = 0
        while (!inputEnded && reads++ < MAX_READS_PER_RENDER) {
            when (readSource(formatHolder, inputBuffer, 0)) {
                C.RESULT_BUFFER_READ -> {
                    if (inputBuffer.isEndOfStream) {
                        inputEnded = true
                    } else {
                        inputBuffer.flip()
                        val data = inputBuffer.data!!
                        val bytes = data.array().copyOfRange(data.arrayOffset(), data.arrayOffset() + data.limit())
                        val timing = cueDecoder.decode(inputBuffer.timeUs, bytes, 0, bytes.size)
                        val sample = EncodedCues(bytes, inputBuffer.timeUs)
                        val durationUs = timing.durationUs.takeIf { it != C.TIME_UNSET }
                        if (track.timeline.add(timing.startTimeUs, durationUs, listOf(sample))) track.bytes += bytes.size
                    }
                    inputBuffer.clear()
                }
                C.RESULT_FORMAT_READ -> Unit
                else -> {
                    inputBuffer.clear()
                    return
                }
            }
        }
    }

    private fun trimOtherTracks() {
        var others = timelines.values.filter { it !== current }.sumOf { it.bytes }
        val iterator = timelines.values.iterator()
        while (others > MAX_OTHER_TRACKS_BYTES && iterator.hasNext()) {
            val track = iterator.next()
            if (track === current) continue
            others -= track.bytes
            iterator.remove()
        }
    }

    private fun output(active: List<ShiftedCueTimeline.Entry<EncodedCues>>, rendererTimeUs: Long) {
        // Decoded cues (bitmaps included) live only while on screen.
        lastOutput.filter { it !in active }.forEach { entry -> entry.cues.forEach { it.decoded = null } }
        lastOutput = active
        val cues = active.flatMap { entry ->
            entry.cues.flatMap { sample ->
                sample.decoded ?: cueDecoder.decode(sample.timeUs, sample.bytes, 0, sample.bytes.size).cues.also { sample.decoded = it }
            }
        }
        val group = CueGroup(cues, rendererTimeUs - streamOffsetUs)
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

        /** Encoded cues kept for text tracks other than the current one, across the media item. */
        const val MAX_OTHER_TRACKS_BYTES = 16L * 1024 * 1024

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
