package com.velvet.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.extractor.ChunkIndexProvider
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackAwareSeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class BulkMkvCuesParserTest {

    private class CountingDataSource(
        private val bytes: ByteArray,
        private val maxBytesPerCuesConnection: Long = Long.MAX_VALUE,
        private val cuesStartOffset: Long = Long.MAX_VALUE,
        private val maxReadChunkBytes: Int = Int.MAX_VALUE,
    ) : DataSource {
        private var inner: ByteArrayDataSource? = null
        private var pos = 0L
        private var openBytesRead = 0L
        private var openStartPos = 0L
        val openPositions = mutableListOf<Long>()
        var readCalls = 0
            private set

        override fun addTransferListener(transferListener: TransferListener) = Unit

        override fun open(dataSpec: DataSpec): Long {
            openPositions += dataSpec.position
            pos = dataSpec.position
            openStartPos = pos
            openBytesRead = 0L
            val ds = ByteArrayDataSource(bytes)
            inner = ds
            return ds.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            readCalls++
            if (openStartPos >= cuesStartOffset && openBytesRead >= maxBytesPerCuesConnection) {
                throw IOException("simulated mid-cues disconnect at $pos")
            }
            val remainingCap = if (openStartPos >= cuesStartOffset && maxBytesPerCuesConnection < Long.MAX_VALUE) {
                (maxBytesPerCuesConnection - openBytesRead).coerceAtLeast(1L).toInt()
            } else {
                Int.MAX_VALUE
            }
            val cappedLen = minOf(length, maxReadChunkBytes, remainingCap)
            val n = inner!!.read(buffer, offset, cappedLen)
            if (n > 0) {
                pos += n
                openBytesRead += n
            }
            return n
        }

        override fun getUri(): Uri? = inner?.uri
        override fun close() {
            inner?.close()
            inner = null
        }
    }

    private class NullTrackOutput : TrackOutput {
        var sampleCount = 0
        override fun format(format: Format) = Unit
        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            val buf = ByteArray(minOf(length, 4096))
            var rem = length
            while (rem > 0) {
                val n = input.read(buf, 0, minOf(rem, buf.size))
                if (n == C.RESULT_END_OF_INPUT) return C.RESULT_END_OF_INPUT
                rem -= n
            }
            return length
        }
        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) = data.skipBytes(length)
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            sampleCount++
        }
    }

    private data class RunResult(
        val seekMap: SeekMap,
        val openPositions: List<Long>,
        val readCalls: Int,
        val sampleCount: Int,
        val elapsedNs: Long,
        val cuesPhaseNs: Long,
    )

    private fun extractUntilFirstSample(
        file: ByteArray,
        extractor: Extractor,
        useReadAhead: Boolean = true,
        maxBytesPerCuesConnection: Long = Long.MAX_VALUE,
        cuesStartOffset: Long = Long.MAX_VALUE,
        maxReadChunkBytes: Int = Int.MAX_VALUE,
    ): RunResult {
        var capturedSeekMap: SeekMap? = null
        var cuesStartNs = -1L
        var cuesEndNs = -1L
        val tracks = mutableListOf<NullTrackOutput>()
        extractor.init(
            object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput = NullTrackOutput().also { tracks += it }
                override fun endTracks() = Unit
                override fun seekMap(seekMap: SeekMap) {
                    cuesEndNs = System.nanoTime()
                    capturedSeekMap = seekMap
                }
            },
        )
        val counting = CountingDataSource(file, maxBytesPerCuesConnection, cuesStartOffset, maxReadChunkBytes)
        val source: DataSource = if (useReadAhead) ReadAheadDataSource(counting) else counting
        val position = PositionHolder()
        var currentPos = 0L
        var input: DefaultExtractorInput? = null
        val t0 = System.nanoTime()
        try {
            var guard = 0
            while (guard++ < 5_000_000) {
                if (input == null) {
                    if (counting.openPositions.size == 1 && cuesStartNs < 0L) cuesStartNs = System.nanoTime()
                    val remaining = source.open(DataSpec(Uri.EMPTY, currentPos, C.LENGTH_UNSET.toLong()))
                    val length = if (remaining == C.LENGTH_UNSET.toLong()) C.LENGTH_UNSET.toLong() else currentPos + remaining
                    input = DefaultExtractorInput(source, currentPos, length)
                }
                val res = try {
                    extractor.read(input, position)
                } catch (e: IOException) {
                    if (e is androidx.media3.common.ParserException) throw e
                    currentPos = input.position
                    source.close()
                    input = null
                    continue
                }
                if (res == Extractor.RESULT_SEEK) {
                    currentPos = position.position
                    source.close()
                    input = null
                } else if (res == Extractor.RESULT_END_OF_INPUT) {
                    break
                } else if (capturedSeekMap != null && tracks.sumOf { it.sampleCount } > 0) {
                    break
                }
            }
        } finally {
            source.close()
        }
        val elapsedNs = System.nanoTime() - t0
        val cuesPhaseNs = if (cuesStartNs >= 0L && cuesEndNs >= cuesStartNs) cuesEndNs - cuesStartNs else elapsedNs
        return RunResult(
            seekMap = requireNotNull(capturedSeekMap) { "SeekMap was never emitted" },
            openPositions = counting.openPositions.toList(),
            readCalls = counting.readCalls,
            sampleCount = tracks.sumOf { it.sampleCount },
            elapsedNs = elapsedNs,
            cuesPhaseNs = cuesPhaseNs,
        )
    }

    private fun assertSeekMapsEqual(expected: SeekMap, actual: SeekMap, trackIds: List<Int> = listOf(1, 2)) {
        assertEquals("isSeekable", expected.isSeekable, actual.isSeekable)
        assertEquals("durationUs", expected.durationUs, actual.durationUs)

        val duration = expected.durationUs.coerceAtLeast(1_000_000L)
        val rng = Random(42)
        val probes = buildList {
            add(-1000L)
            add(0L)
            add(1L)
            add(duration / 2)
            add(duration - 1)
            add(duration)
            add(duration + 10_000_000L)
            repeat(200) { add(rng.nextLong(0L, duration + 5_000_000L)) }
        }
        for (t in probes) {
            assertEquals("getSeekPoints($t)", expected.getSeekPoints(t), actual.getSeekPoints(t))
        }
        if (expected is TrackAwareSeekMap) {
            assertTrue("actual must implement TrackAwareSeekMap", actual is TrackAwareSeekMap)
            actual as TrackAwareSeekMap
            for (trackId in trackIds) {
                assertEquals("isSeekable(track=$trackId)", expected.isSeekable(trackId), actual.isSeekable(trackId))
                if (expected.isSeekable(trackId)) {
                    var cursor = 0L
                    var visited = 0
                    while (true) {
                        val sp = expected.getSeekPoints(cursor, trackId)
                        val firstTime = sp.first.timeUs
                        for (t in longArrayOf(cursor - 1L, cursor, cursor + 1L, firstTime - 1L, firstTime, firstTime + 1L)) {
                            assertEquals(
                                "exhaustive getSeekPoints($t, track=$trackId)",
                                expected.getSeekPoints(t, trackId),
                                actual.getSeekPoints(t, trackId),
                            )
                        }
                        val next = expected.getSeekPoints(maxOf(cursor, firstTime) + 1L, trackId).second.timeUs
                        visited++
                        assertTrue("walk bound exceeded for track=$trackId", visited <= 200_000)
                        if (next <= maxOf(cursor, firstTime)) break
                        cursor = next
                    }
                    assertTrue("visited >= 1 cue on seekable track=$trackId", visited >= 1)
                }
                for (t in probes) {
                    assertEquals(
                        "getSeekPoints($t, track=$trackId)",
                        expected.getSeekPoints(t, trackId),
                        actual.getSeekPoints(t, trackId),
                    )
                }
            }
        }
        if (expected is ChunkIndexProvider) {
            assertTrue("actual must implement ChunkIndexProvider", actual is ChunkIndexProvider)
            val expIdx = expected.chunkIndex
            val actIdx = (actual as ChunkIndexProvider).chunkIndex
            if (expIdx == null) {
                assertEquals(null, actIdx)
            } else {
                assertNotNull(actIdx)
                assertArrayEquals("chunkIndex.sizes", expIdx.sizes, actIdx!!.sizes)
                assertArrayEquals("chunkIndex.offsets", expIdx.offsets, actIdx.offsets)
                assertArrayEquals("chunkIndex.durationsUs", expIdx.durationsUs, actIdx.durationsUs)
                assertArrayEquals("chunkIndex.timesUs", expIdx.timesUs, actIdx.timesUs)
            }
        }
    }

    // Compact EBML builders (compact VINT sizes matching real muxers like mkvmerge/ffmpeg).
    private fun writeId(out: ByteArrayOutputStream, id: Int) {
        when {
            id <= 0xFF -> out.write(id)
            id <= 0xFFFF -> {
                out.write((id ushr 8) and 0xFF)
                out.write(id and 0xFF)
            }
            id <= 0xFFFFFF -> {
                out.write((id ushr 16) and 0xFF)
                out.write((id ushr 8) and 0xFF)
                out.write(id and 0xFF)
            }
            else -> {
                out.write((id ushr 24) and 0xFF)
                out.write((id ushr 16) and 0xFF)
                out.write((id ushr 8) and 0xFF)
                out.write(id and 0xFF)
            }
        }
    }

    private fun writeVintSize(out: ByteArrayOutputStream, size: Long) {
        when {
            size < 0x7FL -> out.write((size.toInt() or 0x80))
            size < 0x3FFFL -> {
                out.write(((size ushr 8).toInt() or 0x40))
                out.write((size and 0xFF).toInt())
            }
            size < 0x1FFFFFL -> {
                out.write(((size ushr 16).toInt() or 0x20))
                out.write(((size ushr 8) and 0xFF).toInt())
                out.write((size and 0xFF).toInt())
            }
            size < 0x0FFFFFFFL -> {
                out.write(((size ushr 24).toInt() or 0x10))
                out.write(((size ushr 16) and 0xFF).toInt())
                out.write(((size ushr 8) and 0xFF).toInt())
                out.write((size and 0xFF).toInt())
            }
            else -> {
                out.write(0x01)
                for (shift in 48 downTo 0 step 8) out.write(((size ushr shift) and 0xFF).toInt())
            }
        }
    }

    private fun ebmlBytes(id: Int, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(payload.size + 12)
        writeId(out, id)
        writeVintSize(out, payload.size.toLong())
        out.write(payload)
        return out.toByteArray()
    }

    private fun ebmlMaster(id: Int, vararg children: ByteArray): ByteArray {
        val total = children.sumOf { it.size }
        val out = ByteArrayOutputStream(total + 12)
        writeId(out, id)
        writeVintSize(out, total.toLong())
        for (c in children) out.write(c)
        return out.toByteArray()
    }

    private fun ebmlUint(id: Int, value: Long): ByteArray {
        var len = 1
        var v = value ushr 8
        while (v != 0L) {
            len++
            v = v ushr 8
        }
        val payload = ByteArray(len)
        for (i in 0 until len) payload[i] = ((value ushr (8 * (len - 1 - i))) and 0xFF).toByte()
        return ebmlBytes(id, payload)
    }

    private fun ebmlStr(id: Int, value: String) = ebmlBytes(id, value.toByteArray(Charsets.UTF_8))

    private fun ebmlFloat64(id: Int, value: Double) =
        ebmlBytes(id, ByteBuffer.allocate(8).putDouble(value).array())

    private fun ebmlFloat32(id: Int, value: Float) =
        ebmlBytes(id, ByteBuffer.allocate(4).putFloat(value).array())

    private fun buildSyntheticMkv(
        timecodeScaleNs: Long = 1_000_000L,
        durationUnits: Double = 7_200_000.0,
        cuesPayload: ByteArray,
        cuesBeforeClusters: Boolean = false,
        extraTracks: Boolean = true,
    ): ByteArray {
        val ebmlHeader = ebmlMaster(
            0x1A45DFA3,
            ebmlUint(0x4286, 1),
            ebmlUint(0x42F7, 1),
            ebmlUint(0x42F2, 4),
            ebmlUint(0x42F3, 8),
            ebmlStr(0x4282, "matroska"),
            ebmlUint(0x4287, 4),
            ebmlUint(0x4285, 2),
        )
        val info = ebmlMaster(
            0x1549A966,
            ebmlUint(0x2AD7B1, timecodeScaleNs),
            ebmlFloat64(0x4489, durationUnits),
        )
        val videoTrack = ebmlMaster(
            0xAE,
            ebmlUint(0xD7, 1),
            ebmlUint(0x73C5, 1),
            ebmlUint(0x83, 1), // video
            ebmlStr(0x86, "V_VP8"),
            ebmlMaster(0xE0, ebmlUint(0xB0, 1920), ebmlUint(0xBA, 1080)),
        )
        val audioTrack = ebmlMaster(
            0xAE,
            ebmlUint(0xD7, 2),
            ebmlUint(0x73C5, 2),
            ebmlUint(0x83, 2), // audio
            ebmlStr(0x86, "A_AC3"),
            ebmlMaster(0xE1, ebmlFloat32(0xB5, 48_000f), ebmlUint(0x9F, 2)),
        )
        val tracks = if (extraTracks) {
            ebmlMaster(0x1654AE6B, videoTrack, audioTrack)
        } else {
            ebmlMaster(0x1654AE6B, videoTrack)
        }
        val blockTrackByte = if (extraTracks) 0x82.toByte() else 0x81.toByte()
        val cluster = ebmlMaster(
            0x1F43B675,
            ebmlUint(0xE7, 0),
            ebmlBytes(0xA3, byteArrayOf(blockTrackByte, 0, 0, 0x80.toByte(), 0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0, 0)),
        )
        val cues = ebmlBytes(0x1C53BB6B, cuesPayload)

        val segmentBody = if (cuesBeforeClusters) {
            info + tracks + cues + cluster
        } else {
            // Fixed-width 8-byte SeekPosition so SeekHead size is constant regardless of offset.
            fun makeSeekHead(cuesOffsetInSegment: Long): ByteArray {
                val posBytes = ByteBuffer.allocate(8).putLong(cuesOffsetInSegment).array()
                val seek = ebmlMaster(
                    0x4DBB,
                    ebmlBytes(0x53AB, byteArrayOf(0x1C, 0x53, 0xBB.toByte(), 0x6B)),
                    ebmlBytes(0x53AC, posBytes),
                )
                return ebmlMaster(0x114D9B74, seek)
            }
            val placeholderSeekHead = makeSeekHead(0L)
            val cuesOffset = (placeholderSeekHead.size + info.size + tracks.size + cluster.size).toLong()
            makeSeekHead(cuesOffset) + info + tracks + cluster + cues
        }
        val segment = ebmlBytes(0x18538067, segmentBody)
        return ebmlHeader + segment
    }

    private fun buildRealisticCuesPayload(cueCount: Int, includeAudioTrack: Boolean = true): ByteArray {
        val out = ByteArrayOutputStream(cueCount * 24)
        val pt = ByteArrayOutputStream(64)
        val tp = ByteArrayOutputStream(32)
        for (i in 0 until cueCount) {
            pt.reset()
            val time = i.toLong() * 200L // every 200 ms -> 35,000 cues = 7,000 s (~2h movie)
            val clusterPos = 100_000L + i.toLong() * 150_000L
            pt.write(ebmlUint(0xB3, time))

            tp.reset()
            tp.write(ebmlUint(0xF7, 1))
            tp.write(ebmlUint(0xF1, clusterPos))
            if (i % 3 == 0) tp.write(ebmlUint(0xF0, (i % 1024).toLong()))
            if (i % 7 == 0) tp.write(ebmlUint(0xB2, 40L)) // CueDuration (unknown to Media3, must skip)
            pt.write(ebmlBytes(0xB7, tp.toByteArray()))

            if (includeAudioTrack && i % 5 == 0) {
                tp.reset()
                tp.write(ebmlUint(0xF7, 2))
                tp.write(ebmlUint(0xF1, clusterPos + 512L))
                pt.write(ebmlBytes(0xB7, tp.toByteArray()))
            }
            out.write(ebmlBytes(0xBB, pt.toByteArray()))
        }
        return out.toByteArray()
    }

    private fun newVelvetMatroskaExtractor(maxBulkCuesBytes: Int = TrackFlagsMatroskaExtractor.DEFAULT_MAX_BULK_CUES_BYTES): Extractor {
        val withFlags = TrackFlagsMatroskaExtractor(maxBulkCuesBytes = maxBulkCuesBytes)
        return MatroskaJocAndFormatGuardExtractor(
            withFlags,
            roleFlagsFor = { withFlags.roleFlags(it) },
            languageFor = { withFlags.bcp47Language(it) },
        )
    }

    @Test
    fun differentialParityMatchesStockMedia3AcrossMultiTrackNonDefaultScaleAndEdgeCases() {
        val cuesOut = ByteArrayOutputStream()
        // Include Void element inside Cues, unsorted CuePoints, multiple CueTrackPositions,
        // CueRelativePosition, duplicate CueClusterPosition (first wins), CueTrackPositions before
        // CueTime (ignored by Media3), unknown elements, and trailing CuePoints past duration.
        cuesOut.write(ebmlBytes(0xEC, byteArrayOf(0, 0, 0, 0))) // Void
        // Out-of-order point at time 4000
        cuesOut.write(
            ebmlMaster(
                0xBB,
                ebmlUint(0xB3, 4000),
                ebmlMaster(0xB7, ebmlUint(0xF7, 1), ebmlUint(0xF1, 400_000), ebmlUint(0xF1, 999_999), ebmlUint(0xF0, 128)),
                ebmlMaster(0xB7, ebmlUint(0xF7, 2), ebmlUint(0xF1, 400_256), ebmlUint(0xB2, 32)),
            ),
        )
        // CueTrackPositions BEFORE CueTime (must be ignored), then one AFTER CueTime (must be kept).
        cuesOut.write(
            ebmlMaster(
                0xBB,
                ebmlMaster(0xB7, ebmlUint(0xF7, 1), ebmlUint(0xF1, 111_111)),
                ebmlUint(0xB3, 1000),
                ebmlMaster(0xB7, ebmlUint(0xF7, 1), ebmlUint(0xF1, 100_000), ebmlUint(0xF0, 64), ebmlUint(0xF0, 999)),
            ),
        )
        // Point at 0
        cuesOut.write(
            ebmlMaster(
                0xBB,
                ebmlUint(0xB3, 0),
                ebmlMaster(0xB7, ebmlUint(0xF7, 1), ebmlUint(0xF1, 50_000)),
                ebmlMaster(0xB7, ebmlUint(0xF7, 2), ebmlUint(0xF1, 50_100)),
            ),
        )
        // Trailing point PAST duration (duration = 10_000 units * 500_000 ns = 5_000_000 us)
        cuesOut.write(
            ebmlMaster(
                0xBB,
                ebmlUint(0xB3, 15_000),
                ebmlMaster(0xB7, ebmlUint(0xF7, 1), ebmlUint(0xF1, 800_000)),
            ),
        )

        val cuesBytes = cuesOut.toByteArray()
        for (cuesBeforeClusters in listOf(false, true)) {
            for (scale in listOf(1_000_000L, 500_000L, 333_333L)) {
                val mkv = buildSyntheticMkv(
                    timecodeScaleNs = scale,
                    durationUnits = 10_000.0,
                    cuesPayload = cuesBytes,
                    cuesBeforeClusters = cuesBeforeClusters,
                )
                val stock = extractUntilFirstSample(mkv, MatroskaExtractor(DefaultSubtitleParserFactory(), 0))
                val velvet = extractUntilFirstSample(mkv, newVelvetMatroskaExtractor())

                assertSeekMapsEqual(stock.seekMap, velvet.seekMap, listOf(1, 2, 99))
                assertEquals("openPositions (inline=$cuesBeforeClusters, scale=$scale)", stock.openPositions, velvet.openPositions)
                assertTrue("samples emitted", velvet.sampleCount > 0)
            }
        }
    }

    @Test
    fun differentialParityMatchesStockMedia3OnAllBundledMkvFixtures() {
        val fixtures = listOf(
            "/media/av-16x16-120s.mkv",
            "/media/black-16x16-120s.mkv",
            "/media/chapters-16x16-20s.mkv",
            "/media/flags-subs-16x16-15s.mkv",
            "/media/atmos-flags-16x16-2s.mkv",
            "/media/late-eac3-64x64-12s.mkv",
        )
        for (path in fixtures) {
            val bytes = requireNotNull(javaClass.getResourceAsStream(path)) { "missing $path" }.readBytes()
            val stock = extractUntilFirstSample(bytes, MatroskaExtractor(DefaultSubtitleParserFactory(), 0))
            val velvet = extractUntilFirstSample(bytes, newVelvetMatroskaExtractor())
            assertSeekMapsEqual(stock.seekMap, velvet.seekMap, listOf(1, 2, 3))
            assertEquals("openPositions for $path", stock.openPositions, velvet.openPositions)
        }
    }

    @Test
    fun exceedsSizeCapFallsBackCleanlyToStockMedia3WithZeroExtraOpens() {
        val cuesPayload = buildRealisticCuesPayload(cueCount = 200, includeAudioTrack = true)
        assertTrue("cues payload > 512 B", cuesPayload.size > 512)
        val mkv = buildSyntheticMkv(cuesPayload = cuesPayload)

        val stock = extractUntilFirstSample(mkv, MatroskaExtractor(DefaultSubtitleParserFactory(), 0))
        val fallback = extractUntilFirstSample(mkv, newVelvetMatroskaExtractor(maxBulkCuesBytes = 512))

        assertSeekMapsEqual(stock.seekMap, fallback.seekMap)
        assertEquals("zero extra opens on fallback", stock.openPositions, fallback.openPositions)
        assertTrue("samples emitted after fallback", fallback.sampleCount > 0)
    }

    @Test
    fun malformedCuesFallsBackToUnseekableWithoutCrashingOrExtraOpens() {
        // Invalid varint 0x00 inside Cues payload.
        val malformed = byteArrayOf(0xBB.toByte(), 0x84.toByte(), 0x00, 0x01, 0x02, 0x03)
        val mkv = buildSyntheticMkv(cuesPayload = malformed)
        val velvet = extractUntilFirstSample(mkv, newVelvetMatroskaExtractor())

        assertFalse("malformed Cues yields Unseekable", velvet.seekMap.isSeekable)
        assertTrue("still seeks back to cluster and reads samples", velvet.sampleCount > 0)
        // Header open + Cues open + Cluster open = 3 opens (zero extra opens).
        assertEquals("openPositions=${velvet.openPositions}", 3, velvet.openPositions.size)
    }

    @Test
    fun midCuesIoExceptionRetriesCleanlyWithParity() {
        val cuesPayload = buildRealisticCuesPayload(cueCount = 10_000, includeAudioTrack = true)
        val mkv = buildSyntheticMkv(cuesPayload = cuesPayload, extraTracks = true)
        val stock = extractUntilFirstSample(mkv, MatroskaExtractor(DefaultSubtitleParserFactory(), 0))
        val cuesStart = stock.openPositions[1]

        // Drop every Cues connection after 64 KB (forcing 3+ consecutive disconnects across ~218 KB).
        val velvet = extractUntilFirstSample(
            file = mkv,
            extractor = newVelvetMatroskaExtractor(),
            useReadAhead = true,
            maxBytesPerCuesConnection = 64 * 1024L,
            cuesStartOffset = cuesStart,
            maxReadChunkBytes = 16 * 1024,
        )
        val cuesOpens = velvet.openPositions.filter { it >= cuesStart }
        assertTrue("expected >= 4 Cues opens across repeated disconnects, got $cuesOpens", cuesOpens.size >= 4)
        for (i in 1 until cuesOpens.size) {
            assertTrue("each retry must advance past previous open offset (got $cuesOpens)", cuesOpens[i] > cuesOpens[i - 1])
        }
        assertSeekMapsEqual(stock.seekMap, velvet.seekMap, listOf(1, 2))
        assertTrue("samples emitted after repeated mid-Cues IOException retries", velvet.sampleCount > 0)
    }

    @Test
    fun benchmarkRealisticA3AndP5ShapedCuesIsDramaticallyFasterWithBulkRead() {
        // A3-shaped (~438 KB, multi-track) and P5-shaped (~743 KB) matching PR #14 TV measurements.
        val cases = listOf(
            Triple("A3-shaped", buildRealisticCuesPayload(cueCount = 20_000, includeAudioTrack = true), true),
            Triple("P5-shaped", buildRealisticCuesPayload(cueCount = 37_500, includeAudioTrack = false), false),
        )
        for ((label, cuesPayload, multiTrack) in cases) {
            val mkv = buildSyntheticMkv(cuesPayload = cuesPayload, extraTracks = multiTrack)
            val trackIds = if (multiTrack) listOf(1, 2) else listOf(1)

            // Verify parity first AND verify bulk read count without read-ahead masking it.
            val stockRaw = extractUntilFirstSample(mkv, MatroskaExtractor(DefaultSubtitleParserFactory(), 0), useReadAhead = false)
            val velvetRaw = extractUntilFirstSample(mkv, newVelvetMatroskaExtractor(), useReadAhead = false)
            assertSeekMapsEqual(stockRaw.seekMap, velvetRaw.seekMap, trackIds)
            assertEquals("zero extra DataSource opens ($label)", stockRaw.openPositions, velvetRaw.openPositions)

            // Warmup (enough iterations for JVM C2 JIT on both extractors).
            repeat(12) {
                extractUntilFirstSample(mkv, MatroskaExtractor(DefaultSubtitleParserFactory(), 0), useReadAhead = true)
                extractUntilFirstSample(mkv, newVelvetMatroskaExtractor(), useReadAhead = true)
            }

            val iterations = 15
            val stockCuesNs = LongArray(iterations)
            val velvetCuesNs = LongArray(iterations)
            for (i in 0 until iterations) {
                if (i % 2 == 0) {
                    stockCuesNs[i] = extractUntilFirstSample(mkv, MatroskaExtractor(DefaultSubtitleParserFactory(), 0), useReadAhead = true).cuesPhaseNs
                    velvetCuesNs[i] = extractUntilFirstSample(mkv, newVelvetMatroskaExtractor(), useReadAhead = true).cuesPhaseNs
                } else {
                    velvetCuesNs[i] = extractUntilFirstSample(mkv, newVelvetMatroskaExtractor(), useReadAhead = true).cuesPhaseNs
                    stockCuesNs[i] = extractUntilFirstSample(mkv, MatroskaExtractor(DefaultSubtitleParserFactory(), 0), useReadAhead = true).cuesPhaseNs
                }
            }
            val stockMedianMs = stockCuesNs.sorted()[iterations / 2] / 1_000_000.0
            val velvetMedianMs = velvetCuesNs.sorted()[iterations / 2] / 1_000_000.0
            val speedup = stockMedianMs / velvetMedianMs.coerceAtLeast(0.001)
            println(
                "BULK_CUES_BENCH fixture=$label cuesBytes=${cuesPayload.size} stockMedianMs=${"%.2f".format(stockMedianMs)} " +
                    "velvetMedianMs=${"%.2f".format(velvetMedianMs)} speedup=${"%.2f".format(speedup)}x " +
                    "rawReadsStock=${stockRaw.readCalls} rawReadsVelvet=${velvetRaw.readCalls}",
            )

            assertTrue(
                "expected bulk Cues read to collapse raw reads (< 250) on $label, got velvet=${velvetRaw.readCalls} vs stock=${stockRaw.readCalls}",
                velvetRaw.readCalls < 250,
            )
            assertTrue(
                "expected bulk Cues read to reduce raw reads by >= 100x on $label, got velvet=${velvetRaw.readCalls} vs stock=${stockRaw.readCalls}",
                stockRaw.readCalls >= velvetRaw.readCalls * 100,
            )
            // Wall-clock speedup is logged via BULK_CUES_BENCH above for review rather than asserted in
            // testDebugUnitTest, because machine load and GC/scheduling jitter can drop sub-ms ratios.
        }
    }
}
