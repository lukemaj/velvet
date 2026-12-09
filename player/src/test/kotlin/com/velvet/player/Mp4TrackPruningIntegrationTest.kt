package com.velvet.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.Log
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.text.SubtitleParser
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import kotlin.concurrent.thread
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Reads an A1-like MP4 (video, two audio tracks, four tx3g subtitle tracks, moov at the end,
 * secondary tracks written late as muxers do for long subtitle gaps) through the real Media3
 * `Mp4Extractor` over HTTP range requests, and counts the opens a local server logs.
 * Spec #1 Pass A1 GET gate: 0 steady-state opens and <= 1 open per seek.
 */
@OptIn(UnstableApi::class)
class Mp4TrackPruningIntegrationTest {
    private lateinit var server: RangeServer
    private val file = SyntheticMp4.file

    @Before
    fun setUp() {
        Log.setLogLevel(Log.LOG_LEVEL_OFF)
        server = RangeServer(file.bytes).also { it.start() }
    }

    @After
    fun tearDown() {
        server.stop()
    }

    @Test
    fun withoutPruningUnselectedTracksForceSteadyStateReopens() {
        val run = Playback(server, file, pruning = null)
        run.startUp()
        val before = server.opens()
        run.playUntil(videoUs = 38_000_000L)
        assertTrue("expected steady re-opens without pruning", server.opens() - before > 0)
    }

    @Test
    fun withPruningSteadyPlaybackOpensNothingAndOnlyKeptTracksExist() {
        val run = Playback(server, file, pruning = Mp4TrackKeepPolicy(subtitlesEnabled = false))
        run.startUp()
        val before = server.opens()
        run.playUntil(videoUs = 38_000_000L)
        assertEquals("steady-state opens", 0, server.opens() - before)
        assertEquals(setOf("video/avc", "audio/ac3"), run.output.mimeTypes())
        assertEquals(1, run.output.trackCount("audio/ac3"))
    }

    @Test
    fun withPruningASeekCostsAtMostOneOpen() {
        val run = Playback(server, file, pruning = Mp4TrackKeepPolicy(subtitlesEnabled = false))
        run.startUp()
        run.playUntil(videoUs = 5_000_000L)
        for (targetUs in listOf(30_000_000L, 12_000_000L, 24_000_000L)) {
            val before = server.opens()
            run.seekTo(targetUs)
            run.playUntil(videoUs = targetUs + 4_000_000L)
            assertTrue("opens for seek to $targetUs: ${server.opens() - before}", server.opens() - before <= 1)
        }
    }

    @Test
    fun subtitlesOnKeepOnlyThePreferredLanguageTrack() {
        val run = Playback(server, file, pruning = Mp4TrackKeepPolicy(subtitlesEnabled = true, preferredSubtitleLanguage = "pl"))
        run.startUp()
        run.playUntil(videoUs = 10_000_000L)
        assertEquals(1, run.output.trackCount("application/x-quicktime-tx3g"))
        // Media3 normalizes the track's ISO 639-2 "pol" to "pl".
        assertEquals(listOf("pl"), run.output.languages("application/x-quicktime-tx3g"))
    }

    /** Drives an extractor the way ProgressiveMediaPeriod does: every RESULT_SEEK is a new HTTP open. */
    private class Playback(private val server: RangeServer, private val file: SyntheticMp4.File, pruning: Mp4TrackKeepPolicy?) {
        val output = RecordingOutput()
        private val client = OkHttpClient()
        private val extractor: Extractor = Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED, Mp4Extractor.FLAG_EMIT_RAW_SUBTITLE_DATA)
            .let { mp4 -> if (pruning == null) mp4 else Mp4TrackPruningExtractor(mp4, { pruning }) }
        private val holder = PositionHolder()
        private var response: Response? = null
        private var input = open(0L)

        init {
            extractor.init(output)
        }

        private fun open(position: Long): DefaultExtractorInput {
            response?.close()
            val r = client.newCall(Request.Builder().url(server.url).header("Range", "bytes=$position-").build()).execute()
            response = r
            val source = r.body!!.source()
            val reader = DataReader { buffer, offset, length ->
                val n = source.read(buffer, offset, length)
                if (n == -1) C.RESULT_END_OF_INPUT else n
            }
            return DefaultExtractorInput(reader, position, file.bytes.size.toLong())
        }

