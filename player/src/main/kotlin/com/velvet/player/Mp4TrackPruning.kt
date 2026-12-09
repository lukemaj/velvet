package com.velvet.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder

/**
 * Which MP4 tracks playback needs. Media3's `Mp4Extractor` reads the samples of every track in
 * the file, selected or not. In files that interleave several subtitle and secondary audio
 * tracks far from the video data, that forces repeated HTTP range re-opens during steady
 * playback. Tracks outside this policy are hidden from the extractor so they are never fetched.
 */
internal data class Mp4TrackKeepPolicy(
    val subtitlesEnabled: Boolean,
    val preferredSubtitleLanguage: String? = null,
    val preferredAudioMime: String? = null,
) {
    /** Returns the tracks to hide; everything else is kept. */
    fun tracksToDrop(tracks: List<Mp4TrakInfo>): List<Mp4TrakInfo> {
        val kept = mutableSetOf<Mp4TrakInfo>()
        pickVideo(tracks)?.let { kept += it }
        pickAudio(tracks)?.let { kept += it }
        if (subtitlesEnabled) pickText(tracks)?.let { kept += it }
        // A file without a playable video track (audio-only, unknown layout) is left untouched.
        if (pickVideo(tracks) == null) return emptyList()
        return tracks.filter { it !in kept }
    }

    private fun pickVideo(tracks: List<Mp4TrakInfo>): Mp4TrakInfo? {
        val candidates = tracks.filter { it.handler == "vide" && it.sampleEntry !in ATTACHED_PICTURE_ENTRIES }
        return candidates.firstOrNull { it.enabled } ?: candidates.firstOrNull()
    }

    private fun pickAudio(tracks: List<Mp4TrakInfo>): Mp4TrakInfo? {
        val audio = tracks.filter { it.handler == "soun" }
        val preferredEntries = preferredAudioMime?.let { audioEntriesFor(it) }.orEmpty()
        return audio.firstOrNull { it.sampleEntry in preferredEntries }
            ?: audio.firstOrNull { it.enabled }
            ?: audio.firstOrNull()
    }

    private fun pickText(tracks: List<Mp4TrakInfo>): Mp4TrakInfo? {
        val text = tracks.filter { it.handler in TEXT_HANDLERS }
        val wanted = preferredSubtitleLanguage?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        // mdhd stores ISO 639-2/T codes ("pol", "deu"); requests may use 639-1 ("pl") or 639-2.
        val wanted3 = wanted?.let { runCatching { java.util.Locale(it).isO3Language }.getOrNull()?.takeIf { c -> c.isNotEmpty() } ?: it }
        return text.firstOrNull { wanted != null && (it.language == wanted || it.language == wanted3) }
            ?: text.firstOrNull { it.enabled }
            ?: text.firstOrNull()
    }

    companion object {
        private val ATTACHED_PICTURE_ENTRIES = setOf("jpeg", "mjpg", "mjpa", "mjpb", "png ")
        private val TEXT_HANDLERS = setOf("sbtl", "text", "subt", "clcp")

        private fun audioEntriesFor(mime: String): Set<String> {
            val m = mime.lowercase()
            return when {
                "truehd" in m || "true-hd" in m || "mlp" in m -> setOf("mlpa")
                "eac3" in m || "e-ac-3" in m || "ec-3" in m -> setOf("ec-3")
                "ac3" in m || "ac-3" in m -> setOf("ac-3")
                "dts" in m -> setOf("dtsc", "dtsh", "dtsl", "dtse", "dtsx")
                "aac" in m || "mp4a" in m -> setOf("mp4a")
                "opus" in m -> setOf("Opus")
                else -> emptySet()
            }
        }
    }
}

/** One `trak` box from a `moov`: where its type field sits in the file and what it carries. */
internal data class Mp4TrakInfo(
    val typeFieldOffset: Long,
    val handler: String,
    val sampleEntry: String?,
    val language: String?,
    val enabled: Boolean,
)

