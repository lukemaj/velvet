package com.velvet.player

import android.net.Uri
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.TrackOutput
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class VelvetExtractorsFactoryTest {

    private class RecordingTrackOutput : TrackOutput {
        val formats = mutableListOf<Format>()
        var metadataCount = 0

        override fun format(format: Format) {
            formats.add(format)
        }

        override fun sampleData(
            input: DataReader,
            length: Int,
            allowEndOfInput: Boolean,
            sampleDataPart: Int,
        ): Int = length

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            data.skipBytes(length)
        }

        override fun sampleMetadata(
            timeUs: Long,
            flags: Int,
            size: Int,
            offset: Int,
            cryptoData: TrackOutput.CryptoData?,
        ) {
            metadataCount++
        }
    }

    @Test
    fun upgradesMkvEac3WithJocSyncframeToAudioEac3Joc() {
        // Real E-AC-3 JOC (Dolby Digital Plus + Dolby Atmos) syncframe header bytes (addbsie=1, addbsil=1, flag_ec3_extension_type_a=1).
        val jocHeader = byteArrayOf(
            0x0b, 0x77, 0x05, 0xff.toByte(), 0x3f, 0x86.toByte(), 0x7f, 0xfa.toByte(),
            0x49, 0x00, 0x8c.toByte(), 0x20, 0x80.toByte(), 0x88.toByte(), 0x00, 0xd0.toByte(),
            0x00, 0x00, 0x00, 0x08, 0x00, 0x00, 0x00, 0x12,
            0x02, 0x00, 0xc3.toByte(), 0x0c, 0x30, 0xc3.toByte(), 0xfe.toByte(), 0x75,
        )

        val recorder = RecordingTrackOutput()
        val guarded = Eac3JocAndFormatGuardTrackOutput(recorder, C.TRACK_TYPE_AUDIO)
        guarded.format(Format.Builder().setSampleMimeType(MimeTypes.AUDIO_E_AC3).setChannelCount(6).build())
        guarded.sampleData(ParsableByteArray(jocHeader), jocHeader.size, TrackOutput.SAMPLE_DATA_PART_MAIN)
        guarded.sampleMetadata(0L, C.BUFFER_FLAG_KEY_FRAME, jocHeader.size, 0, null)

        assertEquals(2, recorder.formats.size)
        assertEquals(MimeTypes.AUDIO_E_AC3, recorder.formats[0].sampleMimeType)
        assertEquals(MimeTypes.AUDIO_E_AC3_JOC, recorder.formats[1].sampleMimeType)
        assertEquals(1, recorder.metadataCount)
    }

    @Test
    fun reemitsLastFormatAfterExtractorSeekToAvoidSampleQueueNullFormat() {
        val recorder = RecordingTrackOutput()
        val guarded = Eac3JocAndFormatGuardTrackOutput(recorder, C.TRACK_TYPE_VIDEO)
        val videoFormat = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION).build()
        guarded.format(videoFormat)
        guarded.onExtractorSeek()
        guarded.sampleMetadata(1000L, C.BUFFER_FLAG_KEY_FRAME, 128, 0, null)

        assertEquals(2, recorder.formats.size)
        assertEquals(MimeTypes.VIDEO_DOLBY_VISION, recorder.formats[1].sampleMimeType)
        assertEquals(1, recorder.metadataCount)
    }

    @Test
    fun addsMatroskaRoleFlagsToTheTrackFormat() {
        val recorder = RecordingTrackOutput()
        val guarded = Eac3JocAndFormatGuardTrackOutput(recorder, C.TRACK_TYPE_AUDIO, extraRoleFlags = C.ROLE_FLAG_COMMENTARY)
        guarded.format(Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).setRoleFlags(C.ROLE_FLAG_MAIN).build())
        assertEquals(C.ROLE_FLAG_MAIN or C.ROLE_FLAG_COMMENTARY, recorder.formats.single().roleFlags)
    }

    /** EBML element: id bytes, an 8-byte size, the data. */
    private fun el(id: Long, data: ByteArray): ByteArray {
        val idBytes = generateSequence(id) { it ushr 8 }.takeWhile { it != 0L }.map { it.toByte() }.toList().reversed().toByteArray()
        val size = ByteArray(8).also { b -> b[0] = 0x01; for (i in 1..7) b[i] = (data.size.toLong() ushr (8 * (7 - i))).toByte() }
        return idBytes + size + data
    }
    private fun el(id: Long, vararg children: ByteArray) = el(id, children.fold(ByteArray(0)) { acc, c -> acc + c })
    private fun uint(id: Long, value: Long) = el(id, byteArrayOf(value.toByte()))
    private fun str(id: Long, value: String) = el(id, value.toByteArray())
    private fun float(id: Long, value: Float) = el(id, java.nio.ByteBuffer.allocate(4).putFloat(value).array())

    private fun audioTrack(number: Long, legacy: String, bcp47: String?) = el(
        0xAE,
        uint(0xD7, number), uint(0x73C5, number), uint(0x83, 2), str(0x86, "A_AC3"),
        str(0x22B59C, legacy),
        *listOfNotNull(bcp47?.let { str(0x22B59D, it) }).toTypedArray(),
        el(0xE1, float(0xB5, 48_000f), uint(0x9F, 2)),
    )

    @Test
    fun matroskaLanguageBcp47IsPreferredOverTheLegacyLanguage() {
        // A minimal MKV: two AC-3 tracks whose legacy Language is "por" and whose LanguageBCP47 is
        // pt-BR and pt-PT, and a third with only the legacy Language.
        val header = el(
            0x1A45DFA3,
            uint(0x4286, 1), uint(0x42F7, 1), uint(0x42F2, 4), uint(0x42F3, 8), str(0x4282, "matroska"), uint(0x4287, 4), uint(0x4285, 2),
        )
        val segment = el(
            0x18538067,
            el(0x1549A966, el(0x2AD7B1, byteArrayOf(0x0F, 0x42, 0x40))),
            el(0x1654AE6B, audioTrack(1, "por", "pt-BR"), audioTrack(2, "por", "pt-PT"), audioTrack(3, "por", null)),
            el(0x1F43B675, uint(0xE7, 0), el(0xA3, byteArrayOf(0x81.toByte(), 0, 0, 0x80.toByte(), 0x0B, 0x77, 0, 0))),
        )
        val file = header + segment
        val extractor = VelvetExtractorsFactory().createExtractors().single { it is MatroskaJocAndFormatGuardExtractor }
        val outputs = linkedMapOf<Int, RecordingTrackOutput>()
        var tracksEnded = false
        extractor.init(
            object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput = RecordingTrackOutput().also { outputs[id] = it }
                override fun endTracks() {
                    tracksEnded = true
                }
                override fun seekMap(seekMap: SeekMap) = Unit
            },
        )
        val source = ByteArrayDataSource(file).apply { open(DataSpec(Uri.EMPTY)) }
        val input = DefaultExtractorInput(source, 0, file.size.toLong())
        val position = PositionHolder()
        var guard = 0
        while (!tracksEnded && guard++ < 1_000) {
            if (extractor.read(input, position) == Extractor.RESULT_END_OF_INPUT) break
        }
        assertEquals(listOf("pt-br", "pt-pt", "pt"), outputs.values.map { it.formats.last().language?.lowercase() })
    }

    @Test
    fun onExtractorSeekResetsPartialEac3SniffBufferSoRetriedJocFrameStillUpgrades() {
        val jocHeader = byteArrayOf(
            0x0b, 0x77, 0x05, 0xff.toByte(), 0x3f, 0x86.toByte(), 0x7f, 0xfa.toByte(),
            0x49, 0x00, 0x8c.toByte(), 0x20, 0x80.toByte(), 0x88.toByte(), 0x00, 0xd0.toByte(),
            0x00, 0x00, 0x00, 0x08, 0x00, 0x00, 0x00, 0x12,
            0x02, 0x00, 0xc3.toByte(), 0x0c, 0x30, 0xc3.toByte(), 0xfe.toByte(), 0x75,
        )

        val recorder = RecordingTrackOutput()
        val guarded = Eac3JocAndFormatGuardTrackOutput(recorder, C.TRACK_TYPE_AUDIO)
        guarded.format(Format.Builder().setSampleMimeType(MimeTypes.AUDIO_E_AC3).setChannelCount(6).build())

        // Feed partial bytes of an aborted first sample, then seek/retry before sampleMetadata().
        val abortedPrefix = byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07)
        guarded.sampleData(ParsableByteArray(abortedPrefix), abortedPrefix.size, TrackOutput.SAMPLE_DATA_PART_MAIN)
        guarded.onExtractorSeek()

        // Next sample delivers the real JOC syncframe from byte 0.
        guarded.sampleData(ParsableByteArray(jocHeader), jocHeader.size, TrackOutput.SAMPLE_DATA_PART_MAIN)
        guarded.sampleMetadata(0L, C.BUFFER_FLAG_KEY_FRAME, jocHeader.size, 0, null)

        assertEquals(MimeTypes.AUDIO_E_AC3_JOC, recorder.formats.last().sampleMimeType)
    }

    @Test
    fun velvetMediaSourceFactoryWithSubtitlesKeepsProgressiveWithoutSubsAndMergesWithSubs() {
        val dsFactory = androidx.media3.datasource.DataSource.Factory { ByteArrayDataSource(ByteArray(0)) }
        val factory = createVelvetMediaSourceFactoryWithSubtitles(
            videoDataSourceFactory = dsFactory,
            subtitleDataSourceFactory = dsFactory,
            subtitleParserFactory = SniffingSubtitleParserFactory(contentTypeForFormatId = { null }),
        )

        val videoOnly = androidx.media3.common.MediaItem.fromUri("https://media.invalid/film.mkv")
        val videoSource = factory.createMediaSource(videoOnly)
        assertEquals(
            androidx.media3.exoplayer.source.ProgressiveMediaSource::class.java,
            videoSource.javaClass,
        )

        val subConfig = androidx.media3.common.MediaItem.SubtitleConfiguration.Builder(Uri.parse("https://subs.invalid/en.srt"))
            .setMimeType(MimeTypes.APPLICATION_SUBRIP)
            .setLanguage("en")
            .setId("addon:en")
            .build()
        val withSubs = videoOnly.buildUpon().setSubtitleConfigurations(listOf(subConfig)).build()
        val merged = factory.createMediaSource(withSubs)
        assertEquals(
            androidx.media3.exoplayer.source.MergingMediaSource::class.java,
            merged.javaClass,
        )
        assertEquals(
            listOf("addon:en"),
            merged.mediaItem.localConfiguration?.subtitleConfigurations?.map { it.id },
        )
    }
}
