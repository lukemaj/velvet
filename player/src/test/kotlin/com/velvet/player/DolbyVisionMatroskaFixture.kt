package com.velvet.player

// Header-only codec fixtures. The sample is a placeholder for exercising track preparation.
internal fun dolbyVisionMatroska(
    codecId: String = "V_AV1",
    dvProfile: Int? = 8,
    mappingType: String = "dvvC",
): ByteArray {
    val codecPrivate = when (codecId) {
        "V_AV1" -> byteArrayOf(0x81.toByte(), 0, 0x40, 0)
        "V_MPEGH/ISO/HEVC" -> ByteArray(23).apply { this[0] = 1 }
        else -> error("Unsupported fixture codec: $codecId")
    }
    val mapping = if (dvProfile == null) {
        ByteArray(0)
    } else {
        element(
            0x41E4, // BlockAdditionMapping
            element(0x41E7, mappingType.toByteArray(Charsets.US_ASCII)),
            element(0x41ED, byteArrayOf(1, 0, (dvProfile shl 1).toByte(), 0x35, 0x10)),
        )
    }
    return element(0x1A45DFA3, element(0x4282, "matroska".toByteArray(Charsets.US_ASCII))) +
        element(
            0x18538067, // Segment
            element(
                0x1549A966, // Info
                element(0x2AD7B1, byteArrayOf(0x0F, 0x42, 0x40)), // 1 ms timestamp scale
            ),
            element(
                0x1654AE6B, // Tracks
                element(
                    0xAE, // TrackEntry
                    element(0xD7, byteArrayOf(1)),
                    element(0x83, byteArrayOf(1)),
                    mapping, // Deliberately precedes CodecID.
                    element(0x86, codecId.toByteArray(Charsets.US_ASCII)),
                    element(0x63A2, codecPrivate),
                    element(
                        0xE0, // Video
                        element(0xB0, byteArrayOf(16)),
                        element(0xBA, byteArrayOf(16)),
                        element(
                            0x55B0, // Colour
                            element(0x55B9, byteArrayOf(1)), // Limited range
                            element(0x55BA, byteArrayOf(16)), // PQ
                            element(0x55BB, byteArrayOf(9)), // BT.2020
                        ),
                    ),
                ),
            ),
            element(
                0x1F43B675, // Cluster
                element(0xE7, byteArrayOf(0)),
                element(0xA3, byteArrayOf(0x81.toByte(), 0, 0, 0x80.toByte(), 0)),
            ),
        )
}

private fun element(id: Int, vararg children: ByteArray): ByteArray {
    val idBytes = (3 downTo 0).map { (id ushr (8 * it)).toByte() }
        .dropWhile { it == 0.toByte() }.toByteArray()
    val payloadSize = children.sumOf { it.size }
    require(payloadSize < 127)
    return idBytes + byteArrayOf((0x80 or payloadSize).toByte()) + children.reduce(ByteArray::plus)
}
