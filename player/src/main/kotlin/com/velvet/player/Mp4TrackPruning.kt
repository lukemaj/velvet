package com.velvet.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Carries Media3's actual track selection (the selected tracks' `Format.id`, which for MP4 is
 * the `tkhd` track ID) from the player to the extractor of one prepared media item.
 * The extractor waits on it once, right after the `moov` is parsed and before any sample is read.
 */
internal class Mp4SelectionGate {
    private val latch = CountDownLatch(1)

    @Volatile
    var selectedIds: Set<String>? = null
        private set

    @Volatile
    var keptIds: Set<String>? = null
        internal set

    /** First settled selection wins; later selection changes re-prepare instead. */
    fun offer(ids: Set<String>) {
        if (selectedIds == null) {
            selectedIds = ids
            latch.countDown()
        }
    }

    fun await(timeoutMs: Long): Set<String>? {
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return selectedIds
    }
}

/** One `trak` box: where its 4-byte type field sits (absolute file offset) and its `tkhd` track ID. */
internal data class Mp4TrakInfo(val typeFieldOffset: Long, val trackId: Int)

/** Reads the `trak` children of a `moov` payload. Malformed input yields no tracks (no pruning). */
internal object Mp4MoovScanner {
    fun scan(payload: ByteArray, payloadStartOffset: Long): List<Mp4TrakInfo> =
        runCatching {
            boxes(payload, 0, payload.size)
                .filter { it.type == "trak" }
                .mapNotNull { trak ->
                    val tkhd = boxes(payload, trak.payload, trak.end).firstOrNull { it.type == "tkhd" } ?: return@mapNotNull null
                    val version = payload[tkhd.payload].toInt()
                    val idOffset = tkhd.payload + if (version == 1) 20 else 12
                    Mp4TrakInfo(payloadStartOffset + trak.start + 4, u32(payload, idOffset).toInt())
                }
                .toList()
        }.getOrDefault(emptyList())

    private class Box(val type: String, val start: Int, val payload: Int, val end: Int)

    private fun boxes(data: ByteArray, from: Int, to: Int): Sequence<Box> = sequence {
        var pos = from
        while (pos + 8 <= to) {
            var size = u32(data, pos)
            var header = 8
            if (size == 1L) {
                if (pos + 16 > to) return@sequence
                size = (u32(data, pos + 8) shl 32) or u32(data, pos + 12)
                header = 16
            } else if (size == 0L) {
                size = (to - pos).toLong()
            }
            if (size < header || pos + size > to) return@sequence
            yield(Box(String(data, pos + 4, 4, Charsets.ISO_8859_1), pos, pos + header, (pos + size).toInt()))
            pos += size.toInt()
        }
    }

    private fun u32(d: ByteArray, p: Int): Long =
        ((d[p].toLong() and 0xFF) shl 24) or ((d[p + 1].toLong() and 0xFF) shl 16) or
            ((d[p + 2].toLong() and 0xFF) shl 8) or (d[p + 3].toLong() and 0xFF)
}

/**
 * Media3 selects, then this prunes. Wraps `Mp4Extractor` so that tracks Media3 did not select
 * are never fetched:
 *
 * 1. Pass 1: the original extractor parses the full `moov` (captured in memory on the way) and
 *    exposes every track, so the player sees the complete track list and selects with its own
 *    `DefaultTrackSelector` and preferences. Samples it would emit before the switch are swallowed.
 * 2. Right after the `moov`, before any sample is fetched, reading waits for the player's actual
 *    selection ([Mp4SelectionGate], keyed by track ID).
 * 3. A fresh extractor parses the captured `moov` from memory with the `trak` box of every
 *    unselected track presented as `free`, and reads samples only for the selected tracks into
 *    the existing track outputs. The track list the player already has stays complete.
 *
 * A later selection change needs a re-prepare (the controller does that only for an item that
 * was actually pruned). Without a selection in time, or with a `moov` too large to buffer, the
 * file is read unpruned.
 */
