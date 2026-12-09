package com.velvet.player

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Timeline
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.PlaybackResumeRecord
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.StreamSource
import com.velvet.core.storage.PlaybackResumeStore
import com.velvet.core.storage.VelvetDatabase
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Resume saving, resume lookup and expired-URL recovery through the real controller, against a
 * local server that serves a synthetic 60 s clip (so the player learns a real duration).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ResumeAndRecoveryTest {
    private val clip = javaClass.getResourceAsStream("/media/black-16x16-60s.mp4")!!.readBytes()
    private val hash = "a".repeat(40)
    private lateinit var server: MockWebServer
    /** While set, torrent resolution (POST /create) is held open: a recovery stays pending. */
    @Volatile private var createGate: java.util.concurrent.CountDownLatch? = null
    private lateinit var db: VelvetDatabase
    private lateinit var store: PlaybackResumeStore
    private lateinit var controller: VelvetPlayerController

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path.orEmpty().substringBefore('?').endsWith("/create")) {
                    createGate?.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    return MockResponse().setBody("{}")
                }
                val range = request.getHeader("Range")?.removePrefix("bytes=")?.split("-")
                val from = range?.getOrNull(0)?.toLongOrNull() ?: 0L
                val to = range?.getOrNull(1)?.toLongOrNull() ?: (clip.size - 1L)
                val body = Buffer().write(clip, from.toInt(), (to - from + 1).toInt())
                return MockResponse().setResponseCode(if (range != null) 206 else 200)
                    .setHeader("Content-Type", "video/mp4")
                    .apply { if (range != null) setHeader("Content-Range", "bytes $from-$to/${clip.size}") }
                    .setBody(body)
            }
        }
        server.start()
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, VelvetDatabase::class.java).allowMainThreadQueries().build()
        store = PlaybackResumeStore(db.playbackResumeDao())
        controller = VelvetPlayerController(context, store)
    }

    @After
    fun tearDown() {
        controller.release()
        db.close()
        server.shutdown()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000L
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
            idle()
            Thread.sleep(10)
        }
    }

    private fun direct(name: String, key: String = "content") = PlaybackRequest(
        fixtureId = name, contentKey = key,
        source = StreamSource.DirectHttp(server.url("/$name.mp4").toString()),
        resumeFromSaved = false, telemetryEnabled = false,
    )

    private fun torrent(key: String = "content", resume: Boolean = false) = PlaybackRequest(
        fixtureId = "torrent", contentKey = key,
        source = StreamSource.RemoteTorrent(infoHash = hash, fileIdx = 0),
        serverConfig = RemoteServerConfig.parse(server.url("/").toString().trimEnd('/')).getOrThrow(),
        resumeFromSaved = resume, telemetryEnabled = false,
    )

    /** A torrent with sources: resolution goes through POST /create, which [createGate] can hold open. */
    private fun gatedTorrent() = torrent().copy(source = StreamSource.RemoteTorrent(infoHash = hash, fileIdx = 0, sources = listOf("dht:$hash")))

    /**
     * Triggers an expired-URL recovery held open at URL resolution; returns the release action.
     * The recovery is applied when the player's media item is replaced (status text is not a
     * reliable signal: the player's own state events overwrite it).
     */
    private fun pendingRecovery(): () -> Unit {
        val before = controller.playerForTest!!.currentMediaItem
        val gate = java.util.concurrent.CountDownLatch(1)
        createGate = gate
        controller.playerListenerForTest.onPlayerError(expired404())
        idle()
        assertTrue("recovery still pending", controller.playerForTest!!.currentMediaItem === before)
        return {
            gate.countDown()
            waitUntil("recovery applied") { controller.playerForTest!!.currentMediaItem !== before }
            createGate = null
        }
    }

    private fun startAndLoad(request: PlaybackRequest) {
        controller.start(request)
        waitUntil("duration") { (controller.playerForTest?.duration ?: C.TIME_UNSET) > 0L }
    }

    private fun showFirstFrame() {
        val eventTime = AnalyticsListener.EventTime(0L, Timeline.EMPTY, 0, null, 0L, Timeline.EMPTY, 0, null, 0L, 0L)
        controller.analyticsListenerForTest.onAudioPositionAdvancing(eventTime, System.currentTimeMillis())
        controller.onHardwareFrameRendered(controller.playerGenerationForTest, System.nanoTime())
        idle()
    }

    private fun record(key: String = "content") = runBlocking { store.get(key) }

    private fun expired404() = PlaybackException(
        "gone",
        HttpDataSource.InvalidResponseCodeException(404, "Not Found", null, emptyMap(), DataSpec(Uri.parse(server.url("/x").toString())), ByteArray(0)),
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
    )

    private fun pcmFailure() = PlaybackException(
        "sink",
        AudioSink.InitializationException(0, 48_000, 0, 0, 0, Format.Builder().build(), false, null),
        PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
    )

    private val seeded = PlaybackResumeRecord(
        contentKey = "content", source = StreamSource.DirectHttp("http://127.0.0.1:9/other.mp4"),
        positionMs = 2_640_000L, durationMs = 3_000_000L, updatedAtMs = 1L,
    )

    @Test
    fun nothingIsSavedBeforeTheFirstVisibleFrameThenSavesStampNow() {
        runBlocking { store.save(seeded) }
        startAndLoad(direct("b"))
        controller.seekTo(10_000L) // a start position, but no picture yet
        controller.onStop() // Home before any frame was shown
        Thread.sleep(200); idle()
        assertEquals("record untouched", seeded, record())

        startAndLoad(direct("b"))
        controller.seekTo(10_000L)
        showFirstFrame()
        val before = System.currentTimeMillis()
        controller.onStop()
        waitUntil("save") { record()?.updatedAtMs != 1L }
        val saved = record()!!
        assertEquals(10_000L, saved.positionMs)
        assertEquals(60_000L, saved.durationMs)
        assertTrue("stamped now", saved.updatedAtMs >= before)
        assertEquals("the stream URL is not stored", null, saved.lastResolvedUrl)
    }

    @Test
    fun aSourceSwitchDisarmsSavingUntilTheNewSourceShowsAFrame() {
        startAndLoad(direct("a"))
        showFirstFrame()
        controller.seekTo(44_000L)
        controller.togglePlayPause() // pause saves A at 44 s
        waitUntil("A saved") { record()?.positionMs == 44_000L }
        val a = record()

        startAndLoad(direct("b")) // switch source; B shows no frame
        controller.seekTo(10_000L)
        controller.onStop()
        Thread.sleep(200); idle()
        assertEquals("A's record unchanged", a, record())
    }

    @Test
    fun anExpiredUrlRecoveryBeforeTheFirstFrameWritesNothing() {
        runBlocking { store.save(seeded) }
        startAndLoad(gatedTorrent())
        pendingRecovery()()
        Thread.sleep(200); idle()
        assertEquals("no write before a frame, never duration 0", seeded, record())
    }

    @Test
    fun aResumeLookupGivesThePositionButTheRequestedSourceGivesTheUrl() {
        // Saved on another source of the same content, with that source's stream URL.
        runBlocking {
            store.save(seeded.copy(positionMs = 30_000L, lastResolvedUrl = server.url("/stale-other.mp4").toString()))
        }
        controller.start(torrent(resume = true))
        waitUntil("player built") { controller.playerForTest?.currentMediaItem != null }
        val exo = controller.playerForTest!!
        assertEquals("/$hash/0", exo.currentMediaItem!!.localConfiguration!!.uri.path)
        assertEquals(30_000L, exo.currentPosition)
    }

    @Test
    fun recoveryAndALaterPcmRetryKeepTheViewersPauseAndSubtitles() {
        startAndLoad(gatedTorrent())
        controller.togglePlayPause()
        assertFalse(controller.playerForTest!!.playWhenReady)

        val release = pendingRecovery()
        controller.setSubtitlesEnabled(true) // while recovery is pending
        release()
        assertFalse("still paused", controller.playerForTest!!.playWhenReady)
        assertTrue("subtitles still on", controller.uiState.value.subtitlesEnabled)

        // An explicit text track chosen on the recovered player.
        val text = TrackGroup(Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_TX3G).setLanguage("pl").build())
        val selector = controller.trackSelectorForTest!!
        selector.parameters = selector.buildUponParameters().addOverride(TrackSelectionOverride(text, 0)).build()

        controller.playerListenerForTest.onPlayerError(pcmFailure())
        idle()
        val rebuilt = controller.trackSelectorForTest!!
        assertTrue("a new player", rebuilt !== selector)
        assertFalse("still paused after PCM retry", controller.playerForTest!!.playWhenReady)
        assertFalse("subtitles on", rebuilt.parameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT))
        assertEquals("explicit text track kept", TrackSelectionOverride(text, 0), rebuilt.parameters.overrides[text])
    }

    @Test
    fun anUnknownDurationIsNeverSaved() {
        runBlocking { store.save(seeded) }
        // A source that never loads: a frame is shown, but the duration stays unknown.
        controller.start(direct("b").copy(source = StreamSource.DirectHttp("http://127.0.0.1:9/b.mp4")))
        idle()
        controller.seekTo(10_000L)
        showFirstFrame()
        controller.onStop()
        Thread.sleep(200); idle()
        assertEquals("no record with durationMs=0", seeded, record())
    }

    @Test
    fun aSeekWhileRecoveryResolvesWinsOverThePositionAtThe404() {
        startAndLoad(gatedTorrent())
        controller.seekTo(5_000L)
        val release = pendingRecovery() // recovery captures 5 s, then resolves
        controller.seekTo(30_000L) // the viewer seeks while the fresh URL resolves
        release()
        assertEquals(30_000L, controller.playerForTest!!.currentPosition)
    }

    private fun waitForRecord(what: String, condition: (PlaybackResumeRecord?) -> Boolean): PlaybackResumeRecord? {
        waitUntil(what) { condition(record()) }
        return record()
    }

    @Test
    fun recoveryPersistsTheLatestViewerPosition() {
        startAndLoad(gatedTorrent())
        showFirstFrame()
        controller.seekTo(5_000L)
        val release = pendingRecovery() // 404 at 5 s
        controller.seekTo(30_000L) // the viewer seeks while the fresh URL resolves
        release()
        assertEquals(30_000L, waitForRecord("save at 30 s") { it?.positionMs == 30_000L }?.positionMs)
    }

    @Test
    fun aSeekToTheStartDuringRecoveryResumesAndSavesAtZero() {
        startAndLoad(gatedTorrent())
        showFirstFrame()
        controller.seekTo(20_000L)
        val release = pendingRecovery()
        controller.seekTo(0L) // back to the start: 0 is a position, not "none"
        release()
        assertEquals(0L, controller.playerForTest!!.currentPosition)
        assertEquals(0L, waitForRecord("save at 0") { it != null }?.positionMs)
    }

    @Test
    fun aRewindToTheStartIsSavedAtZero() {
        startAndLoad(direct("b"))
        controller.seekTo(30_000L)
        showFirstFrame()
        controller.seekTo(0L)
        controller.onStop()
        assertEquals(0L, waitForRecord("save at 0") { it != null }?.positionMs)
    }

    @Test
    fun releaseWaitsForTheLastSaveBeforeTheStoreCloses() {
        val written = java.util.concurrent.atomic.AtomicBoolean(false)
        val realDao = db.playbackResumeDao()
        val slowDao = object : com.velvet.core.storage.PlaybackResumeDao by realDao {
            override suspend fun upsert(entity: com.velvet.core.storage.PlaybackResumeEntity) {
                kotlinx.coroutines.delay(300)
                realDao.upsert(entity)
                written.set(true)
            }
        }
        controller.release()
        controller = VelvetPlayerController(ApplicationProvider.getApplicationContext(), PlaybackResumeStore(slowDao))
        startAndLoad(direct("b"))
        showFirstFrame()
        controller.seekTo(10_000L)
        controller.onStop() // Home: the save starts
        controller.release() // onDestroy right after: the store closes next
        assertTrue("the last save finished before release returned", written.get())
    }
}
