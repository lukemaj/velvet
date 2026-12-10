package com.velvet.tv.app

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.StreamSource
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
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A torrent's stream address expires while the play stands at 0:05, and the
 * viewer rewinds to the start while a fresh address is being fetched. Replayed
 * through the real stack: the player screen's state, the real engine, and
 * Milestone 1's real controller with a real player under it, against a local
 * server standing in for the streaming server.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RewindDuringRecoveryTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val rows = TemporaryResumeRows()
    private val second = 1_000L

    // Milestone 1's own test clip, read where it lives.
    private val clip = java.io.File("../player/src/test/resources/media/black-16x16-60s.mp4").readBytes()

    /** While true the stream's address answers 404, as an expired one does. */
    @Volatile private var expired = true
    private val addressesAsked = AtomicInteger()
    private val streamsServed = AtomicInteger()

    /** Holds the second request for an address, the one the recovery makes, until the test lets it go. */
    private val refresh = CountDownLatch(1)

    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path.orEmpty().substringBefore('?').endsWith("/create")) {
                    if (addressesAsked.incrementAndGet() > 1) refresh.await(20, TimeUnit.SECONDS)
                    return MockResponse().setBody("{}")
                }
                if (expired) return MockResponse().setResponseCode(404)
                streamsServed.incrementAndGet()
                val range = request.getHeader("Range")?.removePrefix("bytes=")?.split("-")
                val from = range?.getOrNull(0)?.toLongOrNull() ?: 0L
                val to = range?.getOrNull(1)?.toLongOrNull() ?: (clip.size - 1L)
                return MockResponse().setResponseCode(if (range != null) 206 else 200)
                    .setHeader("Content-Type", "video/mp4")
                    .apply { if (range != null) setHeader("Content-Range", "bytes $from-$to/${clip.size}") }
                    .setBody(Buffer().write(clip, from.toInt(), (to - from + 1).toInt()))
            }
        }
        start()
    }

    private val hash = "a".repeat(40)
    private val torrent = StreamSource.RemoteTorrent(infoHash = hash, fileIdx = 0, sources = listOf("dht:$hash"))
    private val film = Title("movie:fixture", "Fixture", TitleKind.Movie)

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

            // The account left this film at 0:05.
            override suspend fun playback(titleId: String, season: Int?, episode: Int?) = PlaybackItem(
                title = film, episode = null, durationMs = 60 * second,
                startPositionMs = 5 * second, startPositionAtMs = System.currentTimeMillis(), startMeasuredMs = 60 * second,
                sources = listOf(SourceOption("t", "1080p", "", "", null, "Relay", stream = torrent)),
                audioTracks = emptyList(), subtitleTracks = emptyList(), skipSegments = emptyList(),
            )
        },
        search = object : SearchRepository {
            override suspend fun trending() = SearchResults("", emptyList(), emptyList())
            override fun search(query: String) = kotlinx.coroutines.flow.flowOf(SearchResults(query, emptyList(), emptyList()))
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
        refresh.countDown()
        state?.release()
        scope.cancel()
        shadowOf(Looper.getMainLooper()).idle()
        server.shutdown()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    // The player underneath works on threads of its own. This lets what they post arrive.
    private fun until(what: String, reached: () -> Boolean) {
        repeat(400) {
            idle()
            if (reached()) return
            Thread.sleep(25)
        }
        assertTrue(what, reached())
    }

    @Test
    fun aRewindToTheStartWhileAFreshAddressIsFetchedResumesAtTheStart() {
        val config = RemoteServerConfig.parse(server.url("/").toString().trimEnd('/')).getOrThrow()
        val deps = PlaybackDeps(context, resumeRows = { rows }, serverConfig = { config }, background = scope)
        val player = PlayerState(film.id, null, null, 0, data, nav, scope, deps, sourceChosenByViewer = true)
        state = player

        // The play opens at 0:05. The stream's address answers 404, and the player underneath
        // asks the streaming server for a fresh one, which takes a while.
        until("the play stands at 0:05") { player.engine != null && player.positionMs == 5 * second }
        // The player underneath tries the dead address a few times first, a second or more apart
        // by its own clock, which only moves here when it is moved.
        until("a fresh address is being fetched") {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
            addressesAsked.get() >= 2
        }
        assertEquals("nothing was served yet", 0, streamsServed.get())

        // Meanwhile the viewer rewinds: ten seconds back from 0:05 is the start.
        player.onRemoteKey(RemoteKey.Rewind)
        idle()
        assertEquals(0L, player.positionMs)

        // The fresh address arrives and works.
        expired = false
        refresh.countDown()
        until("the stream is read from the fresh address") { streamsServed.get() > 0 && (player.engine?.measuredDurationMs ?: 0L) > 0L }
        idle()

        // The player resumes where the viewer rewound to, not at the 0:05 the address expired at.
        assertNull("the recovery is no failure", player.failure)
        assertEquals("where the player underneath stands", 0L, player.engine!!.positionMs())
        assertEquals(0L, player.positionMs)
    }
}