        fun startUp() = playUntil(videoUs = 0L)

        fun playUntil(videoUs: Long) {
            var guard = 0
            while (output.latestVideoUs() < videoUs && guard++ < 2_000_000) {
                when (extractor.read(input, holder)) {
                    Extractor.RESULT_SEEK -> input = open(holder.position)
                    Extractor.RESULT_END_OF_INPUT -> return
                }
            }
        }

        fun seekTo(timeUs: Long) {
            val point = output.seekMap!!.getSeekPoints(timeUs).first
            extractor.seek(point.position, point.timeUs)
            output.resetVideoTime(point.timeUs)
            input = open(point.position)
        }
    }

    private class RecordingOutput : ExtractorOutput {
        private val tracks = mutableListOf<Track>()
        var seekMap: SeekMap? = null

        override fun track(id: Int, type: Int): TrackOutput = Track(type).also { tracks += it }
        override fun endTracks() = Unit
        override fun seekMap(seekMap: SeekMap) {
            this.seekMap = seekMap
        }

        fun mimeTypes() = tracks.mapNotNull { it.format?.sampleMimeType }.toSet()
        fun trackCount(mime: String) = tracks.count { it.format?.sampleMimeType == mime }
        fun languages(mime: String) = tracks.filter { it.format?.sampleMimeType == mime }.map { it.format?.language }
        fun latestVideoUs() = tracks.firstOrNull { it.type == C.TRACK_TYPE_VIDEO }?.latestUs ?: Long.MIN_VALUE
        fun resetVideoTime(us: Long) {
            tracks.firstOrNull { it.type == C.TRACK_TYPE_VIDEO }?.latestUs = us - 1
        }

        class Track(val type: Int) : TrackOutput {
            var format: Format? = null
            var latestUs: Long = Long.MIN_VALUE
            private val scratch = ByteArray(64 * 1024)

            override fun format(format: Format) {
                this.format = format
            }

            override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
                val n = input.read(scratch, 0, minOf(length, scratch.size))
                return if (n == C.RESULT_END_OF_INPUT) C.RESULT_END_OF_INPUT else n
            }

            override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
                data.skipBytes(length)
            }

            override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
                latestUs = timeUs
            }
        }
    }

    /** Minimal HTTP/1.1 server that answers `Range: bytes=N-` and logs every request it opens. */
    private class RangeServer(private val data: ByteArray) {
        private val socket = ServerSocket(0)
        private val log = Collections.synchronizedList(mutableListOf<Long>())
        val url get() = "http://127.0.0.1:${socket.localPort}/a1-like.mp4"

        fun opens(): Int = log.size

        fun start() {
            thread(isDaemon = true) {
                while (!socket.isClosed) {
                    val client = runCatching { socket.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) { serve(client) }
                }
            }
        }

        fun stop() = socket.close()

        private fun serve(client: Socket) = client.use { s ->
            val reader = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            val headers = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList()
            val start = headers.firstOrNull { it.startsWith("Range:", ignoreCase = true) }
                ?.substringAfter("bytes=")?.substringBefore("-")?.toLong() ?: 0L
            log += start
            val out = s.getOutputStream()
            val length = data.size - start
            out.write(
                ("HTTP/1.1 206 Partial Content\r\nContent-Length: $length\r\n" +
                    "Content-Range: bytes $start-${data.size - 1}/${data.size}\r\nConnection: close\r\n\r\n").toByteArray(),
            )
            runCatching {
                var pos = start.toInt()
                while (pos < data.size) {
                    val n = minOf(64 * 1024, data.size - pos)
                    out.write(data, pos, n)
                    pos += n
                }
                out.flush()
            }
        }
    }
}

/**
 * Builds an A1-like MP4 in memory: one sample per chunk, `moov` after `mdat`.
 * Main data (video + primary audio) is written per second. Secondary tracks are written late:
 * subtitle samples when their (long) duration ends, secondary audio 12 s after its time, so the
 * extractor must jump far forward and back to read them, as with the reference fixture.
 */
private object SyntheticMp4 {
    class File(val bytes: ByteArray)