/** Reads the `trak` children of a `moov` payload. Malformed input yields no tracks (no pruning). */
internal object Mp4MoovScanner {
    fun scan(payload: ByteArray, payloadStartOffset: Long): List<Mp4TrakInfo> =
        runCatching {
            boxes(payload, 0, payload.size)
                .filter { it.type == "trak" }
                .map { trak ->
                    Mp4TrakInfo(
                        typeFieldOffset = payloadStartOffset + trak.start + 4,
                        handler = handler(payload, trak) ?: "",
                        sampleEntry = sampleEntry(payload, trak),
                        language = language(payload, trak),
                        enabled = enabled(payload, trak),
                    )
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
                size = u64(data, pos + 8)
                header = 16
            } else if (size == 0L) {
                size = (to - pos).toLong()
            }
            if (size < header || pos + size > to) return@sequence
            yield(Box(String(data, pos + 4, 4, Charsets.ISO_8859_1), pos, pos + header, (pos + size).toInt()))
            pos += size.toInt()
        }
    }

    private fun child(data: ByteArray, parent: Box, vararg path: String): Box? {
        var current = parent
        for (type in path) {
            current = boxes(data, current.payload, current.end).firstOrNull { it.type == type } ?: return null
        }
        return current
    }

    private fun handler(data: ByteArray, trak: Box): String? =
        child(data, trak, "mdia", "hdlr")?.let { String(data, it.payload + 8, 4, Charsets.ISO_8859_1) }

    private fun sampleEntry(data: ByteArray, trak: Box): String? =
        child(data, trak, "mdia", "minf", "stbl", "stsd")?.let { stsd ->
            if (u32(data, stsd.payload + 4) < 1) null else String(data, stsd.payload + 12, 4, Charsets.ISO_8859_1)
        }

    private fun language(data: ByteArray, trak: Box): String? =
        child(data, trak, "mdia", "mdhd")?.let { mdhd ->
            val version = data[mdhd.payload].toInt()
            val packed = u16(data, mdhd.payload + if (version == 1) 32 else 20)
            if (packed == 0 || packed == 0x7FFF) {
                null
            } else {
                String(charArrayOf(
                    ((packed shr 10 and 31) + 0x60).toChar(),
                    ((packed shr 5 and 31) + 0x60).toChar(),
                    ((packed and 31) + 0x60).toChar(),
                ))
            }
        }

    private fun enabled(data: ByteArray, trak: Box): Boolean =
        child(data, trak, "tkhd")?.let { (u32(data, it.payload) and 1L) == 1L } ?: true

    private fun u16(d: ByteArray, p: Int): Int = ((d[p].toInt() and 0xFF) shl 8) or (d[p + 1].toInt() and 0xFF)

    private fun u32(d: ByteArray, p: Int): Long =
        ((d[p].toLong() and 0xFF) shl 24) or ((d[p + 1].toLong() and 0xFF) shl 16) or
            ((d[p + 2].toLong() and 0xFF) shl 8) or (d[p + 3].toLong() and 0xFF)

    private fun u64(d: ByteArray, p: Int): Long = (u32(d, p) shl 32) or u32(d, p + 4)
}

/**
 * Wraps `Mp4Extractor`. When the extractor reads the `moov` header, the whole `moov` is peeked
 * once (it is read next anyway, so this adds no request), the tracks are scanned, and the type
 * field of every `trak` outside [policy] is presented to the extractor as `free`. The extractor
 * then never creates those tracks and never schedules reads for their samples.
 */
