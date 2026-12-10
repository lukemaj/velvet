package com.velvet.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import com.velvet.core.model.skip.ContainerChapter
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * Wraps Media3's `Mp4Extractor` to extract Nero `chpl` chapters from `moov -> udta -> chpl`
 * in-band during header parsing (zero extra HTTP opens, zero overhead after `endTracks()`).
 */
@OptIn(UnstableApi::class)
internal class Mp4ChaptersExtractor(
    private val delegate: Extractor,
    private val onChapters: (List<ContainerChapter>) -> Unit,
) : Extractor {
    private var finishedHeader = false
    private val observer = Mp4UdtaChplObserver(onChapters)

    override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)

    override fun init(output: ExtractorOutput) {
        finishedHeader = false
        observer.reset()
        delegate.init(
            object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput = output.track(id, type)
                override fun endTracks() { finishedHeader = true; output.endTracks() }
                override fun seekMap(seekMap: SeekMap) = output.seekMap(seekMap)
            },
        )
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int =
        delegate.read(if (finishedHeader) input else observer.wrap(input), seekPosition)

    override fun seek(position: Long, timeUs: Long) { observer.reset(); delegate.seek(position, timeUs) }
    override fun release() { observer.reset(); delegate.release() }
}

@OptIn(UnstableApi::class)
private class Mp4UdtaChplObserver(private val onChapters: (List<ContainerChapter>) -> Unit) {
    private class BoxFrame(val type: Int, val endPos: Long)

    private val containers = ArrayDeque<BoxFrame>()
    private var pendingLargeBoxType = 0
    private var pendingLargeBoxStartPos = -1L
    private var pendingUdtaPayloadPos = -1L
    private var pendingUdtaPayloadSize = 0

    fun reset() {
        containers.clear()
        pendingLargeBoxType = 0; pendingLargeBoxStartPos = -1L
        pendingUdtaPayloadPos = -1L; pendingUdtaPayloadSize = 0
    }

    fun wrap(input: ExtractorInput): ExtractorInput = object : ExtractorInput by input {
        override fun readFully(target: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean): Boolean {
            val pos = input.position
            return input.readFully(target, offset, length, allowEndOfInput).also { ok ->
                if (ok && length == 8) onFourArgAtomHeader(pos, target, offset, input.length)
            }
        }

        override fun readFully(target: ByteArray, offset: Int, length: Int) {
            val pos = input.position
            input.readFully(target, offset, length)
            onThreeArgRead(pos, target, offset, length)
        }
    }

    private fun onFourArgAtomHeader(readPos: Long, target: ByteArray, offset: Int, inputLength: Long) {
        while (containers.isNotEmpty() && containers.last().endPos in 1L..readPos) containers.removeLast()
        pendingLargeBoxStartPos = -1L; pendingLargeBoxType = 0
        pendingUdtaPayloadPos = -1L; pendingUdtaPayloadSize = 0
        val size = readBeUInt32(target, offset)
        val type = readBeInt32(target, offset + 4)
        if (size == 1L) {
            pendingLargeBoxType = type
            pendingLargeBoxStartPos = readPos + 8L
            return
        }
        val endPos = when {
            size == 0L -> containers.lastOrNull()?.endPos ?: inputLength
            size >= 8L -> readPos + size
            else -> -1L
        }
        onBoxHeader(type, readPos, 8, if (size == 0L && endPos > readPos) endPos - readPos else size, endPos)
    }

    private fun onThreeArgRead(readPos: Long, target: ByteArray, offset: Int, length: Int) {
        if (pendingLargeBoxStartPos >= 0L && readPos == pendingLargeBoxStartPos && length == 8) {
            val type = pendingLargeBoxType
            val headerStartPos = pendingLargeBoxStartPos - 8L
            pendingLargeBoxStartPos = -1L; pendingLargeBoxType = 0
            val largeSize = readBeLong(target, offset)
            onBoxHeader(type, headerStartPos, 16, largeSize, if (largeSize >= 16L) headerStartPos + largeSize else -1L)
            return
        }
        if (pendingUdtaPayloadPos >= 0L && readPos == pendingUdtaPayloadPos && length == pendingUdtaPayloadSize) {
            pendingUdtaPayloadPos = -1L; pendingUdtaPayloadSize = 0
            parseNeroChplFromUdta(target, offset, length).takeIf { it.isNotEmpty() }?.let(onChapters)
        }
    }