    private const val DURATION_S = 40
    private const val VIDEO_FPS = 25
    private const val VIDEO_SAMPLE_BYTES = 40_000 // 1 MB/s, so Mp4Extractor's 10 MB read-ahead is ~10 s
    private const val AUDIO_FRAME_MS = 32
    private const val AUDIO_SAMPLE_BYTES = 768
    private val AVCC = hex("0142c00affe100166742c00ad91ec044000003000400000300c83c48992001000568cb83cb20")

    private class Sample(val timeMs: Long, val durationMs: Long, val data: ByteArray, val writeAtMs: Long) {
        var offset = 0L
    }

    private class TrackSpec(
        val handler: String,
        val entry: ByteArray,
        val language: String,
        val enabled: Boolean,
        val samples: List<Sample>,
    )

    val file: File by lazy { build() }

    private fun build(): File {
        val video = (0 until DURATION_S * VIDEO_FPS).map { i ->
            val t = i * 1000L / VIDEO_FPS
            Sample(t, 1000L / VIDEO_FPS, nal(VIDEO_SAMPLE_BYTES), t)
        }
        val audio = { lateMs: Long ->
            (0 until DURATION_S * 1000 / AUDIO_FRAME_MS).map { i ->
                val t = i.toLong() * AUDIO_FRAME_MS
                Sample(t, AUDIO_FRAME_MS.toLong(), sharedAudio, t + lateMs)
            }
        }
        val subtitle = { phaseMs: Long ->
            // Alternating 2 s cue / 16 s empty gap; each sample is written when it ends.
            val samples = mutableListOf<Sample>()
            var t = 0L
            var cue = phaseMs == 0L
            if (phaseMs > 0) {
                samples += Sample(0, phaseMs, byteArrayOf(0, 0), phaseMs)
                t = phaseMs
                cue = true
            }
            while (t < DURATION_S * 1000L) {
                val d = minOf(if (cue) 2_000L else 16_000L, DURATION_S * 1000L - t)
                samples += Sample(t, d, if (cue) byteArrayOf(0, 2, 'h'.code.toByte(), 'i'.code.toByte()) else byteArrayOf(0, 0), t + d)
                t += d
                cue = !cue
            }
            samples
        }
        val tracks = listOf(
            TrackSpec("vide", avc1(), "und", true, video),
            TrackSpec("soun", ac3(), "eng", true, audio(0)),
            TrackSpec("soun", ac3(), "eng", false, audio(12_000)),
            TrackSpec("sbtl", tx3g(), "eng", true, subtitle(1_000)),
            TrackSpec("sbtl", tx3g(), "pol", false, subtitle(3_000)),
            TrackSpec("sbtl", tx3g(), "ger", false, subtitle(5_000)),
            TrackSpec("sbtl", tx3g(), "fre", false, subtitle(7_000)),
        )

        // mdat payload: every sample in write-time order (main data first within a write time).
        val ordered = tracks.flatMapIndexed { ti, tr -> tr.samples.map { ti to it } }
            .sortedWith(compareBy({ it.second.writeAtMs }, { it.first }))
        val ftyp = box("ftyp", "isom".ascii() + int(512) + "isomavc1".ascii())
        val mdatPayloadSize = ordered.sumOf { it.second.data.size }
        var offset = (ftyp.size + 8).toLong()
        for ((_, s) in ordered) {
            s.offset = offset
            offset += s.data.size
        }
        val moov = box("moov", mvhd() + tracks.mapIndexed { i, t -> trak(i + 1, t) }.fold(ByteArray(0)) { a, b -> a + b })
        val out = ByteArrayOutputStream(ftyp.size + 8 + mdatPayloadSize + moov.size)
        out.write(ftyp)
        out.write(int(8 + mdatPayloadSize))
        out.write("mdat".ascii())
        for ((_, s) in ordered) out.write(s.data)
        out.write(moov)
        return File(out.toByteArray())
    }

