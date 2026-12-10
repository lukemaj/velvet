package com.velvet.player

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Parcel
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
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.extractor.text.CueDecoder
import com.velvet.core.model.subtitles.ShiftedCueTimeline

/**
 * Text renderer for merge-mode [MimeTypes.APPLICATION_MEDIA3_CUES] tracks (embedded/addon SRT,
 * WebVTT, SSA/ASS) with live timing offset (`position - offset`), bounded encoded cue history
 * ([cueHistoryBytes]), and decode-on-display. Replace-mode tracks stay with Media3's stock renderer.
 */
@OptIn(UnstableApi::class)
class ShiftedTextRenderer(
    private val output: TextOutput,
    outputLooper: Looper?,
    private val cueHistoryBytes: Long = MAX_CUE_HISTORY_BYTES,
) : BaseRenderer(C.TRACK_TYPE_TEXT), Handler.Callback {

    private val outputHandler: Handler? = outputLooper?.let { Util.createHandler(it, this) }
    private val cueDecoder = CueDecoder()
    private val inputBuffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
    private val probeBuffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DISABLED)
    private val formatHolder = FormatHolder()

    private class EncodedCues(val bytes: ByteArray, val timeUs: Long) {
        var decoded: List<Cue>? = null
        override fun equals(other: Any?) = other is EncodedCues && other.timeUs == timeUs && other.bytes.contentEquals(bytes)
        override fun hashCode() = bytes.contentHashCode() * 31 + timeUs.hashCode()
    }

    private class TrackTimeline(val timeline: ShiftedCueTimeline<EncodedCues>) {
        var bytes = 0L
        var readUntilUs = C.TIME_UNSET
    }

    private val timelines = LinkedHashMap<String, TrackTimeline>(4, 0.75f, true)
    private var periodUid: Any? = null
    private var current: TrackTimeline? = null
    private var oversized: Pair<TrackTimeline, ShiftedCueTimeline.Entry<EncodedCues>>? = null
    private var offsetUs = 0L
    private var inputEnded = false
    private var lastOutput: List<ShiftedCueTimeline.Entry<EncodedCues>> = emptyList()
    private var outputStale = false
    private var lastPositionUs = C.TIME_UNSET

    internal val retainedBytes: Long
        get() = heldBytes +
            (oversized?.second?.cues?.sumOf { it.bytes.size.toLong() + CUE_OVERHEAD_BYTES } ?: 0L) +
            (inputBuffer.data?.capacity()?.toLong() ?: 0L)
    internal val heldBytes: Long get() = timelines.values.sumOf { it.bytes }
    internal val heldCueStartsUs: List<Long> get() = current?.timeline?.startsUs.orEmpty()
    internal val heldTracks: List<String> get() = timelines.keys.toList()
    internal var evictionPasses = 0
        private set
    internal var decodedSamples = 0
        private set

    override fun getName(): String = NAME

    override fun supportsFormat(format: Format): Int = RendererCapabilities.create(
        when {
            isOffsetAdjustable(format) -> if (format.cryptoType == C.CRYPTO_TYPE_NONE) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_DRM
            MimeTypes.isText(format.sampleMimeType) -> C.FORMAT_UNSUPPORTED_SUBTYPE
            else -> C.FORMAT_UNSUPPORTED_TYPE
        },
    )

    override fun handleMessage(messageType: Int, message: Any?) {
        if (messageType == MSG_SET_SUBTITLE_OFFSET_MS) offsetUs = (message as Long) * 1000
        else super.handleMessage(messageType, message)
    }

    override fun onStreamChanged(formats: Array<out Format>, startPositionUs: Long, offsetUs: Long, mediaPeriodId: MediaSource.MediaPeriodId) {
        if (mediaPeriodId.periodUid != periodUid) {
            timelines.clear()
            dropOversized()
            periodUid = mediaPeriodId.periodUid
        }
        val f = formats[0]
        current = timelines.getOrPut("${f.id}|${f.language}|${f.label}") { TrackTimeline(ShiftedCueTimeline()) }
        if (oversized?.first !== current) dropOversized()
        inputEnded = false
        enforceBudget(startPositionUs)
    }

    override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamIsResetToKeyFrame: Boolean) {
        inputEnded = false
        current?.readUntilUs = positionUs
        lastPositionUs = positionUs
        output(emptyList(), positionUs)
    }

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        oversized?.let { if (it.second.endUs <= positionUs - offsetUs) dropOversized() }
        readBufferedSamples(positionUs)
        val timeline = current?.timeline ?: return
        val active = timeline.activeAt(positionUs, offsetUs)
        if (outputStale || active != lastOutput) output(active, active.maxOfOrNull { it.startUs + offsetUs } ?: positionUs)
        lastPositionUs = positionUs
        enforceBudget(positionUs)
    }

    override fun isReady(): Boolean = true

    override fun isEnded(): Boolean {
        val timeline = current?.timeline ?: return inputEnded
        return inputEnded && lastPositionUs != C.TIME_UNSET && !timeline.hasCuesAfter(lastPositionUs, offsetUs)
    }

    override fun onDisabled() {
        inputEnded = false
        dropOversized()
        output(emptyList(), lastPositionUs.takeIf { it != C.TIME_UNSET } ?: 0L)
        lastPositionUs = C.TIME_UNSET
        current = null
    }

    override fun onReset() {
        timelines.clear()
        oversized = null
        lastOutput = emptyList()
        outputStale = false
        periodUid = null
    }

    override fun handleMessage(msg: Message): Boolean {
        deliver(msg.obj as CueGroup)
        return true
    }

    private fun readBufferedSamples(positionUs: Long) {
        val track = current ?: return
        var reads = 0
        while (!inputEnded && reads++ < MAX_READS_PER_RENDER) {
            probeBuffer.clear()
            when (readSource(formatHolder, probeBuffer, SampleStream.FLAG_PEEK or SampleStream.FLAG_OMIT_SAMPLE_DATA)) {
                C.RESULT_BUFFER_READ -> {
                    if (probeBuffer.isEndOfStream) {
                        inputEnded = true
                        probeBuffer.clear()
                        return
                    }
                    val timeUs = probeBuffer.timeUs
                    probeBuffer.clear()
                    val size = peekSampleSizeBytes().toLong() + CUE_OVERHEAD_BYTES
                    val due = timeUs <= positionUs - offsetUs + DUE_SOON_US
                    val fits = size <= cueHistoryBytes
                    if (fits && heldBytes + size > cueHistoryBytes) enforceBudget(positionUs, size, keepTextMinute = !due)
                    if (fits && heldBytes + size > cueHistoryBytes) return
                    if (!fits && oversized != null && timeUs > positionUs - offsetUs) return
                    if (!fits) {
                        dropOversized()
                        inputBuffer.data = null
                    }
                    if (readSource(formatHolder, inputBuffer, 0) != C.RESULT_BUFFER_READ || inputBuffer.isEndOfStream) {
                        inputBuffer.clear()
                        return
                    }
                    inputBuffer.flip()
                    val data = inputBuffer.data!!
                    val array = data.array()
                    val bytes = if (data.arrayOffset() == 0 && array.size == data.limit()) {
                        inputBuffer.data = null
                        array
                    } else {
                        val copy = array.copyOfRange(data.arrayOffset(), data.arrayOffset() + data.limit())
                        if (!fits) inputBuffer.data = null
                        copy
                    }
                    inputBuffer.clear()
                    val durationUs = readDurationUs(bytes)
                    val cues = listOf(EncodedCues(bytes, timeUs))
                    when {
                        durationUs == null -> Unit
                        fits -> if (track.timeline.add(timeUs, durationUs, cues) != null) track.bytes += bytes.size.toLong() + CUE_OVERHEAD_BYTES
                        timeUs + durationUs > positionUs - offsetUs -> oversized = track.timeline.add(timeUs, durationUs, cues)?.let { track to it }
                    }
                    track.readUntilUs = maxOf(track.readUntilUs, timeUs)
                }
                C.RESULT_FORMAT_READ -> Unit
                else -> { probeBuffer.clear(); return }
            }
        }
    }

    private fun peekSampleSizeBytes(): Int = try {
        readSource(formatHolder, probeBuffer, SampleStream.FLAG_PEEK)
        0
    } catch (e: DecoderInputBuffer.InsufficientCapacityException) {
        e.requiredCapacity
    } finally {
        probeBuffer.clear()
    }

    private fun enforceBudget(positionUs: Long, extraBytes: Long = 0, keepTextMinute: Boolean = true) {
        var total = heldBytes
        if (total <= cueHistoryBytes - extraBytes) return
        evictionPasses++
        val limit = cueHistoryBytes * 9 / 10 - extraBytes
        val iterator = timelines.values.iterator()
        while (total > limit && iterator.hasNext()) {
            val track = iterator.next()
            if (track === current) continue
            total -= track.bytes
            if (oversized?.first === track) oversized = null
            iterator.remove()
        }
        val track = current ?: return
        fun drop(entry: ShiftedCueTimeline.Entry<EncodedCues>) {
            if (oversized?.second === entry) { oversized = null; return }
            val size = entry.cues.sumOf { it.bytes.size.toLong() + CUE_OVERHEAD_BYTES }
            track.bytes -= size
            total -= size
        }
        if (track.readUntilUs != C.TIME_UNSET) {
            for (entry in track.timeline.startingAfter(track.readUntilUs)) {
                if (total <= limit) break
                if (track.timeline.remove(entry)) drop(entry)
            }
        }
        val keepBehindUs = if (keepTextMinute) TEXT_HISTORY_KEPT_US else 0L
        for (entry in track.timeline.endedBy(positionUs - keepBehindUs, offsetUs)) {
            if (total <= limit) break
            if (track.timeline.remove(entry)) drop(entry)
        }
    }

    private fun dropOversized() {
        val (track, entry) = oversized ?: return
        track.timeline.remove(entry)
        oversized = null
        if (entry in lastOutput) {
            entry.cues.forEach { it.decoded = null }
            lastOutput = lastOutput - entry
            outputStale = true
        }
    }

    private fun readDurationUs(bytes: ByteArray): Long? {
        val parcel = Parcel.obtain()
        return try {
            parcel.unmarshall(bytes, 0, bytes.size)
            parcel.setDataPosition(0)
            parcel.readBundle(Bundle::class.java.classLoader)?.getLong(CUE_BUNDLE_DURATION_US, C.TIME_UNSET)?.takeIf { it != C.TIME_UNSET }
        } finally {
            parcel.recycle()
        }
    }

    private fun output(active: List<ShiftedCueTimeline.Entry<EncodedCues>>, rendererTimeUs: Long) {
        outputStale = false
        lastOutput.filter { it !in active }.forEach { entry -> entry.cues.forEach { it.decoded = null } }
        lastOutput = active
        val cues = active.flatMap { entry ->
            entry.cues.flatMap { sample ->
                sample.decoded ?: cueDecoder.decode(sample.timeUs, sample.bytes, 0, sample.bytes.size).cues.also {
                    decodedSamples++
                    sample.decoded = it
                }
            }
        }
        val group = CueGroup(cues, rendererTimeUs - streamOffsetUs)
        outputHandler?.obtainMessage(0, group)?.sendToTarget() ?: deliver(group)
    }

    @Suppress("DEPRECATION")
    private fun deliver(group: CueGroup) {
        output.onCues(group.cues)
        output.onCues(group)
    }

    companion object {
        const val NAME = "ShiftedTextRenderer"
        const val MSG_SET_SUBTITLE_OFFSET_MS = Renderer.MSG_CUSTOM_BASE + 1
        const val MAX_CUE_HISTORY_BYTES = 16L * 1024 * 1024
        const val CUE_OVERHEAD_BYTES = 128L
        const val TEXT_HISTORY_KEPT_US = 60_000_000L
        private const val DUE_SOON_US = 5_000_000L
        private const val CUE_BUNDLE_DURATION_US = "d"
        private const val MAX_READS_PER_RENDER = 64

        fun isOffsetAdjustable(format: Format): Boolean =
            format.sampleMimeType == MimeTypes.APPLICATION_MEDIA3_CUES &&
                format.cueReplacementBehavior == Format.CUE_REPLACEMENT_BEHAVIOR_MERGE

        fun setSubtitleOffsetMs(player: ExoPlayer, offsetMs: Long) {
            for (i in 0 until player.rendererCount) {
                val renderer = player.getRenderer(i)
                if (renderer is ShiftedTextRenderer) {
                    player.createMessage(renderer).setType(MSG_SET_SUBTITLE_OFFSET_MS).setPayload(offsetMs).send()
                }
            }
        }
    }
}
