package com.velvet.tv.app

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import coil3.asImage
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
import com.velvet.ui.px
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
    fun settingsScreenWithTraktConnectedScrollsLastRowInto1080pViewport() {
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
                override fun openLibraryCatalogs() = Unit
                override fun openAbout() = Unit
                override fun accountChanged() = Unit
                override fun signedIn() = Unit
                override fun signOut() = Unit
                override fun serverChanged() = Unit
                override fun message(text: String) = Unit
            }
            val state = SettingsState(account, nav, scope)
            withActivity(content = { SettingsScreen(state) }) {
                compose.waitUntil(3_000L) { state.rows.any { it.label == "Trakt lists on Home" } }
                compose.waitForIdle()
                assertEquals("About and licenses", state.rows.last().label)
                repeat(state.rows.lastIndex) { state.onRemoteKey(RemoteKey.Down) }
                compose.mainClock.advanceTimeBy(1_000L)
                compose.waitForIdle()

                val aboutRow = compose.onNodeWithContentDescription("About and licenses, Open").fetchSemanticsNode()
                val top = aboutRow.positionInRoot.y
                val height = aboutRow.size.height
                val bottom = top + height
                assertTrue("last row full height must be rendered (not squished), was height=$height", height >= 108)
                assertTrue("last row unclipped bottom must fit inside 1080p viewport, was [$top..$bottom]", top >= 0f && bottom <= 1080f)
                assertEquals("last row must not be clipped at the bottom of the screen", height.toFloat(), aboutRow.boundsInRoot.height, 1f)
                assertTrue("LazyColumn scrolled down to reveal the last row", state.listState.firstVisibleItemIndex > 0)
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
                    override fun search(query: String) = kotlinx.coroutines.flow.flowOf(SearchResults(query, emptyList(), emptyList()))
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
    fun posterCardNamesTheTitleWhenItsPosterFailsToLoad() {
        // An addon's poster URL that points at nothing, like metahub's 404 for obscure titles (#70).
        val title = Title("movie:tt0000000", "Missing Poster Film", TitleKind.Movie, poster = "file:///velvet-test/missing-poster.jpg", posterShowsName = true)

        withActivity(content = { PosterCard(title, focused = false, after = false) }) {
            val name = { compose.onAllNodesWithText("Missing Poster Film", substring = true, ignoreCase = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            compose.waitUntil(timeoutMillis = 5_000L) { name() }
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
    @OptIn(coil3.annotation.DelicateCoilApi::class)
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun homeBackdropRefreshesWhenSameFeaturedTitleUpdatesArtworkUrl() {
        val requestedUrls = java.util.Collections.synchronizedList(mutableListOf<String>())
        val requestedCacheKeys = java.util.Collections.synchronizedList(mutableListOf<String>())
        val appContext = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val artA = "https://example.invalid/art-a.jpg"
        val artB = "https://example.invalid/art-b.jpg"
        val recordingLoader = coil3.ImageLoader.Builder(appContext)
            .components {
                add(
                    coil3.intercept.Interceptor { chain ->
                        val url = chain.request.data.toString()
                        requestedUrls += url
                        chain.request.extras.asMap().values.filterIsInstance<List<*>>().flatten()
                            .filterIsInstance<coil3.transform.Transformation>()
                            .forEach { requestedCacheKeys += it.cacheKey }
                        val bmp = android.graphics.Bitmap.createBitmap(64, 36, android.graphics.Bitmap.Config.ARGB_8888)
                        bmp.eraseColor(if (url == artB) android.graphics.Color.BLUE else android.graphics.Color.RED)
                        coil3.request.SuccessResult(
                            image = bmp.asImage(),
                            request = chain.request,
                            dataSource = coil3.decode.DataSource.MEMORY,
                        )
                    },
                )
            }
            .build()
        coil3.SingletonImageLoader.setUnsafe(recordingLoader)

        val featuredFlow = MutableStateFlow(
            listOf(Title("movie:same", "Same Film", TitleKind.Movie, year = "2026", backdrop = artA)),
        )
        val watchState = object : WatchStateRepository {
            override val watchlist: StateFlow<Set<String>> = MutableStateFlow(emptySet())
            override val watched: StateFlow<Set<String>> = MutableStateFlow(emptySet())
            override suspend fun setOnWatchlist(titleId: String, on: Boolean) = WriteOutcome.Saved
            override suspend fun setWatched(titleId: String, watched: Boolean) = WriteOutcome.Saved
        }
        val data = VelvetData(
            home = object : HomeRepository {
                override val featured: Flow<List<Title>> = featuredFlow
                override fun rows(section: Section): Flow<List<HomeRow>> = flowOf(emptyList())
            },
            watchState = watchState,
            titles = object : TitleRepository {
                override suspend fun details(titleId: String): TitleDetails? = null
                override fun watch(titleId: String): Flow<TitleWatch> = flowOf(TitleWatch())
                override suspend fun episodes(titleId: String, season: Int) = emptyList<Episode>()
                override suspend fun sources(titleId: String, season: Int?, episode: Int?) = emptyList<SourceOption>()
                override suspend fun playback(titleId: String, season: Int?, episode: Int?) = null
            },
            search = object : SearchRepository {
                override suspend fun trending() = SearchResults("", emptyList(), emptyList())
                override fun search(query: String) = kotlinx.coroutines.flow.flowOf(SearchResults(query, emptyList(), emptyList()))
            },
        )
        val nav = object : com.velvet.feature.home.HomeNavigator {
            override fun openDetails(titleId: String) = Unit
            override fun play(title: Title) = Unit
            override fun openTab(tab: Tab) = Unit
            override fun message(text: String) = Unit
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val state = com.velvet.feature.home.HomeState(data, nav, scope, heroRatingsDebounceMs = 0L)
            withActivity(content = { com.velvet.feature.home.HomeScreen(state, watchState) }) {
                compose.waitUntil(3_000L) { artA in requestedUrls }

                // Refresh artwork URL for the exact same featured title ID.
                featuredFlow.value = listOf(Title("movie:same", "Same Film", TitleKind.Movie, year = "2026", backdrop = artB))
                // The write happens outside composition: deliver it, rather than rely on some other screen effect to.
                androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                compose.mainClock.advanceTimeBy(500L)
                compose.waitForIdle()
                compose.waitUntil(3_000L) { artB in requestedUrls }

                assertTrue("initial artwork A must be requested (got $requestedUrls)", artA in requestedUrls)
                assertTrue("refreshed artwork B for same title id must be requested (got $requestedUrls)", artB in requestedUrls)
                val keyA = requestedCacheKeys.firstOrNull { it.contains(artA) }
                val keyB = requestedCacheKeys.firstOrNull { it.contains(artB) }
                assertNotNull("ScrimTransformation cacheKey must include artwork URL A (keys=$requestedCacheKeys)", keyA)
                assertNotNull("ScrimTransformation cacheKey must include artwork URL B (keys=$requestedCacheKeys)", keyB)
                assertTrue("distinct artwork URLs must produce distinct transformation cache keys", keyA != keyB)
            }
        } finally {
            scope.cancel()
            coil3.SingletonImageLoader.reset()
        }
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun cardRowReversingHorizontalScrollKeepsVisibleCardsDrawnAcrossAnimationPath() {
        val items = List(20) { i -> Title("movie:$i", "Film $i", TitleKind.Movie) }
        val focus = ZoneFocus(listOf(Zone("row", count = { items.size })), start = "row")
        val rowState = CardRowState()
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            var rootView: android.view.View? = null
            activity.setContent {
                rootView = androidx.compose.ui.platform.LocalView.current
                Box(Modifier.fillMaxSize().drawBehind { drawRect(androidx.compose.ui.graphics.Color.Black) }) {
                    CardRow(items, focus, "row", rowState, itemWidth = 400, key = { it.id }, label = { it.name }) { _, _, _, _ ->
                        androidx.compose.foundation.layout.Spacer(
                            Modifier.size(400.px, 225.px).drawBehind { drawRect(androidx.compose.ui.graphics.Color.Red) },
                        )
                    }
                }
            }
            compose.waitForIdle()
            val view = requireNotNull(rootView)

            compose.mainClock.autoAdvance = false
            try {
                // Press Right 6 times at 96 ms intervals (interrupted slides, never settling).
                repeat(6) {
                    focus.handle(RemoteKey.Right)
                    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                    compose.mainClock.advanceTimeBy(96L)
                }
                // Reverse with Left 6 times at 96 ms intervals, sampling 32 ms into every Left step.
                val bmp = android.graphics.Bitmap.createBitmap(view.width.coerceAtLeast(1920), view.height.coerceAtLeast(400), android.graphics.Bitmap.Config.ARGB_8888)
                val canvas = android.graphics.Canvas(bmp)
                repeat(6) { step ->
                    focus.handle(RemoteKey.Left)
                    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                    compose.mainClock.advanceTimeBy(32L)
                    bmp.eraseColor(android.graphics.Color.BLACK)
                    view.draw(canvas)
                    // Sample the horizontal scanline through the middle of the 225px card row (y = 112).
                    var covered = 0
                    val y = 112.coerceAtMost(bmp.height - 1)
                    for (x in 0 until bmp.width) {
                        if (android.graphics.Color.red(bmp.getPixel(x, y)) > 150) covered++
                    }
                    assertTrue(
                        "Left reversal step $step at 32ms must not blank visible cards (covered=$covered/${bmp.width}, scrollX=${rowState.currentScrollX})",
                        covered >= 1700,
                    )
                    compose.mainClock.advanceTimeBy(64L)
                }
            } finally {
                compose.mainClock.autoAdvance = true
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun cardRowLongJumpToEpisodeFiveHundredMountsOnlyVisibleWindow() {
        val items = List(510) { i -> Title("ep:$i", "Episode ${i + 1}", TitleKind.Movie) }
        val focus = ZoneFocus(listOf(Zone("row", count = { items.size })), start = "row")
        val rowState = CardRowState()
        val mounted = mutableSetOf<Int>()

        withActivity(content = {
            CardRow(items, focus, "row", rowState, itemWidth = 316, key = { it.id }, label = { it.name }) { title, idx, focused, after ->
                mounted += idx
                PosterCard(title, focused, after)
            }
        }) {
            assertTrue("initial mount bounded (mounted=${mounted.size})", mounted.size < 40)

            // Jump from episode 1 to episode 500 (index 499) like resuming a long-running series.
            focus.focus("row", 499)
            compose.mainClock.advanceTimeBy(500L)
            compose.waitForIdle()

            assertTrue("long jump must not mount all 510 items (mounted=${mounted.size})", mounted.size < 60)
            compose.onNodeWithContentDescription("Episode 500").assertExists()
        }
    }

    @Test
    @OptIn(coil3.annotation.DelicateCoilApi::class)
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun cardRowHoldingRightThroughFiveHundredEpisodesKeepsComposedCardsAndBitmapsBounded() {
        val allocatedBitmaps = java.util.Collections.synchronizedList(mutableListOf<java.lang.ref.WeakReference<android.graphics.Bitmap>>())
        val appContext = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val loader = coil3.ImageLoader.Builder(appContext)
            .memoryCache(null)
            .coroutineContext(Dispatchers.Main.immediate)
            .components {
                add(
                    coil3.intercept.Interceptor { chain ->
                        val bmp = android.graphics.Bitmap.createBitmap(316, 178, android.graphics.Bitmap.Config.RGB_565)
                        bmp.eraseColor(android.graphics.Color.DKGRAY)
                        allocatedBitmaps += java.lang.ref.WeakReference(bmp)
                        coil3.request.SuccessResult(
                            image = bmp.asImage(),
                            request = chain.request,
                            dataSource = coil3.decode.DataSource.MEMORY,
                        )
                    },
                )
            }
            .build()
        coil3.SingletonImageLoader.setUnsafe(loader)

        val episodes = List(510) { i ->
            Episode(
                season = 1,
                number = i + 1,
                name = "Episode ${i + 1}",
                still = "https://example.invalid/still-${i + 1}.jpg",
            )
        }
        val focus = ZoneFocus(listOf(Zone("episodes", count = { episodes.size })), start = "episodes")
        val rowState = CardRowState()
        val activeComposed = mutableSetOf<Int>()
        var maxComposed = 0
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                Box(Modifier.fillMaxSize()) {
                    CardRow(
                        episodes, focus, "episodes", rowState,
                        itemWidth = 316, key = { "${it.season}:${it.number}" },
                        label = { "Episode ${it.number}, ${it.name}" },
                    ) { ep, idx, focused, _ ->
                        androidx.compose.runtime.DisposableEffect(idx) {
                            activeComposed += idx
                            if (activeComposed.size > maxComposed) maxComposed = activeComposed.size
                            onDispose { activeComposed -= idx }
                        }
                        com.velvet.ui.WideCard(ep.still, 316, 16, focused) {}
                    }
                }
            }
            compose.waitForIdle()

            compose.mainClock.autoAdvance = false
            try {
                // Hold Right every 96 ms across all 510 episodes (interrupting the 220 ms slide
                // before idle cleanup can run).
                repeat(509) {
                    focus.handle(RemoteKey.Right)
                    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                    compose.mainClock.advanceTimeBy(96L)
                    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                }

                // Check BEFORE idle cleanup can run: window and retained bitmaps must stay bounded.
                assertEquals("focus reached last episode", 509, focus.index)
                assertTrue(
                    "episodes must actually load stills during hold (loaded=${allocatedBitmaps.size}, active=${activeComposed.size}, max=$maxComposed, scrollX=${rowState.currentScrollX})",
                    allocatedBitmaps.size >= 400,
                )
                assertTrue(
                    "active composed cards during hold must stay bounded (active=${activeComposed.size}, max=$maxComposed)",
                    activeComposed.size <= 25 && maxComposed <= 25,
                )

                var retained = Int.MAX_VALUE
                repeat(8) {
                    System.gc()
                    System.runFinalization()
                    Thread.sleep(15L)
                    retained = allocatedBitmaps.count { it.get() != null }
                    if (retained <= 25) return@repeat
                }
                assertTrue(
                    "retained still bitmaps after GC during hold must stay bounded (retained=$retained, allocated=${allocatedBitmaps.size})",
                    retained <= 25,
                )

                // Reversing immediately mid-hold keeps the destination card mounted without losing focus.
                repeat(3) {
                    focus.handle(RemoteKey.Left)
                    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                    compose.mainClock.advanceTimeBy(96L)
                    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                }
                assertEquals(506, focus.index)
                assertTrue("focused card after reversal stays composed", 506 in activeComposed)
                assertTrue("window stays bounded after reversal (active=${activeComposed.size})", activeComposed.size <= 25)
            } finally {
                compose.mainClock.autoAdvance = true
            }
        } finally {
            controller.pause().stop().destroy()
            coil3.SingletonImageLoader.reset()
        }
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun homeReversingVerticalScrollKeepsVisibleRowsDrawnAcrossAnimationPath() {
        val heroTitle = Title("movie:hero", "Hollow Sun", TitleKind.Movie, year = "2026")
        val rows = List(8) { r ->
            HomeRow.Posters("r$r", "Row $r", List(6) { c -> Title("m:$r:$c", "Row $r Film $c", TitleKind.Movie) })
        }
        val watchState = object : WatchStateRepository {
            override val watchlist: StateFlow<Set<String>> = MutableStateFlow(emptySet())
            override val watched: StateFlow<Set<String>> = MutableStateFlow(emptySet())
            override suspend fun setOnWatchlist(titleId: String, on: Boolean) = WriteOutcome.Saved
            override suspend fun setWatched(titleId: String, watched: Boolean) = WriteOutcome.Saved
        }
        val data = VelvetData(
            home = object : HomeRepository {
                override val featured: Flow<List<Title>> = flowOf(listOf(heroTitle))
                override fun rows(section: Section): Flow<List<HomeRow>> = flowOf(rows)
            },
            watchState = watchState,
            titles = object : TitleRepository {
                override suspend fun details(titleId: String): TitleDetails? = null
                override fun watch(titleId: String): Flow<TitleWatch> = flowOf(TitleWatch())
                override suspend fun episodes(titleId: String, season: Int) = emptyList<Episode>()
                override suspend fun sources(titleId: String, season: Int?, episode: Int?) = emptyList<SourceOption>()
                override suspend fun playback(titleId: String, season: Int?, episode: Int?) = null
            },
            search = object : SearchRepository {
                override suspend fun trending() = SearchResults("", emptyList(), emptyList())
                override fun search(query: String) = kotlinx.coroutines.flow.flowOf(SearchResults(query, emptyList(), emptyList()))
            },
        )
        val nav = object : com.velvet.feature.home.HomeNavigator {
            override fun openDetails(titleId: String) = Unit
            override fun play(title: Title) = Unit
            override fun openTab(tab: Tab) = Unit
            override fun message(text: String) = Unit
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val state = com.velvet.feature.home.HomeState(data, nav, scope, heroRatingsDebounceMs = 0L)
            var rootView: android.view.View? = null
            controller.get().setContent {
                rootView = androidx.compose.ui.platform.LocalView.current
                Box(Modifier.fillMaxSize()) { com.velvet.feature.home.HomeScreen(state, watchState) }
            }
            compose.waitForIdle()
            val view = requireNotNull(rootView)

            compose.mainClock.autoAdvance = false
            try {
                // Press Down 5 times at 96 ms intervals (Hero -> Row 4, never settling so
                // settledPageY remains 0f while pageY advances to ~1715), then reverse Up 3 times.
                repeat(5) {
                    state.onRemoteKey(RemoteKey.Down)
                    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                    compose.mainClock.advanceTimeBy(96L)
                }
                val bmp = android.graphics.Bitmap.createBitmap(view.width.coerceAtLeast(1920), view.height.coerceAtLeast(1080), android.graphics.Bitmap.Config.ARGB_8888)
                val canvas = android.graphics.Canvas(bmp)
                repeat(3) { step ->
                    state.onRemoteKey(RemoteKey.Up)
                    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                    compose.mainClock.advanceTimeBy(32L)
                    bmp.eraseColor(android.graphics.Color.BLACK)
                    view.draw(canvas)
                    // On Up step 2 (Row 4 -> 3 -> 2 -> 1), Row 4 (rowTop=2064) sits exclusively in
                    // the bottom band y=[960..1075] while targetPageY=738 (2064 - 738 = 1326 >= 1080).
                    // Without slideStartPageY, Row 4 is culled and this band renders pure black.
                    if (step == 2) {
                        var bottomBandLit = 0
                        for (y in 960 until 1076 step 4) {
                            for (x in 80 until 1360 step 8) {
                                val px = bmp.getPixel(x, y)
                                if (android.graphics.Color.red(px) > 10 || android.graphics.Color.green(px) > 10 || android.graphics.Color.blue(px) > 10) {
                                    bottomBandLit++
                                }
                            }
                        }
                        assertTrue(
                            "vertical reversal step $step must keep affected lower Row 4 drawn in y=[960..1075] (litPixels=$bottomBandLit)",
                            bottomBandLit > 200,
                        )
                    }
                    compose.mainClock.advanceTimeBy(64L)
                }
            } finally {
                compose.mainClock.autoAdvance = true
            }
        } finally {
            controller.pause().stop().destroy()
            scope.cancel()
        }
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
                override fun search(query: String) = kotlinx.coroutines.flow.flowOf(SearchResults(query, emptyList(), emptyList()))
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

    @Test
    fun playerErrorScreenChooseAnotherSourceOpensPickerAndShowsLoadingHudForAlternative() {
        val sources = listOf(
            SourceOption(
                id = "s0", quality = "1080p", dynamicRange = "", audio = "E-AC-3 5.1 Atmos",
                sizeBytes = 1_500_000_000L, addonName = "FixtureAddon",
                stream = com.velvet.core.model.StreamSource.RemoteTorrent("a".repeat(40), fileIdx = 0),
                seeders = 8,
            ),
            SourceOption(
                id = "s1", quality = "1080p", dynamicRange = "", audio = "E-AC-3 5.1",
                sizeBytes = 1_600_000_000L, addonName = "FixtureAddon",
                stream = com.velvet.core.model.StreamSource.RemoteTorrent("b".repeat(40), fileIdx = 0),
                seeders = 7,
            ),
        )
        val item = PlaybackItem(
            title = Title("series:fixture-err", "Fixture Series", TitleKind.Series),
            episode = Episode(1, 1, "Pilot", 33, null),
            durationMs = 1_800_000L,
            startPositionMs = 0L,
            sources = sources,
            audioTracks = emptyList(),
            subtitleTracks = emptyList(),
            skipSegments = emptyList(),
            imdbId = null,
            malId = null,
        )
        class FakeErrorEngine(initialHasPlayed: Boolean, initialBuffering: Boolean) : PlayerEngine {
            override var playing by mutableStateOf(true)
            override val ended = false
            override val durationMs = 1_800_000L
            override val measuredDurationMs = 1_800_000L
            override val startMeasuredMs = 0L
            override val startRecordAtMs = 0L
            override val decodingToPcm: Boolean? = null
            override var buffering by mutableStateOf(initialBuffering)
            override var hasPlayed by mutableStateOf(initialHasPlayed)
            override val endsOnStop = true
            override var error by mutableStateOf<String?>(null)
            override val video: VideoOutput? = null
            override suspend fun awaitStart(): Long = 0L
            override fun bufferedMs(): Long? = null
            override fun positionMs(): Long = 15_000L
            override fun togglePlay() { playing = !playing }
            override fun seekTo(positionMs: Long) = Unit
            override fun setSubtitlesEnabled(enabled: Boolean) = Unit
            override fun onStop() = Unit
            override fun release() = Unit
        }
        val engines = mutableListOf<FakeErrorEngine>()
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
                override suspend fun sources(titleId: String, season: Int?, episode: Int?): List<SourceOption> = sources
                override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem = item
                override fun watch(titleId: String): Flow<TitleWatch> = flowOf(TitleWatch())
            },
            search = object : SearchRepository {
                override suspend fun trending() = SearchResults("", emptyList(), emptyList())
                override fun search(query: String) = kotlinx.coroutines.flow.flowOf(SearchResults(query, emptyList(), emptyList()))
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
                season = 1,
                episode = 1,
                initialSourceIndex = 0,
                data = data,
                nav = nav,
                scope = scope,
                deps = null,
                sourceChosenByViewer = true,
                engines = { _, _, _, _, _, _ ->
                    val first = engines.isEmpty()
                    FakeErrorEngine(initialHasPlayed = first, initialBuffering = !first).also { engines += it }
                },
            )
            compose.mainClock.autoAdvance = false
            try {
                withActivity(content = { PlayerScreen(state) }) {
                    fun pump() {
                        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                        compose.mainClock.advanceTimeBy(500L)
                    }
                    pump()
                    // Trigger mid-playback fatal error on source 0.
                    engines.single().error = "ERROR_CODE_IO_UNSPECIFIED: IllegalStateException"
                    pump()
                    compose.onNodeWithContentDescription("Choose another source").assertExists()

                    // Enter opens the Source popup focused on alternative source 1.
                    assertTrue(state.onRemoteKey(RemoteKey.Enter))
                    pump()
                    compose.onNodeWithText("Source").assertExists()
                    assertEquals(1, state.focus.index)

                    // Back closes the popup; a second Back exits the player screen.
                    assertTrue(state.onRemoteKey(RemoteKey.Back))
                    pump()
                    assertEquals(false, state.menu.isOpen)
                    assertEquals(false, state.onRemoteKey(RemoteKey.Back))

                    // Opening again and confirming starts source 1 with the Loading HUD visible.
                    assertTrue(state.onRemoteKey(RemoteKey.Enter))
                    assertTrue(state.onRemoteKey(RemoteKey.Enter))
                    pump()
                    assertEquals(1, state.sourceIndex)
                    assertTrue(state.hudVisible)
                    compose.onNodeWithText("Loading…").assertExists()
                }
            } finally {
                compose.mainClock.autoAdvance = true
            }
            state.release()
        } finally {
            scope.cancel()
        }
    }
}
