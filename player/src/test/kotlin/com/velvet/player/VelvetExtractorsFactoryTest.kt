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

    /** A TrueHD access unit start: 4-byte unit header, then a major sync per MediaInfoLib/FFmpeg. */
    private fun trueHdAccessUnit(substreamInfo: Int): ByteArray = byteArrayOf(
        0x10, 0x00, 0x00, 0x00, // check nibble + access unit length, input timing
        0xF8.toByte(), 0x72, 0x6F, 0xBA.toByte(), // format_sync, TrueHD
        0x00, 0x00, 0x00, 0x00, // format_info
        0xB7.toByte(), 0x52, // signature
        0x00, 0x00, 0x00, 0x00, // flags, reserved
        0x80.toByte(), 0x00, // variable_rate, peak_data_rate
        0x40, // substreams = 4, extended_substream_info = 0
        substreamInfo.toByte(), // top bit: 16-channel presentation present
        0x00, 0x00, 0x00, 0x00,
    )

    @Test
    fun marksTrueHdWithASixteenChannelPresentationAsAtmos() {
        data class Case(val name: String, val bytes: ByteArray, val atmos: Boolean)
        val cases = listOf(
            Case("16-channel presentation present", trueHdAccessUnit(0x80), true),
            Case("7.1 TrueHD without Atmos", trueHdAccessUnit(0x48), false),
            Case("no major sync in the sample", ByteArray(24) { 0x11 }, false),
        )
        for (case in cases) {
            val recorder = RecordingTrackOutput()
            val guarded = Eac3JocAndFormatGuardTrackOutput(recorder, C.TRACK_TYPE_AUDIO)
            guarded.format(Format.Builder().setSampleMimeType(MimeTypes.AUDIO_TRUEHD).setChannelCount(8).build())
            guarded.sampleData(ParsableByteArray(case.bytes), case.bytes.size, TrackOutput.SAMPLE_DATA_PART_MAIN)
            guarded.sampleMetadata(0L, C.BUFFER_FLAG_KEY_FRAME, case.bytes.size, 0, null)
            assertEquals(case.name, case.atmos, TrueHdAtmos.isMarked(recorder.formats.last()))
            assertEquals(case.name, MimeTypes.AUDIO_TRUEHD, recorder.formats.last().sampleMimeType)
        }
    }

    @Test
    fun addsMatroskaRoleFlagsToTheTrackFormat() {
        val recorder = RecordingTrackOutput()
        val guarded = Eac3JocAndFormatGuardTrackOutput(recorder, C.TRACK_TYPE_AUDIO, extraRoleFlags = C.ROLE_FLAG_COMMENTARY)
        guarded.format(Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).setRoleFlags(C.ROLE_FLAG_MAIN).build())
        assertEquals(C.ROLE_FLAG_MAIN or C.ROLE_FLAG_COMMENTARY, recorder.formats.single().roleFlags)
    }
}
