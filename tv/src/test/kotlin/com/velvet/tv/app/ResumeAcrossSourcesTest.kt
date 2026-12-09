package com.velvet.tv.app

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.PlaybackResumeRecord
import com.velvet.core.model.StreamSource
import com.velvet.core.storage.PlaybackResumeStore
import com.velvet.feature.api.Episode
import com.velvet.feature.api.HomeRepository
import com.velvet.feature.api.HomeRow
import com.velvet.feature.api.PlaybackItem
import com.velvet.feature.api.PlaybackReporter
import com.velvet.feature.api.SearchRepository
import com.velvet.feature.api.SearchResults
import com.velvet.feature.api.Section
import com.velvet.feature.api.SourceOption
import com.velvet.feature.api.Title
import com.velvet.feature.api.TitleDetails
import com.velvet.feature.api.TitleKind
import com.velvet.feature.api.TitleRepository
import com.velvet.feature.api.TitleWatch
import com.velvet.feature.api.VelvetData
import com.velvet.feature.api.WatchStateRepository
import com.velvet.feature.api.WriteOutcome
import com.velvet.feature.player.PlaybackDeps
import com.velvet.feature.player.PlayerNavigator
import com.velvet.feature.player.PlayerState
import com.velvet.feature.player.resumeKey
import com.velvet.tv.app.data.TemporaryResumeRows
import com.velvet.ui.KeyTarget
import com.velvet.ui.RemoteKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * One video left at different places on two sources, replayed through the real
 * stack: the player screen's state, the real engine, and Milestone 1's real
 * controller with a real player under it. The streams point at a closed local
 * port, so nothing is fetched and no picture is ever shown.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ResumeAcrossSourcesTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val rows = TemporaryResumeRows()
    private val minute = 60_000L

    private val a = StreamSource.DirectHttp("http://127.0.0.1:9/a.mp4")
    private val b = StreamSource.DirectHttp("http://127.0.0.1:9/b.mp4")
    private val episode = Title("series:fixture", "Fixture", TitleKind.Series)
    private val titleKey = "series:fixture:1:1"

    private val data = VelvetData(
        home = object : HomeRepository {
            override val featured: Flow<List<Title>> = flowOf(emptyList())
            override fun rows(section: Section): Flow<List<HomeRow>> = flowOf(emptyList())
        },
        watchState = object : WatchStateRepository {
            override val watchlist: StateFlow<Set<String>> = MutableStateFlow(emptySet())
            override val watched: StateFlow<Set<String>> = MutableStateFlow(emptySet())
            override suspend fun setOnWatchlist(titleId: String, on: Boolean) = WriteOutcome.Saved
            override suspend fun setWatched(titleId: String, watched: Boolean) = WriteOutcome.Saved
        },
        titles = object : TitleRepository {
            override suspend fun details(titleId: String): TitleDetails? = null
            override suspend fun episodes(titleId: String, season: Int): List<Episode> = emptyList()
            override suspend fun sources(titleId: String, season: Int?, episode: Int?): List<SourceOption> = emptyList()
            override fun watch(titleId: String): Flow<TitleWatch> = flowOf(TitleWatch())

            // The account has moved on to another episode: it holds no place for this one.
            override suspend fun playback(titleId: String, season: Int?, episode: Int?) = PlaybackItem(
                title = this@ResumeAcrossSourcesTest.episode, episode = Episode(1, 1, "One"), durationMs = 52 * minute,
                startPositionMs = 0L, startPositionAtMs = 0L,
                sources = listOf(
                    SourceOption("a", "1080p", "", "", "", "Harbor", stream = a),
                    SourceOption("b", "1080p", "", "", "", "Harbor", stream = b),
                ),
                audioTracks = emptyList(), subtitleTracks = emptyList(), skipSegments = emptyList(),
            )
        },
        search = object : SearchRepository {
            override suspend fun trending() = SearchResults("", emptyList(), emptyList())
            override suspend fun search(query: String) = SearchResults(query, emptyList(), emptyList())
        },
        playback = PlaybackReporter { },
    )

    private val nav = object : PlayerNavigator {
        override fun close(screen: KeyTarget) = Unit
        override fun message(text: String) = Unit
        override fun playNext(titleId: String, season: Int, episode: Int, sourceIndex: Int) = Unit
        override fun notAvailable(what: String) = Unit
    }

    private var state: PlayerState? = null

    @After
    fun tearDown() {
        state?.release()
        scope.cancel()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun record(stream: StreamSource) = runBlocking { PlaybackResumeStore(rows).get(resumeKey(titleKey, stream, null)) }

    // The player underneath works on threads of its own. This lets what they post arrive.
    private fun until(what: String, reached: () -> Boolean) {
        repeat(200) {
            idle()
            if (reached()) return
            Thread.sleep(25)
        }
        assertTrue(what, reached())
    }

    @Test
    fun aSourceTriedWithoutAPictureLeavesTheOtherSourcesLaterPlaceToWin() {
        // Episode 1 was left at 10:00 on source B, and later at 44:00 on source A.
        val now = System.currentTimeMillis()
        runBlocking {
            val store = PlaybackResumeStore(rows)
            store.save(PlaybackResumeRecord(resumeKey(titleKey, b, null), b, positionMs = 10 * minute, durationMs = 65 * minute, updatedAtMs = now - 2 * 3_600_000L, lastResolvedUrl = null))
            store.save(PlaybackResumeRecord(resumeKey(titleKey, a, null), a, positionMs = 44 * minute, durationMs = 65 * minute, updatedAtMs = now - 3_600_000L, lastResolvedUrl = null))
        }
        val deps = PlaybackDeps(context, resumeRows = { rows }, serverConfig = { null }, background = scope)

        // The episode is opened again on B, the viewer's pick.
        val player = PlayerState(episode.id, 1, 1, 1, data, nav, scope, deps, sourceChosenByViewer = true)
        state = player
        until("B's engine is up") { player.engine != null }
        until("B starts from its own record") { player.positionMs == 10 * minute }

        // Three seconds and more go by without a picture, which is when the player underneath
        // used to write B's record down afresh.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(4))
        // Home, and back: the stream is started over.
        player.onStop()
        idle()
        player.onStart()
        until("B's engine is up again") { player.engine != null && player.positionMs == 10 * minute }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(4))

        // B never starts: the engine's own limit fails it. From the failure screen the viewer picks A.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(46))
        until("B fails") { player.failure != null }
        player.onRemoteKey(RemoteKey.Enter)
        player.onRemoteKey(RemoteKey.Up)
        player.onRemoteKey(RemoteKey.Enter)
        assertEquals("A is the source now", a, player.source?.stream)

        // A's own record is the later one, so A starts at 44:00, and its record still says so.
        until("A starts where A was left") { player.positionMs == 44 * minute }
        assertEquals(44 * minute, record(a)!!.positionMs)
        assertNotNull(record(b))
        assertEquals("B's record is as old as it was: nothing was written for a source that showed nothing", now - 2 * 3_600_000L, record(b)!!.updatedAtMs)
    }
}
