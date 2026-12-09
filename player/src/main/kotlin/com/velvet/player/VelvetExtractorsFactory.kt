package com.velvet.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.Metadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableBitArray
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Ac3Util
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.EbmlProcessor
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import java.io.IOException

/**
 * Wraps Media3's [DefaultExtractorsFactory] to fix two Matroska playback issues on Google TV:
 * 1. [MatroskaExtractor] tags all `A_EAC3` tracks as `audio/eac3` because Matroska lacks an MP4
 *    `dec3` box; sniffing the first E-AC-3 syncframe via [Ac3Util.parseAc3SyncframeInfo] upgrades
 *    Dolby Atmos JOC streams to `audio/eac3-joc` so the Audio HAL opens `AUDIO_FORMAT_E_AC3_JOC`.
 * 2. When a transient HTTP timeout causes `ProgressiveMediaPeriod` to reset `SampleQueue`
 *    (clearing `upstreamFormat`) and retry via `Extractor.seek()`, re-emitting each track's last
 *    [Format] prevents Media3 1.9.0's `SampleQueue.commitSample` `NullPointerException`.
 * 3. [MatroskaExtractor] skips the `FlagCommentary`, `FlagHearingImpaired` and `FlagVisualImpaired`
 *    track flags; [TrackFlagsMatroskaExtractor] reads them into the format's role flags, so automatic
 *    track choice sees a flagged commentary or audio-description track.
 * 4. TrueHD carries no Atmos MIME type; the first major sync's "16-channel presentation" bit marks
 *    the format with [TrueHdAtmos] metadata.
 * On a load from the beginning both sniffs finish before the tracks are announced (`endTracks` is
 * held for at most [ATMOS_PROBE_BUDGET_BYTES] of the file), so the track list Media3 exposes, and the
 * automatic track choice made from it, already carries the Atmos fact.
 */
@OptIn(UnstableApi::class)
internal class VelvetExtractorsFactory(
    private val delegate: ExtractorsFactory = DefaultExtractorsFactory(),
    /**
     * Whether the coming load starts at the beginning of the media. Only then may the Matroska
     * wrapper read a little ahead of announcing the tracks to sniff Atmos; a resume never does.
     */
    private val loadStartsAtBeginning: () -> Boolean = { true },
    private val atmosProbeBudgetBytes: Long = ATMOS_PROBE_BUDGET_BYTES,
) : ExtractorsFactory {

    override fun createExtractors(): Array<Extractor> =
        wrapExtractors(delegate.createExtractors())

    override fun createExtractors(
        uri: Uri,
        responseHeaders: MutableMap<String, MutableList<String>>,
    ): Array<Extractor> =
        wrapExtractors(delegate.createExtractors(uri, responseHeaders))

    private fun wrapExtractors(extractors: Array<Extractor>): Array<Extractor> =
        Array(extractors.size) { idx ->
            val extractor = extractors[idx]
            if (extractor is MatroskaExtractor) {
                // Same configuration DefaultExtractorsFactory uses by default (this factory never
                // forwards subtitle settings to it): parsed subtitles, no extra Matroska flags.
                val withFlags = TrackFlagsMatroskaExtractor()
                MatroskaJocAndFormatGuardExtractor(
                    withFlags,
                    roleFlagsFor = { trackNumber -> withFlags.roleFlags(trackNumber) },
                    atmosProbeBudgetBytes = if (loadStartsAtBeginning()) atmosProbeBudgetBytes else 0L,
                )
            } else {
                extractor
            }
        }

    companion object {
        /** File bytes read past the track headers, at most, before the tracks are announced. */
        const val ATMOS_PROBE_BUDGET_BYTES = 2L * 1024 * 1024
    }
}

