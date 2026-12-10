package com.velvet.player

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.StreamSource
import com.velvet.core.storage.PlaybackResumeStore
import com.velvet.core.storage.VelvetDatabase
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodec
import org.robolectric.shadows.ShadowMediaCodecList

/**
 * Real ExoPlayer + a local HTTP server that fails range requests: Media3's own load retry path
 * (ProgressiveMediaPeriod/Loader), with a shadow video/avc decoder so the video track is selected
 * and actually buffers frames past each interruption.
 */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MkvRetryTest {
    private var mkv = javaClass.getResourceAsStream("/media/black-16x16-120s.mkv")!!.readBytes()
    private lateinit var server: MockWebServer
    private lateinit var db: VelvetDatabase
    private lateinit var controller: VelvetPlayerController
    private val requests = java.util.Collections.synchronizedList(mutableListOf<Long>())

    private fun registerShadowAvcDecoder() {
        val decoderName = "OMX.velvet.test.avc.decoder"
        val format = MediaFormat.createVideoFormat("video/avc", 16, 16)
        val caps = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
            .setMediaFormat(format)
            .setIsEncoder(false)
            .setColorFormats(intArrayOf(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible))
            .setProfileLevels(
                arrayOf(
                    MediaCodecInfo.CodecProfileLevel().apply {
                        profile = MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
                        level = MediaCodecInfo.CodecProfileLevel.AVCLevel51
                    },
                ),
            )
            .build()
        ShadowMediaCodecList.addCodec(
            MediaCodecInfoBuilder.newBuilder()
                .setName(decoderName)
                .setIsEncoder(false)
                .setIsSoftwareOnly(true)
                .setCapabilities(caps)
                .build(),
        )
        ShadowMediaCodec.addDecoder(
            decoderName,
            ShadowMediaCodec.CodecConfig(
                64 * 1024,
                64 * 1024,
                object : ShadowMediaCodec.CodecConfig.Codec {
                    override fun process(input: ByteBuffer, output: ByteBuffer) {
                        val n = minOf(input.remaining(), output.remaining())
                        if (n > 0) {
                            val tmp = ByteArray(n)
                            input.get(tmp)
                            output.put(tmp)
                        }
                    }
                },
            ),
        )
        MediaCodecUtil.clearDecoderInfoCache()
    }

    /** Fails the request number [failRequest] (1-based) with [failure], once. */
    private fun serve(failRequest: Int, failure: () -> MockResponse) {
        val count = AtomicInteger(0)
        val failed = AtomicBoolean(false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")?.removePrefix("bytes=")?.split("-")
                val from = range?.getOrNull(0)?.toLongOrNull() ?: 0L
                requests += from
                if (count.incrementAndGet() == failRequest && failed.compareAndSet(false, true)) return failure()
                val to = range?.getOrNull(1)?.toLongOrNull() ?: (mkv.size - 1L)
                return MockResponse().setResponseCode(if (range != null) 206 else 200)
                    .apply { if (range != null) setHeader("Content-Range", "bytes $from-$to/${mkv.size}") }
                    .setBody(Buffer().write(mkv, from.toInt(), (to - from + 1).toInt()))
            }
        }
    }

    @Before
    fun setUp() {
        registerShadowAvcDecoder()
        server = MockWebServer().apply { start() }
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, VelvetDatabase::class.java).allowMainThreadQueries().build()
        controller = VelvetPlayerController(context, PlaybackResumeStore(db.playbackResumeDao()))
    }

    @After
    fun tearDown() {
        controller.release()
        db.close()
        server.shutdown()
        ShadowMediaCodecList.reset()
        ShadowMediaCodec.clearCodecs()
        MediaCodecUtil.clearDecoderInfoCache()
    }

    private fun startAndWaitUntil(
        deadlineMs: Long = 15_000L,
        condition: (Player) -> Boolean,
    ): PlaybackException? {
        var error: PlaybackException? = null
        controller.start(
            PlaybackRequest(
                "mkv",
                "mkv",
                StreamSource.DirectHttp(server.url("/clip.mkv").toString()),
                resumeFromSaved = false,
                telemetryEnabled = false,
            ),
        )
        shadowOf(Looper.getMainLooper()).idle()
        val exo = controller.playerForTest!!
        exo.addListener(object : Player.Listener {
            override fun onPlayerError(e: PlaybackException) {
                error = e
            }
        })
        waitFor(deadlineMs) { error != null || condition(exo) }
        return error
    }

    private fun waitFor(deadlineMs: Long = 15_000L, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + deadlineMs
        while (!condition() && System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
            Thread.sleep(20)
        }
    }

    private fun describe(e: Throwable?): String {
        val sb = StringBuilder()
        var t = e
        while (t != null) {
            sb.append(t.javaClass.name).append(": ").append(t.message).append('\n')
            t.stackTrace.take(12).forEach { sb.append("    at ").append(it).append('\n') }
            t = t.cause
        }
        return sb.toString()
    }

    @Test
    fun aFailedCuesRequestIsRetriedWithoutANullFormat() {
        // Request 2 is the Cues fetch (byte 4237) after the header.
        serve(failRequest = 2) { MockResponse().setResponseCode(503) }
        val error = startAndWaitUntil { p ->
            p.duration > 0L && p.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO) && p.bufferedPosition >= 10_000L
        }
        val exo = controller.playerForTest!!
        assertNull("no playback error after the retry:\n" + describe(error), error)
        assertTrue("video track selected", exo.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO))
        assertTrue("buffered past start (was ${exo.bufferedPosition} ms)", exo.bufferedPosition >= 10_000L)
        assertEquals(listOf(0L, 4237L, 4237L, 588L), requests.take(4))
    }

    @Test
    fun aServerErrorOnTheCuesRequestIsRetriedOnATwoTrackMkv() {
        mkv = javaClass.getResourceAsStream("/media/av-16x16-120s.mkv")!!.readBytes()
        serve(failRequest = 2) { MockResponse().setResponseCode(500) }
        val error = startAndWaitUntil { p ->
            p.duration > 0L && p.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO) && p.bufferedPosition >= 10_000L
        }
        val exo = controller.playerForTest!!
        assertNull("no playback error after the retry:\n" + describe(error), error)
        assertEquals("both tracks prepared", 2, exo.currentTracks.groups.size)
        assertTrue("video track selected", exo.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO))
        assertTrue("buffered past start (was ${exo.bufferedPosition} ms)", exo.bufferedPosition >= 10_000L)
        assertEquals(listOf(0L, 131544L, 131544L, 765L), requests.take(4))
    }

    @Test
    fun aHeaderTimeoutOnTheCuesRequestIsRetried() {
        // Response headers held past OkHttp's 30 s read timeout: open() throws a timeout.
        serve(failRequest = 2) { MockResponse().setHeadersDelay(31, TimeUnit.SECONDS).setResponseCode(206) }
        val error = startAndWaitUntil(deadlineMs = 50_000L) { p ->
            p.duration > 0L && p.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO) && p.bufferedPosition >= 10_000L
        }
        val exo = controller.playerForTest!!
        assertNull("no playback error after the retry:\n" + describe(error), error)
        assertTrue("video track selected", exo.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO))
        assertTrue("buffered past start (was ${exo.bufferedPosition} ms)", exo.bufferedPosition >= 10_000L)
        assertEquals(listOf(0L, 4237L, 4237L, 588L), requests.take(4))
    }

    @Test
    fun aFailedOpenOnAViewerSeekResumesAtTheSeekTargetAndCountsBothGets() {
        mkv = javaClass.getResourceAsStream("/media/av-16x16-120s.mkv")!!.readBytes()
        val failNext = AtomicBoolean(false)
        val throttleInitialCluster = AtomicBoolean(true)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")?.removePrefix("bytes=")?.split("-")
                val from = range?.getOrNull(0)?.toLongOrNull() ?: 0L
                requests += from
                if (failNext.compareAndSet(true, false)) {
                    return MockResponse().setResponseCode(503)
                }
                val to = range?.getOrNull(1)?.toLongOrNull() ?: (mkv.size - 1L)
                val response = MockResponse().setResponseCode(if (range != null) 206 else 200)
                    .apply { if (range != null) setHeader("Content-Range", "bytes $from-$to/${mkv.size}") }
                    .setBody(Buffer().write(mkv, from.toInt(), (to - from + 1).toInt()))
                // Pace the initial cluster stream after the first ~16 KB (~14 s) so 105 s is NOT
                // already in the SampleQueue buffer when the viewer seeks there.
                if (from == 765L && throttleInitialCluster.compareAndSet(true, false)) {
                    response.throttleBody(16_000L, 500, TimeUnit.MILLISECONDS)
                }
                return response
            }
        }

        var error: PlaybackException? = startAndWaitUntil { p ->
            p.duration > 0L && p.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO) && p.bufferedPosition >= 10_000L
        }
        val exo = controller.playerForTest!!
        assertNull("no initial error:\n" + describe(error), error)
        assertTrue("initial buffer stops well before 105 s (was ${exo.bufferedPosition} ms)", exo.bufferedPosition < 60_000L)
        exo.addListener(object : Player.Listener {
            override fun onPlayerError(e: PlaybackException) {
                error = e
            }
        })

        val beforeSeekCount = requests.size
        failNext.set(true)
        controller.seekTo(105_000L)
        waitFor { error != null || (requests.size >= beforeSeekCount + 2 && exo.bufferedPosition >= 110_000L) }

        assertNull("no playback error on viewer seek retry:\n" + describe(error), error)
        assertTrue("selected track buffered past 105 s (was ${exo.bufferedPosition} ms)", exo.bufferedPosition >= 110_000L)
        val seekRequests = requests.drop(beforeSeekCount)
        assertTrue("at least two requests for the retried seek: $seekRequests", seekRequests.size >= 2)
        assertTrue("first seek open targets ~105 s cluster (>100 KB), was ${seekRequests[0]}", seekRequests[0] > 100_000L)
        assertEquals("retry resumes directly at the seek target with no extra open at old position", seekRequests[0], seekRequests[1])
        assertEquals("both the failed 503 GET and the retry GET are counted", listOf(2), controller.opensPerSeekForTest)
    }

    @Test
    fun aFailedOpenOnAViewerSeekBackResumesAtTheSeekTargetAndBuffersPastIt() {
        mkv = javaClass.getResourceAsStream("/media/av-16x16-120s.mkv")!!.readBytes()
        val failNext = AtomicBoolean(false)
        val throttleInitialCluster = AtomicBoolean(true)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")?.removePrefix("bytes=")?.split("-")
                val from = range?.getOrNull(0)?.toLongOrNull() ?: 0L
                requests += from
                if (failNext.compareAndSet(true, false)) {
                    return MockResponse().setResponseCode(503)
                }
                val to = range?.getOrNull(1)?.toLongOrNull() ?: (mkv.size - 1L)
                val response = MockResponse().setResponseCode(if (range != null) 206 else 200)
                    .apply { if (range != null) setHeader("Content-Range", "bytes $from-$to/${mkv.size}") }
                    .setBody(Buffer().write(mkv, from.toInt(), (to - from + 1).toInt()))
                if (from == 765L && throttleInitialCluster.compareAndSet(true, false)) {
                    response.throttleBody(16_000L, 500, TimeUnit.MILLISECONDS)
                }
                return response
            }
        }

        var error: PlaybackException? = startAndWaitUntil { p ->
            p.duration > 0L && p.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO) && p.bufferedPosition >= 10_000L
        }
        val exo = controller.playerForTest!!
        assertNull("no initial error:\n" + describe(error), error)
        exo.addListener(object : Player.Listener {
            override fun onPlayerError(e: PlaybackException) {
                error = e
            }
        })

        // Seek forward outside buffer to 105 s so SampleQueue resets to [105 s..120 s] and 10 s is
        // evicted from the buffer before the seek-back.
        val beforeForwardSeek = requests.size
        controller.seekTo(105_000L)
        waitFor { error != null || (requests.size > beforeForwardSeek && exo.bufferedPosition >= 110_000L) }
        assertNull("no error after forward seek:\n" + describe(error), error)

        val beforeSeekBack = requests.size
        failNext.set(true)
        controller.seekTo(10_000L)
        waitFor {
            error != null || (
                requests.size >= beforeSeekBack + 2 &&
                    exo.currentPosition >= 10_000L &&
                    exo.bufferedPosition >= 20_000L
                )
        }

        assertNull("no playback error on seek-back retry:\n" + describe(error), error)
        assertTrue(
            "selected track buffered past the 10 s seek-back target (was ${exo.bufferedPosition} ms)",
            exo.bufferedPosition >= 20_000L,
        )
        val seekBackRequests = requests.drop(beforeSeekBack)
        assertTrue("at least two requests for the retried seek-back: $seekBackRequests", seekBackRequests.size >= 2)
        assertTrue("seek-back open targets ~10 s cluster (1..20 KB), was ${seekBackRequests[0]}", seekBackRequests[0] in 1_000L..20_000L)
        assertEquals("retry resumes directly at the seek-back target, not at 105 s", seekBackRequests[0], seekBackRequests[1])
    }

    @Test
    fun aMidClusterReadInterruptionResumesAndBuffersPastTheInterruption() {
        mkv = javaClass.getResourceAsStream("/media/av-16x16-120s.mkv")!!.readBytes()
        // Cluster 3 spans bytes 15275..19572 (~14..18 s). Truncate the initial cluster response
        // mid-cluster at byte 17000, and also return 503 once on the retry open at that offset.
        val cutAtByte = 17_000
        val truncatedOnce = AtomicBoolean(false)
        val failRetryOpenOnce = AtomicBoolean(false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")?.removePrefix("bytes=")?.split("-")
                val from = range?.getOrNull(0)?.toLongOrNull() ?: 0L
                requests += from
                if (from == 765L && truncatedOnce.compareAndSet(false, true)) {
                    val to = mkv.size - 1L
                    val partialLen = cutAtByte - from.toInt()
                    return MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes $from-$to/${mkv.size}")
                        // Set body first so Content-Length advertises full remaining bytes (not partialLen).
                        .setBody(Buffer().write(mkv, from.toInt(), partialLen))
                        .setHeader("Content-Length", (to - from + 1).toString())
                        .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
                }
                if (from >= 15_000L && from <= 18_000L && failRetryOpenOnce.compareAndSet(false, true)) {
                    return MockResponse().setResponseCode(503)
                }
                val to = range?.getOrNull(1)?.toLongOrNull() ?: (mkv.size - 1L)
                return MockResponse().setResponseCode(if (range != null) 206 else 200)
                    .apply { if (range != null) setHeader("Content-Range", "bytes $from-$to/${mkv.size}") }
                    .setBody(Buffer().write(mkv, from.toInt(), (to - from + 1).toInt()))
            }
        }

        val loadErrors = java.util.Collections.synchronizedList(mutableListOf<java.io.IOException>())
        var error: PlaybackException? = null
        controller.start(
            PlaybackRequest(
                "mkv",
                "mkv",
                StreamSource.DirectHttp(server.url("/clip.mkv").toString()),
                resumeFromSaved = false,
                telemetryEnabled = false,
            ),
        )
        val exo = controller.playerForTest!!
        exo.addListener(object : Player.Listener {
            override fun onPlayerError(e: PlaybackException) {
                error = e
            }
        })
        exo.addAnalyticsListener(object : AnalyticsListener {
            override fun onLoadError(
                eventTime: AnalyticsListener.EventTime,
                loadEventInfo: LoadEventInfo,
                mediaLoadData: MediaLoadData,
                loadError: java.io.IOException,
                wasCanceled: Boolean,
            ) {
                loadErrors += loadError
            }
        })
        shadowOf(Looper.getMainLooper()).idle()
        waitFor {
            error != null || (
                exo.duration > 0L &&
                    exo.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO) &&
                    exo.bufferedPosition >= 25_000L
                )
        }
        assertNull("no playback error after mid-cluster interruption:\n" + describe(error), error)
        assertTrue("video track selected", exo.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO))
        assertTrue(
            "selected track buffered past the ~15 s mid-cluster interruption (was ${exo.bufferedPosition} ms)",
            exo.bufferedPosition >= 25_000L,
        )
        // Distinguish a genuine mid-body truncated response (HttpDataSourceException TYPE_READ)
        // from a clean short-Content-Length 206 (which ends with EOF, not a network read error).
        assertTrue(
            "truncated mid-cluster body triggered an HTTP read IOException (saw: ${loadErrors.map { it.javaClass.simpleName + ":" + it.message }})",
            loadErrors.any { it is HttpDataSource.HttpDataSourceException && it.type == HttpDataSource.HttpDataSourceException.TYPE_READ },
        )
        // Requests: 0 (header), 131544 (Cues), 765 (truncated mid-cluster at 17000),
        // mid-cluster retry (503), mid-cluster retry (206).
        val afterCluster = requests.drop(3)
        assertTrue("retried from mid-cluster position: $requests", afterCluster.size >= 2)
        assertTrue("mid-cluster retry offset in 15000..18000, was ${afterCluster[0]}", afterCluster[0] in 15_000L..18_000L)
        assertEquals("failed retry open stays at mid-cluster offset", afterCluster[0], afterCluster[1])
    }

    @Test
    fun aViewerSeekWithOkHttpInternalRetryCountsBothGets() {
        mkv = javaClass.getResourceAsStream("/media/av-16x16-120s.mkv")!!.readBytes()
        val failNextWithRetryAfter = AtomicBoolean(false)
        val throttleInitialCluster = AtomicBoolean(true)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")?.removePrefix("bytes=")?.split("-")
                val from = range?.getOrNull(0)?.toLongOrNull() ?: 0L
                requests += from
                if (failNextWithRetryAfter.compareAndSet(true, false)) {
                    return MockResponse()
                        .setResponseCode(503)
                        .setHeader("Retry-After", "0")
                }
                val to = range?.getOrNull(1)?.toLongOrNull() ?: (mkv.size - 1L)
                val response = MockResponse().setResponseCode(if (range != null) 206 else 200)
                    .apply { if (range != null) setHeader("Content-Range", "bytes $from-$to/${mkv.size}") }
                    .setBody(Buffer().write(mkv, from.toInt(), (to - from + 1).toInt()))
                if (from == 765L && throttleInitialCluster.compareAndSet(true, false)) {
                    response.throttleBody(16_000L, 500, TimeUnit.MILLISECONDS)
                }
                return response
            }
        }

        var error: PlaybackException? = startAndWaitUntil { p ->
            p.duration > 0L && p.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO) && p.bufferedPosition >= 10_000L
        }
        val exo = controller.playerForTest!!
        assertNull("no initial error:\n" + describe(error), error)
        exo.addListener(object : Player.Listener {
            override fun onPlayerError(e: PlaybackException) {
                error = e
            }
        })

        val beforeSeek = requests.size
        failNextWithRetryAfter.set(true)
        controller.seekTo(105_000L)
        waitFor { error != null || (requests.size >= beforeSeek + 2 && exo.bufferedPosition >= 110_000L) }

        assertNull("no playback error:\n" + describe(error), error)
        assertEquals("OkHttp-internal 503 + Retry-After: 0 retry counts as 2 GETs", listOf(2), controller.opensPerSeekForTest)
    }

    @Test
    fun anIncompleteMkvWith200OnEofRangeDoesNotDownloadTheWholeFile() {
        // Incomplete cached MKV with the final Cues byte missing: Media3 retries bytes=<size>-,
        // and a Stremio-style server answers with 200 OK + full file from byte 0.
        val full = javaClass.getResourceAsStream("/media/av-16x16-120s.mkv")!!.readBytes()
        val truncated = full.copyOf(full.size - 1)
        val eofRequests = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")?.removePrefix("bytes=")?.split("-")
                val from = range?.getOrNull(0)?.toLongOrNull() ?: 0L
                requests += from
                if (from >= truncated.size.toLong()) {
                    eofRequests.incrementAndGet()
                    // Stremio streaming server behavior: 200 OK with full file from byte 0.
                    return MockResponse()
                        .setResponseCode(200)
                        .setHeader("Accept-Ranges", "bytes")
                        .setBody(Buffer().write(truncated))
                }
                val to = (range?.getOrNull(1)?.toLongOrNull() ?: (truncated.size - 1L)).coerceAtMost(truncated.size - 1L)
                return MockResponse().setResponseCode(if (range != null) 206 else 200)
                    .apply { if (range != null) setHeader("Content-Range", "bytes $from-$to/${truncated.size}") }
                    .setBody(Buffer().write(truncated, from.toInt(), (to - from + 1).toInt()))
            }
        }

        val error = startAndWaitUntil(deadlineMs = 15_000L) { false }
        // Let the truncated Cues fail after retries; the point is that 200-on-EOF does not
        // download and discard 3 x 132 KB (~407 KB), staying under ~20 KB like an exact-end 416.
        assertTrue("at least one bytes=<size>- request was sent (got ${eofRequests.get()}, requests=$requests)", eofRequests.get() >= 1)
        val transferred = controller.totalBytesTransferredForTest
        assertTrue(
            "bytes transferred ($transferred B) must stay small (< 25 KB), not re-download the full file on 200-at-EOF (error=${error?.errorCodeName})",
            transferred < 25_000L,
        )
    }

    @Test
    fun repeatedMidCuesDisconnectsResumeAndBufferPlayback() {
        val base = javaClass.getResourceAsStream("/media/av-16x16-120s.mkv")!!.readBytes()
        val cuesOffset = 131_544
        val origCuesPayload = base.copyOfRange(cuesOffset + 6, base.size)
        // Build a ~480 KB Cues payload from real CuePoints (original CuePoints repeated in small
        // blocks so both stock Media3 and Velvet parse element-by-element / bulk across >480 KB).
        val largeCuesBody = java.io.ByteArrayOutputStream(500_000).apply {
            repeat(410) { write(origCuesPayload) }
        }.toByteArray()
        val cuesSize = largeCuesBody.size
        val cuesHeader = byteArrayOf(
            0x1C, 0x53, 0xBB.toByte(), 0x6B,
            ((cuesSize ushr 16) or 0x20).toByte(),
            ((cuesSize ushr 8) and 0xFF).toByte(),
            (cuesSize and 0xFF).toByte(),
        )
        mkv = ByteArray(cuesOffset + cuesHeader.size + cuesSize).apply {
            System.arraycopy(base, 0, this, 0, cuesOffset)
            System.arraycopy(cuesHeader, 0, this, cuesOffset, cuesHeader.size)
            System.arraycopy(largeCuesBody, 0, this, cuesOffset + cuesHeader.size, cuesSize)
            // Update 8-byte Segment VINT size at bytes 44..51 (segment content starts at byte 52).
            val segContentSize = (size - 52L) or (1L shl 56)
            for (i in 0 until 8) this[44 + i] = ((segContentSize ushr (56 - i * 8)) and 0xFFL).toByte()
        }

        // Cap every Cues connection to 180 KB then drop the socket mid-body, forcing 2 consecutive
        // mid-Cues disconnects across the ~480 KB payload (3 total Cues connections).
        val maxCuesBytesPerConnection = 180_000
        val loadErrors = java.util.Collections.synchronizedList(mutableListOf<java.io.IOException>())
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")?.removePrefix("bytes=")?.split("-")
                val from = range?.getOrNull(0)?.toLongOrNull() ?: 0L
                requests += from
                val to = range?.getOrNull(1)?.toLongOrNull() ?: (mkv.size - 1L)
                val fullLen = (to - from + 1).toInt()
                if (from >= cuesOffset.toLong() && fullLen > maxCuesBytesPerConnection) {
                    return MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes $from-$to/${mkv.size}")
                        .setBody(Buffer().write(mkv, from.toInt(), maxCuesBytesPerConnection))
                        .setHeader("Content-Length", fullLen.toString())
                        .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
                }
                return MockResponse().setResponseCode(if (range != null) 206 else 200)
                    .apply { if (range != null) setHeader("Content-Range", "bytes $from-$to/${mkv.size}") }
                    .setBody(Buffer().write(mkv, from.toInt(), fullLen))
            }
        }

        var error: PlaybackException? = null
        controller.start(
            PlaybackRequest(
                "mkv",
                "mkv",
                StreamSource.DirectHttp(server.url("/clip.mkv").toString()),
                resumeFromSaved = false,
                telemetryEnabled = false,
            ),
        )
        val exo = controller.playerForTest!!
        exo.addListener(object : Player.Listener {
            override fun onPlayerError(e: PlaybackException) {
                error = e
            }
        })
        exo.addAnalyticsListener(object : AnalyticsListener {
            override fun onLoadError(
                eventTime: AnalyticsListener.EventTime,
                loadEventInfo: LoadEventInfo,
                mediaLoadData: MediaLoadData,
                loadError: java.io.IOException,
                wasCanceled: Boolean,
            ) {
                loadErrors += loadError
            }
        })
        shadowOf(Looper.getMainLooper()).idle()
        waitFor(deadlineMs = 20_000L) {
            error != null || (
                exo.duration > 0L &&
                    exo.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO) &&
                    exo.bufferedPosition >= 115_000L
                )
        }

        assertNull("playback must start and buffer across repeated mid-Cues disconnects (requests=$requests):\n" + describe(error), error)
        assertTrue("video track selected", exo.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO))
        assertTrue("buffered full 120s clip (was ${exo.bufferedPosition} ms)", exo.bufferedPosition >= 115_000L)
        val cuesRequests = requests.filter { it >= cuesOffset.toLong() }
        assertTrue("expected >= 3 Cues requests across 2 disconnects, got $cuesRequests", cuesRequests.size >= 3)
        for (i in 1 until cuesRequests.size) {
            assertTrue(
                "each retry must resume past the previous offset (got $cuesRequests)",
                cuesRequests[i] > cuesRequests[i - 1],
            )
        }
        assertTrue(
            "expected >= 2 HTTP read IOExceptions during Cues, got ${loadErrors.size}",
            loadErrors.count { it is HttpDataSource.HttpDataSourceException && it.type == HttpDataSource.HttpDataSourceException.TYPE_READ } >= 2,
        )
    }

    @Test
    fun aShrunkenFileMidCuesReadFailsWithoutExtraGetsAtEof() {
        val base = javaClass.getResourceAsStream("/media/av-16x16-120s.mkv")!!.readBytes()
        val cuesOffset = 131_544
        val origCuesPayload = base.copyOfRange(cuesOffset + 6, base.size)
        val largeCuesBody = java.io.ByteArrayOutputStream(500_000).apply {
            repeat(410) { write(origCuesPayload) }
        }.toByteArray()
        val cuesSize = largeCuesBody.size
        val cuesHeader = byteArrayOf(
            0x1C, 0x53, 0xBB.toByte(), 0x6B,
            ((cuesSize ushr 16) or 0x20).toByte(),
            ((cuesSize ushr 8) and 0xFF).toByte(),
            (cuesSize and 0xFF).toByte(),
        )
        val original = ByteArray(cuesOffset + cuesHeader.size + cuesSize).apply {
            System.arraycopy(base, 0, this, 0, cuesOffset)
            System.arraycopy(cuesHeader, 0, this, cuesOffset, cuesHeader.size)
            System.arraycopy(largeCuesBody, 0, this, cuesOffset + cuesHeader.size, cuesSize)
            val segContentSize = (size - 52L) or (1L shl 56)
            for (i in 0 until 8) this[44 + i] = ((segContentSize ushr (56 - i * 8)) and 0xFFL).toByte()
        }

        // Case 1: file shrinks below the resume offset (416 on retry GET).
        // Case 2: file shrinks between resume offset and original Cues end (short 206 -> EOF).
        val firstChunk = 180_000
        for (shrunkSize in listOf(base.size, cuesOffset + firstChunk + 20_000)) {
            requests.clear()
            val shrunk = original.copyOf(shrunkSize)
            val swapped = AtomicBoolean(false)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val range = request.getHeader("Range")?.removePrefix("bytes=")?.split("-")
                    val from = range?.getOrNull(0)?.toLongOrNull() ?: 0L
                    requests += from
                    if (!swapped.get()) {
                        val to = range?.getOrNull(1)?.toLongOrNull() ?: (original.size - 1L)
                        val fullLen = (to - from + 1).toInt()
                        if (from >= cuesOffset.toLong()) {
                            swapped.set(true)
                            return MockResponse()
                                .setResponseCode(206)
                                .setHeader("ETag", "\"v1\"")
                                .setHeader("Content-Range", "bytes $from-$to/${original.size}")
                                .setBody(Buffer().write(original, from.toInt(), firstChunk))
                                .setHeader("Content-Length", fullLen.toString())
                                .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
                        }
                        return MockResponse()
                            .setResponseCode(if (range != null) 206 else 200)
                            .setHeader("ETag", "\"v1\"")
                            .apply { if (range != null) setHeader("Content-Range", "bytes $from-$to/${original.size}") }
                            .setBody(Buffer().write(original, from.toInt(), fullLen))
                    }
                    if (from >= shrunk.size.toLong()) {
                        return MockResponse()
                            .setResponseCode(416)
                            .setHeader("ETag", "\"v2\"")
                            .setHeader("Content-Range", "bytes */${shrunk.size}")
                    }
                    val to = (range?.getOrNull(1)?.toLongOrNull() ?: (shrunk.size - 1L)).coerceAtMost(shrunk.size - 1L)
                    return MockResponse()
                        .setResponseCode(206)
                        .setHeader("ETag", "\"v2\"")
                        .setHeader("Content-Range", "bytes $from-$to/${shrunk.size}")
                        .setBody(Buffer().write(shrunk, from.toInt(), (to - from + 1).toInt()))
                }
            }

            val error = startAndWaitUntil(deadlineMs = 15_000L) { false }
            val exo = controller.playerForTest!!
            assertTrue("shrunken file ($shrunkSize B) must fail playback", error != null)
            assertEquals("0 ms buffered on shrunken file ($shrunkSize B)", 0L, exo.bufferedPosition)
            assertEquals(
                "must make zero extra GETs at EOF after the retry hits the shortened file (shrunkSize=$shrunkSize, requests=$requests)",
                3,
                requests.size,
            )
            controller.onStop()
        }
    }
}
