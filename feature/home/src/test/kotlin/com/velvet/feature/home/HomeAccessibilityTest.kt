package com.velvet.feature.home

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import androidx.test.core.app.ApplicationProvider
import org.robolectric.Shadows
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import com.velvet.feature.api.HomeRepository
import com.velvet.feature.api.HomeRow
import com.velvet.feature.api.SearchRepository
import com.velvet.feature.api.SearchResults
import com.velvet.feature.api.Section
import com.velvet.feature.api.Title
import com.velvet.feature.api.TitleDetails
import com.velvet.feature.api.TitleKind
import com.velvet.feature.api.TitleRepository
import com.velvet.feature.api.TitleWatch
import com.velvet.feature.api.VelvetData
import com.velvet.feature.api.WatchStateRepository
import com.velvet.feature.api.WriteOutcome
import com.velvet.ui.RemoteKey
import com.velvet.ui.Tab
import com.velvet.ui.px
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies Issue #13 at the real Android AccessibilityNodeProvider seam (the same
 * AccessibilityNodeInfo tree uiautomator and TalkBack inspect): every text button,
 * tab, and icon button is exposed as a single clickable, focusable android.widget.Button
 * whose focused/selected state follows ZoneFocus as the remote moves.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-xhdpi")
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class HomeAccessibilityTest {

    @get:Rule
    val composeRule = createComposeRule()

    private data class A11yNode(
        val className: String,
        val text: String,
        val contentDesc: String,
        val stateDesc: String,
        val clickable: Boolean,
        val focusable: Boolean,
        val focused: Boolean,
        val checked: Boolean,
        val childCount: Int,
    )

    private fun dumpAccessibilityNodes(view: View): List<A11yNode> {
        val delegate = androidx.core.view.ViewCompat.getAccessibilityDelegate(view)
            ?: error("Compose view has no ViewCompat AccessibilityDelegate")
        delegate::class.java.getDeclaredField("accessibilityForceEnabledForTesting").apply {
            isAccessible = true
            setBoolean(delegate, true)
        }
        delegate::class.java.getDeclaredField("currentSemanticsNodesInvalidated").apply {
            isAccessible = true
            setBoolean(delegate, true)
        }
        val provider = delegate.getAccessibilityNodeProvider(view)
            ?: error("Compose delegate has no AccessibilityNodeProviderCompat")
        val getNodes = delegate::class.java.getDeclaredMethod("getCurrentSemanticsNodes").apply { isAccessible = true }
        val nodesMap = getNodes.invoke(delegate) as androidx.collection.IntObjectMap<*>
        val collected = mutableListOf<A11yNode>()
        nodesMap.forEach { virtualId, entry ->
            if (virtualId == AccessibilityNodeProvider.HOST_VIEW_ID) return@forEach
            val compat = provider.createAccessibilityNodeInfo(virtualId) ?: return@forEach
            val info = compat.unwrap()
            val semanticsNode = entry!!::class.java.getMethod("getSemanticsNode").invoke(entry)
                as androidx.compose.ui.semantics.SemanticsNode
            val replacedChildren = semanticsNode::class.java.getMethod("getReplacedChildren\$ui_release").invoke(semanticsNode) as List<*>
            val childCount = replacedChildren.size
            collected += A11yNode(
                className = info.className?.toString().orEmpty(),
                text = info.text?.toString().orEmpty(),
                contentDesc = info.contentDescription?.toString().orEmpty(),
                stateDesc = info.stateDescription?.toString().orEmpty(),
                clickable = info.isClickable,
                focusable = info.isFocusable,
                focused = info.isFocused,
                checked = info.isChecked,
                childCount = childCount,
            )
        }
        return collected
    }

    @Test
    fun textButtonsTabsAndIconButtonsExposeSingleFocusableClickableButtonNodesAndMoveFocus() {
        val am = ApplicationProvider.getApplicationContext<Context>().getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        Shadows.shadowOf(am).apply {
            setEnabled(true)
            setTouchExplorationEnabled(true)
            setEnabledAccessibilityServiceList(listOf(AccessibilityServiceInfo()))
        }
        val heroTitle = Title(
            id = "movie:hollow-sun",
            name = "Hollow Sun",
            kind = TitleKind.Movie,
            year = "2026",
            synopsis = "A quiet space drama.",
        )
        val data = fakeData(heroTitle)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val state = HomeState(
                data = data,
                nav = object : HomeNavigator {
                    override fun openTab(tab: Tab) = Unit
                    override fun openDetails(titleId: String) = Unit
                    override fun play(title: Title) = Unit
                    override fun message(text: String) = Unit
                },
                scope = scope,
            )
            var composeView: View? = null
            composeRule.setContent {
                composeView = LocalView.current
                CompositionLocalProvider(LocalDensity provides Density(2f, 1f)) {
                    Box(Modifier.size(1920.px, 1080.px)) {
                        HomeScreen(state, data.watchState)
                    }
                }
            }
            composeRule.waitForIdle()

            val view = requireNotNull(composeView)
            val initial = dumpAccessibilityNodes(view)

            // 1. Text button ("Play Hollow Sun"): focused, clickable Button with one merged node.
            val playNodes = initial.filter { it.contentDesc == "Play Hollow Sun" }
            assertEquals("exactly one node for Play Hollow Sun (all=${initial.size}): $initial", 1, playNodes.size)
            val play = playNodes.single()
            assertEquals("android.widget.Button", play.className)
            assertTrue("Play button must be clickable", play.clickable)
            assertTrue("Play button must be focusable", play.focusable)
            assertTrue("Play button must be focused initially", play.focused)
            assertTrue("Play button must expose checked/selected state initially", play.checked)
            assertEquals("Play button must have no unmerged children", 0, play.childCount)
            assertTrue("no stray unmerged Play TextView", initial.none { it.text == "Play" && it.className == "android.widget.TextView" })

            // 2. Tab ("Movies"): clickable Button with one merged node and no separate TextView.
            val moviesNodes = initial.filter { it.contentDesc == "Movies" }
            assertEquals("exactly one node for Movies tab: $moviesNodes", 1, moviesNodes.size)
            val movies = moviesNodes.single()
            assertEquals("android.widget.Button", movies.className)
            assertTrue("Movies tab must be clickable", movies.clickable)
            assertTrue("Movies tab must be focusable", movies.focusable)
            assertFalse("Movies tab is not focused initially", movies.focused)
            assertEquals("Movies tab must have no unmerged children", 0, movies.childCount)
            assertTrue("no stray unmerged Movies TextView", initial.none { it.text == "Movies" && it.className == "android.widget.TextView" })

            // 3. Icon button ("Search"): clickable Button with one merged node.
            val searchNodes = initial.filter { it.contentDesc == "Search" }
            assertEquals("exactly one node for Search icon button: $searchNodes", 1, searchNodes.size)
            val search = searchNodes.single()
            assertEquals("android.widget.Button", search.className)
            assertTrue("Search icon button must be clickable", search.clickable)
            assertTrue("Search icon button must be focusable", search.focusable)
            assertFalse("Search icon button is not focused initially", search.focused)
            assertEquals(0, search.childCount)

            // 4. Move remote Right onto "Add to Watchlist" (which expands its label VText on focus):
            // focus flag moves, and the button remains a single clickable Button even with visible text.
            composeRule.runOnIdle { state.onRemoteKey(RemoteKey.Right) }
            composeRule.waitForIdle()
            val afterRight = dumpAccessibilityNodes(view)
            val playAfterRight = afterRight.single { it.contentDesc == "Play Hollow Sun" }
            val watchlistAfterRight = afterRight.single { it.contentDesc == "Add to Watchlist" }
            assertFalse("Play loses focus after Right", playAfterRight.focused)
            assertEquals("android.widget.Button", watchlistAfterRight.className)
            assertTrue("focused ActionButton stays clickable", watchlistAfterRight.clickable)
            assertTrue("focused ActionButton gains focused=true", watchlistAfterRight.focused)
            assertTrue("focused ActionButton gains checked=true", watchlistAfterRight.checked)
            assertEquals("focused ActionButton stays one merged node", 0, watchlistAfterRight.childCount)

            // 5. Back opens the side rail (on the active tab "Home"), then Down to "Movies":
            composeRule.runOnIdle {
                state.onRemoteKey(RemoteKey.Back)
                state.onRemoteKey(RemoteKey.Down)
            }
            composeRule.waitForIdle()
            val afterTabMove = dumpAccessibilityNodes(view)
            val moviesFocused = afterTabMove.single { it.contentDesc == "Movies" }
            val watchlistUnfocused = afterTabMove.single { it.contentDesc == "Add to Watchlist" }
            assertFalse("Watchlist loses focus after moving to the rail", watchlistUnfocused.focused)
            assertEquals("android.widget.Button", moviesFocused.className)
            assertTrue("Movies tab gains focused=true", moviesFocused.focused)
            assertTrue("Movies tab gains checked=true", moviesFocused.checked)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun continueWatchingCardsExposeButtonRoleWithEpisodeRemainingTimeAndProgressState() {
        val am = ApplicationProvider.getApplicationContext<Context>().getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        Shadows.shadowOf(am).apply {
            setEnabled(true)
            setTouchExplorationEnabled(true)
            setEnabledAccessibilityServiceList(listOf(AccessibilityServiceInfo()))
        }
        val heroTitle = Title(
            id = "movie:hollow",
            name = "Hollow Sun",
            year = "2026",
            kind = TitleKind.Movie,
            genres = listOf("Sci-Fi"),
            synopsis = "A desert convoy.",
        )
        val cwSeries = Title(
            id = "series:meridian",
            name = "Saltwater Meridian",
            year = "2025",
            kind = TitleKind.Series,
            genres = listOf("Mystery"),
            synopsis = "A tide surveyor.",
        )
        val cwItem = com.velvet.feature.api.ContinueItem(
            title = cwSeries,
            progress = com.velvet.feature.api.WatchProgress(
                season = 2,
                episode = 4,
                fraction = 0.64f,
                remainingMinutes = 18,
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val data = fakeData(
                heroTitle,
                rows = listOf(HomeRow.ContinueWatching("cw", "Continue Watching", listOf(cwItem))),
            )
            val state = HomeState(
                section = Section.Home,
                data = data,
                nav = object : HomeNavigator {
                    override fun openDetails(titleId: String) = Unit
                    override fun play(title: Title) = Unit
                    override fun openTab(tab: Tab) = Unit
                    override fun message(text: String) = Unit
                },
                scope = scope,
            )
            var composeView: View? = null
            composeRule.setContent {
                composeView = LocalView.current
                CompositionLocalProvider(LocalDensity provides Density(2f, 1f)) {
                    Box(Modifier.size(1920.px, 1080.px)) {
                        HomeScreen(state, data.watchState)
                    }
                }
            }
            composeRule.waitForIdle()

            val nodes = dumpAccessibilityNodes(requireNotNull(composeView))
            val cwNode = nodes.single { it.contentDesc == "Saltwater Meridian" }
            assertEquals("Continue Watching card must keep Button role", "android.widget.Button", cwNode.className)
            assertTrue("Continue Watching card must be clickable", cwNode.clickable)
            assertTrue("Continue Watching card must be focusable", cwNode.focusable)
            assertTrue("stateDescription must include episode S2 · E4 (was '${cwNode.stateDesc}')", cwNode.stateDesc.contains("S2 · E4"))
            assertTrue("stateDescription must include remaining time 18 min left (was '${cwNode.stateDesc}')", cwNode.stateDesc.contains("18 min left"))
            assertTrue("stateDescription must include progress 64% (was '${cwNode.stateDesc}')", cwNode.stateDesc.contains("64%"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun scrolledOffRowsAndHeroAreHiddenFromAccessibilityWhileFocusedRowStaysExposed() {
        val am = ApplicationProvider.getApplicationContext<Context>().getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        Shadows.shadowOf(am).apply {
            setEnabled(true)
            setTouchExplorationEnabled(true)
            setEnabledAccessibilityServiceList(listOf(AccessibilityServiceInfo()))
        }
        val heroTitle = Title(id = "movie:hero", name = "Hollow Sun", kind = TitleKind.Movie, year = "2026")
        val row0Title = Title(id = "movie:r0", name = "Row Zero Film", kind = TitleKind.Movie)
        val row1Title = Title(id = "movie:r1", name = "Row One Film", kind = TitleKind.Movie)
        val row2Title = Title(id = "movie:r2", name = "Row Two Film", kind = TitleKind.Movie)
        val row3Title = Title(id = "movie:r3", name = "Row Three Film", kind = TitleKind.Movie)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val data = fakeData(
                heroTitle,
                rows = listOf(
                    HomeRow.Posters("r0", "Row Zero", listOf(row0Title)),
                    HomeRow.Posters("r1", "Row One", listOf(row1Title)),
                    HomeRow.Posters("r2", "Row Two", listOf(row2Title)),
                    HomeRow.Posters("r3", "Row Three", listOf(row3Title)),
                ),
            )
            val state = HomeState(
                section = Section.Home,
                data = data,
                nav = object : HomeNavigator {
                    override fun openDetails(titleId: String) = Unit
                    override fun play(title: Title) = Unit
                    override fun openTab(tab: Tab) = Unit
                    override fun message(text: String) = Unit
                },
                scope = scope,
            )
            var composeView: View? = null
            composeRule.setContent {
                composeView = LocalView.current
                CompositionLocalProvider(LocalDensity provides Density(2f, 1f)) {
                    Box(Modifier.size(1920.px, 1080.px)) {
                        HomeScreen(state, data.watchState)
                    }
                }
            }
            composeRule.waitForIdle()
            val view = requireNotNull(composeView)

            // At Hero, off-screen Row 2 (top = 1250 >= 1080) is hidden from accessibility.
            val atHero = dumpAccessibilityNodes(view)
            assertTrue("Row 0 visible at Hero", atHero.any { it.contentDesc == "Row Zero Film" })
            assertTrue("off-screen Row 2 hidden at Hero", atHero.none { it.contentDesc == "Row Two Film" })

            // Move DOWN to Row 0, then DOWN to Row 1 (scrolling Hero and Row 0 off-screen).
            composeRule.runOnIdle {
                state.onRemoteKey(RemoteKey.Down)
                state.onRemoteKey(RemoteKey.Down)
            }
            composeRule.waitForIdle()
            val atRow1 = dumpAccessibilityNodes(view)
            assertTrue("scrolled Hero Play button hidden at Row 1", atRow1.none { it.contentDesc == "Play Hollow Sun" })
            assertTrue("faded Row 0 hidden at Row 1", atRow1.none { it.contentDesc == "Row Zero Film" })
            val focusedRow1 = atRow1.single { it.contentDesc == "Row One Film" }
            assertTrue("focused Row 1 card stays exposed and focused", focusedRow1.focused && focusedRow1.clickable)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun insertingContinueWatchingAboveSelectedRowKeepsFocusedCardExposedToTalkBack() {
        val am = ApplicationProvider.getApplicationContext<Context>().getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        Shadows.shadowOf(am).apply {
            setEnabled(true)
            setTouchExplorationEnabled(true)
            setEnabledAccessibilityServiceList(listOf(AccessibilityServiceInfo()))
        }
        val heroTitle = Title(id = "movie:hero", name = "Hollow Sun", kind = TitleKind.Movie, year = "2026")
        val catalogItems = List(40) { i -> Title(id = "movie:cat-$i", name = "Catalog Film $i", kind = TitleKind.Movie) }
        val catalogRow = HomeRow.Posters("catalog", "Popular", catalogItems)
        val trailingRow = HomeRow.Posters("trailing", "More Films", listOf(Title(id = "movie:trail-0", name = "Trailing Film 0", kind = TitleKind.Movie)))
        val cwRow = HomeRow.ContinueWatching(
            "cw",
            "Continue Watching",
            listOf(
                com.velvet.feature.api.ContinueItem(
                    title = Title(id = "series:cw0", name = "Inserted Show", kind = TitleKind.Series),
                    progress = com.velvet.feature.api.WatchProgress(season = 1, episode = 2, fraction = 0.5f, remainingMinutes = 20),
                ),
            ),
        )
        // Start with two initial rows so inserting Continue Watching above catalogRow (0 -> 1)
        // reuses catalogRow's A11yHiddenNode instead of recreating it.
        val rowsFlow = MutableStateFlow<List<HomeRow>>(listOf(catalogRow, trailingRow))
        val watchState = object : WatchStateRepository {
            override val watchlist: StateFlow<Set<String>> = MutableStateFlow(emptySet())
            override val watched: StateFlow<Set<String>> = MutableStateFlow(emptySet())
            override suspend fun setOnWatchlist(titleId: String, on: Boolean) = WriteOutcome.Saved
            override suspend fun setWatched(titleId: String, watched: Boolean) = WriteOutcome.Saved
        }
        val data = VelvetData(
            home = object : HomeRepository {
                override val featured: Flow<List<Title>> = flowOf(listOf(heroTitle))
                override fun rows(section: Section): Flow<List<HomeRow>> = rowsFlow
            },
            watchState = watchState,
            titles = object : TitleRepository {
                override suspend fun details(titleId: String): TitleDetails? = null
                override fun watch(titleId: String): Flow<TitleWatch> = flowOf(TitleWatch())
                override suspend fun episodes(titleId: String, season: Int) = emptyList<com.velvet.feature.api.Episode>()
                override suspend fun sources(titleId: String, season: Int?, episode: Int?) = emptyList<com.velvet.feature.api.SourceOption>()
                override suspend fun playback(titleId: String, season: Int?, episode: Int?) = null
            },
            search = object : SearchRepository {
                override suspend fun trending() = SearchResults("", emptyList(), emptyList())
                override fun search(query: String) = kotlinx.coroutines.flow.flowOf(SearchResults(query, emptyList(), emptyList()))
            },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val state = HomeState(
                section = Section.Home,
                data = data,
                nav = object : HomeNavigator {
                    override fun openDetails(titleId: String) = Unit
                    override fun play(title: Title) = Unit
                    override fun openTab(tab: Tab) = Unit
                    override fun message(text: String) = Unit
                },
                scope = scope,
            )
            var composeView: View? = null
            composeRule.setContent {
                composeView = LocalView.current
                CompositionLocalProvider(LocalDensity provides Density(2f, 1f)) {
                    Box(Modifier.size(1920.px, 1080.px)) {
                        HomeScreen(state, data.watchState)
                    }
                }
            }
            composeRule.waitForIdle()
            val view = requireNotNull(composeView)

            // Move DOWN into catalogRow (index 0) and settle on card 35.
            composeRule.runOnIdle {
                state.onRemoteKey(RemoteKey.Down)
                repeat(35) { state.onRemoteKey(RemoteKey.Right) }
            }
            composeRule.mainClock.advanceTimeBy(1_500L)
            composeRule.waitForIdle()
            assertEquals("row:catalog", state.focus.zoneId)
            assertEquals(35, state.focus.index)
            val beforeInsert = dumpAccessibilityNodes(view).single { it.contentDesc == "Catalog Film 35" }
            assertTrue("card 35 must be focused before insertion", beforeInsert.focused)

            // Insert Continue Watching above the selected catalog row (shifting catalogRow 0 -> 1).
            composeRule.runOnIdle { rowsFlow.value = listOf(cwRow, catalogRow, trailingRow) }
            composeRule.mainClock.advanceTimeBy(1_500L)
            composeRule.waitForIdle()

            assertEquals("ZoneFocus retains catalog row after CW insertion", "row:catalog", state.focus.zoneId)
            assertEquals("ZoneFocus retains card 35 after CW insertion", 35, state.focus.index)
            val afterNodes = dumpAccessibilityNodes(view)
            val focusedAfter = afterNodes.filter { it.contentDesc == "Catalog Film 35" }
            assertEquals("Catalog Film 35 must stay exposed to TalkBack after CW insertion (exposed=${afterNodes.map { it.contentDesc }})", 1, focusedAfter.size)
            assertTrue("Catalog Film 35 must remain focused and clickable", focusedAfter.single().focused && focusedAfter.single().clickable)
        } finally {
            scope.cancel()
        }
    }

    private fun fakeData(
        heroTitle: Title,
        rows: List<HomeRow> = listOf(HomeRow.Posters("popular", "Popular", listOf(heroTitle))),
    ): VelvetData {
        val watchState = object : WatchStateRepository {
            override val watchlist: StateFlow<Set<String>> = MutableStateFlow(emptySet())
            override val watched: StateFlow<Set<String>> = MutableStateFlow(emptySet())
            override suspend fun setOnWatchlist(titleId: String, on: Boolean) = WriteOutcome.Saved
            override suspend fun setWatched(titleId: String, watched: Boolean) = WriteOutcome.Saved
        }
        val homeRepo = object : HomeRepository {
            override val featured: Flow<List<Title>> = flowOf(listOf(heroTitle))
            override fun rows(section: Section): Flow<List<HomeRow>> = flowOf(rows)
        }
        val titlesRepo = object : TitleRepository {
            override suspend fun details(titleId: String): TitleDetails? = null
            override fun watch(titleId: String): Flow<TitleWatch> = flowOf(TitleWatch())
            override suspend fun episodes(titleId: String, season: Int) = emptyList<com.velvet.feature.api.Episode>()
            override suspend fun sources(titleId: String, season: Int?, episode: Int?) = emptyList<com.velvet.feature.api.SourceOption>()
            override suspend fun playback(titleId: String, season: Int?, episode: Int?) = null
        }
        val searchRepo = object : SearchRepository {
            override suspend fun trending() = SearchResults("", emptyList(), emptyList())
            override fun search(query: String) = kotlinx.coroutines.flow.flowOf(SearchResults(query, emptyList(), emptyList()))
        }
        return VelvetData(homeRepo, watchState, titlesRepo, searchRepo)
    }
}
