package com.velvet.tv.app

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import com.velvet.core.model.skip.ContainerChapter
import com.velvet.feature.api.CastInfo
import com.velvet.feature.api.CastPerson
import com.velvet.feature.api.Episode
import com.velvet.feature.api.HomeRepository
import com.velvet.feature.api.HomeRow
import com.velvet.feature.api.PlaybackItem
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
import com.velvet.feature.player.PlayerEngine
import com.velvet.feature.player.PlayerNavigator
import com.velvet.feature.player.PlayerScreen
import com.velvet.feature.player.PlayerState
import com.velvet.feature.player.VideoOutput
import com.velvet.ui.KeyTarget
import com.velvet.ui.RemoteKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import coil3.asImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Renders the real [PlayerScreen] on a 1920x1080 TV surface in each of the cast overlay's three states.
 * Runs on SDK 35 so it gets its own Robolectric sandbox. In the shared SDK 34 sandbox, four later
 * `ScreenRegressionTest` CardRow cases timed out waiting for Compose to idle in the full :tv run;
 * the cause is not identified (main alone passes, and the test passes alone or in small subsets).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w960dp-h540dp-xhdpi")
class CastOverlayRenderTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private class Engine : PlayerEngine {
        override var playing by mutableStateOf(true)
        override val ended: Boolean = false
        override val durationMs: Long = 3_000_000L
        override val measuredDurationMs: Long = 3_000_000L
        override val startMeasuredMs: Long = 0L
        override val startRecordAtMs: Long = 0L
        override val decodingToPcm: Boolean? = null
        override val buffering: Boolean = false
        override val hasPlayed: Boolean = true
        override val endsOnStop: Boolean = false
        override val error: String? = null
        override val video: VideoOutput? = null
        override val chapters: List<ContainerChapter> = emptyList()
        override suspend fun awaitStart(): Long = 0L
        override fun bufferedMs(): Long? = null
        override fun positionMs(): Long = 600_000L
        override fun togglePlay() { playing = !playing }
        override fun seekTo(positionMs: Long) = Unit
        override fun setSubtitlesEnabled(enabled: Boolean) = Unit
        override fun onStop() = Unit
        override fun release() = Unit
    }

    private val item = PlaybackItem(
        title = Title("series:fixture", "Fixture Show", TitleKind.Series),
        episode = Episode(2, 5, "Fixture Episode"),
        durationMs = 3_000_000L, startPositionMs = 0L,
        sources = listOf(SourceOption("s0", "1080p", "", "AAC", null, "FixtureAddon")),
        audioTracks = emptyList(), subtitleTracks = emptyList(), skipSegments = emptyList(),
    )

    /** Image URLs the overlay asked for, served from memory: no network, and a fresh loader per test. */
    private val requestedImages = java.util.Collections.synchronizedList(mutableListOf<String>())

    @OptIn(coil3.annotation.DelicateCoilApi::class)
    private fun render(cast: CastInfo?, block: (PlayerState, Engine) -> Unit) {
        val appContext = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        coil3.SingletonImageLoader.setUnsafe(
            coil3.ImageLoader.Builder(appContext).components {
                add(
                    coil3.intercept.Interceptor { chain ->
                        requestedImages += chain.request.data.toString()
                        val bmp = android.graphics.Bitmap.createBitmap(30, 40, android.graphics.Bitmap.Config.ARGB_8888)
                        coil3.request.SuccessResult(image = bmp.asImage(), request = chain.request, dataSource = coil3.decode.DataSource.MEMORY)
                    },
                )
            }.build(),
        )
        val engine = Engine()
        val data = VelvetData(
            home = object : HomeRepository {
                override val featured: Flow<List<Title>> = emptyFlow()
                override fun rows(section: Section): Flow<List<HomeRow>> = emptyFlow()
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
                override suspend fun sources(titleId: String, season: Int?, episode: Int?): List<SourceOption> = item.sources
                override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem = item
                override fun watch(titleId: String): Flow<TitleWatch> = flowOf(TitleWatch())
                override suspend fun cast(titleId: String, season: Int?, episode: Int?): CastInfo? = cast
            },
            search = object : SearchRepository {
                override suspend fun trending() = SearchResults("", emptyList(), emptyList())
                override suspend fun search(query: String) = SearchResults(query, emptyList(), emptyList())
            },
        )
        val nav = object : PlayerNavigator {
            override fun close(screen: KeyTarget) = Unit
            override fun message(text: String) = Unit
            override fun playNext(titleId: String, season: Int, episode: Int, sourceIndex: Int) = Unit
            override fun notAvailable(what: String) = Unit
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val state = PlayerState(item.title.id, 2, 5, 0, data, nav, scope, deps = null, engines = { _, _, _, _, _, _ -> engine })
            controller.get().setContent { Box(Modifier.fillMaxSize()) { PlayerScreen(state) } }
            compose.waitForIdle()
            block(state, engine)
            state.release()
        } finally {
            controller.pause().stop().destroy()
            scope.cancel()
            coil3.SingletonImageLoader.reset()
        }
    }

    private fun openCast(state: PlayerState) {
        state.onRemoteKey(RemoteKey.Up)
        repeat(3) { state.onRemoteKey(RemoteKey.Right) }
        state.onRemoteKey(RemoteKey.Enter)
        compose.waitForIdle()
    }

    @Test
    fun creditedCastShowsPeopleRolesGuestStarsInitialsAndTmdbCredit() = render(
        CastInfo.Credited(
            listOf(
                CastPerson("Ines Vey", "The Surveyor", "https://images.invalid/p1.jpg"),
                CastPerson("Tobias Brandt", "Harbour Master", null),
                CastPerson("Mara Solano", "Ferry Captain", null, guestStar = true),
            ),
        ),
    ) { state, engine ->
        compose.onAllNodesWithContentDescription("Cast").assertCountEquals(1)
        openCast(state)
        assertTrue(state.castOpen)
        assertFalse(engine.playing)
        compose.onNodeWithText("S2, E5 · 1 guest star · Playback paused", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Ines Vey", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("The Surveyor", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Guest star", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("TB", useUnmergedTree = true).assertExists() // no photo: initials, not an empty frame
        compose.onNodeWithText("MS", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Cast and photos from TMDB · Back returns to the video", useUnmergedTree = true).assertExists()
        compose.onAllNodesWithContentDescription("Audio").assertCountEquals(0) // options row gives way to the overlay
        assertEquals("only people with photos load an image", listOf("https://images.invalid/p1.jpg"), requestedImages.distinct())

        state.onRemoteKey(RemoteKey.Back)
        compose.waitForIdle()
        compose.onAllNodesWithText("Ines Vey", useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithContentDescription("Cast").assertCountEquals(1)
    }

    @Test
    fun namesOnlyCastShowsNamesWithNoPhotoFramesOrTmdbCredit() = render(CastInfo.NamesOnly(listOf("Jonah Hale", "Selin Duret"))) { state, engine ->
        openCast(state)
        assertTrue(state.castOpen)
        assertFalse(engine.playing)
        compose.onNodeWithText("Jonah Hale", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Selin Duret", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("S2, E5 · Playback paused", useUnmergedTree = true).assertExists()
        compose.onAllNodesWithText("JH", useUnmergedTree = true).assertCountEquals(0) // no photo placeholders of any kind
        assertTrue("names only: no image is requested at all, got $requestedImages", requestedImages.isEmpty())
        compose.onAllNodesWithText("Guest star", useUnmergedTree = true).assertCountEquals(0)
        compose.onNodeWithText("Back returns to the video", useUnmergedTree = true).assertExists()
        compose.onAllNodesWithText("Cast and photos from TMDB", substring = true, useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun noCastMetadataRendersNoCastButton() = render(null) { state, engine ->
        compose.onAllNodesWithContentDescription("Audio").assertCountEquals(1)
        compose.onAllNodesWithContentDescription("Source").assertCountEquals(1)
        compose.onAllNodesWithContentDescription("Cast").assertCountEquals(0)
        openCast(state) // Up, Right x3, Enter lands on Source instead
        assertFalse(state.castOpen)
        assertTrue(engine.playing)
    }
}
