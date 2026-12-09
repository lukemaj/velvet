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
}