@OptIn(UnstableApi::class)
internal class MatroskaJocAndFormatGuardExtractor(
    private val delegate: Extractor,
    private val roleFlagsFor: (trackNumber: Int) -> Int = { 0 },
    /** Zero: announce the tracks at once (a resume, or a load not starting at the beginning). */
    private val atmosProbeBudgetBytes: Long = 0L,
) : Extractor {
    private val trackedOutputs = mutableListOf<Eac3JocAndFormatGuardTrackOutput>()
    private var downstream: ExtractorOutput? = null

    // On a load from the beginning, endTracks() is held back until every E-AC-3 and TrueHD track's
    // first frame has been sniffed, so the track list (and the automatic choice made from it)
    // carries the Atmos fact. The hold reads at most atmosProbeBudgetBytes of the file after it
    // began; a track whose first frame is not within that budget is announced at
    // once with its container format, and falls back to label and channel rules. A seek before the
    // tracks are announced (a load not starting at the beginning) never holds.
    private var endTracksHeld = false
    private var heldBytesRead = 0L
    private var seekedBeforeTracks = false
    private var tracksAnnounced = false

    override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)

    override fun init(output: ExtractorOutput) {
        downstream = output
        delegate.init(
            object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput {
                    val wrapped = Eac3JocAndFormatGuardTrackOutput(
                        delegate = output.track(id, type),
                        trackType = type,
                        extraRoleFlags = roleFlagsFor(id),
                        onSampleCommitted = ::onSampleCommitted,
                    )
                    trackedOutputs.add(wrapped)
                    return wrapped
                }

                override fun endTracks() {
                    if (atmosProbeBudgetBytes > 0 && !seekedBeforeTracks && trackedOutputs.any { it.awaitingSniff }) {
                        endTracksHeld = true
                        heldBytesRead = 0L
                    } else {
                        announceTracks()
                    }
                }

                override fun seekMap(seekMap: SeekMap) = output.seekMap(seekMap)
            },
        )
    }

    private fun onSampleCommitted() {
        if (endTracksHeld && trackedOutputs.none { it.awaitingSniff }) releaseEndTracks()
    }

    private fun announceTracks() {
        tracksAnnounced = true
        downstream?.endTracks()
    }

    private fun releaseEndTracks() {
        if (!endTracksHeld) return
        endTracksHeld = false
        announceTracks()
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int =
        try {
            val before = input.position
            delegate.read(input, seekPosition).also { result ->
                // Bytes consumed, not position: the Matroska reader may jump to the Cues and back.
                if (endTracksHeld) heldBytesRead += (input.position - before).coerceAtLeast(0)
                if (endTracksHeld && (result == Extractor.RESULT_END_OF_INPUT || heldBytesRead > atmosProbeBudgetBytes)) {
                    releaseEndTracks()
                }
            }
        } catch (e: IOException) {
            for (track in trackedOutputs) {
                track.onExtractorSeek()
            }
            throw e
        }

    override fun seek(position: Long, timeUs: Long) {
        // A jump away from the beginning before the tracks are announced: no probing from here on.
        if (!tracksAnnounced && position > 0) {
            seekedBeforeTracks = true
            releaseEndTracks()
        }
        for (track in trackedOutputs) {
            track.onExtractorSeek()
        }
        delegate.seek(position, timeUs)
    }

    override fun release() {
        trackedOutputs.clear()
        delegate.release()
    }

}