    private fun trak(id: Int, t: TrackSpec): ByteArray {
        val durationMs = t.samples.sumOf { it.durationMs }
        val isVideo = t.handler == "vide"
        val tkhd = box("tkhd", int(if (t.enabled) 3 else 2) + int(0) + int(0) + int(id) + int(0) + int(durationMs.toInt()) +
            ByteArray(8) + short(0) + short(0) + short(if (t.handler == "soun") 0x0100 else 0) + short(0) +
            int(0x00010000) + int(0) + int(0) + int(0) + int(0x00010000) + int(0) + int(0) + int(0) + int(0x40000000) +
            int(if (isVideo) 16 shl 16 else 0) + int(if (isVideo) 16 shl 16 else 0))
        val mdhd = box("mdhd", int(0) + int(0) + int(0) + int(1000) + int(durationMs.toInt()) + short(lang(t.language)) + short(0))
        val hdlr = box("hdlr", int(0) + int(0) + t.handler.ascii() + ByteArray(12) + "h\u0000".ascii())
        val mediaHeader = when (t.handler) {
            "vide" -> box("vmhd", int(1) + ByteArray(8))
            "soun" -> box("smhd", int(0) + ByteArray(4))
            else -> box("nmhd", int(0))
        }
        val dinf = box("dinf", box("dref", int(0) + int(1) + box("url ", int(1))))
        val stsd = box("stsd", int(0) + int(1) + t.entry)
        val stts = box("stts", int(0) + int(t.samples.size) + t.samples.fold(ByteArray(0)) { a, s -> a + int(1) + int(s.durationMs.toInt()) })
        val stsc = box("stsc", int(0) + int(1) + int(1) + int(1) + int(1))
        val stsz = box("stsz", int(0) + int(0) + int(t.samples.size) + t.samples.fold(ByteArray(0)) { a, s -> a + int(s.data.size) })
        val stco = box("stco", int(0) + int(t.samples.size) + t.samples.fold(ByteArray(0)) { a, s -> a + int(s.offset.toInt()) })
        val stbl = box("stbl", stsd + stts + stsc + stsz + stco)
        return box("trak", tkhd + box("mdia", mdhd + hdlr + box("minf", mediaHeader + dinf + stbl)))
    }

    private fun mvhd() = box("mvhd", int(0) + int(0) + int(0) + int(1000) + int(DURATION_S * 1000) + int(0x00010000) + short(0x0100) +
        ByteArray(10) + int(0x00010000) + int(0) + int(0) + int(0) + int(0x00010000) + int(0) + int(0) + int(0) + int(0x40000000) +
        ByteArray(24) + int(100))

    private fun avc1() = box("avc1", ByteArray(6) + short(1) + ByteArray(16) + short(16) + short(16) + int(0x00480000) + int(0x00480000) +
        int(0) + short(1) + ByteArray(32) + short(0x18) + short(-1) + box("avcC", AVCC))

    // dac3: fscod 0 (48 kHz), bsid 8, bsmod 0, acmod 2, lfeon 0, bit_rate_code 10.
    private fun ac3() = box("ac-3", ByteArray(6) + short(1) + ByteArray(8) + short(2) + short(16) + int(0) + int(48000 shl 16) +
        box("dac3", hex("104050")))

    private fun tx3g() = box("tx3g", ByteArray(6) + short(1) + int(0) + byteArrayOf(1, -1) + int(0) + ByteArray(8) +
        ByteArray(4) + short(1) + byteArrayOf(0, 18) + int(-1))

    private val sharedNal by lazy { nalBytes(VIDEO_SAMPLE_BYTES) }
    private val sharedAudio = ByteArray(AUDIO_SAMPLE_BYTES)

    private fun nal(size: Int): ByteArray = if (size == VIDEO_SAMPLE_BYTES) sharedNal else nalBytes(size)

    private fun nalBytes(size: Int): ByteArray = ByteArray(size).also {
        val n = size - 4
        it[0] = (n ushr 24).toByte(); it[1] = (n ushr 16).toByte(); it[2] = (n ushr 8).toByte(); it[3] = n.toByte()
        it[4] = 0x65
    }

    private fun lang(code: String) = code.fold(0) { acc, c -> (acc shl 5) or (c.code - 0x60) }
    private fun box(type: String, payload: ByteArray) = int(8 + payload.size) + type.ascii() + payload
    private fun int(v: Int) = ByteArrayOutputStream().also { DataOutputStream(it).writeInt(v) }.toByteArray()
    private fun short(v: Int) = ByteArrayOutputStream().also { DataOutputStream(it).writeShort(v) }.toByteArray()
    private fun String.ascii() = toByteArray(Charsets.ISO_8859_1)
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
