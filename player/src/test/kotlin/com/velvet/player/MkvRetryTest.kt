package com.velvet.player

import android.content.Context
import android.os.Looper
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.StreamSource
import com.velvet.core.storage.PlaybackResumeStore
import com.velvet.core.storage.VelvetDatabase
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Real ExoPlayer + a local HTTP server that fails one range request: Media3's own load retry path
 * (ProgressiveMediaPeriod/Loader), not a fake extractor.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MkvRetryTest {
    private var mkv = javaClass.getResourceAsStream("/media/black-16x16-120s.mkv")!!.readBytes()
    private lateinit var server: MockWebServer
    private lateinit var db: VelvetDatabase
    private lateinit var controller: VelvetPlayerController
    private val requests = java.util.Collections.synchronizedList(mutableListOf<String>())

    /** Fails the request number [failRequest] (1-based) with [failure], once. */
    private fun serve(failRequest: Int, failure: () -> MockResponse) {
        val count = java.util.concurrent.atomic.AtomicInteger(0)
        val failed = AtomicBoolean(false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")?.removePrefix("bytes=")?.split("-")
                val from = range?.getOrNull(0)?.toLongOrNull() ?: 0L
                requests += "from=$from"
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
    }

    private fun play(deadlineMs: Long = 15_000L): Pair<PlaybackException?, Long> {
        var error: PlaybackException? = null
        controller.start(PlaybackRequest("mkv", "mkv", StreamSource.DirectHttp(server.url("/clip.mkv").toString()), resumeFromSaved = false, telemetryEnabled = false))
        shadowOf(Looper.getMainLooper()).idle()
        controller.playerForTest!!.addListener(object : Player.Listener {
            override fun onPlayerError(e: PlaybackException) { error = e }
        })
        val end = System.currentTimeMillis() + deadlineMs
        while (error == null && (controller.playerForTest?.duration ?: -1L) <= 0L && System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(200))
            Thread.sleep(20)
        }
        // Let a few more loads happen after the duration is known (samples are committed then).
        repeat(20) { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(200)); Thread.sleep(20) }
        return error to (controller.playerForTest?.duration ?: -1L)
    }

    private fun describe(e: Throwable?): String {
        val sb = StringBuilder(); var t = e
        while (t != null) { sb.append(t.javaClass.name).append(": ").append(t.message).append('\n'); t.stackTrace.take(12).forEach { sb.append("    at ").append(it).append('\n') }; t = t.cause }
        return sb.toString()
    }

    @Test
    fun aFailedCuesRequestIsRetriedWithoutANullFormat() {
        // Request 2 is the Cues fetch (byte 4237) after the header.
        serve(failRequest = 2) { MockResponse().setResponseCode(503) }
        val (error, duration) = play()
        assertNull("no playback error after the retry:\n" + describe(error), error)
        assertTrue("prepared with a duration", duration > 0L)
        org.junit.Assert.assertEquals(listOf("from=0", "from=4237", "from=588", "from=4237", "from=588"), requests.take(5))
    }

    @Test
    fun aServerErrorOnTheCuesRequestIsRetriedOnATwoTrackMkv() {
        mkv = javaClass.getResourceAsStream("/media/av-16x16-120s.mkv")!!.readBytes()
        serve(failRequest = 2) { MockResponse().setResponseCode(500) }
        val (error, duration) = play()
        assertNull("no playback error after the retry:\n" + describe(error), error)
        assertTrue("prepared with a duration", duration > 0L)
        org.junit.Assert.assertEquals("both tracks prepared", 2, controller.playerForTest!!.currentTracks.groups.size)
        org.junit.Assert.assertEquals(listOf("from=0", "from=131544", "from=765", "from=131544", "from=765"), requests.take(5))
    }

    @Test
    fun aHeaderTimeoutOnTheCuesRequestIsRetried() {
        // Response headers held past OkHttp's 30 s read timeout: open() throws a timeout.
        serve(failRequest = 2) { MockResponse().setHeadersDelay(31, java.util.concurrent.TimeUnit.SECONDS).setResponseCode(206) }
        val (error, duration) = play(deadlineMs = 50_000L)
        assertNull("no playback error after the retry:\n" + describe(error), error)
        assertTrue("prepared with a duration", duration > 0L)
    }
}