@OptIn(UnstableApi::class)
internal class Eac3JocAndFormatGuardTrackOutput(
    private val delegate: TrackOutput,
    private val trackType: Int,
    private val extraRoleFlags: Int = 0,
    private val onSampleCommitted: () -> Unit = {},
) : TrackOutput {
    private var lastFormat: Format? = null
    private var formatNeedsReemit: Boolean = false
    private var firstSampleCommitted: Boolean = false
    private var jocSniffNeeded: Boolean = false
    private var sniffBuffer: ByteArray? = null
    private var sniffLength: Int = 0

    /** True while this track's first frame has yet to be sniffed for Atmos. */
    val awaitingSniff: Boolean get() = jocSniffNeeded

    fun onExtractorSeek() {
        if (lastFormat != null) {
            formatNeedsReemit = true
        }
    }

    override fun format(incoming: Format) {
        val format = if (extraRoleFlags != 0 && incoming.roleFlags and extraRoleFlags != extraRoleFlags) {
            incoming.buildUpon().setRoleFlags(incoming.roleFlags or extraRoleFlags).build()
        } else {
            incoming
        }
        lastFormat = format
        formatNeedsReemit = false
        val sniffable = format.sampleMimeType == MimeTypes.AUDIO_E_AC3 || format.sampleMimeType == MimeTypes.AUDIO_TRUEHD
        if (trackType == C.TRACK_TYPE_AUDIO && sniffable && sniffBuffer == null) {
            jocSniffNeeded = true
            sniffBuffer = ByteArray(MAX_SNIFF_BYTES)
            sniffLength = 0
        }
        delegate.format(format)
    }

    @Throws(IOException::class)
    override fun sampleData(
        input: DataReader,
        length: Int,
        allowEndOfInput: Boolean,
        sampleDataPart: Int,
    ): Int {
        if (!jocSniffNeeded) {
            return delegate.sampleData(input, length, allowEndOfInput, sampleDataPart)
        }
        val tmp = ByteArray(length.coerceAtMost(READ_CHUNK_BYTES))
        val read = input.read(tmp, 0, tmp.size)
        if (read == C.RESULT_END_OF_INPUT) {
            if (allowEndOfInput) return C.RESULT_END_OF_INPUT
            throw java.io.EOFException()
        }
        appendSniffBytes(tmp, 0, read)
        delegate.sampleData(ParsableByteArray(tmp, read), read, sampleDataPart)
        return read
    }

    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
        if (jocSniffNeeded && length > 0) {
            appendSniffBytes(data.data, data.position, length)
        }
        delegate.sampleData(data, length, sampleDataPart)
    }

    override fun sampleMetadata(
        timeUs: Long,
        flags: Int,
        size: Int,
        offset: Int,
        cryptoData: TrackOutput.CryptoData?,
    ) {
        if (jocSniffNeeded) {
            jocSniffNeeded = false
            val buf = sniffBuffer
            val len = sniffLength
            sniffBuffer = null
            sniffLength = 0
            val current = lastFormat
            val upgraded = when {
                buf == null || current == null -> null
                current.sampleMimeType == MimeTypes.AUDIO_TRUEHD ->
                    if (sniffTrueHdAtmos(buf, len) && !TrueHdAtmos.isMarked(current)) TrueHdAtmos.mark(current) else null
                len >= MIN_EAC3_HEADER_BYTES && sniffEac3MimeType(buf, len) == MimeTypes.AUDIO_E_AC3_JOC &&
                    current.sampleMimeType != MimeTypes.AUDIO_E_AC3_JOC ->
                    current.buildUpon().setSampleMimeType(MimeTypes.AUDIO_E_AC3_JOC).build()
                else -> null
            }
            if (upgraded != null) {
                lastFormat = upgraded
                formatNeedsReemit = false
                firstSampleCommitted = true
                delegate.format(upgraded)
            }
        }
        if (formatNeedsReemit || !firstSampleCommitted) {
            formatNeedsReemit = false
            firstSampleCommitted = true
            lastFormat?.let { delegate.format(it) }
        }
        delegate.sampleMetadata(timeUs, flags, size, offset, cryptoData)
        onSampleCommitted()
    }

    private fun appendSniffBytes(src: ByteArray, offset: Int, length: Int) {
        val buf = sniffBuffer ?: return
        val remaining = buf.size - sniffLength
        if (remaining <= 0) return
        val toCopy = minOf(length, remaining)
        System.arraycopy(src, offset, buf, sniffLength, toCopy)
        sniffLength += toCopy
    }

    companion object {
        private const val MAX_SNIFF_BYTES = 256
        private const val MIN_EAC3_HEADER_BYTES = 16
        private const val READ_CHUNK_BYTES = 4096

        /**
         * True when the first TrueHD major sync (`F8 72 6F BA`) in [bytes] sets the "16-channel
         * presentation is present" bit, the top bit of `substream_info`, 17 bytes after the sync
         * word (layout as parsed by MediaInfoLib `File_Ac3.cpp` and FFmpeg `mlp_parse.c`).
         */
        internal fun sniffTrueHdAtmos(bytes: ByteArray, length: Int): Boolean {
            val limit = minOf(length, bytes.size) - 18
            for (i in 0 until limit.coerceAtLeast(0)) {
                if (bytes[i] == 0xF8.toByte() && bytes[i + 1] == 0x72.toByte() &&
                    bytes[i + 2] == 0x6F.toByte() && bytes[i + 3] == 0xBA.toByte()
                ) {
                    return bytes[i + 17].toInt() and 0x80 != 0
                }
            }
            return false
        }

        internal fun sniffEac3MimeType(bytes: ByteArray, length: Int): String? {
            if (length < MIN_EAC3_HEADER_BYTES) return null
            // Verify E-AC-3 syncword 0x0B 0x77 before invoking Ac3Util bit reader.
            if (bytes[0] != 0x0B.toByte() || bytes[1] != 0x77.toByte()) return null
            return runCatching {
                Ac3Util.parseAc3SyncframeInfo(ParsableBitArray(bytes, length)).mimeType
            }.getOrNull()
        }
    }
}

