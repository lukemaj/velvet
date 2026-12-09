package com.velvet.player

import androidx.annotation.OptIn
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * For each case, the pruned extractor must expose the same tracks as an unpruned Media3 player and
 * feed samples to exactly the tracks that player's DefaultTrackSelector selects.
 */
@OptIn(UnstableApi::class)
class Mp4PruningSelectionTableTest {
    @Before
    fun setUp() = Log.setLogLevel(Log.LOG_LEVEL_OFF)

    private class Case(
        val name: String,
        val audio: List<SyntheticMp4.TrackSpec>,
        val params: DefaultTrackSelector.Parameters,
        val supported: Set<String>,
        /** Pinned only where a preference or quality rule decides; otherwise Media3's choice is the oracle. */
        val expectAudioMime: String?,
        val expectAudioLanguage: String? = null,
    )

    private val d = 12
    private val video get() = SyntheticMp4.videoTrack(d, fps = 25, sampleBytes = 4_000)
    private val all = setOf(
        MimeTypes.VIDEO_H264, MimeTypes.AUDIO_AAC, MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_E_AC3,
        MimeTypes.AUDIO_E_AC3_JOC, MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD,
    )
    private fun params(block: DefaultTrackSelector.Parameters.Builder.() -> Unit = {}) =
        DefaultTrackSelector.Parameters.Builder().apply(block).build()

    private val cases = listOf(
        Case(
            "AAC stereo enabled + AC-3 5.1 disabled",
            listOf(
                SyntheticMp4.audioTrack(d, SyntheticMp4.aacStereo(), "eng", enabled = true),
                SyntheticMp4.audioTrack(d, SyntheticMp4.ac3(acmod = 7, lfe = true), "eng", enabled = false),
            ),
            params(), all, expectAudioMime = MimeTypes.AUDIO_AC3,
        ),
        Case(
            "English + Polish dub on a Polish-language device",
            listOf(
                SyntheticMp4.audioTrack(d, SyntheticMp4.eac3(joc = false), "eng", enabled = true),
                SyntheticMp4.audioTrack(d, SyntheticMp4.eac3(joc = false), "pol", enabled = false),
            ),
            params { setPreferredAudioLanguage("pl") }, all, expectAudioMime = MimeTypes.AUDIO_E_AC3, expectAudioLanguage = "pl",
        ),
        Case(
            "plain E-AC-3 before Atmos JOC, JOC preferred",
            listOf(
                SyntheticMp4.audioTrack(d, SyntheticMp4.eac3(joc = false), "eng", enabled = true),
                SyntheticMp4.audioTrack(d, SyntheticMp4.eac3(joc = true), "eng", enabled = false),
            ),
            params { setPreferredAudioMimeType(MimeTypes.AUDIO_E_AC3_JOC) }, all, expectAudioMime = MimeTypes.AUDIO_E_AC3_JOC,
        ),
        Case(
            "DTS before DTS-HD",
            listOf(
                SyntheticMp4.audioTrack(d, SyntheticMp4.dts("dtsc"), "eng", enabled = true),
                SyntheticMp4.audioTrack(d, SyntheticMp4.dts("dtsh", channels = 8), "eng", enabled = false),
            ),
            params(), all, expectAudioMime = null,
        ),
        Case(
            "`ger` track exposed as `de`, German preferred",
            listOf(
                SyntheticMp4.audioTrack(d, SyntheticMp4.ac3(), "eng", enabled = true),
                SyntheticMp4.audioTrack(d, SyntheticMp4.ac3(), "ger", enabled = false),
            ),
            params { setPreferredAudioLanguage("de") }, all, expectAudioMime = MimeTypes.AUDIO_AC3, expectAudioLanguage = "de",
        ),
    )

    @Test
    fun prunedExtractorKeepsExactlyTheTracksAnUnprunedMedia3PlayerSelects() {
        for (case in cases) {
            val bytes = SyntheticMp4.build(d, listOf(video) + case.audio)
            val server = Mp4TestKit.RangeServer(bytes).start()
            try {
                val select = { formats: List<androidx.media3.common.Format> -> Mp4TestKit.media3Selection(formats, case.params, case.supported) }
                val unpruned = Mp4TestKit.Playback(server, bytes.size.toLong(), pruned = false, select = select)
                unpruned.playUntil(videoUs = 4_000_000L)
                val expected = select(unpruned.output.formats())
                val pruned = Mp4TestKit.Playback(server, bytes.size.toLong(), pruned = true, select = select)
                pruned.playUntil(videoUs = 8_000_000L)

                assertEquals(case.name, unpruned.output.formats().map { it.id to it.sampleMimeType }, pruned.output.formats().map { it.id to it.sampleMimeType })
                assertEquals(case.name, expected, pruned.output.idsWithSamples())
                val audio = pruned.output.tracks.single { it.samples > 0 && MimeTypes.isAudio(it.format?.sampleMimeType) }.format!!
                case.expectAudioMime?.let { assertEquals(case.name, it, audio.sampleMimeType) }
                case.expectAudioLanguage?.let { assertEquals(case.name, it, audio.language) }
                assertTrue(case.name, expected.size == 2)
            } finally {
                server.stop()
            }
        }
    }
}
