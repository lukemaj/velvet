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
 * Velvet's text renderer: shows text subtitle cues shifted by the viewer's timing adjustment.
 *
 * Media3 parses text tracks during extraction (embedded and addon SRT, WebVTT, SSA/ASS) into
 * [MimeTypes.APPLICATION_MEDIA3_CUES] samples whose cues overlap freely and carry their own end
 * ("merge" cue replacement). This renderer takes only those: it keeps them in a
 * [ShiftedCueTimeline] and at each position outputs the cues active at `position - offset`.
 * Positive offsets show subtitles later, negative earlier. A new offset ([setSubtitleOffsetMs])
 * re-renders at once, paused or playing, and applies to the cue on screen and every later one,
 * also after seeks and track switches.
 *
 * Replace-mode tracks (tx3g, PGS, VobSub, DVB), whose cues end when the next starts, go to Media3's
 * stock `TextRenderer`, which [VelvetRenderersFactory] adds after this one: no history, no offset
 * ([isOffsetAdjustable] is false for them). Decision D-e on Issue #7: Stremio itself shifts only
 * addon text subtitles. CEA-608/708 captions also stay with the stock renderer.
 *
 * Stremio's web player shifts only addon subtitles; Velvet shifts embedded text tracks too, since
 * remuxed releases are often mistimed as well and one control for every track is simpler on a
 * remote.
 *
 * Samples are read as soon as they are buffered and fit under the cap, so cues ahead of the
 * playhead are there when a negative offset needs them; they are kept encoded per text track of the
 * current media item and decoded only for display. All tracks together hold at most
 * [cueHistoryBytes] (16 MB by default), a hard cap: a sample is peeked first and taken from the
 * stream only once it fits, after dropping, in order, other tracks (least recently used), cues read
 * before a seek back (reading on delivers them again), and the current track's cues that ended
 * longest ago. The last 60 s behind the shifted playhead stay unless a cue due within 5 s would not
 * fit otherwise. Each cue counts its encoded size plus [CUE_OVERHEAD_BYTES] for the objects that hold
 * it. A cue on screen is not dropped while it is on screen, except one read before a seek back that
 * reading has not reached again (under a negative offset it can be on screen); reading on delivers
 * it again. A single cue larger than the whole cap is still taken, outside the cap, so it never
 * blocks later cues: one such cue at most, dropped once it ends or once the next one is due (two
 * overlapping cues each over the cap show only the later one from its start).
 *
 * Limits: after a seek into a range whose cues were dropped, a cue that started before the
 * container's seek point may stay blank until the next cue, as with Media3's own renderer. An
 * offset is honoured for the history held (at least the last 60 s); a larger change into dropped
 * history may blank until the next cue. A negative offset larger than what is buffered ahead
 * shows nothing until those cues are read.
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

    /** One read sample, kept encoded; equal bytes mean the same sample delivered again. */
    private class EncodedCues(val bytes: ByteArray, val timeUs: Long) {
        var decoded: List<Cue>? = null
        override fun equals(other: Any?) = other is EncodedCues && other.timeUs == timeUs && other.bytes.contentEquals(bytes)
        override fun hashCode() = bytes.contentHashCode() * 31 + timeUs.hashCode()
    }

    private class TrackTimeline(val timeline: ShiftedCueTimeline<EncodedCues>) {
        var bytes = 0L

        /** Latest sample time read since the last reset; later entries were read before a seek back. */
        var readUntilUs = C.TIME_UNSET
    }

    /** Timelines of the current media item's text tracks, least recently used first. */
    private val timelines = LinkedHashMap<String, TrackTimeline>(4, 0.75f, true)
    private var periodUid: Any? = null
    private var current: TrackTimeline? = null

    /**
     * A cue larger than the whole budget, held outside it so it never blocks the stream: at most
     * one, dropped once it ends or once the next oversized cue is due.
     */
    private var oversized: Pair<TrackTimeline, ShiftedCueTimeline.Entry<EncodedCues>>? = null

    private var offsetUs = 0L
    private var inputEnded = false
    private var lastOutput: List<ShiftedCueTimeline.Entry<EncodedCues>> = emptyList()
    private var outputStale = false
    private var lastPositionUs = C.TIME_UNSET

    override fun getName(): String = NAME

    override fun supportsFormat(format: Format): Int = RendererCapabilities.create(
        when {
            isOffsetAdjustable(format) ->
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
            dropOversized()
            periodUid = mediaPeriodId.periodUid
        }
        val format = formats[0]
        val key = "${format.id}|${format.language}|${format.label}"
        current = timelines.getOrPut(key) { TrackTimeline(ShiftedCueTimeline()) }
        // An oversized cue of another track is not kept: its memory is outside the budget.
        if (oversized?.first !== current) dropOversized()
        inputEnded = false
        enforceBudget(startPositionUs)
    }

    // Seeks keep the timeline: cues read before a seek stay available to any offset, and the
    // source does not deliver again a cue that ended before the seek position. Re-delivered cues
    // are not added twice (every merge-mode cue carries its own end).
    override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamIsResetToKeyFrame: Boolean) {
        inputEnded = false
        current?.readUntilUs = positionUs
        lastPositionUs = positionUs
        output(emptyList(), positionUs)
    }

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        dropOversizedIfEnded(positionUs)
        readBufferedSamples(positionUs)
        val timeline = current?.timeline ?: return
        val active = timeline.activeAt(positionUs, offsetUs)
        if (outputStale || active != lastOutput) output(active, active.maxOfOrNull { it.startUs + offsetUs } ?: positionUs)
        lastPositionUs = positionUs
        enforceBudget(positionUs)
    }

    override fun isReady(): Boolean = true

    // Ended once the stream is read to its end and nothing on screen will change again, as Media3's
    // TextRenderer does: an open-ended last cue (often an empty clear) does not hold playback.
    override fun isEnded(): Boolean {
        val timeline = current?.timeline ?: return inputEnded
        return inputEnded && lastPositionUs != C.TIME_UNSET && !timeline.hasCuesAfter(lastPositionUs, offsetUs)
    }

    // Disabled when subtitles are turned off or the player stops; the timelines stay for this media
    // item so turning a track back on shows its earlier cues at once.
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

    /**
     * Reads the buffered samples while they fit: each is peeked first, room is made under the cap,
     * and only then is it taken from the stream. A sample that does not fit stays in the stream
     * until the playhead moves on, so the held bytes never exceed [cueHistoryBytes]. A sample larger
     * than the whole budget could never fit: it is taken anyway as the one oversized cue, outside the
     * budget, so it never blocks the cues after it.
     */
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
                    // Probe the sample's byte length before allocating any payload buffer, so a
                    // queued cue that must wait (over budget or a second oversized cue) never
                    // allocates or retains an array.
                    val size = peekSampleSizeBytes().toLong() + CUE_OVERHEAD_BYTES
                    // A cue due within seconds must be read even if the text minute has to give.
                    val due = timeUs <= positionUs - offsetUs + DUE_SOON_US
                    val fits = size <= cueHistoryBytes
                    if (fits && heldBytes + size > cueHistoryBytes) enforceBudget(positionUs, size, keepTextMinute = !due)
                    if (fits && heldBytes + size > cueHistoryBytes) return
                    // Another oversized cue waits until it is due, then replaces the one held.
                    if (!fits && oversized != null && timeUs > positionUs - offsetUs) return
                    if (!fits) {
                        // Release the held oversized cue before allocating the next, so two are never held at once.
                        dropOversized()
                        inputBuffer.data = null
                    }
                    if (readSource(formatHolder, inputBuffer, /* readFlags = */ 0) != C.RESULT_BUFFER_READ || inputBuffer.isEndOfStream) {
                        inputBuffer.clear()
                        return
                    }
                    inputBuffer.flip()
                    val data = inputBuffer.data!!
                    val array = data.array()
                    val bytes = if (data.arrayOffset() == 0 && array.size == data.limit()) {
                        // The read buffer was sized to this sample: hold its array itself and let the
                        // buffer allocate anew, so the sample is never in memory twice.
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
                        // Merge-mode samples always carry their duration; one without is skipped.
                        durationUs == null -> Unit
                        fits -> if (track.timeline.add(timeUs, durationUs, cues) != null) track.bytes += bytes.size.toLong() + CUE_OVERHEAD_BYTES
                        // Oversized and not ended yet: held outside the budget until it ends or the next is due.
                        timeUs + durationUs > positionUs - offsetUs -> {
                            oversized = track.timeline.add(timeUs, durationUs, cues)?.let { track to it }
                        }
                    }
                    track.readUntilUs = maxOf(track.readUntilUs, timeUs)
                }
                C.RESULT_FORMAT_READ -> Unit
                else -> {
                    probeBuffer.clear()
                    return
                }
            }
        }
    }

    /**
     * Reads the next queued sample's encoded byte length without allocating its payload:
     * [probeBuffer] disables buffer replacement, so `ensureSpaceForWrite(size)` throws
     * [DecoderInputBuffer.InsufficientCapacityException] with `requiredCapacity == size` before
     * any array is allocated or the stream advances.
     */
    private fun peekSampleSizeBytes(): Int = try {
        readSource(formatHolder, probeBuffer, SampleStream.FLAG_PEEK)
        0
    } catch (e: DecoderInputBuffer.InsufficientCapacityException) {
        e.requiredCapacity
    } finally {
        probeBuffer.clear()
    }

    /**
     * Bytes this renderer keeps alive: the held history, the oversized cue if any (each at its
     * encoded size plus [CUE_OVERHEAD_BYTES]) and the read buffer.
     */
    internal val retainedBytes: Long
        get() = heldBytes +
            (oversized?.second?.cues?.sumOf { it.bytes.size.toLong() + CUE_OVERHEAD_BYTES } ?: 0L) +
            (inputBuffer.data?.capacity()?.toLong() ?: 0L)

    /** Encoded bytes of cue history held for all tracks. */
    internal val heldBytes: Long get() = timelines.values.sumOf { it.bytes }

    /** Start times of the current track's cues held. */
    internal val heldCueStartsUs: List<Long> get() = current?.timeline?.startsUs.orEmpty()

    /** Keys of the tracks with history held, least recently used first. */
    internal val heldTracks: List<String> get() = timelines.keys.toList()

    /** Times eviction ran; each run frees down to 90 % of the cap, so it runs rarely. */
    internal var evictionPasses = 0
        private set

    /** Drops history until [extraBytes] more fit under the cap, in the order the class describes. */
    private fun enforceBudget(positionUs: Long, extraBytes: Long = 0, keepTextMinute: Boolean = true) {
        var total = heldBytes
        if (total <= cueHistoryBytes - extraBytes) return
        evictionPasses++
        // One pass down to 90 % of the cap, so the next samples fit without another sort.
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
            if (oversized?.second === entry) {
                oversized = null
                return
            }
            val size = entry.cues.sumOf { it.bytes.size.toLong() + CUE_OVERHEAD_BYTES }
            track.bytes -= size
            total -= size
        }
        // Cues read before a seek back and not read again yet: reading on delivers them again.
        if (track.readUntilUs != C.TIME_UNSET) {
            for (entry in track.timeline.startingAfter(track.readUntilUs)) {
                if (total <= limit) break
                if (track.timeline.remove(entry)) drop(entry)
            }
        }
        // Then every cue that ended behind the (shifted) playhead, longest ago first, wherever it is:
        // a long-running sign does not shield later dialogue. Text keeps at least the last minute.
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

    private fun dropOversizedIfEnded(positionUs: Long) {
        val (_, entry) = oversized ?: return
        if (entry.endUs <= positionUs - offsetUs) dropOversized()
    }

    /** Samples decoded so far; each is decoded when it comes on screen, never while read ahead. */
    internal var decodedSamples = 0
        private set

    private fun decodeCues(sample: EncodedCues): List<Cue> {
        decodedSamples++
        return cueDecoder.decode(sample.timeUs, sample.bytes, 0, sample.bytes.size).cues
    }

    /** The cue duration from an encoded sample, without decoding its cues. */
    private fun readDurationUs(bytes: ByteArray): Long? {
        val parcel = Parcel.obtain()
        try {
            parcel.unmarshall(bytes, 0, bytes.size)
            parcel.setDataPosition(0)
            val bundle = parcel.readBundle(Bundle::class.java.classLoader) ?: return null
            return bundle.getLong(CUE_BUNDLE_DURATION_US, C.TIME_UNSET).takeIf { it != C.TIME_UNSET }
        } finally {
            parcel.recycle()
        }
    }

    private fun output(active: List<ShiftedCueTimeline.Entry<EncodedCues>>, rendererTimeUs: Long) {
        outputStale = false
        // Decoded cues live only while on screen.
        lastOutput.filter { it !in active }.forEach { entry -> entry.cues.forEach { it.decoded = null } }
        lastOutput = active
        val cues = active.flatMap { entry ->
            entry.cues.flatMap { sample ->
                sample.decoded ?: decodeCues(sample).also { sample.decoded = it }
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

        /** Encoded cue history kept for all text tracks together. */
        const val MAX_CUE_HISTORY_BYTES = 16L * 1024 * 1024

        /**
         * Memory a held cue costs beyond its encoded bytes: the timeline entry, its list, the
         * encoded wrapper and the byte array header (about 30 references and headers).
         */
        const val CUE_OVERHEAD_BYTES = 128L

        /** Text cue history always kept behind the shifted playhead, for offset changes. */
        const val TEXT_HISTORY_KEPT_US = 60_000_000L

        /** A cue starting this soon after the shifted playhead is read before the text minute is kept. */
        private const val DUE_SOON_US = 5_000_000L

        /** CueEncoder's duration field (`androidx.media3.extractor.text.CueDecoder`, Media3 1.9.0). */
        private const val CUE_BUNDLE_DURATION_US = "d"

        /**
         * Whether the timing offset applies to a text track: Media3-parsed cues in merge mode (SRT,
         * WebVTT, SSA/ASS). Replace-mode tracks (tx3g, PGS, VobSub, DVB) and captions are not
         * adjustable; the player UI shows the control disabled for them.
         */
        fun isOffsetAdjustable(format: Format): Boolean =
            format.sampleMimeType == MimeTypes.APPLICATION_MEDIA3_CUES &&
                format.cueReplacementBehavior == Format.CUE_REPLACEMENT_BEHAVIOR_MERGE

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
