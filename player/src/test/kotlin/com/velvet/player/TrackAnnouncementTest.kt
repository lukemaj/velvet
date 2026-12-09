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
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.DefaultExtractorInput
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
 * Velvet's Matroska wrapper never delays the track announcement: with a real ExoPlayer on
 * FFmpeg-made MKVs it consumes exactly the bytes stock Media3 consumes before announcing the tracks.
 * `late-eac3-64x64-12s.mkv` has 10 s of video before its first E-AC-3 frame (byte 176 173), the
 * case an Atmos probe would have delayed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TrackAnnouncementTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val dir = File(context.cacheDir, "track-announcement-test").apply { mkdirs() }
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
        writeBytes(this@TrackAnnouncementTest.javaClass.getResourceAsStream("/media/$name")!!.readBytes())
    }

    /** Wraps every extractor to note the bytes it consumed when it announced the tracks. */
    private class Measuring(private val inner: ExtractorsFactory) : ExtractorsFactory {
        @Volatile var consumedAtAnnounce = -1L

        override fun createExtractors(): Array<Extractor> = inner.createExtractors().map(::wrap).toTypedArray()

        override fun createExtractors(uri: Uri, responseHeaders: MutableMap<String, MutableList<String>>): Array<Extractor> =
            inner.createExtractors(uri, responseHeaders).map(::wrap).toTypedArray()

        private fun wrap(extractor: Extractor): Extractor = object : Extractor {
            var consumed = 0L
            var reading: ExtractorInput? = null
            var readStart = 0L
            override fun sniff(input: ExtractorInput) = extractor.sniff(input)
            override fun init(output: ExtractorOutput) = extractor.init(
                object : ExtractorOutput {
                    override fun track(id: Int, type: Int): TrackOutput = output.track(id, type)
                    override fun endTracks() {
                        // Measured inside the callback: bytes of earlier reads plus this read so far.
                        val inProgress = reading?.let { it.position - readStart }?.coerceAtLeast(0) ?: 0L
                        if (consumedAtAnnounce < 0) consumedAtAnnounce = consumed + inProgress
                        output.endTracks()
                    }
                    override fun seekMap(seekMap: SeekMap) = output.seekMap(seekMap)
                },
            )
            override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
                reading = input
                readStart = input.position
                return extractor.read(input, seekPosition).also {
                    consumed += (input.position - readStart).coerceAtLeast(0)
                    reading = null
                }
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

    @Test
    fun tracksAreAnnouncedAsSoonAsStockAndPlay() {
        for (name in listOf("late-eac3-64x64-12s.mkv", "atmos-flags-16x16-2s.mkv", "flags-subs-16x16-15s.mkv")) {
            val file = fixture(name)
            val stock = prepare(file, DefaultExtractorsFactory())
            val velvet = prepare(file, VelvetExtractorsFactory())
            assertEquals("$name: bytes before the tracks are announced", stock.consumedAtAnnounce, velvet.consumedAtAnnounce)
        }
        val late = prepare(fixture("late-eac3-64x64-12s.mkv"), VelvetExtractorsFactory())
        assertEquals(listOf(MimeTypes.AUDIO_E_AC3), late.announced.audioMimes())
        late.player.play()
        waitUntil("playback") { late.player.currentPosition > 1_500 }
    }

    @Test
    fun theCounterIncludesTheReadInProgressWhenTracksAreAnnounced() {
        // An extractor that announces its tracks 40 bytes into a read, then reads 10 more.
        val announcing = object : Extractor {
            lateinit var out: ExtractorOutput
            override fun sniff(input: ExtractorInput) = true
            override fun init(output: ExtractorOutput) {
                out = output
            }
            override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
                input.skipFully(40)
                out.endTracks()
                input.skipFully(10)
                return Extractor.RESULT_END_OF_INPUT
            }
            override fun seek(position: Long, timeUs: Long) = Unit
            override fun release() = Unit
        }
        val measuring = Measuring(object : ExtractorsFactory { override fun createExtractors() = arrayOf<Extractor>(announcing) })
        val extractor = measuring.createExtractors().single()
        extractor.init(
            object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput = throw UnsupportedOperationException()
                override fun endTracks() = Unit
                override fun seekMap(seekMap: SeekMap) = Unit
            },
        )
        val source = ByteArrayDataSource(ByteArray(100)).apply { open(DataSpec(Uri.EMPTY)) }
        extractor.read(DefaultExtractorInput(source, 0, 100), PositionHolder())
        assertEquals("bytes up to the announcement, inside the read", 40L, measuring.consumedAtAnnounce)
    }

    @Test
    fun aResumeReadsWhatStockReads() {
        val file = fixture("late-eac3-64x64-12s.mkv")
        val stock = prepare(file, DefaultExtractorsFactory(), startMs = 11_000)
        val resumed = prepare(file, VelvetExtractorsFactory(), startMs = 11_000)
        assertEquals(stock.consumedAtAnnounce, resumed.consumedAtAnnounce)
    }
}
