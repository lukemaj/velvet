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
import org.junit.Assert.assertNull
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
    private val heldGate = java.util.concurrent.CountDownLatch(1)
    private lateinit var db: VelvetDatabase
    private lateinit var store: PlaybackResumeStore
    private lateinit var controller: VelvetPlayerController

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path.orEmpty().startsWith("/held")) {
                    heldGate.await(10, java.util.concurrent.TimeUnit.SECONDS) // response headers held back
                }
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
        heldGate.countDown()
        ResumeSaveQueue.writeTimeoutMs = ResumeSaveQueue.DEFAULT_WRITE_TIMEOUT_MS
        controller.release()
        // A test must not leave a stuck write behind (cleanup belongs in finally).
        // Generous bound: a loaded parallel gate can delay the IO queue well beyond normal.
        val drained = runBlocking { kotlinx.coroutines.withTimeoutOrNull(15_000L) { ResumeSaveQueue.afterPendingWrites { true } } }
        assertEquals("save queue drained after the test", true, drained)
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
        startAndLoad(direct("b")) // the player holds only the requested start position, no picture yet
        controller.onStop() // Home before any frame was shown and without a viewer seek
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

        startAndLoad(direct("b")) // switch source; B shows no frame and the viewer does not seek
        controller.onStop()
        Thread.sleep(200); idle()
        // The switch re-saves A's outgoing position (same place, newer time); B saves nothing.
        assertEquals("still A's source", a?.source, record()?.source)
        assertEquals("still A's position", a?.positionMs, record()?.positionMs)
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
        // A source that never loads: a frame is shown, but the duration stays unknown, and the
        // viewer did not seek (only viewer-caused saves may carry the stored duration).
        controller.start(direct("b").copy(source = StreamSource.DirectHttp("http://127.0.0.1:9/b.mp4")))
        idle()
        showFirstFrame()
        controller.onStop()
        Thread.sleep(200); idle()
        assertEquals("no record with durationMs=0", seeded, record())
    }

    @Test
    fun firstEverPlaySeekOrRewindBeforeDurationIsKnownSavesPositionWithNullDuration() {
        // Issue #17 item 6: no stored row yet; viewer seeks/rewinds before duration is known and hits Home.
        assertNull(record())
        controller.start(direct("b").copy(source = StreamSource.DirectHttp("http://127.0.0.1:9/b.mp4")))
        idle()
        assertEquals(C.TIME_UNSET, controller.playerForTest!!.duration)
        controller.seekTo(12_000L)
        controller.seekTo(4_000L)
        controller.onStop()

        val saved = waitForRecord("first-ever play seek saved with null duration") { it != null }!!
        assertEquals(4_000L, saved.positionMs)
        assertNull("unknown duration must be stored as null, never 0", saved.durationMs)

        // Subsequent playback with resumeFromSaved=true resumes at that saved position.
        controller.start(direct("b").copy(resumeFromSaved = true))
        waitUntil("player built") { controller.playerForTest?.currentMediaItem != null }
        assertEquals(4_000L, controller.playerForTest!!.currentPosition)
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


    /** A DAO over the real one whose writes take [delayMs] (per call, by order) before applying. */
    private fun slowDao(vararg delayMs: Long, written: MutableList<Long>? = null): com.velvet.core.storage.PlaybackResumeDao {
        val realDao = db.playbackResumeDao()
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        return object : com.velvet.core.storage.PlaybackResumeDao by realDao {
            override suspend fun upsert(entity: com.velvet.core.storage.PlaybackResumeEntity) {
                val n = calls.getAndIncrement()
                kotlinx.coroutines.delay(delayMs.getOrElse(n) { delayMs.lastOrNull() ?: 0L })
                realDao.upsert(entity)
                written?.add(entity.positionMs)
            }
        }
    }

    private fun useStore(dao: com.velvet.core.storage.PlaybackResumeDao) {
        controller.release()
        controller = VelvetPlayerController(ApplicationProvider.getApplicationContext(), PlaybackResumeStore(dao))
    }

    @Test
    fun savesApplyInTheOrderTheViewerMadeThem() {
        val written = java.util.Collections.synchronizedList(mutableListOf<Long>())
        useStore(slowDao(400L, 0L, written = written)) // the first write (30 s) is slow
        startAndLoad(direct("b"))
        showFirstFrame()
        controller.seekTo(30_000L)
        controller.togglePlayPause() // pause at 30 s: saved
        controller.seekTo(0L) // rewind to the start
        controller.onStop() // leave: saved at 0
        waitUntil("both writes") { written.size >= 2 }
        assertEquals(listOf(30_000L, 0L), written.toList())
        assertEquals(0L, record()?.positionMs)
    }

    @Test
    fun destroyNeitherBlocksOnNorCancelsTheLastSave() {
        // The store stays busy until the test lets it go, which is only after release() returned.
        val storeFree = kotlinx.coroutines.CompletableDeferred<Unit>()
        val realDao = db.playbackResumeDao()
        useStore(object : com.velvet.core.storage.PlaybackResumeDao by realDao {
            override suspend fun upsert(entity: com.velvet.core.storage.PlaybackResumeEntity) {
                storeFree.await()
                realDao.upsert(entity)
            }
        })
        startAndLoad(direct("b"))
        showFirstFrame()
        controller.seekTo(0L) // rewound to the start
        controller.onStop() // the save is queued behind the busy store
        try {
            val started = System.nanoTime()
            controller.release() // onDestroy
            val releaseMs = (System.nanoTime() - started) / 1_000_000
            // The old code waited up to 500 ms for the save, then cancelled it.
            assertTrue("release did not wait for the save ($releaseMs ms)", releaseMs < 450)
        } finally {
            storeFree.complete(Unit) // never leave a stuck write in the shared queue
        }
        assertEquals(0L, waitForRecord("the last save lands") { it != null }?.positionMs)
    }

    @Test
    fun aSeekBeforeTheFirstFrameThenHomeSavesThatPosition() {
        startAndLoad(direct("b"))
        controller.seekTo(25_000L) // a viewer position, before any picture
        controller.onStop()
        assertEquals(25_000L, waitForRecord("save at 25 s") { it != null }?.positionMs)
    }

    @Test
    fun aViewerSeekBeforeThe404WinsOverTheRequestedStart() {
        runBlocking { store.save(seeded.copy(positionMs = 40_000L)) } // what Room would offer
        startAndLoad(gatedTorrent()) // no frame yet
        controller.seekTo(20_000L) // the viewer seeks before anything is shown
        pendingRecovery()()
        assertEquals(20_000L, controller.playerForTest!!.currentPosition)
    }

    @Test
    fun reopeningRightAfterLeavingStartsAtTheLastSave() {
        runBlocking { store.save(seeded.copy(positionMs = 30_000L, durationMs = 60_000L)) }
        useStore(slowDao(400L)) // the leave-time save is slow to land
        startAndLoad(direct("b"))
        showFirstFrame()
        controller.seekTo(5_000L)
        controller.onStop() // leave at 5 s (queued)
        controller.start(direct("b").copy(resumeFromSaved = true)) // reopen at once
        waitUntil("player built") { controller.playerForTest?.currentMediaItem != null }
        assertEquals("resumes at the last save, not the row before it", 5_000L, controller.playerForTest!!.currentPosition)
    }

    @Test
    fun aRewindBeforeTheDurationIsKnownIsSavedWithTheStoredDuration() {
        runBlocking { store.save(seeded.copy(positionMs = 30_000L, durationMs = 60_000L)) }
        // Resume at 30 s on a source whose response headers are held: the duration stays unknown.
        controller.start(direct("held").copy(resumeFromSaved = true))
        waitUntil("player built") { controller.playerForTest?.currentMediaItem != null }
        assertEquals(30_000L, controller.playerForTest!!.currentPosition)
        controller.seekTo(0L) // the viewer rewinds
        controller.onStop() // Home
        val saved = waitForRecord("save at 0") { it?.positionMs == 0L }!!
        assertEquals(0L, saved.positionMs)
        assertEquals("carries the stored duration, never 0", 60_000L, saved.durationMs)
    }

    @Test
    fun aStuckWriteCannotBlockLaterSaves() {
        ResumeSaveQueue.writeTimeoutMs = 300L
        val stuck = kotlinx.coroutines.CompletableDeferred<Unit>()
        ResumeSaveQueue.enqueue { stuck.await() } // never completes on its own
        try {
            startAndLoad(direct("b"))
            showFirstFrame()
            controller.seekTo(12_000L)
            controller.onStop()
            assertEquals(12_000L, waitForRecord("the later save lands") { it != null }?.positionMs)
        } finally {
            stuck.complete(Unit)
        }
    }

    @Test
    fun theProductionWriteTimeoutIsFiveSeconds() {
        assertEquals(5_000L, ResumeSaveQueue.DEFAULT_WRITE_TIMEOUT_MS)
    }

    @Test
    fun aResumeLookupGivesUpOnAStuckQueueAfterTwoSeconds() {
        runBlocking { store.save(seeded.copy(positionMs = 30_000L, durationMs = 60_000L)) }
        ResumeSaveQueue.writeTimeoutMs = 20_000L
        val stuck = kotlinx.coroutines.CompletableDeferred<Unit>()
        ResumeSaveQueue.enqueue { stuck.await() } // a write that does not finish
        try {
            controller.start(direct("b").copy(resumeFromSaved = true))
            // The deadline runs on the main looper's clock: advance it in 100 ms steps.
            var advancedMs = 0L
            val realDeadline = System.currentTimeMillis() + 10_000L
            while (controller.playerForTest?.currentMediaItem == null && System.currentTimeMillis() < realDeadline) {
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))
                advancedMs += 100
                Thread.sleep(10)
            }
            assertTrue("player built", controller.playerForTest?.currentMediaItem != null)
            assertTrue("lookup bounded (${advancedMs} ms of looper time)", advancedMs <= VelvetPlayerController.RESUME_LOOKUP_DEADLINE_MS + 600L)
            assertEquals("starts from what Room returns", 30_000L, controller.playerForTest!!.currentPosition)
        } finally {
            stuck.complete(Unit)
        }
    }

    @Test
    fun aStartWithTheCallersRecordUsesItsPositionWithoutReadingRoomAgain() {
        // Room now holds another source's row at 40 s; the caller already read A's row at 10 s.
        runBlocking { store.save(seeded.copy(source = StreamSource.DirectHttp(server.url("/b.mp4").toString()), positionMs = 40_000L)) }
        val callersRecord = seeded.copy(source = StreamSource.DirectHttp(server.url("/a.mp4").toString()), positionMs = 10_000L)
        controller.start(direct("a").copy(resumeFromSaved = true), callersRecord)
        waitUntil("player built") { controller.playerForTest?.currentMediaItem != null }
        assertEquals("/a.mp4", controller.playerForTest!!.currentMediaItem!!.localConfiguration!!.uri.path)
        assertEquals(10_000L, controller.playerForTest!!.currentPosition)
    }

    @Test
    fun theResumeLookupDeadlineIsTwoSeconds() {
        assertEquals(2_000L, VelvetPlayerController.RESUME_LOOKUP_DEADLINE_MS)
    }

    @Test
    fun aRecoveryWithResumeOffRestartsAtTheSessionStartNotRoom() {
        runBlocking { store.save(seeded.copy(positionMs = 40_000L)) } // a row for this content exists
        startAndLoad(gatedTorrent()) // resume off: this session starts at 0; nothing shown yet
        pendingRecovery()()
        assertEquals(0L, controller.playerForTest!!.currentPosition)
    }

    @Test
    fun aRecoveryWithResumeOnUsesTheSessionStartNotALaterRow() {
        runBlocking { store.save(seeded.copy(positionMs = 30_000L, durationMs = 60_000L)) }
        startAndLoad(gatedTorrent().copy(resumeFromSaved = true)) // starts at 30 s
        // Another player saves a different position for the content meanwhile.
        runBlocking { store.save(seeded.copy(positionMs = 50_000L, durationMs = 60_000L)) }
        pendingRecovery()() // 404 before the first frame
        assertEquals(30_000L, controller.playerForTest!!.currentPosition)
    }

    @Test
    fun aResumeRecordForAnotherContentOrSourceIsRejected() {
        runBlocking { store.save(seeded.copy(positionMs = 40_000L)) }
        val request = direct("a").copy(resumeFromSaved = true)
        val otherContent = seeded.copy(contentKey = "someone-else", source = request.source, positionMs = 10_000L)
        controller.start(request, otherContent)
        waitUntil("player built") { controller.playerForTest?.currentMediaItem != null }
        assertEquals("not the foreign record, and not Room", 0L, controller.playerForTest!!.currentPosition)

        val otherSource = seeded.copy(contentKey = request.contentKey, source = StreamSource.DirectHttp(server.url("/b.mp4").toString()), positionMs = 10_000L)
        controller.start(request, otherSource)
        waitUntil("player rebuilt") { controller.playerForTest?.currentMediaItem != null }
        assertEquals(0L, controller.playerForTest!!.currentPosition)
        assertEquals("/a.mp4", controller.playerForTest!!.currentMediaItem!!.localConfiguration!!.uri.path)
    }

    @Test
    fun anMkvIsReadThroughTheReadAheadBuffer() {
        // Matroska element headers are read a few bytes at a time; without the read-ahead buffer each
        // of those is its own network read (about one per byte of the index).
        val mkv = javaClass.getResourceAsStream("/media/black-16x16-120s.mkv")!!.readBytes()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")?.removePrefix("bytes=")?.split("-")
                val from = range?.getOrNull(0)?.toLongOrNull() ?: 0L
                val to = range?.getOrNull(1)?.toLongOrNull() ?: (mkv.size - 1L)
                return MockResponse().setResponseCode(if (range != null) 206 else 200)
                    .apply { if (range != null) setHeader("Content-Range", "bytes $from-$to/${mkv.size}") }
                    .setBody(Buffer().write(mkv, from.toInt(), (to - from + 1).toInt()))
            }
        }
        startAndLoad(direct("clip").copy(source = StreamSource.DirectHttp(server.url("/clip.mkv").toString())))
        val reads = controller.networkReadsForTest
        assertTrue("network reads for a ${mkv.size} B MKV: $reads", reads in 1..40)
    }

    @Test
    fun aStreamSwitchSavesTheOutgoingPositionFirst() {
        runBlocking { store.save(seeded.copy(positionMs = 30_000L, durationMs = 60_000L)) }
        startAndLoad(direct("a").copy(resumeFromSaved = true)) // resumes at 30 s
        showFirstFrame()
        controller.seekTo(5_000L) // the viewer rewinds to 5 s
        // Switch to another stream of the same video, resume on.
        controller.start(direct("b").copy(resumeFromSaved = true))
        waitUntil("new player built") { controller.playerForTest?.currentMediaItem?.localConfiguration?.uri?.path == "/b.mp4" }
        assertEquals(5_000L, controller.playerForTest!!.currentPosition)
    }

    @Test
    fun aStreamSwitchCarriesTheOutgoingPositionInMemoryWhenTheRoomSaveIsSlow() {
        runBlocking { store.save(seeded.copy(positionMs = 30_000L, durationMs = 60_000L)) }
        // The switch-time save takes 2.8 s (past the 2 s lookup deadline).
        val realDao = db.playbackResumeDao()
        val getCallsDuringSwitch = java.util.concurrent.atomic.AtomicInteger(0)
        val switchStarted = java.util.concurrent.atomic.AtomicBoolean(false)
        useStore(object : com.velvet.core.storage.PlaybackResumeDao by realDao {
            override suspend fun upsert(entity: com.velvet.core.storage.PlaybackResumeEntity) {
                if (switchStarted.get()) kotlinx.coroutines.delay(2_800L)
                realDao.upsert(entity)
            }

            override suspend fun getByContentKey(contentKey: String): com.velvet.core.storage.PlaybackResumeEntity? {
                if (switchStarted.get()) getCallsDuringSwitch.incrementAndGet()
                return realDao.getByContentKey(contentKey)
            }
        })

        startAndLoad(direct("a").copy(resumeFromSaved = true)) // resumes at 30 s
        showFirstFrame()
        controller.seekTo(5_000L) // rewind to 5 s

        switchStarted.set(true)
        controller.start(direct("b").copy(resumeFromSaved = true))
        // Advance the main looper clock in 100 ms steps: a Room lookup would hit its 2 s deadline
        // before the 2.8 s save lands and fall back to the stale 30 s row.
        var advancedMs = 0L
        val realDeadline = System.currentTimeMillis() + 10_000L
        while (
            controller.playerForTest?.currentMediaItem?.localConfiguration?.uri?.path != "/b.mp4" &&
            System.currentTimeMillis() < realDeadline
        ) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))
            advancedMs += 100
            Thread.sleep(10)
        }
        assertEquals("/b.mp4", controller.playerForTest?.currentMediaItem?.localConfiguration?.uri?.path)
        assertEquals("new stream starts at the carried 5 s position", 5_000L, controller.playerForTest!!.currentPosition)
        assertEquals("no Room read during same-content switch", 0, getCallsDuringSwitch.get())
        assertTrue("built without waiting on the 2 s lookup deadline (${advancedMs} ms)", advancedMs < VelvetPlayerController.RESUME_LOOKUP_DEADLINE_MS)
        // The outgoing save still lands in Room in the background.
        assertEquals(5_000L, waitForRecord("background save lands at 5 s") { it?.positionMs == 5_000L }?.positionMs)
    }

    @Test
    fun aSwitchToDifferentContentReadsItsOwnRoomRecord() {
        runBlocking {
            store.save(seeded.copy(contentKey = "movie-a", positionMs = 30_000L, durationMs = 60_000L))
            store.save(seeded.copy(contentKey = "movie-b", positionMs = 42_000L, durationMs = 60_000L))
        }
        startAndLoad(direct("a", key = "movie-a").copy(resumeFromSaved = true))
        showFirstFrame()
        controller.seekTo(5_000L)
        controller.start(direct("b", key = "movie-b").copy(resumeFromSaved = true))
        waitUntil("movie-b built") { controller.playerForTest?.currentMediaItem?.localConfiguration?.uri?.path == "/b.mp4" }
        assertEquals("other content uses its own Room position", 42_000L, controller.playerForTest!!.currentPosition)
    }

    @Test
    fun aCarriedPositionSurvivesConsecutiveSwitchesBeforeTheFirstFrame() {
        runBlocking { store.save(seeded.copy(positionMs = 30_000L, durationMs = 60_000L)) }
        val realDao = db.playbackResumeDao()
        val getCallsDuringSwitches = java.util.concurrent.atomic.AtomicInteger(0)
        val switchesStarted = java.util.concurrent.atomic.AtomicBoolean(false)
        useStore(object : com.velvet.core.storage.PlaybackResumeDao by realDao {
            override suspend fun upsert(entity: com.velvet.core.storage.PlaybackResumeEntity) {
                if (switchesStarted.get()) kotlinx.coroutines.delay(2_800L)
                realDao.upsert(entity)
            }

            override suspend fun getByContentKey(contentKey: String): com.velvet.core.storage.PlaybackResumeEntity? {
                if (switchesStarted.get()) getCallsDuringSwitches.incrementAndGet()
                return realDao.getByContentKey(contentKey)
            }
        })

        startAndLoad(direct("a").copy(resumeFromSaved = true)) // resumes at 30 s
        showFirstFrame()
        controller.seekTo(5_000L) // rewind to 5 s

        switchesStarted.set(true)
        // First switch: opens at 5 s while the 2.8 s Room write is still pending.
        controller.start(direct("b").copy(resumeFromSaved = true))
        waitUntil("second source built") { controller.playerForTest?.currentMediaItem?.localConfiguration?.uri?.path == "/b.mp4" }
        assertEquals(5_000L, controller.playerForTest!!.currentPosition)

        // Second consecutive switch BEFORE source B shows a first frame: third source must still
        // open at 5 s (not fall back to the stale 30 s Room row after the 2 s lookup deadline).
        controller.start(direct("c").copy(resumeFromSaved = true))
        var advancedMs = 0L
        val realDeadline = System.currentTimeMillis() + 10_000L
        while (
            controller.playerForTest?.currentMediaItem?.localConfiguration?.uri?.path != "/c.mp4" &&
            System.currentTimeMillis() < realDeadline
        ) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))
            advancedMs += 100
            Thread.sleep(10)
        }
        assertEquals("/c.mp4", controller.playerForTest?.currentMediaItem?.localConfiguration?.uri?.path)
        assertEquals("third source keeps the carried 5 s position", 5_000L, controller.playerForTest!!.currentPosition)
        assertEquals("no Room reads during consecutive same-content switches", 0, getCallsDuringSwitches.get())
        assertTrue("built without waiting on the 2 s deadline (${advancedMs} ms)", advancedMs < VelvetPlayerController.RESUME_LOOKUP_DEADLINE_MS)

        // Once source C shows a frame and moves to 12 s, a later switch carries 12 s.
        waitUntil("source C duration") { (controller.playerForTest?.duration ?: C.TIME_UNSET) > 0L }
        showFirstFrame()
        controller.seekTo(12_000L)
        controller.start(direct("d").copy(resumeFromSaved = true))
        waitUntil("fourth source built") { controller.playerForTest?.currentMediaItem?.localConfiguration?.uri?.path == "/d.mp4" }
        assertEquals(12_000L, controller.playerForTest!!.currentPosition)
    }
}