@OptIn(UnstableApi::class)
internal class Mp4TrackPruningExtractor(
    private val delegate: Extractor,
    private val policy: () -> Mp4TrackKeepPolicy?,
    private val onPruned: (kept: Int, dropped: List<Mp4TrakInfo>) -> Unit = { _, _ -> },
) : Extractor {
    /** Absolute offsets of the 4-byte type fields to rewrite; sorted. */
    private var patchOffsets: LongArray = LongArray(0)
    private var moovScanned = false
    private var wrappedInput: PruningInput? = null

    override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)

    override fun init(output: ExtractorOutput) = delegate.init(output)

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        val wrapped = wrappedInput?.takeIf { it.inner === input } ?: PruningInput(input).also { wrappedInput = it }
        return delegate.read(wrapped, seekPosition)
    }

    override fun seek(position: Long, timeUs: Long) = delegate.seek(position, timeUs)

    override fun release() {
        wrappedInput = null
        delegate.release()
    }

    private fun maybeScanMoov(input: ExtractorInput, header: ByteArray, headerOffset: Int, headerStart: Long) {
        if (moovScanned) return
        if (String(header, headerOffset + 4, 4, Charsets.ISO_8859_1) != "moov") return
        val activePolicy = policy() ?: run { moovScanned = true; return }
        val size32 = ((header[headerOffset].toLong() and 0xFF) shl 24) or ((header[headerOffset + 1].toLong() and 0xFF) shl 16) or
            ((header[headerOffset + 2].toLong() and 0xFF) shl 8) or (header[headerOffset + 3].toLong() and 0xFF)
        var headerSize = 8L
        val totalSize = when (size32) {
            1L -> {
                val ext = ByteArray(8)
                input.peekFully(ext, 0, 8)
                headerSize = 16L
                ext.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xFF) }
            }
            0L -> if (input.length == C.LENGTH_UNSET.toLong()) -1L else input.length - headerStart
            else -> size32
        }
        moovScanned = true
        if (totalSize <= headerSize || totalSize - headerSize > MAX_MOOV_BYTES) {
            input.resetPeekPosition()
            return
        }
        val payloadLength = (totalSize - headerSize).toInt()
        val payload = ByteArray(payloadLength)
        // For a 64-bit size the 8 extended-size bytes were already peeked; continue after them.
        input.peekFully(payload, 0, payloadLength)
        input.resetPeekPosition()
        val tracks = Mp4MoovScanner.scan(payload, headerStart + headerSize)
        val dropped = activePolicy.tracksToDrop(tracks)
        patchOffsets = dropped.map { it.typeFieldOffset }.sorted().toLongArray()
        onPruned(tracks.size - dropped.size, dropped)
    }

    /** Rewrites dropped `trak` type fields inside [buffer] for the file range starting at [filePosition]. */
    private fun patch(buffer: ByteArray, offset: Int, length: Int, filePosition: Long) {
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

    private inner class PruningInput(val inner: ExtractorInput) : ExtractorInput by inner {
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val start = inner.position
            val n = inner.read(buffer, offset, length)
            if (n > 0) patch(buffer, offset, n, start)
            return n
        }

        override fun readFully(target: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean): Boolean {
            val start = inner.position
            val ok = inner.readFully(target, offset, length, allowEndOfInput)
            if (ok) {
                patch(target, offset, length, start)
                if (length == 8) maybeScanMoov(inner, target, offset, start)
            }
            return ok
        }

        override fun readFully(target: ByteArray, offset: Int, length: Int) {
            readFully(target, offset, length, false)
        }

        override fun peek(target: ByteArray, offset: Int, length: Int): Int {
            val start = inner.peekPosition
            val n = inner.peek(target, offset, length)
            if (n > 0) patch(target, offset, n, start)
            return n
        }

        override fun peekFully(target: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean): Boolean {
            val start = inner.peekPosition
            val ok = inner.peekFully(target, offset, length, allowEndOfInput)
            if (ok) patch(target, offset, length, start)
            return ok
        }

        override fun peekFully(target: ByteArray, offset: Int, length: Int) {
            peekFully(target, offset, length, false)
        }
    }

    companion object {
        private val FREE = "free".toByteArray(Charsets.ISO_8859_1)

        /** Larger `moov` boxes are left to the extractor unpruned rather than buffered twice. */
        private const val MAX_MOOV_BYTES = 64L * 1024 * 1024
    }
}