/** Marks a TrueHD format whose stream carries a Dolby Atmos (16-channel) presentation. */
@OptIn(UnstableApi::class)
object TrueHdAtmos : Metadata.Entry {
    fun isMarked(format: Format): Boolean {
        val metadata = format.metadata ?: return false
        return (0 until metadata.length()).any { metadata.get(it) === this }
    }

    internal fun mark(format: Format): Format =
        format.buildUpon()
            .setMetadata(format.metadata?.copyWithAppendedEntries(this) ?: Metadata(this))
            .build()

    override fun toString(): String = "TrueHdAtmos"
}

/**
 * [MatroskaExtractor] that also reads `FlagHearingImpaired` (0x55AB), `FlagVisualImpaired` (0x55AC)
 * and `FlagCommentary` (0x55AF), which Media3 1.9.0 skips, as Media3 role flags per track number.
 */
@OptIn(UnstableApi::class)
internal class TrackFlagsMatroskaExtractor : MatroskaExtractor(DefaultSubtitleParserFactory(), 0) {
    private val pending = java.util.IdentityHashMap<Any, Int>()
    private val byTrackNumber = HashMap<Int, Int>()

    fun roleFlags(trackNumber: Int): Int = byTrackNumber[trackNumber] ?: 0

    override fun getElementType(id: Int): Int =
        if (id in ROLE_BY_ELEMENT) EbmlProcessor.ELEMENT_TYPE_UNSIGNED_INT else super.getElementType(id)

    override fun integerElement(id: Int, value: Long) {
        val role = ROLE_BY_ELEMENT[id]
        if (role == null) {
            super.integerElement(id, value)
            return
        }
        if (value == 1L) {
            val track = getCurrentTrack(id)
            pending[track] = (pending[track] ?: 0) or role
        }
    }

    override fun endMasterElement(id: Int) {
        if (id == ID_TRACK_ENTRY) {
            val track = getCurrentTrack(id)
            pending.remove(track)?.let { byTrackNumber[track.number] = it }
        }
        super.endMasterElement(id)
    }

    private companion object {
        const val ID_TRACK_ENTRY = 0xAE
        val ROLE_BY_ELEMENT = mapOf(
            0x55AB to C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND,
            0x55AC to C.ROLE_FLAG_DESCRIBES_VIDEO,
            0x55AF to C.ROLE_FLAG_COMMENTARY,
        )
    }
}
