package com.velvet.tv.app

import com.velvet.feature.player.PlayerState
import kotlinx.coroutines.CompletableDeferred
import com.velvet.feature.account.FinishingSignOutState
import com.velvet.feature.account.SignInState
import com.velvet.feature.home.HomeState
import com.velvet.tv.app.data.Fixture
import com.velvet.tv.app.data.Fixture.Companion.noUser
import com.velvet.tv.app.data.Fixture.Companion.signedInAs
import com.velvet.tv.app.data.RealData
import com.velvet.ui.RemoteKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Which screen is at the bottom of the stack, for every state the data
 * adapter's gate can be in. The navigator is the real one, over the real
 * adapter and Milestone 2's fake client.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppNavigatorTest {
    private val scheduler = TestCoroutineScheduler()
    private val main = UnconfinedTestDispatcher(scheduler)

    @Before
    fun setMain() = Dispatchers.setMain(main)

    @After
    fun resetMain() = Dispatchers.resetMain()

    private fun TestScope.navigatorOver(f: Fixture) = AppNavigator(
        f.real.data, playbackDeps = null, parentJob = backgroundScope.coroutineContext[Job]!!,
        account = f.client.account, real = f.real, version = "test",
    )

    private val AppNavigator.root get() = stack.firstOrNull()?.state

    @Test
    fun beforeTheAdapterKnowsWhoIsSignedInThereIsNoScreenAtAll() = runTest(main) {
        // The adapter has not run yet: its gate still says "starting".
        val f = Fixture(backgroundScope, StandardTestDispatcher(scheduler))
        val nav = navigatorOver(f)
        assertEquals(RealData.Gate.Starting, f.real.gate.value)
        assertEquals(0, nav.stack.size)

        advanceTimeBy(1_000L)
        runCurrent()
        assertTrue(nav.root is HomeState)
    }

    @Test
    fun aSignedInAccountStartsOnHomeAndNobodyOnSignIn() = runTest(main) {
        assertTrue(navigatorOver(Fixture(backgroundScope, main)).root is HomeState)
        assertTrue(navigatorOver(Fixture(backgroundScope, main, startAs = noUser)).root is SignInState)
    }

    @Test
    fun whileASignOutIsNotFinishedOnlyTheFinishingScreenIsThere() = runTest(main) {
        val f = Fixture(backgroundScope, main)
        val nav = navigatorOver(f)
        f.traktCannotBeReached = true
        nav.signOut()
        advanceTimeBy(10_000L)
        runCurrent()

        assertEquals(RealData.Gate.FinishingSignOut, f.real.gate.value)
        assertTrue(nav.root is FinishingSignOutState)
        assertEquals(1, nav.stack.size)

        // A launcher card is opened: there is nothing to play it for.
        nav.openPlayback(PlayLink("movie:tt0000001", null, null))
        assertEquals(1, nav.stack.size)
        // Back leads nowhere.
        assertTrue("Back is taken by the screen", nav.onKey(RemoteKey.Back))
        assertTrue(nav.root is FinishingSignOutState)
    }

    @Test
    fun aSignInScreenSayingItIsDoneDoesNotOpenHomeByItself() = runTest(main) {
        val f = Fixture(backgroundScope, main)
        val nav = navigatorOver(f)
        f.traktCannotBeReached = true
        nav.signOut()
        advanceTimeBy(10_000L)
        runCurrent()
        assertTrue(nav.root is FinishingSignOutState)

        // The data layer names a new user (a QR code approved on a phone), and a sign-in
        // screen that was still polling reports success. The last account's Trakt is still connected.
        f.account.value = signedInAs("user-b")
        nav.signedIn()
        runCurrent()
        assertTrue("no Home, and with it no Settings, for someone the adapter has not let in", nav.root is FinishingSignOutState)

        // Trakt is disconnected at last: now B gets Home.
        f.traktCannotBeReached = false
        f.real.retryPending()
        runCurrent()
        assertEquals(RealData.Gate.SignedIn, f.real.gate.value)
        assertTrue(nav.root is HomeState)
    }

    @Test
    fun aLateSignedInCallAfterTheAccountLeftChangesNothing() = runTest(main) {
        val f = Fixture(backgroundScope, main, startAs = noUser)
        val nav = navigatorOver(f)
        val signIn = nav.root
        assertTrue(signIn is SignInState)

        // Nobody is signed in as far as the adapter knows, whatever a screen believes.
        nav.signedIn()
        runCurrent()
        assertTrue("the very same sign-in screen stays", nav.root === signIn)

        // When the adapter lets an account in, Home comes up by itself, once.
        f.account.value = signedInAs("user-a")
        runCurrent()
        val home = nav.root
        assertTrue(home is HomeState)
        nav.signedIn()
        assertTrue("and a repeated call does not rebuild it", nav.root === home)
    }

    @Test
    fun signingOutEndsOnSignIn() = runTest(main) {
        val f = Fixture(backgroundScope, main)
        val nav = navigatorOver(f)
        nav.signOut()
        advanceTimeBy(1_000L)
        runCurrent()
        assertTrue(nav.root is SignInState)
        assertEquals(1, nav.stack.size)
    }

    @Test
    fun anotherAccountInPlaceOfTheFirstFindsNothingOfItOpen() = runTest(main) {
        val f = Fixture(backgroundScope, main)
        val nav = navigatorOver(f)
        val homeOfA = nav.root
        // A has a title open.
        nav.openDetails("movie:tt9000001")
        assertEquals(2, nav.stack.size)

        // B is signed in straight after A, with no sign-out in between.
        f.account.value = signedInAs("user-b")
        advanceTimeBy(1_000L)
        runCurrent()

        assertEquals("A's title screen is gone", 1, nav.stack.size)
        assertTrue(nav.root is HomeState)
        assertTrue("and Home is B's own, built anew", nav.root !== homeOfA)
    }

    @Test
    fun theFinishingScreenIsUpWhileTheSignOutIsStillRunning() = runTest(main) {
        val f = Fixture(backgroundScope, main)
        val nav = navigatorOver(f)
        nav.openTab(com.velvet.ui.Tab.Settings)
        f.logoutGate = kotlinx.coroutines.CompletableDeferred()

        nav.signOut()
        runCurrent()
        // The logout has not answered yet. Settings is no longer there to take a key.
        assertTrue(nav.root is FinishingSignOutState)
        assertEquals(1, nav.stack.size)

        f.logoutGate!!.complete(Unit)
        advanceTimeBy(1_000L)
        runCurrent()
        assertTrue(nav.root is SignInState)
    }


    @Test
    fun aLauncherCardStillBeingLookedUpWhenAnotherAccountTakesOverOpensNoPlayer() = runTest(main) {
        val f = Fixture(backgroundScope, main)
        val nav = navigatorOver(f)
        // A's card names its episode by the addon's own id, so the title's episode list is asked for.
        f.metaGate = CompletableDeferred()
        nav.openPlayback(PlayLink("series:tt9000101", null, null, videoId = "tt9000101:1:2"))
        assertEquals(1, nav.stack.size)

        // B is signed in before the answer is back. B starts on a Home of one screen, as A had.
        f.account.value = signedInAs("user-b")
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1, nav.stack.size)

        f.metaGate!!.complete(Unit)
        runCurrent()
        assertEquals("A's card does not start playing for B", 1, nav.stack.size)
        assertTrue(nav.root is HomeState)
    }

    @Test
    fun aLauncherCardLookedUpUnderTheSameAccountOpensItsEpisode() = runTest(main) {
        val f = Fixture(backgroundScope, main)
        val nav = navigatorOver(f)
        f.metaGate = CompletableDeferred()
        nav.openPlayback(PlayLink("series:tt9000101", null, null, videoId = "tt9000101:1:2"))
        f.metaGate!!.complete(Unit)
        runCurrent()
        assertEquals("the player is on top of Home", 2, nav.stack.size)
    }


    @Test
    fun aLauncherCardLookedUpWhileStoppedWaitsForOnStartAndNeverStartsBehindLauncher() = runTest(main) {
        val f = Fixture(backgroundScope, main)
        val nav = navigatorOver(f)
        f.metaGate = CompletableDeferred()
        nav.openPlayback(PlayLink("series:tt9000101", null, null, videoId = "tt9000101:1:2"))
        assertEquals(1, nav.stack.size)

        // Viewer presses Home before the episode lookup finishes: nothing opens while stopped.
        nav.onStop()
        f.metaGate!!.complete(Unit)
        runCurrent()
        assertEquals("stopped app must not push a player behind the launcher", 1, nav.stack.size)
        assertTrue(nav.top!!.state is HomeState)

        // Returning to the app resolves the pending Watch Next episode and opens the player.
        nav.onStart()
        runCurrent()
        assertEquals("pending Watch Next episode opens once the app returns to foreground", 2, nav.stack.size)
        assertTrue(nav.top!!.state is PlayerState)
    }

    @Test
    fun aNewerLinkOrBackCancelsAnOlderPendingEpisodeLookup() = runTest(main) {
        val f = Fixture(backgroundScope, main)
        val nav = navigatorOver(f)
        f.metaGate = CompletableDeferred()
        nav.openPlayback(PlayLink("series:tt9000101", null, null, videoId = "tt9000101:1:2"))
        assertEquals(1, nav.stack.size)

        // A newer movie link arrives before the old episode lookup finishes, then the viewer backs out.
        nav.openPlayback(PlayLink("movie:tt9000001", null, null))
        runCurrent()
        assertEquals(2, nav.stack.size)
        assertTrue(nav.top!!.state is PlayerState)
        nav.onKey(RemoteKey.Back)
        assertEquals(1, nav.stack.size)

        // The stale episode lookup completes: it was superseded and must not open.
        f.metaGate!!.complete(Unit)
        runCurrent()
        assertEquals("stale episode lookup must not open after a newer link and Back", 1, nav.stack.size)
        assertTrue(nav.top!!.state is HomeState)

        // Also when pressing Back directly on Home during an in-flight episode lookup (even across stop/start).
        f.metaGate = CompletableDeferred()
        nav.openPlayback(PlayLink("series:tt9000101", null, null, videoId = "tt9000101:1:2"))
        nav.onKey(RemoteKey.Back)
        f.metaGate!!.complete(Unit)
        nav.onStop()
        nav.onStart()
        runCurrent()
        assertEquals("Back cancels the pending lookup permanently", 1, nav.stack.size)
        assertTrue(nav.top!!.state is HomeState)
    }

    @Test
    fun aWatchNextPlayerPushedWhileStoppedWaitsForOnStartBeforeStartingPlayback() = runTest(main) {
        val f = Fixture(backgroundScope, main)
        val nav = navigatorOver(f)
        nav.onStop()

        // Warm deep link arrives before onStart().
        nav.openPlayback(PlayLink("movie:tt9000001", null, null))
        runCurrent()
        val player = nav.top!!.state as PlayerState
        assertEquals("nothing starts playing while the activity is stopped", null, player.engine)

        nav.onStart()
        runCurrent()
        assertTrue("playback starts once onStart() brings the app to the foreground", player.engine != null || player.failure != null)
    }

    @Test
    fun aSourcePickedOnTheTitleScreenReachesThePlayerAsTheViewersOwn() = runTest(main) {
        val f = Fixture(backgroundScope, main)
        val nav = navigatorOver(f)
        val picked = com.velvet.feature.api.SourceOption("s0", "1080p", "", "", null, "Harbor")
        nav.play("movie:tt9000001", null, null, picked, sourceChosen = true)
        assertTrue((nav.top!!.state as PlayerState).keepsToViewersSource)

        // The same source handed over without the viewer having picked it is not.
        nav.close(nav.top!!.state)
        nav.play("movie:tt9000001", null, null, picked)
        assertEquals(false, (nav.top!!.state as PlayerState).keepsToViewersSource)
    }


    @Test
    fun theNextEpisodesPlayerIsToldItContinuesABinge() = runTest(main) {
        val f = Fixture(backgroundScope, main)
        val nav = navigatorOver(f)
        nav.play("series:tt9000101", 1, 1, null)
        assertEquals(false, (nav.top!!.state as PlayerState).continuesBinge)

        nav.playNext("series:tt9000101", 1, 2, 0)
        assertEquals("one player, the next episode's", 2, nav.stack.size)
        assertTrue((nav.top!!.state as PlayerState).continuesBinge)
    }

    @Test
    fun playFromDetailsAfterSourceListReordersStartsSameSourceByStableIdentityNotRowIndex() = runTest(main) {
        val f = Fixture(backgroundScope, main)
        val harborV1 = com.velvet.feature.api.SourceOption(
            "s0", "1080p", "", "AAC", 2_000_000_000L, "Harbor",
            stream = com.velvet.core.model.StreamSource.DirectHttp("https://cdn.invalid/harbor.mp4?token=expired"),
            refreshKey = "stable-harbor",
        )
        val inserted720 = com.velvet.feature.api.SourceOption(
            "s0", "720p", "", "AAC", 900_000_000L, "NewAddon",
            stream = com.velvet.core.model.StreamSource.DirectHttp("https://cdn.invalid/new720.mp4"),
            refreshKey = "stable-new720",
        )
        val harborV2 = harborV1.copy(
            id = "s1",
            stream = com.velvet.core.model.StreamSource.DirectHttp("https://cdn.invalid/harbor.mp4?token=fresh"),
        )
        val best4k = com.velvet.feature.api.SourceOption(
            "s1", "4K", "HDR10", "E-AC-3 5.1", 12_000_000_000L, "Best",
            stream = com.velvet.core.model.StreamSource.DirectHttp("https://cdn.invalid/best4k.mp4"),
            refreshKey = "stable-best4k",
        )
        var playbackSources = listOf(inserted720, harborV2)
        val base = f.real.data
        val titles = object : com.velvet.feature.api.TitleRepository by base.titles {
            override suspend fun sources(titleId: String, season: Int?, episode: Int?) = listOf(harborV1)
            override suspend fun playback(titleId: String, season: Int?, episode: Int?) =
                base.titles.playback(titleId, season, episode)?.copy(sources = playbackSources)
        }
        val wrapped = com.velvet.feature.api.VelvetData(base.home, base.watchState, titles, base.search, base.playback, base.sourcePicks)
        val nav = AppNavigator(wrapped, playbackDeps = null, parentJob = backgroundScope.coroutineContext[Job]!!)

        // Details loads Harbor at index 0; viewer presses Play after the addon reordered its fresh list.
        nav.openDetails("movie:tt9000001")
        runCurrent()
        nav.onKey(RemoteKey.Enter)
        runCurrent()
        val reorderedPlayer = nav.top!!.state as PlayerState
        assertEquals(
            "Play resolves Harbor at index 1 in the reordered list instead of blind index 0",
            "https://cdn.invalid/harbor.mp4?token=fresh",
            (reorderedPlayer.source?.stream as? com.velvet.core.model.StreamSource.DirectHttp)?.url,
        )

        // Back on Details; if Harbor disappears completely, Play falls back to ranking (best4k at index 1), not blind index 0.
        nav.onKey(RemoteKey.Back)
        playbackSources = listOf(inserted720, best4k)
        nav.onKey(RemoteKey.Enter)
        runCurrent()
        val fallbackPlayer = nav.top!!.state as PlayerState
        assertEquals(
            "Play falls back to normal ranking when the previously selected source disappeared",
            "https://cdn.invalid/best4k.mp4",
            (fallbackPlayer.source?.stream as? com.velvet.core.model.StreamSource.DirectHttp)?.url,
        )
    }

    @Test
    fun manuallyPickingSecondOfTwoIdenticalMetadataDirectStreamsStartsSecondUrl() = runTest(main) {
        val f = Fixture(backgroundScope, main)
        val mirror1 = com.velvet.feature.api.SourceOption(
            "s0", "1080p", "", "AAC", 2_000_000_000L, "Harbor",
            stream = com.velvet.core.model.StreamSource.DirectHttp("https://cdn.invalid/mirror1.mp4?token=v1"),
            refreshKey = "harbor-same",
        )
        val mirror2 = mirror1.copy(
            id = "s1",
            stream = com.velvet.core.model.StreamSource.DirectHttp("https://cdn.invalid/mirror2.mp4?token=v1"),
        )
        val mirror1v2 = mirror1.copy(id = "s0", stream = com.velvet.core.model.StreamSource.DirectHttp("https://cdn.invalid/mirror1.mp4?token=v2"))
        val mirror2v2 = mirror2.copy(id = "s1", stream = com.velvet.core.model.StreamSource.DirectHttp("https://cdn.invalid/mirror2.mp4?token=v2"))
        var playbackSources = listOf(mirror1, mirror2)
        val base = f.real.data
        val titles = object : com.velvet.feature.api.TitleRepository by base.titles {
            override suspend fun sources(titleId: String, season: Int?, episode: Int?) = listOf(mirror1, mirror2)
            override suspend fun playback(titleId: String, season: Int?, episode: Int?) =
                base.titles.playback(titleId, season, episode)?.copy(sources = playbackSources)
        }
        val wrapped = com.velvet.feature.api.VelvetData(base.home, base.watchState, titles, base.search, base.playback, base.sourcePicks)
        val nav = AppNavigator(wrapped, playbackDeps = null, parentJob = backgroundScope.coroutineContext[Job]!!)

        // Open Details -> Source sheet -> pick the second identical-metadata stream -> Play.
        nav.openDetails("movie:tt9000001")
        runCurrent()
        nav.onKey(RemoteKey.Right) // Source button
        nav.onKey(RemoteKey.Enter) // open Source sheet
        nav.onKey(RemoteKey.Down)  // focus second mirror
        nav.onKey(RemoteKey.Enter) // select second mirror
        nav.onKey(RemoteKey.Left)  // Play button
        nav.onKey(RemoteKey.Enter) // Play
        runCurrent()

        val exactPlayer = nav.top!!.state as PlayerState
        assertEquals(
            "unchanged list starts the second mirror's exact URL instead of the first",
            "https://cdn.invalid/mirror2.mp4?token=v1",
            (exactPlayer.source?.stream as? com.velvet.core.model.StreamSource.DirectHttp)?.url,
        )

        // Back on Details; both URLs rotate -> Play still matches the second mirror by occurrence.
        nav.onKey(RemoteKey.Back)
        playbackSources = listOf(mirror1v2, mirror2v2)
        nav.onKey(RemoteKey.Enter)
        runCurrent()
        val rotatedPlayer = nav.top!!.state as PlayerState
        assertEquals(
            "rotated URLs still match the second mirror among equal refresh keys",
            "https://cdn.invalid/mirror2.mp4?token=v2",
            (rotatedPlayer.source?.stream as? com.velvet.core.model.StreamSource.DirectHttp)?.url,
        )
    }

    @Test
    fun pickingSecondRowWithSharedStreamKeepsSecondRowInsteadOfFirst() = runTest(main) {
        val f = Fixture(backgroundScope, main)
        val sharedStream = com.velvet.core.model.StreamSource.DirectHttp("https://cdn.invalid/shared.mp4")
        val row0NoSubs = com.velvet.feature.api.SourceOption(
            "s0", "1080p", "", "AAC", 2_000_000_000L, "Harbor",
            stream = sharedStream,
            refreshKey = "shared-same-key",
        )
        val row1WithSubs = row0NoSubs.copy(id = "s1")
        val base = f.real.data
        val titles = object : com.velvet.feature.api.TitleRepository by base.titles {
            override suspend fun sources(titleId: String, season: Int?, episode: Int?) = listOf(row0NoSubs, row1WithSubs)
            override suspend fun playback(titleId: String, season: Int?, episode: Int?) =
                base.titles.playback(titleId, season, episode)?.copy(sources = listOf(row0NoSubs, row1WithSubs))
        }
        val wrapped = com.velvet.feature.api.VelvetData(base.home, base.watchState, titles, base.search, base.playback, base.sourcePicks)
        val nav = AppNavigator(wrapped, playbackDeps = null, parentJob = backgroundScope.coroutineContext[Job]!!)

        // Open Details -> Source sheet -> pick second row sharing the exact same stream -> Play.
        nav.openDetails("movie:tt9000001")
        runCurrent()
        nav.onKey(RemoteKey.Right) // Source button
        nav.onKey(RemoteKey.Enter) // open sheet
        nav.onKey(RemoteKey.Down)  // row 1 (with subtitles)
        nav.onKey(RemoteKey.Enter) // pick row 1
        nav.onKey(RemoteKey.Left)  // Play button
        nav.onKey(RemoteKey.Enter) // Play
        runCurrent()

        val player = nav.top!!.state as PlayerState
        assertEquals("must start row 1 (index 1), not clobber back to row 0", "s1", player.source?.id)
    }
}
