package com.velvet.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Timeline
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.trackselection.TrackSelector
import androidx.media3.exoplayer.upstream.BandwidthMeter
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

/** Test support for MP4 track pruning: synthetic files, a logging range server, Media3 selection. */
@OptIn(UnstableApi::class)
internal object Mp4TestKit {

    fun plainMp4Extractor(): Extractor = Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED, Mp4Extractor.FLAG_EMIT_RAW_SUBTITLE_DATA)

    /** What Media3's DefaultTrackSelector selects for these exposed formats (as ProgressiveMediaPeriod groups them). */
    fun media3Selection(
        formats: List<Format>,
        parameters: DefaultTrackSelector.Parameters,
        supportedMimes: Set<String>,
    ): Set<String> {
        val selector = DefaultTrackSelector(parameters, AdaptiveTrackSelection.Factory())
        selector.init(object : TrackSelector.InvalidationListener {
            override fun onTrackSelectionsInvalidated() = Unit
        }, NoBandwidthMeter)
        val groups = TrackGroupArray(*formats.mapIndexed { i, f -> TrackGroup(i.toString(), f.copyWithCryptoType(C.CRYPTO_TYPE_NONE)) }.toTypedArray())
        val renderers = arrayOf(
            FakeRenderer(C.TRACK_TYPE_VIDEO, supportedMimes),
            FakeRenderer(C.TRACK_TYPE_AUDIO, supportedMimes),
            FakeRenderer(C.TRACK_TYPE_TEXT, supportedMimes),
        )
        val result = selector.selectTracks(renderers, groups, MediaSource.MediaPeriodId(Any()), Timeline.EMPTY)
        return result.selections.filterNotNull().flatMap { sel ->
            (0 until sel.length()).mapNotNull { sel.getFormat(it).id }
        }.toSet()
    }

    private class FakeRenderer(private val type: Int, private val supported: Set<String>) : RendererCapabilities {
        override fun getName() = "fake-$type"
        override fun getTrackType() = type
        override fun supportsFormat(format: Format): Int {
            val mime = format.sampleMimeType ?: return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
            if (MimeTypes.getTrackType(mime) != type) return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
            return RendererCapabilities.create(if (mime in supported) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_SUBTYPE)
        }
        override fun supportsMixedMimeTypeAdaptation() = RendererCapabilities.ADAPTIVE_NOT_SUPPORTED
    }

    private object NoBandwidthMeter : BandwidthMeter {
        override fun getBitrateEstimate() = 10_000_000L
        override fun getTransferListener(): TransferListener? = null
        override fun addEventListener(eventHandler: android.os.Handler, eventListener: BandwidthMeter.EventListener) = Unit
        override fun removeEventListener(eventListener: BandwidthMeter.EventListener) = Unit
    }

    /**
     * Drives an extractor the way ProgressiveMediaPeriod does (every RESULT_SEEK is a new HTTP
     * open). After the tracks are exposed it hands the pruner the selection from [select], as the
     * player's onTracksChanged would.
     */
    class Playback(
        private val server: RangeServer,
        private val fileLength: Long,
        pruned: Boolean,
        private val select: (List<Format>) -> Set<String>,
    ) {
        val output = RecordingOutput()
        private val gate = Mp4SelectionGate()
        private val client = OkHttpClient()
        private val extractor: Extractor =
            if (pruned) Mp4TrackPruningExtractor({ plainMp4Extractor() }, { gate }, selectionTimeoutMs = 2_000L) else plainMp4Extractor()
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
            return DefaultExtractorInput(reader, position, fileLength)
        }

        fun startUp() = playUntil(videoUs = 0L)

        fun playUntil(videoUs: Long) {
            var guard = 0
            while (output.latestVideoUs() < videoUs && guard++ < 2_000_000) {
                if (output.ended && gate.selectedIds == null) gate.offer(select(output.formats()))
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

    class RecordingOutput : ExtractorOutput {
        val tracks = mutableListOf<Track>()
        var seekMap: SeekMap? = null
        var ended = false

        override fun track(id: Int, type: Int): TrackOutput = Track(type).also { tracks += it }
        override fun endTracks() {
            ended = true
        }
        override fun seekMap(seekMap: SeekMap) {
            this.seekMap = seekMap
        }

        fun formats() = tracks.map { it.format!! }
        fun idsWithSamples() = tracks.filter { it.samples > 0 }.mapNotNull { it.format?.id }.toSet()
        fun latestVideoUs() = tracks.firstOrNull { it.type == C.TRACK_TYPE_VIDEO }?.latestUs ?: Long.MIN_VALUE
        fun resetVideoTime(us: Long) {
            tracks.firstOrNull { it.type == C.TRACK_TYPE_VIDEO }?.latestUs = us - 1
        }

        class Track(val type: Int) : TrackOutput {
            var format: Format? = null
            var latestUs: Long = Long.MIN_VALUE
            var samples = 0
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
                samples++
            }
        }
    }

    /** Minimal HTTP/1.1 server that answers `Range: bytes=N-` and logs every request it opens. */
    class RangeServer(private val data: ByteArray) {
        private val socket = ServerSocket(0)
        private val log = Collections.synchronizedList(mutableListOf<Long>())
        val url get() = "http://127.0.0.1:${socket.localPort}/fixture.mp4"

        fun opens(): Int = log.size
        fun positions(): List<Long> = log.toList()

        fun start() = apply {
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
            out.write(
                ("HTTP/1.1 206 Partial Content\r\nContent-Length: ${data.size - start}\r\n" +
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
 * Writes MP4 files in memory: one sample per chunk, `moov` after `mdat`, samples placed by
 * their write time so secondary tracks can be written late, as muxers do.
 */
internal object SyntheticMp4 {
    class TrackSpec(
        val handler: String,
        val entry: ByteArray,
        val language: String,
        val enabled: Boolean,
        val samples: List<Sample>,
    )

    class Sample(val timeMs: Long, val durationMs: Long, val data: ByteArray, val writeAtMs: Long) {
        var offset = 0L
    }

    private val AVCC = hex("0142c00affe100166742c00ad91ec044000003000400000300c83c48992001000568cb83cb20")

    fun build(durationS: Int, tracks: List<TrackSpec>): ByteArray {
        val ordered = tracks.flatMapIndexed { ti, tr -> tr.samples.map { ti to it } }
            .sortedWith(compareBy({ it.second.writeAtMs }, { it.first }))
        val ftyp = box("ftyp", "isom".ascii() + int(512) + "isomavc1".ascii())
        val mdatPayloadSize = ordered.sumOf { it.second.data.size }
        var offset = (ftyp.size + 8).toLong()
        for ((_, s) in ordered) {
            s.offset = offset
            offset += s.data.size
        }
        val moov = box("moov", mvhd(durationS) + tracks.mapIndexed { i, t -> trak(i + 1, t) }.fold(ByteArray(0)) { a, b -> a + b })
        val out = ByteArrayOutputStream(ftyp.size + 8 + mdatPayloadSize + moov.size)
        out.write(ftyp)
        out.write(int(8 + mdatPayloadSize))
        out.write("mdat".ascii())
        for ((_, s) in ordered) out.write(s.data)
        out.write(moov)
        return out.toByteArray()
    }

    fun videoTrack(durationS: Int, fps: Int, sampleBytes: Int): TrackSpec {
        val payload = ByteArray(sampleBytes).also {
            val n = sampleBytes - 4
            it[0] = (n ushr 24).toByte(); it[1] = (n ushr 16).toByte(); it[2] = (n ushr 8).toByte(); it[3] = n.toByte()
            it[4] = 0x65
        }
        val samples = (0 until durationS * fps).map { i -> val t = i * 1000L / fps; Sample(t, 1000L / fps, payload, t) }
        return TrackSpec("vide", avc1(), "und", true, samples)
    }

    fun audioTrack(durationS: Int, entry: ByteArray, language: String, enabled: Boolean, lateMs: Long = 0, sampleBytes: Int = 768): TrackSpec {
        val payload = ByteArray(sampleBytes)
        val samples = (0 until durationS * 1000 / 32).map { i -> val t = i * 32L; Sample(t, 32, payload, t + lateMs) }
        return TrackSpec("soun", entry, language, enabled, samples)
    }

    /** Alternating 2 s cue / 16 s empty gap; each sample is written when it ends. */
    fun subtitleTrack(durationS: Int, language: String, enabled: Boolean, phaseMs: Long): TrackSpec {
        val samples = mutableListOf<Sample>()
        var t = 0L
        var cue = phaseMs == 0L
        if (phaseMs > 0) {
            samples += Sample(0, phaseMs, byteArrayOf(0, 0), phaseMs)
            t = phaseMs
            cue = true
        }
        while (t < durationS * 1000L) {
            val d = minOf(if (cue) 2_000L else 16_000L, durationS * 1000L - t)
            samples += Sample(t, d, if (cue) byteArrayOf(0, 2, 'h'.code.toByte(), 'i'.code.toByte()) else byteArrayOf(0, 0), t + d)
            t += d
            cue = !cue
        }
        return TrackSpec("sbtl", tx3g(), language, enabled, samples)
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
        return box("trak", tkhd + box("mdia", mdhd + hdlr + box("minf", mediaHeader + dinf + box("stbl", stsd + stts + stsc + stsz + stco))))
    }

    private fun mvhd(durationS: Int) = box("mvhd", int(0) + int(0) + int(0) + int(1000) + int(durationS * 1000) + int(0x00010000) +
        short(0x0100) + ByteArray(10) + int(0x00010000) + int(0) + int(0) + int(0) + int(0x00010000) + int(0) + int(0) + int(0) +
        int(0x40000000) + ByteArray(24) + int(100))

    private fun avc1() = box("avc1", ByteArray(6) + short(1) + ByteArray(16) + short(16) + short(16) + int(0x00480000) + int(0x00480000) +
        int(0) + short(1) + ByteArray(32) + short(0x18) + short(-1) + box("avcC", AVCC))

    private fun audioEntry(type: String, channels: Int, vararg children: ByteArray) =
        box(type, ByteArray(6) + short(1) + ByteArray(8) + short(channels) + short(16) + int(0) + int(48000 shl 16) +
            children.fold(ByteArray(0)) { a, b -> a + b })

    /** AC-3: dac3 fscod 0, bsid 8, bsmod 0, acmod (2 = stereo, 7 = 3/2), lfeon, bit_rate_code 14. */
    fun ac3(acmod: Int = 2, lfe: Boolean = false): ByteArray {
        val bits = BitWriter().bits(0, 2).bits(8, 5).bits(0, 3).bits(acmod, 3).bits(if (lfe) 1 else 0, 1).bits(14, 5).bits(0, 5)
        return audioEntry("ac-3", if (acmod == 7) 6 else 2, box("dac3", bits.bytes()))
    }

    /** E-AC-3 5.1: dec3 with one substream; [joc] adds the Atmos (JOC) extension byte pair. */
    fun eac3(joc: Boolean): ByteArray {
        val w = BitWriter().bits(768, 13).bits(0, 3)
            .bits(0, 2).bits(16, 5).bits(0, 1).bits(0, 1).bits(0, 3).bits(7, 3).bits(1, 1).bits(0, 3).bits(0, 4).bits(0, 1)
        if (joc) w.bits(0, 7).bits(1, 1).bits(16, 8)
        return audioEntry("ec-3", 6, box("dec3", w.bytes()))
    }

    /** AAC-LC 48 kHz stereo (esds with AudioSpecificConfig 0x1190). */
    fun aacStereo(): ByteArray {
        val asc = hex("1190")
        val dsi = byteArrayOf(0x05, asc.size.toByte()) + asc
        val dcd = byteArrayOf(0x40, 0x15, 0, 0, 0) + int(128_000) + int(128_000) + dsi
        val es = short(1) + byteArrayOf(0) + byteArrayOf(0x04, dcd.size.toByte()) + dcd + byteArrayOf(0x06, 1, 2)
        return audioEntry("mp4a", 2, box("esds", int(0) + byteArrayOf(0x03, es.size.toByte()) + es))
    }

    fun dts(type: String, channels: Int = 6) = audioEntry(type, channels)

    private fun tx3g() = box("tx3g", ByteArray(6) + short(1) + int(0) + byteArrayOf(1, -1) + int(0) + ByteArray(8) +
        ByteArray(4) + short(1) + byteArrayOf(0, 18) + int(-1))

    private class BitWriter {
        private val bits = mutableListOf<Int>()
        fun bits(value: Int, count: Int) = apply { for (i in count - 1 downTo 0) bits += (value ushr i) and 1 }
        fun bytes(): ByteArray {
            while (bits.size % 8 != 0) bits += 0
            return ByteArray(bits.size / 8) { i -> (0 until 8).fold(0) { acc, b -> (acc shl 1) or bits[i * 8 + b] }.toByte() }
        }
    }

    private fun lang(code: String) = code.fold(0) { acc, c -> (acc shl 5) or (c.code - 0x60) }
    private fun box(type: String, payload: ByteArray) = int(8 + payload.size) + type.ascii() + payload
    private fun int(v: Int) = ByteArrayOutputStream().also { DataOutputStream(it).writeInt(v) }.toByteArray()
    private fun short(v: Int) = ByteArrayOutputStream().also { DataOutputStream(it).writeShort(v) }.toByteArray()
    private fun String.ascii() = toByteArray(Charsets.ISO_8859_1)
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
