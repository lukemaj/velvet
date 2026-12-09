package com.velvet.player

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Bounds of the Atmos probe (the Matroska wrapper holding the track announcement until the first
 * E-AC-3/TrueHD frame is sniffed), with a real ExoPlayer on FFmpeg-made MKVs. "Bytes before the
 * tracks are announced" is measured at the extractor and compared with stock Media3, as a
 * deterministic stand-in for time to first frame.
 *
 * `late-eac3-64x64-12s.mkv`: 10 s of 200 kb/s video before the first E-AC-3 frame (byte 176 173),
 * whose header is patched to JOC. The reviewers' case (10 s of ~93 Mb/s video under a 64 MB load
 * control) is the same shape at scale: here the budget is scaled down to 64 KB to stay below 176 KB.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AtmosProbeBoundsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val dir = File(context.cacheDir, "atmos-probe-test").apply { mkdirs() }
    private val players = mutableListOf<ExoPlayer>()

    @After
    fun tearDown() {
        players.forEach { it.release() }
        dir.deleteRecursively()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 15_000L
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
            idle()
            Thread.sleep(5)
        }
    }

    private fun fixture(name: String) = File(dir, name).apply {
        writeBytes(this@AtmosProbeBoundsTest.javaClass.getResourceAsStream("/media/$name")!!.readBytes())
    }

    /** Wraps every extractor to note the bytes it consumed when it announced the tracks. */
    private class Measuring(private val inner: ExtractorsFactory) : ExtractorsFactory {
        @Volatile var consumedAtAnnounce = -1L

        override fun createExtractors(): Array<Extractor> = inner.createExtractors().map(::wrap).toTypedArray()

        override fun createExtractors(uri: Uri, responseHeaders: MutableMap<String, MutableList<String>>): Array<Extractor> =
            inner.createExtractors(uri, responseHeaders).map(::wrap).toTypedArray()

        private fun wrap(extractor: Extractor): Extractor = object : Extractor {
            var consumed = 0L
            override fun sniff(input: ExtractorInput) = extractor.sniff(input)
            override fun init(output: ExtractorOutput) = extractor.init(
                object : ExtractorOutput {
                    override fun track(id: Int, type: Int): TrackOutput = output.track(id, type)
                    override fun endTracks() {
                        if (consumedAtAnnounce < 0) consumedAtAnnounce = consumed
                        output.endTracks()
                    }
                    override fun seekMap(seekMap: SeekMap) = output.seekMap(seekMap)
                },
            )
            override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
                val before = input.position
                return extractor.read(input, seekPosition).also { consumed += (input.position - before).coerceAtLeast(0) }
            }
            override fun seek(position: Long, timeUs: Long) = extractor.seek(position, timeUs)
            override fun release() = extractor.release()
        }
    }

    private data class Run(val consumedAtAnnounce: Long, val announced: Tracks, val player: ExoPlayer)

    private fun prepare(file: File, factory: ExtractorsFactory, startMs: Long = 0L): Run {
        val measuring = Measuring(factory)
        val player = ExoPlayer.Builder(context, VelvetRenderersFactory(context, ObservingMediaCodecAdapterFactory(context, { _, _ -> })))
            .setMediaSourceFactory(DefaultMediaSourceFactory(context, measuring))
            .build()
            .also { players += it }
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
            .build()
        var announced: Tracks? = null
        player.addListener(
            object : Player.Listener {
                override fun onTracksChanged(tracks: Tracks) {
                    if (announced == null && !tracks.isEmpty) announced = tracks
                }
            },
        )
        player.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)), startMs)
        player.prepare()
        waitUntil("tracks of ${file.name}") { announced != null && player.playbackState == Player.STATE_READY }
        return Run(measuring.consumedAtAnnounce, announced!!, player)
    }

    private fun Tracks.audioMimes() = groups.filter { it.type == C.TRACK_TYPE_AUDIO }.map { it.getTrackFormat(0).sampleMimeType }

    private fun velvet(startMs: Long = 0L, budget: Long = VelvetExtractorsFactory.ATMOS_PROBE_BUDGET_BYTES) =
        VelvetExtractorsFactory(loadStartsAtBeginning = { startMs == 0L }, atmosProbeBudgetBytes = budget)

    @Test
    fun aLateEac3TrackIsAnnouncedWithinTheBudgetAndPlays() {
        val file = fixture("late-eac3-64x64-12s.mkv")
        val stock = prepare(file, DefaultExtractorsFactory())
        val bounded = prepare(file, velvet(budget = 64L * 1024))
        val extra = bounded.consumedAtAnnounce - stock.consumedAtAnnounce
        assertTrue("read $extra bytes past stock before announcing; budget 64 KB", extra <= 64L * 1024 + 16 * 1024)
        // The first frame lies beyond the budget: announced with the container's format.
        assertEquals(listOf(MimeTypes.AUDIO_E_AC3), bounded.announced.audioMimes())

        bounded.player.play()
        waitUntil("playback") { bounded.player.currentPosition > 1_500 }

        // Within a budget that reaches it, the frame is sniffed first and announced as JOC.
        val probed = prepare(file, velvet())
        assertEquals(listOf(MimeTypes.AUDIO_E_AC3_JOC), probed.announced.audioMimes())
    }

    @Test
    fun aResumeNeverHoldsNorReadsEarlyAudio() {
        val file = fixture("late-eac3-64x64-12s.mkv")
        val stock = prepare(file, DefaultExtractorsFactory(), startMs = 11_000)
        val resumed = prepare(file, velvet(startMs = 11_000), startMs = 11_000)
        assertEquals("same bytes as stock before the tracks are announced", stock.consumedAtAnnounce, resumed.consumedAtAnnounce)
        assertEquals(listOf(MimeTypes.AUDIO_E_AC3), resumed.announced.audioMimes())
    }

    @Test
    fun onTimeAndAacOnlyFilesAnnounceAsSoonAsStock() {
        val onTime = fixture("atmos-flags-16x16-2s.mkv")
        val stockOnTime = prepare(onTime, DefaultExtractorsFactory())
        val velvetOnTime = prepare(onTime, velvet())
        val extra = velvetOnTime.consumedAtAnnounce - stockOnTime.consumedAtAnnounce
        // The first audio frames are in the first cluster: a few kilobytes more than stock.
        assertTrue("on time: $extra extra bytes of ${stockOnTime.consumedAtAnnounce}", extra in 0..16L * 1024)
        assertEquals(MimeTypes.AUDIO_E_AC3_JOC, velvetOnTime.announced.audioMimes().first())

        val aacOnly = fixture("flags-subs-16x16-15s.mkv")
        assertEquals(
            "AAC only: no probe",
            prepare(aacOnly, DefaultExtractorsFactory()).consumedAtAnnounce,
            prepare(aacOnly, velvet()).consumedAtAnnounce,
        )
    }
}
