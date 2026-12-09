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
    fun aSourcePickedOnTheTitleScreenReachesThePlayerAsTheViewersOwn() = runTest(main) {
        val f = Fixture(backgroundScope, main)
        val nav = navigatorOver(f)
        nav.play("movie:tt9000001", null, null, 0, sourceChosen = true)
        assertTrue((nav.top!!.state as PlayerState).keepsToViewersSource)

        // The same source handed over without the viewer having picked it is not.
        nav.close(nav.top!!.state)
        nav.play("movie:tt9000001", null, null, 0)
        assertEquals(false, (nav.top!!.state as PlayerState).keepsToViewersSource)
    }


    @Test
    fun theNextEpisodesPlayerIsToldItContinuesABinge() = runTest(main) {
        val f = Fixture(backgroundScope, main)
        val nav = navigatorOver(f)
        nav.play("series:tt9000101", 1, 1, 0)
        assertEquals(false, (nav.top!!.state as PlayerState).continuesBinge)

        nav.playNext("series:tt9000101", 1, 2, 0)
        assertEquals("one player, the next episode's", 2, nav.stack.size)
        assertTrue((nav.top!!.state as PlayerState).continuesBinge)
    }
}
