package com.velvet.tv.app

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import com.velvet.core.data.fake.FakeVelvetDataClient
import com.velvet.core.model.AccountState
import com.velvet.core.model.StremioUser
import com.velvet.feature.account.AccountNavigator
import com.velvet.feature.account.SettingsScreen
import com.velvet.feature.account.SettingsState
import com.velvet.feature.account.TextEntrySpec
import com.velvet.ui.KeyTarget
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
import com.velvet.feature.api.WatchProgress
import com.velvet.feature.api.WatchStateRepository
import com.velvet.feature.api.WriteOutcome
import com.velvet.feature.details.DetailsNavigator
import com.velvet.feature.details.DetailsScreen
import com.velvet.feature.details.DetailsState
import com.velvet.feature.player.PlayerEngine
import com.velvet.feature.player.PlayerNavigator
import com.velvet.feature.player.PlayerScreen
import com.velvet.feature.player.PlayerState
import com.velvet.feature.player.VideoOutput
import com.velvet.ui.CardRow
import com.velvet.ui.CardRowState
import com.velvet.ui.PosterCard
import com.velvet.ui.RemoteKey
import com.velvet.ui.Tab
import com.velvet.ui.Zone
import com.velvet.ui.ZoneFocus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Composable-level regression tests on a real 1920x1080 TV surface (`w960dp-h540dp-xhdpi`).
 * Each test renders the actual screen composable so reverting the UI code breaks the test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-xhdpi")
class ScreenRegressionTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private fun withActivity(content: @androidx.compose.runtime.Composable () -> Unit, block: () -> Unit) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent { Box(Modifier.fillMaxSize()) { content() } }
            compose.waitForIdle()
            block()
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun settingsScreenWithTraktConnectedScrollsRowEightInto1080pViewport() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val fake = FakeVelvetDataClient()
            val account = object : com.velvet.core.data.AccountRepository by fake.account {
                override fun observeAccountState(): Flow<AccountState> = flowOf(
                    AccountState(
                        stremioSignedIn = true,
                        stremioUser = StremioUser(id = "u1", email = "viewer@example.invalid", traktLinked = true),
                        traktCredentialsConfigured = true,
                        traktConnected = true,
                    ),
                )
            }
            val nav = object : AccountNavigator {
                override fun close(screen: KeyTarget) = Unit
                override fun openTab(tab: Tab) = Unit
                override fun openTextEntry(spec: TextEntrySpec) = Unit
                override fun openAddons() = Unit
                override fun openTraktConnect() = Unit
                override fun openTraktLists() = Unit
                override fun openTrackSettings() = Unit
                override fun openAbout() = Unit
                override fun accountChanged() = Unit
                override fun signedIn() = Unit
                override fun signOut() = Unit
                override fun serverChanged() = Unit
                override fun message(text: String) = Unit
            }
            val state = SettingsState(account, nav, scope)
            withActivity(content = { SettingsScreen(state) }) {
                compose.waitUntil(3_000L) { state.rows.size == 9 }
                compose.waitForIdle()
                assertEquals(9, state.rows.size)
                repeat(8) { state.onRemoteKey(RemoteKey.Down) }
                compose.mainClock.advanceTimeBy(1_000L)
                compose.waitForIdle()

                val aboutRow = compose.onNodeWithContentDescription("About and licenses, Open").fetchSemanticsNode()
                val top = aboutRow.positionInRoot.y
                val height = aboutRow.size.height
                val bottom = top + height
                assertTrue("row 8 full height must be rendered (not squished), was height=$height", height >= 108)
                assertTrue("row 8 unclipped bottom must fit inside 1080p viewport, was [$top..$bottom]", top >= 0f && bottom <= 1080f)
                assertEquals("row 8 must not be clipped at the bottom of the screen", height.toFloat(), aboutRow.boundsInRoot.height, 1f)
                assertTrue("LazyColumn scrolled down to reveal row 8", state.listState.firstVisibleItemIndex > 0)
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun detailsScreenShowsLiveEpisodeProgressAndSpecialsHeading() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val series = Title("series:tt7", "Fixture Series", TitleKind.Series, year = "2026")
            val openingSnapshot = WatchProgress(season = 1, episode = 1, fraction = 0.25f, remainingMinutes = 30)
            val watchFlow = MutableStateFlow(TitleWatch(progress = openingSnapshot))
            val episodesBySeason = mapOf(
                1 to listOf(
                    Episode(1, 1, "Pilot", runtimeMinutes = 40),
                    Episode(1, 2, "Second", runtimeMinutes = 40),
                ),
                0 to listOf(
                    Episode(0, 1, "Holiday Special", runtimeMinutes = 25),
                ),
            )
            val data = VelvetData(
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
                    override suspend fun details(titleId: String) = TitleDetails(series, seasons = listOf(1, 0), progress = openingSnapshot, related = emptyList())
                    override suspend fun episodes(titleId: String, season: Int) = episodesBySeason[season].orEmpty()
                    override suspend fun sources(titleId: String, season: Int?, episode: Int?) = emptyList<SourceOption>()
                    override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem? = null
                    override fun watch(titleId: String): Flow<TitleWatch> = watchFlow
                },
                search = object : SearchRepository {
                    override suspend fun trending() = SearchResults("", emptyList(), emptyList())
                    override suspend fun search(query: String) = SearchResults(query, emptyList(), emptyList())
                },
            )
            val nav = object : DetailsNavigator {
                override fun play(
                    titleId: String,
                    season: Int?,
                    episode: Int?,
                    selectedSource: SourceOption?,
                    sourceChosen: Boolean,
                    previousSources: List<SourceOption>,
                ) = Unit
                override fun openDetails(titleId: String) = Unit
                override fun close(screen: KeyTarget) = Unit
                override fun message(text: String) = Unit
            }
            val state = DetailsState(series.id, data, nav, scope)
            withActivity(content = { DetailsScreen(state, data.watchState) }) {
                // Live watch moves to episode 2 at 75% while details.progress stays on episode 1 at 25%.
                watchFlow.value = TitleWatch(progress = WatchProgress(season = 1, episode = 2, fraction = 0.75f, remainingMinutes = 10))
                compose.waitForIdle()

                fun progressOf(node: androidx.compose.ui.semantics.SemanticsNode): Float? {
                    if (SemanticsProperties.ProgressBarRangeInfo in node.config) {
                        return node.config[SemanticsProperties.ProgressBarRangeInfo].current
                    }
                    return node.children.firstNotNullOfOrNull(::progressOf)
                }

                val ep1Node = compose.onNodeWithContentDescription("Episode 1, Pilot", useUnmergedTree = true).fetchSemanticsNode()
                val ep2Node = compose.onNodeWithContentDescription("Episode 2, Second", useUnmergedTree = true).fetchSemanticsNode()
                assertEquals("episode 1 no longer renders a progress bar", null, progressOf(ep1Node))
                val ep2Progress = progressOf(ep2Node)
                assertNotNull("episode 2 renders a live progress bar", ep2Progress)
                assertEquals("episode 2 renders live 0.75f instead of stale 0.25f", 0.75f, ep2Progress!!, 0.001f)

                // Switch to season 0 (Specials): rendered heading says "Specials", never "Season 0".
                state.onRemoteKey(RemoteKey.Down) // SEASON button
                state.onRemoteKey(RemoteKey.Enter) // open season menu
                state.onRemoteKey(RemoteKey.Down) // season 0
                state.onRemoteKey(RemoteKey.Enter) // select season 0
                compose.waitForIdle()

                compose.onNodeWithContentDescription("Specials").assertExists()
                compose.onNodeWithContentDescription("Season 0").assertDoesNotExist()
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cardRowRaisesFocusedItemContainerZIndexAboveRightNeighbour() {
        val items = listOf(
            Title("movie:1", "First Film", TitleKind.Movie),
            Title("movie:2", "Second Film", TitleKind.Movie),
        )
        val focus = ZoneFocus(listOf(Zone("row", count = { items.size })), start = "row")
        val rowState = CardRowState()

        withActivity(content = {
            CardRow(items, focus, "row", rowState, itemWidth = 190, key = { it.id }, label = { it.name }) { title, _, focused, after ->
                PosterCard(title, focused, after)
            }
        }) {
            fun zIndexOnNode(description: String): Float? {
                val node = compose.onNodeWithContentDescription(description).fetchSemanticsNode()
                for (info in node.layoutInfo.getModifierInfo()) {
                    val mod = info.modifier
                    if (mod::class.java.simpleName == "ZIndexElement") {
                        return mod::class.java.getDeclaredField("zIndex").apply { isAccessible = true }.getFloat(mod)
                    }
                }
                return null
            }

            assertEquals("focused CardRow item Box must have zIndex 1f on LazyRow child", 1f, zIndexOnNode("First Film"))
            assertEquals("unfocused right neighbour must stay at zIndex 0f", 0f, zIndexOnNode("Second Film"))

            focus.handle(RemoteKey.Right)
            compose.waitForIdle()
            assertEquals(0f, zIndexOnNode("First Film"))
            assertEquals(1f, zIndexOnNode("Second Film"))
        }
    }

    @Test
    fun cardRowWindowedStripSlidesAcrossThirtyItemsWithoutMountingAll() {
        val items = List(30) { i -> Title("movie:$i", "Film $i", TitleKind.Movie) }
        val focus = ZoneFocus(listOf(Zone("row", count = { items.size })), start = "row")
        val rowState = CardRowState()
        val mounted = mutableSetOf<Int>()

        withActivity(content = {
            CardRow(items, focus, "row", rowState, itemWidth = 400, key = { it.id }, label = { it.name }, afterShift = 32) { title, idx, focused, after ->
                mounted += idx
                PosterCard(title, focused, after)
            }
        }) {
            assertTrue("initial window mounts fewer than all 30 items (mounted=${mounted.size})", mounted.size < items.size)
            assertTrue("item 0 mounted initially", 0 in mounted)
            assertTrue("far-right item 29 not mounted initially", 29 !in mounted)

            repeat(12) { focus.handle(RemoteKey.Right) }
            compose.mainClock.advanceTimeBy(1_000L)
            compose.waitForIdle()
            assertEquals("focus landed on item 12", 12, focus.index)
            compose.onNodeWithContentDescription("Film 12").assertExists()
            assertTrue("far-left item 0 no longer exposed after scrolling to 12", compose.onNodeWithContentDescription("Film 0").let { runCatching { it.fetchSemanticsNode() }.isFailure })
        }
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun precompositeScrimProducesOpaqueRgb565WithExpectedDarkening() {
        val white = android.graphics.Bitmap.createBitmap(640, 360, android.graphics.Bitmap.Config.ARGB_8888)
        white.eraseColor(android.graphics.Color.WHITE)

        val hero = com.velvet.ui.precompositeScrim(white, com.velvet.ui.ArtScrim.Hero, 960, 380, allowHardware = false)
        assertEquals(android.graphics.Bitmap.Config.RGB_565, hero.config)
        assertEquals(960, hero.width)
        assertEquals(380, hero.height)
        assertTrue("hero bitmap must be opaque", !hero.hasAlpha())
        val heroLeft = android.graphics.Color.red(hero.getPixel(4, 190))
        val heroCenterRight = android.graphics.Color.red(hero.getPixel(760, 120))
        val heroBottom = android.graphics.Color.red(hero.getPixel(760, 379))
        assertTrue("hero left scrim darkens left edge ($heroLeft)", heroLeft < 60)
        assertTrue("hero center-right stays bright ($heroCenterRight)", heroCenterRight > 200)
        assertTrue("hero bottom fades to black ($heroBottom)", heroBottom < 12)

        val details = com.velvet.ui.precompositeScrim(white, com.velvet.ui.ArtScrim.Details(848f / 1080f), 960, 540, allowHardware = false)
        assertEquals(android.graphics.Bitmap.Config.RGB_565, details.config)
        assertEquals(960, details.width)
        assertEquals(424, details.height)
        assertTrue("details bottom row is pure black", android.graphics.Color.red(details.getPixel(800, 423)) == 0)

        val card = com.velvet.ui.precompositeScrim(white, com.velvet.ui.ArtScrim.CardBottom(0.3f, 0.86f), 400, 225, allowHardware = false)
        assertEquals(android.graphics.Bitmap.Config.RGB_565, card.config)
        assertEquals(400, card.width)
        assertEquals(225, card.height)
        assertTrue("card top stays bright", android.graphics.Color.red(card.getPixel(200, 20)) > 240)
        assertTrue("card bottom darkened by ~86%", android.graphics.Color.red(card.getPixel(200, 224)) < 50)
    }

    @Test
    fun playerScreenSyncsSkipSegmentsImmediatelyWhenEngineChaptersArrive() {
        val loadedQueries = mutableListOf<com.velvet.core.model.skip.SkipQuery>()
        val engine = object : PlayerEngine {
            override val playing: Boolean = false
            override val ended: Boolean = false
            override val durationMs: Long = 20_000L
            override val measuredDurationMs: Long = 20_000L
            override val startMeasuredMs: Long = 0L
            override val startRecordAtMs: Long = 0L
            override val decodingToPcm: Boolean? = null
            override val buffering: Boolean = false
            override val hasPlayed: Boolean = true
            override val endsOnStop: Boolean = false
            override val error: String? = null
            override val video: VideoOutput? = null
            override var chapters by mutableStateOf<List<com.velvet.core.model.skip.ContainerChapter>>(emptyList())
            override suspend fun awaitStart(): Long = 0L
            override fun bufferedMs(): Long? = null
            override fun positionMs(): Long = 1_000L
            override fun togglePlay() = Unit
            override fun seekTo(positionMs: Long) = Unit
            override fun setSubtitlesEnabled(enabled: Boolean) = Unit
            override fun onStop() = Unit
            override fun release() = Unit
        }
        val item = PlaybackItem(
            title = Title("movie:local-1", "Local Film", TitleKind.Movie),
            episode = null,
            durationMs = 20_000L,
            startPositionMs = 0L,
            sources = listOf(SourceOption("s0", "1080p", "", "AAC", null, "Local")),
            audioTracks = emptyList(),
            subtitleTracks = emptyList(),
            skipSegments = emptyList(),
            imdbId = null,
            malId = null,
        )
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
            },
            search = object : SearchRepository {
                override suspend fun trending() = SearchResults("", emptyList(), emptyList())
                override suspend fun search(query: String) = SearchResults(query, emptyList(), emptyList())
            },
            skipSegments = { query ->
                loadedQueries += query
                listOf(com.velvet.feature.api.SkipSegment(0L, 4_000L, "Skip intro"))
            },
        )
        val nav = object : PlayerNavigator {
            override fun close(screen: KeyTarget) = Unit
            override fun message(text: String) = Unit
            override fun playNext(titleId: String, season: Int, episode: Int, sourceIndex: Int) = Unit
            override fun notAvailable(what: String) = Unit
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val state = PlayerState(
                titleId = item.title.id,
                season = null,
                episode = null,
                initialSourceIndex = 0,
                data = data,
                nav = nav,
                scope = scope,
                deps = null,
                engines = { _, _, _, _, _, _ -> engine },
            )
            withActivity(content = { PlayerScreen(state) }) {
                compose.waitForIdle()
                assertTrue("no skip query before chapters arrive", loadedQueries.isEmpty())

                engine.chapters = listOf(
                    com.velvet.core.model.skip.ContainerChapter.fromMs("Opening", 0L, 4_000L),
                    com.velvet.core.model.skip.ContainerChapter.fromMs("Episode", 4_000L, 20_000L),
                )
                compose.waitForIdle()

                assertEquals("LaunchedEffect must re-run immediately when engine.chapters updates", 1, loadedQueries.size)
                assertEquals(2, loadedQueries[0].chapters.size)
                assertEquals(listOf(com.velvet.feature.api.SkipSegment(0L, 4_000L, "Skip intro")), state.skipSegments)
            }
            state.release()
        } finally {
            scope.cancel()
        }
    }
}
