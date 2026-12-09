package com.velvet.tv

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.PlaybackResumeRecord
import com.velvet.core.model.StreamSource
import com.velvet.core.storage.DebugConfigStore
import com.velvet.core.storage.PlaybackResumeStore
import com.velvet.core.storage.SubtitleChoice
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * Subtitle on/off survives a process-death relaunch (no stream extras, resume from Room).
 * SDK 29: Robolectric's Activity.getDisplay() (API 30+) throws during onCreate; on API 29 the
 * activity reads the display through WindowManager.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class SubtitleRelaunchTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @org.junit.After
    fun restoreStores() = AppStores.restoreAfterTest()

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000L
        while (!condition() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
    }

    private fun prepareLine(): String? =
        ShadowLog.getLogsForTag("VelvetTelemetry").map { it.msg }.lastOrNull { it.startsWith("PREPARE ") }

    private fun seedResume(positionMs: Long) {
        val resume = PlaybackResumeStore.create(context)
        runBlocking {
            resume.save(PlaybackResumeRecord("fx", StreamSource.DirectHttp("http://127.0.0.1:9/fx.mp4"), positionMs, 60_000L, 1L))
        }
        resume.close()
    }

    @Test
    fun anExplicitStartAndAToggleAreSavedForTheContent() {
        val intent = Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_STREAM_URL, "http://127.0.0.1:9/fx.mp4")
            .putExtra(MainActivity.EXTRA_CONTENT_KEY, "fx")
            .putExtra(MainActivity.EXTRA_SUBTITLES_ENABLED, true)
            .putExtra(MainActivity.EXTRA_SUBTITLE_LANG, "pl")
        val activity = Robolectric.buildActivity(MainActivity::class.java, intent).setup().get()
        val store = DebugConfigStore(context)
        assertEquals(SubtitleChoice(true, "pl"), store.getSubtitleChoice("fx"))

        waitFor { activity.controller.uiState.value.subtitlesEnabled }
        activity.onKeyDown(KeyEvent.KEYCODE_DPAD_UP, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP))
        assertEquals(SubtitleChoice(false, "pl"), store.getSubtitleChoice("fx"))
    }

    @Test
    fun aRelaunchRestoresTheSavedSubtitleChoice() {
        DebugConfigStore(context).apply {
            saveLastContentKey("fx")
            saveSubtitleChoice("fx", enabled = true, language = "pl")
        }
        seedResume(20_000L)

        val activity = Robolectric.buildActivity(MainActivity::class.java, Intent(context, MainActivity::class.java)).setup().get()
        waitFor { prepareLine() != null }

        assertTrue("subtitles restored on", activity.controller.uiState.value.subtitlesEnabled)
        val prepare = prepareLine().orEmpty()
        assertTrue(prepare, prepare.contains("subs=true subLang=pl"))
    }

    @Test
    fun aRecreatedActivityResumesWithTheSavedChoiceNotTheLaunchDefaults() {
        val intent = Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_STREAM_URL, "http://127.0.0.1:9/fx.mp4")
            .putExtra(MainActivity.EXTRA_CONTENT_KEY, "fx")
            .putExtra(MainActivity.EXTRA_SUBTITLES_ENABLED, true)
            .putExtra(MainActivity.EXTRA_SUBTITLE_LANG, "pl")
        val launched = Robolectric.buildActivity(MainActivity::class.java, intent).setup()
        waitFor { launched.get().controller.uiState.value.subtitlesEnabled }
        // The viewer turns subtitles off and watches to 20 s; then the activity is recreated.
        launched.get().onKeyDown(KeyEvent.KEYCODE_DPAD_UP, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP))
        seedResume(20_000L)
        ShadowLog.clear()

        launched.recreate()
        waitFor { prepareLine() != null }

        val prepare = prepareLine().orEmpty()
        assertTrue(prepare, prepare.contains("subs=false subLang=pl"))
        assertTrue(prepare, prepare.contains("startPosMs=20000"))
    }

    @Test
    fun aRecreateWithNoSavedPositionRestartsTheLaunchIntentWithTheViewersSubtitles() {
        val intent = Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_STREAM_URL, "http://127.0.0.1:9/fx.mp4")
            .putExtra(MainActivity.EXTRA_CONTENT_KEY, "fx")
            .putExtra(MainActivity.EXTRA_SUBTITLES_ENABLED, true)
            .putExtra(MainActivity.EXTRA_SUBTITLE_LANG, "pl")
        val launched = Robolectric.buildActivity(MainActivity::class.java, intent).setup()
        waitFor { launched.get().controller.uiState.value.subtitlesEnabled }
        launched.get().onKeyDown(KeyEvent.KEYCODE_DPAD_UP, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP))
        ShadowLog.clear()

        launched.recreate() // no Room row: nothing was shown yet
        waitFor { prepareLine() != null }

        val prepare = prepareLine().orEmpty()
        assertTrue(prepare, prepare.contains("subs=false subLang=pl"))
        assertTrue(prepare, prepare.contains("startPosMs=0"))
    }

    @Test
    fun aRecreatedActivityKeepsItsOwnSourceNotAnotherSourcesRoomRow() {
        val intent = Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_STREAM_URL, "http://127.0.0.1:9/a.mp4")
            .putExtra(MainActivity.EXTRA_CONTENT_KEY, "fx")
        val launched = Robolectric.buildActivity(MainActivity::class.java, intent).setup()
        waitFor { prepareLine() != null }
        // Meanwhile the content's Room row belongs to another source (B) at 20 s.
        val resume = PlaybackResumeStore.create(context)
        runBlocking {
            resume.save(PlaybackResumeRecord("fx", StreamSource.DirectHttp("http://127.0.0.1:9/b.mp4"), 20_000L, 60_000L, 1L))
        }
        resume.close()
        ShadowLog.clear()

        launched.recreate()
        waitFor { prepareLine() != null }

        val prepare = prepareLine().orEmpty()
        assertTrue(prepare, prepare.contains("stream=" + com.velvet.core.model.TelemetryRedactor.redactUrl("http://127.0.0.1:9/a.mp4")))
        assertTrue("position from Room: $prepare", prepare.contains("startPosMs=20000"))
    }

    @Test
    fun savedStateKeepsOnlyVelvetsOwnExtras() {
        val intent = Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_STREAM_URL, "http://127.0.0.1:9/a.mp4")
            .putExtra(MainActivity.EXTRA_CONTENT_KEY, "fx")
            .putExtra("com.example.FOREIGN_BLOB", ByteArray(64 * 1024))
            .putExtra("android.intent.extra.REFERRER_NAME", "launcher")
        val launched = Robolectric.buildActivity(MainActivity::class.java, intent).setup()
        val out = android.os.Bundle()
        launched.saveInstanceState(out)
        val kept = out.getBundle(MainActivity.STATE_PLAYING_EXTRAS)!!.keySet()
        org.junit.Assert.assertEquals(setOf(MainActivity.EXTRA_STREAM_URL, MainActivity.EXTRA_CONTENT_KEY), kept)
    }

    @Test
    fun aRecreatedActivityKeepsAManuallyEnteredStream() {
        val launched = Robolectric.buildActivity(MainActivity::class.java, Intent(context, MainActivity::class.java)).setup()
        val root = launched.get().window.decorView
        fun <T : android.view.View> all(view: android.view.View, type: Class<T>): List<T> =
            (if (type.isInstance(view)) listOf(type.cast(view)!!) else emptyList()) +
                ((view as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).flatMap { all(g.getChildAt(it), type) } } ?: emptyList())
        val inputs = all(root, android.widget.EditText::class.java)
        inputs[1].setText("http://127.0.0.1:9/manual.mp4") // [0] server URL, [1] stream URL
        all(root, android.widget.Button::class.java).single { it.text == "Play Stream" }.performClick()
        waitFor { prepareLine() != null }
        ShadowLog.clear()

        launched.recreate()
        waitFor { prepareLine() != null }

        val prepare = prepareLine().orEmpty()
        assertTrue(prepare, prepare.contains("stream=" + com.velvet.core.model.TelemetryRedactor.redactUrl("http://127.0.0.1:9/manual.mp4")))
    }

    @Test
    fun theVideoPlaneSitsInAnAspectRatioFrame() {
        val activity = Robolectric.buildActivity(MainActivity::class.java, Intent(context, MainActivity::class.java)).setup().get()
        fun find(view: android.view.View): android.view.SurfaceView? =
            view as? android.view.SurfaceView ?: (view as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        val surface = find(activity.window.decorView)!!
        val frame = surface.parent as androidx.media3.ui.AspectRatioFrameLayout
        org.junit.Assert.assertEquals(androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT, frame.resizeMode)
    }

    @Test
    fun destroyingTheActivityLeavesTheSharedResumeStoreOpen() {
        // The process store is an in-memory database the test can inspect.
        val db = androidx.room.Room.inMemoryDatabaseBuilder(context, com.velvet.core.storage.VelvetDatabase::class.java)
            .allowMainThreadQueries().build()
        AppStores.useForTest(context, PlaybackResumeStore(db.playbackResumeDao(), ownedDatabase = db))
        runBlocking { AppStores.resumeStore(context).get("warm-up") } // Room opens lazily on first use
        org.junit.Assert.assertTrue(db.isOpen)

        Robolectric.buildActivity(MainActivity::class.java, Intent(context, MainActivity::class.java)).setup().pause().stop().destroy()

        // Queued saves outlive the activity, so onDestroy must not close the per-process store.
        org.junit.Assert.assertTrue("shared store still open after onDestroy", db.isOpen)
    }

    @Test
    fun aRelaunchRightAfterASourceSwitchPlaysTheNewSource() {
        // The process store is slow to write, so the switch's save is still queued at relaunch.
        val db = androidx.room.Room.inMemoryDatabaseBuilder(context, com.velvet.core.storage.VelvetDatabase::class.java)
            .allowMainThreadQueries().build()
        val dao = db.playbackResumeDao()
        val slow = object : com.velvet.core.storage.PlaybackResumeDao by dao {
            override suspend fun upsert(entity: com.velvet.core.storage.PlaybackResumeEntity) {
                kotlinx.coroutines.delay(600)
                dao.upsert(entity)
            }
        }
        AppStores.useForTest(context, PlaybackResumeStore(slow, ownedDatabase = db))
        runBlocking { // the content's row is on source A
            PlaybackResumeStore(dao).save(PlaybackResumeRecord("fx", StreamSource.DirectHttp("http://127.0.0.1:9/a.mp4"), 40_000L, 60_000L, 1L))
        }

        // The viewer switches to source B, seeks (a viewer position) and leaves.
        val intent = Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_STREAM_URL, "http://127.0.0.1:9/b.mp4")
            .putExtra(MainActivity.EXTRA_CONTENT_KEY, "fx")
        val first = Robolectric.buildActivity(MainActivity::class.java, intent).setup()
        first.get().onKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT))
        first.pause().stop()
        ShadowLog.clear()

        // The app is relaunched at once with no stream extras: it resumes the content from Room.
        Robolectric.buildActivity(MainActivity::class.java, Intent(context, MainActivity::class.java)).setup()
        waitFor { prepareLine() != null }
        val prepare = prepareLine().orEmpty()
        assertTrue(prepare, prepare.contains("stream=" + com.velvet.core.model.TelemetryRedactor.redactUrl("http://127.0.0.1:9/b.mp4")))
    }

    @Test
    fun aTestStoreIsClosedAndThePreviousStoreRestored() {
        val before = AppStores.resumeStore(context)
        val db = androidx.room.Room.inMemoryDatabaseBuilder(context, com.velvet.core.storage.VelvetDatabase::class.java)
            .allowMainThreadQueries().build()
        val testStore = PlaybackResumeStore(db.playbackResumeDao(), ownedDatabase = db)
        AppStores.useForTest(context, testStore)
        runBlocking { AppStores.resumeStore(context).get("warm-up") }
        AppStores.restoreAfterTest()
        org.junit.Assert.assertFalse("test store closed", db.isOpen)
        org.junit.Assert.assertSame("previous store back", before, AppStores.resumeStore(context))
    }

    /** Slow storage: blocks an IO thread (as a slow Room open would), not the caller's dispatcher. */
    private suspend fun slowIo(ms: Long) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Thread.sleep(ms) }

    private fun record(key: String, url: String, positionMs: Long) =
        PlaybackResumeRecord(key, StreamSource.DirectHttp(url), positionMs, 60_000L, 1L)

    /** An in-memory process store whose reads can be shaped by [read]. */
    private fun useStore(read: suspend (com.velvet.core.storage.PlaybackResumeDao, Int) -> com.velvet.core.storage.PlaybackResumeEntity?): com.velvet.core.storage.PlaybackResumeDao {
        val db = androidx.room.Room.inMemoryDatabaseBuilder(context, com.velvet.core.storage.VelvetDatabase::class.java)
            .allowMainThreadQueries().build()
        val dao = db.playbackResumeDao()
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        val shaped = object : com.velvet.core.storage.PlaybackResumeDao by dao {
            override suspend fun getByContentKey(contentKey: String) = read(dao, calls.getAndIncrement())
        }
        AppStores.useForTest(context, PlaybackResumeStore(shaped, ownedDatabase = db))
        return dao
    }

    @Test
    fun aRelaunchUsesOneRecordForSourceAndPosition() {
        // The first read sees source A at 10 s; any later read would see source B at 40 s.
        val dao = useStore { d, n -> d.getByContentKey(if (n == 0) "rowA" else "rowB")?.copy(contentKey = "fx") }
        runBlocking {
            PlaybackResumeStore(dao).save(record("rowA", "http://127.0.0.1:9/a.mp4", 10_000L))
            PlaybackResumeStore(dao).save(record("rowB", "http://127.0.0.1:9/b.mp4", 40_000L))
        }
        DebugConfigStore(context).saveLastContentKey("fx")
        Robolectric.buildActivity(MainActivity::class.java, Intent(context, MainActivity::class.java)).setup()
        waitFor { prepareLine() != null }
        val prepare = prepareLine().orEmpty()
        assertTrue(prepare, prepare.contains("stream=" + com.velvet.core.model.TelemetryRedactor.redactUrl("http://127.0.0.1:9/a.mp4")))
        assertTrue(prepare, prepare.contains("startPosMs=10000"))
    }

    @Test
    fun aRelaunchLookupThatFinishesAfterOnStopStartsNothing() {
        val dao = useStore { d, _ -> slowIo(800); d.getByContentKey("fx") }
        runBlocking { PlaybackResumeStore(dao).save(record("fx", "http://127.0.0.1:9/a.mp4", 10_000L)) }
        DebugConfigStore(context).saveLastContentKey("fx")
        val launched = Robolectric.buildActivity(MainActivity::class.java, Intent(context, MainActivity::class.java)).setup()
        launched.pause().stop() // Home while the lookup is still running
        val end = System.currentTimeMillis() + 4_000L
        while (System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        org.junit.Assert.assertNull("nothing prepared in the background", prepareLine())
    }

    @Test
    fun aRelaunchLookupThatFinishesWhileStartedDoesPrepare() {
        // Control for the test above: the same slow lookup, but the activity stays started.
        val dao = useStore { d, _ -> slowIo(800); d.getByContentKey("fx") }
        runBlocking { PlaybackResumeStore(dao).save(record("fx", "http://127.0.0.1:9/a.mp4", 10_000L)) }
        DebugConfigStore(context).saveLastContentKey("fx")
        Robolectric.buildActivity(MainActivity::class.java, Intent(context, MainActivity::class.java)).setup()
        waitFor { prepareLine() != null }
        assertTrue(prepareLine().orEmpty().contains("startPosMs=10000"))
    }

    @Test
    fun aSlowFirstRoomOpenOnAColdRelaunchStillResumes() {
        val dao = useStore { d, _ -> slowIo(3_000); d.getByContentKey("fx") }
        runBlocking { PlaybackResumeStore(dao).save(record("fx", "http://127.0.0.1:9/a.mp4", 10_000L)) }
        DebugConfigStore(context).saveLastContentKey("fx")
        Robolectric.buildActivity(MainActivity::class.java, Intent(context, MainActivity::class.java)).setup()
        // Advance the main looper's clock with real time so the lookup deadline can fire.
        val end = System.currentTimeMillis() + 8_000L
        while (prepareLine() == null && System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))
            Thread.sleep(100)
        }
        assertTrue("resumed instead of manual input", prepareLine().orEmpty().contains("startPosMs=10000"))
    }

    @Test
    fun replacingAndRestoringTestStoresDoesNotLeak() {
        val before = AppStores.resumeStore(context)
        fun memoryStore(): Pair<PlaybackResumeStore, androidx.room.RoomDatabase> {
            val db = androidx.room.Room.inMemoryDatabaseBuilder(context, com.velvet.core.storage.VelvetDatabase::class.java).allowMainThreadQueries().build()
            return PlaybackResumeStore(db.playbackResumeDao(), ownedDatabase = db) to db
        }
        val (first, firstDb) = memoryStore()
        val (second, secondDb) = memoryStore()
        AppStores.useForTest(context, first)
        runBlocking { first.get("warm-up") }
        AppStores.useForTest(context, second)
        org.junit.Assert.assertFalse("replaced test store closed", firstDb.isOpen)
        runBlocking { second.get("warm-up") }
        AppStores.restoreAfterTest()
        AppStores.restoreAfterTest() // idempotent
        org.junit.Assert.assertFalse(secondDb.isOpen)
        org.junit.Assert.assertSame(before, AppStores.resumeStore(context))
    }

    @Test
    fun returningAfterOnStopRestartsExplicitStreamAtSavedPositionWithSavedSubtitles() {
        val intent = Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_STREAM_URL, "http://127.0.0.1:9/a.mp4")
            .putExtra(MainActivity.EXTRA_CONTENT_KEY, "fx")
            .putExtra(MainActivity.EXTRA_SUBTITLES_ENABLED, true)
            .putExtra(MainActivity.EXTRA_SUBTITLE_LANG, "pl")
        val launched = Robolectric.buildActivity(MainActivity::class.java, intent).setup()
        waitFor { prepareLine() != null }
        // Viewer turns subtitles off, advances to 25 s, then presses Home (onStop) without destroying the activity.
        launched.get().onKeyDown(KeyEvent.KEYCODE_DPAD_UP, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP))
        launched.pause().stop()
        seedResume(25_000L)
        ShadowLog.clear()

        // Returning to the stopped activity calls onStart/onResume and must restart playback at 25 s.
        launched.start().resume()
        waitFor { prepareLine() != null }

        val prepare = prepareLine().orEmpty()
        assertTrue("restarts explicit stream after onStop: $prepare", prepare.contains("stream=" + com.velvet.core.model.TelemetryRedactor.redactUrl("http://127.0.0.1:9/a.mp4")))
        assertTrue("resumes at saved position after onStop: $prepare", prepare.contains("startPosMs=25000"))
        assertTrue("keeps saved subtitle choice after onStop: $prepare", prepare.contains("subs=false subLang=pl"))
    }

    @Test
    fun returningAfterOnStopRestartsRoomRelaunchAndRespectsNewIntentAndIdleManualInput() {
        // 1. Room relaunch (playingExtras == null): Home then return restarts from Room.
        DebugConfigStore(context).saveLastContentKey("fx")
        seedResume(20_000L)
        val launched = Robolectric.buildActivity(MainActivity::class.java, Intent(context, MainActivity::class.java)).setup()
        waitFor { prepareLine() != null }
        launched.pause().stop()
        seedResume(35_000L)
        ShadowLog.clear()

        launched.start().resume()
        waitFor { prepareLine() != null }
        val resumed = prepareLine().orEmpty()
        assertTrue("Room relaunch restarts at updated saved position: $resumed", resumed.contains("startPosMs=35000"))

        // 2. Stopping and returning via onNewIntent starts the new intent once (onStart does not override it).
        launched.pause().stop()
        ShadowLog.clear()
        val newIntent = Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_STREAM_URL, "http://127.0.0.1:9/new.mp4")
            .putExtra(MainActivity.EXTRA_CONTENT_KEY, "fx_new")
            .putExtra(MainActivity.EXTRA_RESUME_FROM_SAVED, false)
        launched.newIntent(newIntent).start().resume()
        waitFor { prepareLine() != null }
        val prepares = ShadowLog.getLogsForTag("VelvetTelemetry").map { it.msg }.filter { it.startsWith("PREPARE ") }
        assertEquals("onNewIntent + onStart must prepare only once: $prepares", 1, prepares.size)
        assertTrue(prepares.single(), prepares.single().contains("stream=" + com.velvet.core.model.TelemetryRedactor.redactUrl("http://127.0.0.1:9/new.mp4")))
        assertTrue(prepares.single(), prepares.single().contains("startPosMs=0"))
    }

    @Test
    fun idleManualInputActivityStartsNothingOnReturnAfterOnStop() {
        val idle = Robolectric.buildActivity(MainActivity::class.java, Intent(context, MainActivity::class.java)).setup()
        ShadowLog.clear()
        idle.pause().stop()
        idle.start().resume()
        shadowOf(Looper.getMainLooper()).idle()
        org.junit.Assert.assertNull("idle manual-input activity must not start playback on return", prepareLine())
    }

    @Test
    fun roomBackedRestartAfterOnStopPreservesFixtureWindowTailAndTelemetryExtras() {
        DebugConfigStore(context).saveLastContentKey("fx")
        seedResume(20_000L)
        val launchIntent = Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_FIXTURE_ID, "bench_a1")
            .putExtra(MainActivity.EXTRA_WINDOW_SEC, 180)
            .putExtra(MainActivity.EXTRA_TAIL_SEC, 12)
            .putExtra(MainActivity.EXTRA_TELEMETRY_ENABLED, true)
            .putExtra(MainActivity.EXTRA_SUBTITLES_ENABLED, true)
            .putExtra(MainActivity.EXTRA_SUBTITLE_LANG, "pl")
        val launched = Robolectric.buildActivity(MainActivity::class.java, launchIntent).setup()
        waitFor { prepareLine() != null }
        // Viewer toggles subtitles off before Home; restart must keep fixture/window/tail/telemetry AND toggled subs.
        launched.get().onKeyDown(KeyEvent.KEYCODE_DPAD_UP, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP))
        launched.pause().stop()
        seedResume(35_000L)
        ShadowLog.clear()

        launched.start().resume()
        waitFor { prepareLine() != null }

        val prepare = prepareLine().orEmpty()
        assertTrue("Room-backed restart must keep fixtureId bench_a1: $prepare", prepare.contains("fixture=bench_a1"))
        assertTrue("Room-backed restart must resume at 35s: $prepare", prepare.contains("startPosMs=35000"))
        assertTrue("Room-backed restart must keep toggled subtitles off: $prepare", prepare.contains("subs=false subLang=pl"))
        val reqField = launched.get().controller::class.java.getDeclaredField("currentRequest").apply { isAccessible = true }
        val req = reqField.get(launched.get().controller) as com.velvet.player.PlaybackRequest
        assertEquals("bench_a1", req.fixtureId)
        assertEquals(180, req.windowSec)
        assertEquals(12, req.tailSec)
        assertTrue(req.telemetryEnabled)
    }
}
