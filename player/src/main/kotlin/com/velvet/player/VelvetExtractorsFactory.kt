package com.velvet.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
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
import androidx.media3.extractor.mkv.MatroskaExtractor
import java.io.IOException

/**
 * Wraps Media3's [DefaultExtractorsFactory] to fix two Matroska playback issues on Google TV:
 * 1. [MatroskaExtractor] tags all `A_EAC3` tracks as `audio/eac3` because Matroska lacks an MP4
 *    `dec3` box; sniffing the first E-AC-3 syncframe via [Ac3Util.parseAc3SyncframeInfo] upgrades
 *    Dolby Atmos JOC streams to `audio/eac3-joc` so the Audio HAL opens `AUDIO_FORMAT_E_AC3_JOC`.
 * 2. When a transient HTTP timeout causes `ProgressiveMediaPeriod` to reset `SampleQueue`
 *    (clearing `upstreamFormat`) and retry via `Extractor.seek()`, re-emitting each track's last
 *    [Format] prevents Media3 1.9.0's `SampleQueue.commitSample` `NullPointerException`.
 */
@OptIn(UnstableApi::class)
internal class VelvetExtractorsFactory(
    private val delegate: ExtractorsFactory = DefaultExtractorsFactory(),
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
                MatroskaJocAndFormatGuardExtractor(extractor)
            } else {
                extractor
            }
        }
}

@OptIn(UnstableApi::class)
internal class MatroskaJocAndFormatGuardExtractor(
    private val delegate: Extractor,
) : Extractor {
    private val trackedOutputs = mutableListOf<Eac3JocAndFormatGuardTrackOutput>()
    /**
     * The byte position of a seek this extractor asked for (RESULT_SEEK) that has not been reached
     * yet, or -1. When the open at that position fails, Media3 1.9.0's ProgressiveMediaPeriod
     * retries at the previous input's position instead of the seek target, so the extractor would
     * parse the wrong bytes (for a Matroska Cues seek: clusters whose tracks have no format yet,
     * because MatroskaExtractor sends track formats only at the end of the Cues element).
     */
    private var pendingSeekPosition = C.INDEX_UNSET.toLong()

    override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)

    override fun init(output: ExtractorOutput) {
        delegate.init(
            object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput {
                    val wrapped = Eac3JocAndFormatGuardTrackOutput(
                        delegate = output.track(id, type),
                        trackType = type,
                    )
                    trackedOutputs.add(wrapped)
                    return wrapped
                }

                override fun endTracks() = output.endTracks()

                override fun seekMap(seekMap: SeekMap) = output.seekMap(seekMap)
            },
        )
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int =
        try {
            if (pendingSeekPosition != C.INDEX_UNSET.toLong() && input.position != pendingSeekPosition) {
                // A retried load resumed somewhere else: ask for the pending seek again.
                seekPosition.position = pendingSeekPosition
                Extractor.RESULT_SEEK
            } else {
                pendingSeekPosition = C.INDEX_UNSET.toLong()
                val result = delegate.read(input, seekPosition)
                if (result == Extractor.RESULT_SEEK) pendingSeekPosition = seekPosition.position
                result
            }
        } catch (e: IOException) {
            for (track in trackedOutputs) {
                track.onExtractorSeek()
            }
            throw e
        }

    override fun seek(position: Long, timeUs: Long) {
        // A player seek (or a reset to the start) supersedes the extractor's own pending seek.
        pendingSeekPosition = C.INDEX_UNSET.toLong()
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
) : TrackOutput {
    private var lastFormat: Format? = null
    private var formatNeedsReemit: Boolean = false
    private var firstSampleCommitted: Boolean = false
    private var jocSniffNeeded: Boolean = false
    private var sniffBuffer: ByteArray? = null
    private var sniffLength: Int = 0

    fun onExtractorSeek() {
        if (lastFormat != null) {
            formatNeedsReemit = true
        }
    }

    override fun format(format: Format) {
        lastFormat = format
        formatNeedsReemit = false
        if (trackType == C.TRACK_TYPE_AUDIO && format.sampleMimeType == MimeTypes.AUDIO_E_AC3 && sniffBuffer == null) {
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
            if (buf != null && len >= MIN_EAC3_HEADER_BYTES) {
                val detectedMime = sniffEac3MimeType(buf, len)
                val current = lastFormat
                if (detectedMime == MimeTypes.AUDIO_E_AC3_JOC && current != null && current.sampleMimeType != MimeTypes.AUDIO_E_AC3_JOC) {
                    val upgraded = current.buildUpon()
                        .setSampleMimeType(MimeTypes.AUDIO_E_AC3_JOC)
                        .build()
                    lastFormat = upgraded
                    formatNeedsReemit = false
                    firstSampleCommitted = true
                    delegate.format(upgraded)
                }
            }
        }
        if (formatNeedsReemit || !firstSampleCommitted) {
            formatNeedsReemit = false
            firstSampleCommitted = true
            lastFormat?.let { delegate.format(it) }
        }
        delegate.sampleMetadata(timeUs, flags, size, offset, cryptoData)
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