@OptIn(UnstableApi::class)
internal class Mp4TrackPruningExtractor(
    private val newDelegate: () -> Extractor,
    private val gate: () -> Mp4SelectionGate?,
    private val onPruned: (keptIds: Set<String>, droppedTrackIds: List<Int>) -> Unit = { _, _ -> },
    private val selectionTimeoutMs: Long = DEFAULT_SELECTION_TIMEOUT_MS,
) : Extractor {
    private enum class State { PASS_ONE, AWAITING_SELECTION, SWITCHED, PASS_THROUGH }

    private var state = State.PASS_ONE
    private var delegate: Extractor = newDelegate()
    private lateinit var output: ExtractorOutput
    private val passOneTracks = mutableListOf<PassOneTrack>()
    private var passOneEnded = false
    private var moovBytes: ByteArray? = null
    private var ftypBytes: ByteArray = ByteArray(0)
    private var moovPayloadStart = 0L
    private var patchOffsets = LongArray(0)
    private var pendingSeek: Pair<Long, Long>? = null
    @Volatile private var released = false
    private var wrappedInput: PatchingInput? = null

    override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)

    override fun init(output: ExtractorOutput) {
        this.output = output
        delegate.init(PassOneOutput())
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        val wrapped = wrappedInput?.takeIf { it.inner === input } ?: PatchingInput(input).also { wrappedInput = it }
        if (state == State.AWAITING_SELECTION) {
            val result = switchToSelection(seekPosition)
            // Continue on the open stream when the first wanted sample is where it already is.
            if (result == Extractor.RESULT_SEEK && seekPosition.position == input.position) {
                return delegate.read(wrapped, seekPosition)
            }
            return result
        }
        val result = delegate.read(wrapped, seekPosition)
        if (state == State.PASS_ONE && passOneEnded) {
            state = if (moovBytes != null && gate() != null) State.AWAITING_SELECTION else State.PASS_THROUGH
        }
        return result
    }

    override fun seek(position: Long, timeUs: Long) {
        if (state == State.AWAITING_SELECTION) {
            pendingSeek = position to timeUs
        } else {
            delegate.seek(position, timeUs)
        }
    }

    override fun release() {
        released = true
        wrappedInput = null
        delegate.release()
    }

    /** Waits for Media3's selection, then restarts reading with unselected tracks hidden. */
    private fun switchToSelection(seekPosition: PositionHolder): Int {
        val waitedFor = gate()
        var selected: Set<String>? = null
        val deadline = System.nanoTime() + selectionTimeoutMs * 1_000_000L
        while (!released && selected == null && System.nanoTime() < deadline) {
            selected = waitedFor?.await(SELECTION_POLL_MS)
        }
        val exposedIds = passOneTracks.mapNotNull { it.formatId }.toSet()
        val keep = selected?.intersect(exposedIds)?.takeIf { it.isNotEmpty() } ?: exposedIds
        val moov = moovBytes!!
        val traks = Mp4MoovScanner.scan(moov.copyOfRange(headerSize(moov), moov.size), moovPayloadStart)
        val dropped = traks.filter { it.trackId.toString() !in keep }
        patchOffsets = dropped.map { it.typeFieldOffset }.sorted().toLongArray()

        // Restart with a fresh extractor that only knows the kept tracks. Pass 1 swallowed every
        // sample, so the new extractor starts from the first sample without duplicates.
        delegate.release()
        delegate = newDelegate()
        delegate.init(SwitchedOutput(passOneTracks.filter { it.formatId in keep }))
        val patchedMoov = moov.copyOf().also { applyPatch(it, 0, it.size, moovPayloadStart - headerSize(moov)) }
        // The brand in ftyp (QuickTime vs ISO) changes how the moov is parsed, so it is replayed too.
        val patched = ftypBytes + patchedMoov
        // Present the moov far past every sample so the extractor asks for a seek to its first
        // sample instead of reading sample data from the in-memory copy.
        val memoryInput = DefaultExtractorInput(ByteArrayReader(patched), MEMORY_MOOV_POSITION, C.LENGTH_UNSET.toLong())
        var result: Int
        var guard = 0
        do {
            result = delegate.read(memoryInput, seekPosition)
        } while (result == Extractor.RESULT_CONTINUE && guard++ < MAX_MEMORY_READS)
        pendingSeek?.let { (position, timeUs) ->
            if (position != 0L) {
                delegate.seek(position, timeUs)
                result = delegate.read(memoryInput, seekPosition)
            }
        }
        pendingSeek = null
        state = State.SWITCHED
        waitedFor?.keptIds = keep
        if (dropped.isNotEmpty()) onPruned(keep, dropped.map { it.trackId })
        return result
    }

    private fun headerSize(moov: ByteArray): Int =
        if (((moov[0].toInt() or moov[1].toInt() or moov[2].toInt()) == 0) && moov[3].toInt() == 1) 16 else 8

    private fun applyPatch(buffer: ByteArray, offset: Int, length: Int, filePosition: Long) {
        if (length <= 0 || patchOffsets.isEmpty()) return
        val rangeEnd = filePosition + length
        for (typeOffset in patchOffsets) {
            if (typeOffset >= rangeEnd) break
            for (k in 0 until 4) {
                val p = typeOffset + k
                if (p in filePosition until rangeEnd) buffer[offset + (p - filePosition).toInt()] = FREE[k]
            }
        }
    }

    /** On the `moov` header, peeks the whole box once (it is read next anyway: no extra request). */
    private fun captureMoov(input: ExtractorInput, header: ByteArray, offset: Int, headerStart: Long) {
        if (moovBytes != null || state != State.PASS_ONE) return
        val type = String(header, offset + 4, 4, Charsets.ISO_8859_1)
        if (type == "ftyp" && ftypBytes.isEmpty()) {
            val size = ((header[offset].toInt() and 0xFF) shl 24) or ((header[offset + 1].toInt() and 0xFF) shl 16) or
                ((header[offset + 2].toInt() and 0xFF) shl 8) or (header[offset + 3].toInt() and 0xFF)
            if (size in 9..4096) {
                val ftyp = ByteArray(size)
                System.arraycopy(header, offset, ftyp, 0, 8)
                input.peekFully(ftyp, 8, size - 8)
                input.resetPeekPosition()
                ftypBytes = ftyp
            }
            return
        }
        if (type != "moov") return
        val size32 = ((header[offset].toLong() and 0xFF) shl 24) or ((header[offset + 1].toLong() and 0xFF) shl 16) or
            ((header[offset + 2].toLong() and 0xFF) shl 8) or (header[offset + 3].toLong() and 0xFF)
        val ext = ByteArray(8)
        val total = when (size32) {
            1L -> {
                input.peekFully(ext, 0, 8)
                ext.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xFF) }
            }
            0L -> -1L
            else -> size32
        }
        val headerSize = if (size32 == 1L) 16 else 8
        if (total <= headerSize || total > MAX_MOOV_BYTES) {
            input.resetPeekPosition()
            return
        }
        val moov = ByteArray(total.toInt())
        System.arraycopy(header, offset, moov, 0, 8)
        if (size32 == 1L) System.arraycopy(ext, 0, moov, 8, 8)
        input.peekFully(moov, headerSize, total.toInt() - headerSize)
        input.resetPeekPosition()
        moovBytes = moov
        moovPayloadStart = headerStart + headerSize
    }

    private class PassOneTrack(val real: TrackOutput) {
        var formatId: String? = null
    }

    /** Pass 1: exposes every track to the player but swallows sample data (re-read after the switch). */
    private inner class PassOneOutput : ExtractorOutput {
        override fun track(id: Int, type: Int): TrackOutput {
            val track = PassOneTrack(output.track(id, type))
            passOneTracks += track
            return object : TrackOutput {
                override fun format(format: Format) {
                    track.formatId = format.id
                    track.real.format(format)
                }

                override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
                    if (!swallowSamples()) return track.real.sampleData(input, length, allowEndOfInput, sampleDataPart)
                    val n = input.read(scratch, 0, minOf(length, scratch.size))
                    return if (n == C.RESULT_END_OF_INPUT) C.RESULT_END_OF_INPUT else n
                }

                override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
                    if (swallowSamples()) data.skipBytes(length) else track.real.sampleData(data, length, sampleDataPart)
                }

                override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
                    if (!swallowSamples()) track.real.sampleMetadata(timeUs, flags, size, offset, cryptoData)
                }
            }
        }

        override fun endTracks() {
            passOneEnded = true
            output.endTracks()
        }

        override fun seekMap(seekMap: SeekMap) = output.seekMap(seekMap)

        private fun swallowSamples() = moovBytes != null && gate() != null && state != State.PASS_THROUGH
    }

    /** After the switch: routes the new extractor's tracks to the outputs pass 1 created, by track ID. */
    private inner class SwitchedOutput(private val kept: List<PassOneTrack>) : ExtractorOutput {
        override fun track(id: Int, type: Int): TrackOutput {
            var bound: TrackOutput? = kept.getOrNull(id)?.real
            return object : TrackOutput {
                override fun format(format: Format) {
                    kept.firstOrNull { it.formatId == format.id }?.let { bound = it.real }
                    bound?.format(format)
                }

                override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int =
                    bound!!.sampleData(input, length, allowEndOfInput, sampleDataPart)

                override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) =
                    bound!!.sampleData(data, length, sampleDataPart)

                override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) =
                    bound!!.sampleMetadata(timeUs, flags, size, offset, cryptoData)
            }
        }

        // The player already has the complete track list and seek map from pass 1.
        override fun endTracks() = Unit
        override fun seekMap(seekMap: SeekMap) = Unit
    }

    /** Captures the `moov` in pass 1 and keeps hidden `trak` boxes hidden if the file is re-parsed. */
    private inner class PatchingInput(val inner: ExtractorInput) : ExtractorInput by inner {
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val start = inner.position
            val n = inner.read(buffer, offset, length)
            if (n > 0) applyPatch(buffer, offset, n, start)
            return n
        }

        override fun readFully(target: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean): Boolean {
            val start = inner.position
            val ok = inner.readFully(target, offset, length, allowEndOfInput)
            if (ok) {
                applyPatch(target, offset, length, start)
                if (length == 8) captureMoov(inner, target, offset, start)
            }
            return ok
        }

        override fun readFully(target: ByteArray, offset: Int, length: Int) {
            readFully(target, offset, length, false)
        }

        override fun peek(target: ByteArray, offset: Int, length: Int): Int {
            val start = inner.peekPosition
            val n = inner.peek(target, offset, length)
            if (n > 0) applyPatch(target, offset, n, start)
            return n
        }

        override fun peekFully(target: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean): Boolean {
            val start = inner.peekPosition
            val ok = inner.peekFully(target, offset, length, allowEndOfInput)
            if (ok) applyPatch(target, offset, length, start)
            return ok
        }

        override fun peekFully(target: ByteArray, offset: Int, length: Int) {
            peekFully(target, offset, length, false)
        }
    }

    private class ByteArrayReader(private val data: ByteArray) : DataReader {
        private var position = 0

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (position >= data.size) return C.RESULT_END_OF_INPUT
            val n = minOf(length, data.size - position)
            System.arraycopy(data, position, buffer, offset, n)
            position += n
            return n
        }
    }

    private val scratch = ByteArray(64 * 1024)

    companion object {
        private val FREE = "free".toByteArray(Charsets.ISO_8859_1)

        /** Larger `moov` boxes are read unpruned rather than buffered twice. */
        private const val MAX_MOOV_BYTES = 64L * 1024 * 1024
        private const val DEFAULT_SELECTION_TIMEOUT_MS = 3_000L
        private const val SELECTION_POLL_MS = 20L
        private const val MAX_MEMORY_READS = 1_000_000
        private const val MEMORY_MOOV_POSITION = Long.MAX_VALUE / 4
    }
}
