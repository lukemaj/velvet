package com.velvet.core.model

import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlin.math.ceil

/**
 * Pure JVM Kotlin implementation of `Stremio/stremio-watched-bitfield` (`watchedBitfield.js` + `bitfield8.js`).
 * Wire format: `{anchorVideoId}:{anchorLength}:{base64(zlib(bitfieldBytes))}`
 */
class StremioWatchedBitfield private constructor(
    private val videoIds: List<String>,
    private val bits: ByteArray,
) {
    fun getVideo(videoId: String): Boolean {
        val idx = videoIds.indexOf(videoId)
        if (idx < 0) return false
        return getBit(idx)
    }

    fun setVideo(videoId: String, watched: Boolean): Boolean {
        val idx = videoIds.indexOf(videoId)
        if (idx < 0) return false
        setBit(idx, watched)
        return true
    }

    fun getBit(index: Int): Boolean {
        if (index < 0 || index >= videoIds.size) return false
        val byteIdx = index ushr 3
        if (byteIdx >= bits.size) return false
        val mask = 1 shl (index and 7)
        return (bits[byteIdx].toInt() and mask) != 0
    }

    fun setBit(index: Int, value: Boolean) {
        if (index < 0 || index >= videoIds.size) return
        val byteIdx = index ushr 3
        val mask = 1 shl (index and 7)
        if (value) {
            bits[byteIdx] = (bits[byteIdx].toInt() or mask).toByte()
        } else {
            bits[byteIdx] = (bits[byteIdx].toInt() and mask.inv()).toByte()
        }
    }

    fun lastWatchedIndex(): Int {
        for (i in videoIds.size - 1 downTo 0) {
            if (getBit(i)) return i
        }
        return -1
    }

    fun serialize(): String? {
        if (videoIds.isEmpty()) return null
        val lastIdx = maxOf(0, lastWatchedIndex())
        val packed = zlibDeflate(bits)
        val encoded = Base64.getEncoder().encodeToString(packed)
        return "${videoIds[lastIdx]}:${lastIdx + 1}:$encoded"
    }

    companion object {
        fun constructEmpty(videoIds: List<String>): StremioWatchedBitfield {
            val nBytes = ceil(videoIds.size / 8.0).toInt()
            return StremioWatchedBitfield(videoIds, ByteArray(nBytes))
        }

        fun constructAndResize(
            serialized: String?,
            videoIds: List<String>,
        ): StremioWatchedBitfield {
            if (serialized.isNullOrBlank() || videoIds.isEmpty()) {
                return constructEmpty(videoIds)
            }
            val components = serialized.split(':')
            if (components.size < 3) return constructEmpty(videoIds)

            val serializedBuf = components.last()
            val anchorLength = components[components.size - 2].toIntOrNull() ?: return constructEmpty(videoIds)
            if (anchorLength <= 0) return constructEmpty(videoIds)
            val anchorVideoId = components.subList(0, components.size - 2).joinToString(":")
            val anchorVideoIdx = videoIds.indexOf(anchorVideoId)
            if (anchorVideoIdx < 0) return constructEmpty(videoIds)

            val inflated = runCatching {
                val compressed = Base64.getDecoder().decode(serializedBuf)
                zlibInflate(compressed)
            }.getOrNull() ?: return constructEmpty(videoIds)

            val prevBytesSize = maxOf(inflated.size, ceil(anchorLength / 8.0).toInt())
            val prevBytes = ByteArray(prevBytesSize)
            System.arraycopy(inflated, 0, prevBytes, 0, inflated.size)

            val offset = (anchorLength - 1) - anchorVideoIdx
            val targetBytesSize = ceil(videoIds.size / 8.0).toInt()
            if (offset == 0) {
                val resized = ByteArray(targetBytesSize)
                System.arraycopy(prevBytes, 0, resized, 0, minOf(prevBytes.size, resized.size))
                return StremioWatchedBitfield(videoIds, resized)
            }

            val result = constructEmpty(videoIds)
            for (i in videoIds.indices) {
                val idxInPrev = i + offset
                if (idxInPrev in 0 until anchorLength) {
                    val bIdx = idxInPrev ushr 3
                    val mask = 1 shl (idxInPrev and 7)
                    val wasSet = bIdx < prevBytes.size && (prevBytes[bIdx].toInt() and mask) != 0
                    if (wasSet) result.setBit(i, true)
                }
            }
            return result
        }

        private fun zlibDeflate(input: ByteArray): ByteArray {
            val deflater = Deflater()
            return try {
                deflater.setInput(input)
                deflater.finish()
                val out = ByteArrayOutputStream(maxOf(16, input.size))
                val buffer = ByteArray(256)
                while (!deflater.finished()) {
                    val count = deflater.deflate(buffer)
                    if (count <= 0 && deflater.needsInput()) break
                    out.write(buffer, 0, count)
                }
                out.toByteArray()
            } finally {
                deflater.end()
            }
        }

        private fun zlibInflate(compressed: ByteArray): ByteArray {
            val inflater = Inflater()
            return try {
                inflater.setInput(compressed)
                val out = ByteArrayOutputStream(maxOf(16, compressed.size * 2))
                val buffer = ByteArray(256)
                while (!inflater.finished()) {
                    val count = inflater.inflate(buffer)
                    if (count == 0) {
                        if (inflater.needsInput() || inflater.needsDictionary()) break
                    } else {
                        out.write(buffer, 0, count)
                    }
                }
                out.toByteArray()
            } finally {
                inflater.end()
            }
        }
    }
}
