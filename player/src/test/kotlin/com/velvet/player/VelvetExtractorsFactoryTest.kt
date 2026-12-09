package com.velvet.player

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

@OptIn(UnstableApi::class)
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
    fun aNewLoadAfterAFailedOpenReemitsEachTracksFormat() {
        // Media3 retries a load whose open() timed out with fresh sample queues and a new input,
        // without an extractor seek or a read IOException; the next sample must carry a format.
        val recorder = RecordingTrackOutput()
        val videoFormat = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION).build()
        val fake = object : androidx.media3.extractor.Extractor {
            lateinit var track: TrackOutput
            override fun sniff(input: androidx.media3.extractor.ExtractorInput) = true
            override fun init(output: androidx.media3.extractor.ExtractorOutput) {
                track = output.track(0, C.TRACK_TYPE_VIDEO)
                track.format(videoFormat)
                output.endTracks()
            }
            override fun read(input: androidx.media3.extractor.ExtractorInput, seekPosition: androidx.media3.extractor.PositionHolder): Int {
                track.sampleMetadata(0L, C.BUFFER_FLAG_KEY_FRAME, 0, 0, null)
                return androidx.media3.extractor.Extractor.RESULT_CONTINUE
            }
            override fun seek(position: Long, timeUs: Long) = Unit
            override fun release() = Unit
        }
        val guarded = MatroskaJocAndFormatGuardExtractor(fake)
        guarded.init(object : androidx.media3.extractor.ExtractorOutput {
            override fun track(id: Int, type: Int) = recorder
            override fun endTracks() = Unit
            override fun seekMap(seekMap: androidx.media3.extractor.SeekMap) = Unit
        })
        fun input() = androidx.media3.extractor.DefaultExtractorInput({ _, _, _ -> C.RESULT_END_OF_INPUT }, 0, C.LENGTH_UNSET.toLong())
        val first = input()
        guarded.read(first, androidx.media3.extractor.PositionHolder())
        guarded.read(first, androidx.media3.extractor.PositionHolder())
        val formatsBeforeRetry = recorder.formats.size
        guarded.read(input(), androidx.media3.extractor.PositionHolder()) // the retried load

        assertEquals("format re-sent for the retried load", formatsBeforeRetry + 1, recorder.formats.size)
        assertEquals(3, recorder.metadataCount)
    }
}

