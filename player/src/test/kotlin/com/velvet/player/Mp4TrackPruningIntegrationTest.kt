package com.velvet.player

import androidx.annotation.OptIn
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Spec #1 Pass A1 GET gate on an A1-like MP4 (video, two audio tracks, four tx3g tracks, moov at
 * the end, secondary tracks written late), read by the real Media3 `Mp4Extractor` over HTTP
 * ranges from a local server that logs every open: 0 steady opens and <= 1 open per seek.
 */
@OptIn(UnstableApi::class)
class Mp4TrackPruningIntegrationTest {
    private lateinit var server: Mp4TestKit.RangeServer
    private val supported = setOf(MimeTypes.VIDEO_H264, MimeTypes.AUDIO_AC3, MimeTypes.APPLICATION_TX3G)

    @Before
    fun setUp() {
        Log.setLogLevel(Log.LOG_LEVEL_OFF)
        server = Mp4TestKit.RangeServer(A1_LIKE).start()
    }

    @After
    fun tearDown() = server.stop()

    private fun playback(pruned: Boolean, subtitles: Boolean) = Mp4TestKit.Playback(server, A1_LIKE.size.toLong(), pruned) { formats ->
        val params = DefaultTrackSelector.Parameters.Builder()
            .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_TEXT, !subtitles)
            .setPreferredTextLanguage("en")
            .build()
        Mp4TestKit.media3Selection(formats, params, supported)
    }

    @Test
    fun withoutPruningUnselectedTracksForceSteadyStateReopens() {
        val run = playback(pruned = false, subtitles = false)
        run.startUp()
        val before = server.opens()
        run.playUntil(videoUs = 38_000_000L)
        assertTrue("expected steady re-opens without pruning", server.opens() - before > 0)
    }

    @Test
    fun withPruningSteadyPlaybackOpensNothingAndEveryTrackStaysExposed() {
        val run = playback(pruned = true, subtitles = false)
        run.startUp()
        val before = server.opens()
        run.playUntil(videoUs = 38_000_000L)
        assertEquals("steady-state opens", 0, server.opens() - before)
        // The player still sees all seven tracks; only the selected two get samples.
        assertEquals(7, run.output.tracks.size)
        assertEquals(setOf("1", "2"), run.output.idsWithSamples())
    }

    @Test
    fun withPruningASeekCostsAtMostOneOpen() {
        val run = playback(pruned = true, subtitles = false)
        run.startUp()
        run.playUntil(videoUs = 5_000_000L)
        for (targetUs in listOf(30_000_000L, 12_000_000L, 24_000_000L)) {
            val before = server.opens()
            run.seekTo(targetUs)
            run.playUntil(videoUs = targetUs + 4_000_000L)
            assertTrue("opens for seek to $targetUs: ${server.opens() - before}", server.opens() - before <= 1)
        }
    }

    private companion object {
        const val DURATION_S = 40

        // 1 MB/s of video so Mp4Extractor's 10 MB read-ahead limit spans ~10 s; secondary audio is
        // written 12 s late and subtitle samples when their 16 s gaps end.
        val A1_LIKE: ByteArray by lazy {
            SyntheticMp4.build(
                DURATION_S,
                listOf(
                    SyntheticMp4.videoTrack(DURATION_S, fps = 25, sampleBytes = 40_000),
                    SyntheticMp4.audioTrack(DURATION_S, SyntheticMp4.ac3(), "eng", enabled = true),
                    SyntheticMp4.audioTrack(DURATION_S, SyntheticMp4.ac3(), "eng", enabled = false, lateMs = 12_000),
                    SyntheticMp4.subtitleTrack(DURATION_S, "eng", enabled = true, phaseMs = 1_000),
                    SyntheticMp4.subtitleTrack(DURATION_S, "pol", enabled = false, phaseMs = 3_000),
                    SyntheticMp4.subtitleTrack(DURATION_S, "ger", enabled = false, phaseMs = 5_000),
                    SyntheticMp4.subtitleTrack(DURATION_S, "fre", enabled = false, phaseMs = 7_000),
                ),
            )
        }
    }
}