    private fun onBoxHeader(type: Int, headerStartPos: Long, headerBytes: Int, size: Long, endPos: Long) {
        if (type in CONTAINER_ATOMS) {
            if (endPos > headerStartPos + headerBytes) containers.addLast(BoxFrame(type, endPos))
            return
        }
        if (type == TYPE_UDTA && containers.lastOrNull()?.type == TYPE_MOOV) {
            val payloadSize = size - headerBytes
            if (payloadSize in 8L..Int.MAX_VALUE.toLong()) {
                pendingUdtaPayloadPos = headerStartPos + headerBytes
                pendingUdtaPayloadSize = payloadSize.toInt()
            }
        }
    }

    private companion object {
        const val TYPE_MOOV = 0x6D6F6F76
        const val TYPE_UDTA = 0x75647461
        val CONTAINER_ATOMS = setOf(TYPE_MOOV, 0x7472616B, 0x6D646961, 0x6D696E66, 0x7374626C, 0x65647473, 0x6D657461, 0x61787465)
    }
}

internal fun parseNeroChplFromUdta(data: ByteArray, offset: Int, length: Int): List<ContainerChapter> {
    val limit = (offset + length).coerceAtMost(data.size)
    var pos = offset
    var visited = 0
    while (pos + 8 <= limit && visited++ < MAX_UDTA_CHILD_BOXES) {
        val rawSize = readBeUInt32(data, pos)
        val type = readBeInt32(data, pos + 4)
        var headerBytes = 8
        val boxSize = when (rawSize) {
            0L -> (limit - pos).toLong()
            1L -> {
                if (pos + 16 > limit) return emptyList()
                headerBytes = 16
                readBeLong(data, pos + 8)
            }
            else -> rawSize
        }
        if (boxSize < headerBytes || boxSize > (limit - pos).toLong()) return emptyList()
        val boxEnd = (pos + boxSize).toInt()
        if (type == TYPE_CHPL) return parseNeroChplPayload(data, pos + headerBytes, boxEnd)
        pos = boxEnd
    }
    return emptyList()
}

private fun parseNeroChplPayload(data: ByteArray, start: Int, end: Int): List<ContainerChapter> {
    if (start + 5 > end) return emptyList()
    val version = data[start].toInt() and 0xFF
    var pos = start + 4
    if (version != 0) {
        if (pos + 5 > end) return emptyList()
        pos += 4
    }
    val count = data[pos++].toInt() and 0xFF
    if (count == 0) return emptyList()
    val chapters = ArrayList<ContainerChapter>(count)
    repeat(count) {
        if (pos + 8 > end) return chapters
        val ts100ns = readBeLong(data, pos)
        pos += 8
        val startNs = if (ts100ns > Long.MAX_VALUE / 100L) Long.MAX_VALUE else ts100ns * 100L
        if (pos >= end) {
            if (ts100ns >= 0L) chapters += ContainerChapter(null, startNs)
            return chapters
        }
        val titleLen = data[pos++].toInt() and 0xFF
        if (pos + titleLen > end) {
            if (ts100ns >= 0L) chapters += ContainerChapter(null, startNs)
            return chapters
        }
        var trimmedEnd = pos + titleLen
        while (trimmedEnd > pos && data[trimmedEnd - 1] == 0.toByte()) trimmedEnd--
        val title = decodeUtf8OrNull(data, pos, trimmedEnd - pos)
        pos += titleLen
        if (ts100ns >= 0L) chapters += ContainerChapter(title, startNs)
    }
    return chapters
}

private fun decodeUtf8OrNull(data: ByteArray, offset: Int, length: Int): String? {
    if (length <= 0) return null
    val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    return try {
        decoder.decode(ByteBuffer.wrap(data, offset, length)).toString().trim().takeIf { it.isNotEmpty() }
    } catch (_: CharacterCodingException) {
        null
    }
}

private const val TYPE_CHPL = 0x6368706C
private const val MAX_UDTA_CHILD_BOXES = 256

private fun readBeInt32(data: ByteArray, offset: Int): Int =
    ((data[offset].toInt() and 0xFF) shl 24) or ((data[offset + 1].toInt() and 0xFF) shl 16) or
        ((data[offset + 2].toInt() and 0xFF) shl 8) or (data[offset + 3].toInt() and 0xFF)

private fun readBeUInt32(data: ByteArray, offset: Int): Long = readBeInt32(data, offset).toLong() and 0xFFFF_FFFFL

private fun readBeLong(data: ByteArray, offset: Int): Long =
    (readBeUInt32(data, offset) shl 32) or readBeUInt32(data, offset + 4)
