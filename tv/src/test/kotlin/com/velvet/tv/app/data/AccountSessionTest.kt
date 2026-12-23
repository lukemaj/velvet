package com.velvet.tv.app.data

import com.velvet.core.model.MetaPreview
import com.velvet.core.model.CatalogRef
import com.velvet.core.model.StremioLibraryItem
import com.velvet.core.model.LibraryItemState
import com.velvet.core.data.LibraryWriteResult
import com.velvet.core.data.fake.FakeVelvetDataClient
import com.velvet.core.data.WatchlistToggleResult
import com.velvet.core.model.PersonalList
import com.velvet.feature.api.ContinueItem
import com.velvet.feature.api.HomeRow
import com.velvet.feature.api.PlaybackMoment
import com.velvet.feature.api.PlaybackReport
import com.velvet.feature.api.Section
import com.velvet.feature.api.Title
import com.velvet.feature.api.WriteOutcome
import com.velvet.feature.api.notice
import com.velvet.feature.api.sourceFingerprint
import com.velvet.tv.app.data.Fixture.Companion.noUser
import com.velvet.tv.app.data.Fixture.Companion.signedInAs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the adapter shows, keeps and deletes as accounts come and go, and how changes the viewer makes are answered. */
@OptIn(ExperimentalCoroutinesApi::class)
class AccountSessionTest {
    /** The app's stored data, stood in for: counts wipes, can be made to fail or to take its time. */
    private class Stored : LocalData {
        var wipes = 0
        var fails = false
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun wipe(): Boolean {
            gate?.await()
            wipes++
            return !fails
        }
    }

    private suspend fun Fixture.continueWatchingHeldStill() {
        // Whatever the data layer does when an account leaves, these titles stay offered to
        // the adapter, so only the adapter can keep them off the screens and the launcher.
        library.continuing.value = fake.library.observeContinueWatching().first().filter { it.progressFraction > 0f }
        assertTrue("the fixture needs something in Continue Watching", library.continuing.value.isNotEmpty())
    }

    // ---- the account boundary ----

    @Test
    fun signingOutWipesTheTvBeforeItReturns() = runTest {
        val stored = Stored()
        val f = Fixture(backgroundScope, UnconfinedTestDispatcher(testScheduler), local = stored)
        assertEquals("the TV knows whose data it holds", false, f.owner.scope == null)
        assertEquals(0, stored.wipes)

        f.real.signOut()

        assertEquals("by the time the sign-in screen may be shown", 1, stored.wipes)
        assertNull("and the TV is on record as holding nobody's data", f.owner.scope)
        assertFalse(f.real.accountKnown)
    }

    @Test
    fun aSignOutIsOnRecordBeforeItTalksToTheNetworkAndTakesTraktWithIt() = runTest {
        val f = Fixture(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        runCurrent()
        assertTrue("the account has a watchlist", f.real.data.watchState.watchlist.value.isNotEmpty())

        f.real.signOut()

        // The sign-out is on record before the first call that can fail. Once the account is
        // logged out the record moves on, so the logout is never repeated; then Trakt goes.
        assertEquals(
            listOf(
                "signOutStremio with ${AccountOwner.SIGN_OUT_DUE} on record",
                "disconnectTrakt with ${AccountOwner.TRAKT_DUE} on record",
            ),
            f.signOutCalls,
        )

        // The next account does not find the last one's watchlist on Home.
        f.account.value = signedInAs("user-b")
        runCurrent()
        assertEquals(emptySet<String>(), f.real.data.watchState.watchlist.value)
    }

    @Test
    fun anAccountThatArrivesDuringASignOutWaitsForItsWipe() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val stored = Stored().apply { gate = CompletableDeferred() }
        val f = Fixture(backgroundScope, dispatcher, local = stored)
        val signOut = backgroundScope.launch(dispatcher) { f.real.signOut() }

        // The wipe is still running when the data layer reports the next user.
        f.account.value = signedInAs("user-b")
        assertFalse("B is not let in through the middle of the wipe", f.real.accountKnown)

        stored.gate!!.complete(Unit)
        signOut.join()
        assertTrue(f.real.accountKnown)
        assertEquals("one wipe, finished before B began; B needed none of its own", 1, stored.wipes)
    }

    @Test
    fun theSameAccountSigningInAgainStartsOnACleanTv() = runTest {
        val stored = Stored()
        val f = Fixture(backgroundScope, UnconfinedTestDispatcher(testScheduler), local = stored)
        val scopeOfA = f.owner.scope
        f.real.signOut()

        f.account.value = signedInAs("user-a")

        // Wiped once, at the sign-out. Nothing was kept for the return, and nothing more is wiped.
        assertEquals(1, stored.wipes)
        assertEquals(scopeOfA, f.owner.scope)
        assertTrue(f.real.accountKnown)
    }

    @Test
    fun anotherUserFoundAtStartIsShownNothingUntilTheWipeIsDone() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        // The TV last held user A's data. The app starts and finds user B signed in. The wipe takes a while.
        val stored = Stored().apply { gate = CompletableDeferred() }
        val owner = InMemoryAccountOwner().apply { scope = "scope-of-user-a" }
        val f = Fixture(backgroundScope, dispatcher, local = stored, owner = owner, startAs = signedInAs("user-b"))
        f.continueWatchingHeldStill()
        val home = mutableListOf<List<HomeRow>>()
        backgroundScope.launch(dispatcher) { f.real.data.home.rows(Section.Home).collect { home += it } }
        runCurrent()

        assertFalse("B is not let in while A's data is still on the TV", f.real.accountKnown)
        assertEquals(emptyList<HomeRow>(), home.lastOrNull().orEmpty())
        assertEquals("the record says a wipe is due, not that B owns the TV", AccountOwner.WIPE_DUE, owner.scope)

        stored.gate!!.complete(Unit)
        runCurrent()

        assertEquals(1, stored.wipes)
        assertTrue(f.real.accountKnown)
        assertTrue(home.last().any { it is HomeRow.ContinueWatching })
        assertTrue("only now is B on record as the owner", owner.scope != null && owner.scope != AccountOwner.WIPE_DUE && owner.scope != "scope-of-user-a")
    }

    @Test
    fun oneUserStraightAfterAnotherIsABoundaryToo() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val stored = Stored()
        val f = Fixture(backgroundScope, dispatcher, local = stored)
        f.continueWatchingHeldStill()
        val published = mutableListOf<List<ContinueItem>>()
        backgroundScope.launch(dispatcher) { f.real.watchNext.collect { published += it } }
        f.real.sync()
        assertTrue(published.last().isNotEmpty())

        // B is reported directly after A, with no moment without a user. B's sync is held.
        val syncOfB = CompletableDeferred<Unit>()
        f.library.syncGates += syncOfB
        val publishedForA = published.size
        f.account.value = signedInAs("user-b")

        // The wipe is what takes A's cards off the launcher; it ran before B was let in.
        assertEquals(1, stored.wipes)
        assertTrue(f.real.accountKnown)
        assertTrue("nothing is published for B before B's own sync", published.drop(publishedForA).all { it.isEmpty() })
        syncOfB.complete(Unit)
        assertTrue(published.size > publishedForA && published.last().isNotEmpty())
    }

    @Test
    fun aWipeThatKeepsFailingIsTriedThreeTimesThenAgainAtTheNextStart() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val owner = InMemoryAccountOwner()
        val stored = Stored().apply { fails = true }
        val f = Fixture(backgroundScope, dispatcher, local = stored, owner = owner)
        f.real.signOut()
        assertEquals("tried again at once, a few times", 3, stored.wipes)
        assertEquals("the failure is on record", AccountOwner.WIPE_DUE, owner.scope)

        // The app starts again; nobody is signed in. The wipe is tried again, and now works.
        stored.fails = false
        Fixture(backgroundScope, dispatcher, local = stored, owner = owner, startAs = noUser)
        assertEquals(4, stored.wipes)
        assertNull(owner.scope)

        // A start after that has nothing left to do.
        Fixture(backgroundScope, dispatcher, local = stored, owner = owner, startAs = noUser)
        assertEquals(4, stored.wipes)
    }

    @Test
    fun aWipeThatFailsOnceIsSimplyDoneAgain() = runTest {
        val stored = object : LocalData {
            var wipes = 0
            override suspend fun wipe(): Boolean = ++wipes > 1
        }
        val f = Fixture(backgroundScope, UnconfinedTestDispatcher(testScheduler), local = stored)
        f.real.signOut()
        assertEquals(2, stored.wipes)
        assertNull("the TV is clean after the second try", f.owner.scope)
    }

    @Test
    fun afterAWipeThatWillNotWorkTheNextAccountMayBrowseButTheStoresStayShut() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val stored = Stored().apply { fails = true }
        val f = Fixture(backgroundScope, dispatcher, local = stored)
        f.continueWatchingHeldStill()
        val published = mutableListOf<List<ContinueItem>>()
        backgroundScope.launch(dispatcher) { f.real.watchNext.collect { published += it } }
        val home = mutableListOf<List<HomeRow>>()
        backgroundScope.launch(dispatcher) { f.real.data.home.rows(Section.Home).collect { home += it } }
        f.real.sync()
        runCurrent()
        assertTrue(f.real.localStoresOpen)
        val publishedForA = published.size

        // B takes A's place, and A's data cannot be wiped.
        f.account.value = signedInAs("user-b")
        advanceTimeBy(10_000L)
        runCurrent()

        assertEquals(3, stored.wipes)
        assertTrue("B is not locked out", f.real.accountKnown)
        assertTrue("and can browse", home.last().isNotEmpty())
        assertFalse("but what is stored on the TV stays shut", f.real.localStoresOpen)
        assertEquals(AccountOwner.WIPE_DUE, f.owner.scope)
        assertTrue("nothing of B goes to the launcher beside A's cards", published.drop(publishedForA).all { it.isEmpty() })

        // Minutes later the wipe is tried again, by itself, and still fails; then it works.
        advanceTimeBy(5 * 60_000L + 1_000L)
        assertEquals(4, stored.wipes)
        assertFalse(f.real.localStoresOpen)
        stored.fails = false
        advanceTimeBy(5 * 60_000L)
        runCurrent()

        assertEquals(5, stored.wipes)
        assertTrue("the stores open for B", f.real.localStoresOpen)
        assertTrue("B is on record as the owner", f.owner.scope != null && f.owner.scope != AccountOwner.WIPE_DUE)
        assertTrue("and B's titles reach the launcher", published.last().isNotEmpty())

        // Nothing more is tried once it has worked.
        advanceTimeBy(15 * 60_000L)
        assertEquals(5, stored.wipes)
    }

    @Test
    fun credentialsThatCannotBeReadForAWhileHideTheAccountAndWipeNothing() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val stored = Stored()
        val f = Fixture(backgroundScope, dispatcher, local = stored)
        f.continueWatchingHeldStill()
        val published = mutableListOf<List<ContinueItem>>()
        backgroundScope.launch(dispatcher) { f.real.watchNext.collect { published += it } }
        f.real.sync()
        assertTrue(published.last().isNotEmpty())
        val ownerBefore = f.owner.scope

        // The data layer reports no user. Nobody signed out.
        f.account.value = noUser
        assertFalse(f.real.accountKnown)
        assertEquals("the launcher shows nothing of the account", emptyList<ContinueItem>(), published.last())
        assertEquals("nothing stored is wiped", 0, stored.wipes)

        // The same user is readable again.
        f.account.value = signedInAs("user-a")
        assertEquals(0, stored.wipes)
        assertEquals(ownerBefore, f.owner.scope)
        assertTrue("and its titles are back on the launcher", published.last().isNotEmpty())
    }

    @Test
    fun aSignOutThatWasCutShortIsFinishedAtTheNextStartBeforeAnyoneIsLetIn() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        // The app died after putting the sign-out on record and before logging the account out:
        // at the next start the data layer still reports that account as signed in.
        val stored = Stored()
        val owner = InMemoryAccountOwner().apply { scope = AccountOwner.SIGN_OUT_DUE }
        val f = Fixture(backgroundScope, dispatcher, local = stored, owner = owner, startAs = signedInAs("user-a"))
        // The account's titles stay on offer whatever the logout does to the data layer.
        f.library.continuing.value = FakeVelvetDataClient().library.observeContinueWatching().first().filter { it.progressFraction > 0f }
        assertTrue(f.library.continuing.value.isNotEmpty())
        val home = mutableListOf<List<HomeRow>>()
        backgroundScope.launch(dispatcher) { f.real.data.home.rows(Section.Home).collect { home += it } }
        runCurrent()

        assertEquals(
            listOf("signOutStremio with ${AccountOwner.SIGN_OUT_DUE} on record", "disconnectTrakt with ${AccountOwner.TRAKT_DUE} on record"),
            f.signOutCalls,
        )
        assertEquals(1, stored.wipes)
        assertNull(owner.scope)
        assertFalse("the account that was being signed out is not opened again", f.real.accountKnown)
        assertEquals("the app comes up on sign-in, not on an empty Home", RealData.Gate.SignedOut, f.real.gate.value)
        assertTrue("and none of its rows was ever shown", home.all { it.isEmpty() })
    }

    @Test
    fun whileTheLogoutWillNotGoThroughNobodyIsLetIn() = runTest {
        val stored = Stored()
        val owner = InMemoryAccountOwner().apply { scope = AccountOwner.SIGN_OUT_DUE }
        // Nothing of the adapter runs until time is moved, so the failure is in place from its first call.
        val f = Fixture(backgroundScope, StandardTestDispatcher(testScheduler), local = stored, owner = owner, startAs = signedInAs("user-a"))
        f.logoutFails = true
        advanceTimeBy(10_000L)
        runCurrent()

        assertEquals("tried a few times", 3, f.signOutCalls.count { it.startsWith("signOutStremio") })
        assertEquals("Trakt is not touched before the logout", 0, f.signOutCalls.count { it.startsWith("disconnectTrakt") })
        assertEquals("and nothing is wiped", 0, stored.wipes)
        assertEquals(AccountOwner.SIGN_OUT_DUE, owner.scope)
        assertFalse("the account being signed out is not opened again", f.real.accountKnown)

        // The data layer reports the account once more, as it does after any sync. Still nobody is let in.
        f.account.value = signedInAs("user-a").copy(lastSyncEpochMs = 1_800_000_000_000L)
        advanceTimeBy(1_000L)
        runCurrent()
        assertFalse(f.real.accountKnown)

        // It works a few minutes later; the rest follows.
        f.logoutFails = false
        advanceTimeBy(5 * 60_000L)
        runCurrent()
        assertNull(owner.scope)
        assertEquals(1, stored.wipes)
        assertFalse(f.real.accountKnown)
    }

    @Test
    fun untilTraktIsDisconnectedNobodyIsLetIn() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val stored = Stored()
        val f = Fixture(backgroundScope, dispatcher, local = stored)
        f.continueWatchingHeldStill()
        val home = mutableListOf<List<HomeRow>>()
        backgroundScope.launch(dispatcher) { f.real.data.home.rows(Section.Home).collect { home += it } }
        runCurrent()
        assertEquals(RealData.Gate.SignedIn, f.real.gate.value)
        f.traktCannotBeReached = true

        f.real.signOut()

        assertEquals("three attempts", 3, f.signOutCalls.count { it.startsWith("disconnectTrakt") })
        assertEquals("the account was logged out once, not three times", 1, f.signOutCalls.count { it.startsWith("signOutStremio") })
        assertEquals("nothing is wiped, so nothing can be recorded as clean, before Trakt is gone", 0, stored.wipes)
        assertEquals(AccountOwner.TRAKT_DUE, f.owner.scope)
        assertEquals("the app shows that the sign-out is not finished", RealData.Gate.FinishingSignOut, f.real.gate.value)

        // The data layer names another user. With A's Trakt still connected, B would see A's
        // lists and B's plays would go to A's Trakt. B is not let in.
        val shownBefore = home.size
        f.account.value = signedInAs("user-b")
        advanceTimeBy(10_000L)
        runCurrent()
        assertFalse(f.real.accountKnown)
        assertTrue("nothing is shown", home.drop(shownBefore).all { it.isEmpty() })
        f.real.data.playback.report(PlaybackReport("movie:tt0000001", null, null, PlaybackMoment.Started, 0L, 7_200_000L))
        assertEquals("and nothing B does is reported", emptyList<String>(), f.library.calls)
        assertEquals(RealData.Gate.FinishingSignOut, f.real.gate.value)

        // Trakt answers again and the viewer chooses "Try again".
        f.traktCannotBeReached = false
        f.real.retryPending()
        runCurrent()

        assertEquals(1, stored.wipes)
        assertTrue("B is let in", f.real.accountKnown)
        assertTrue(f.real.localStoresOpen)
        assertEquals(RealData.Gate.SignedIn, f.real.gate.value)
        assertTrue(home.last().isNotEmpty())
        assertEquals("B was never logged out by a late retry", 1, f.signOutCalls.count { it.startsWith("signOutStremio") })
    }

    @Test
    fun credentialsThatCannotBeRemovedFromDiskKeepTheSignOutUnfinished() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val stored = Stored()
        val f = Fixture(backgroundScope, dispatcher, local = stored)
        // The data layer cannot write the sign-out to disk and says so: nothing changed, the account is still signed in.
        f.credentialsCannotBeWritten = true

        f.real.signOut()

        assertEquals(3, f.signOutCalls.count { it.startsWith("signOutStremio") })
        assertEquals(AccountOwner.SIGN_OUT_DUE, f.owner.scope)
        assertEquals("the app stays on the finishing screen", RealData.Gate.FinishingSignOut, f.real.gate.value)
        assertFalse("and the account, though still signed in underneath, is not shown again", f.real.accountKnown)
        assertEquals(0, stored.wipes)

        // The disk takes it at the next try.
        f.credentialsCannotBeWritten = false
        f.real.retryPending()
        assertEquals(1, stored.wipes)
        assertNull(f.owner.scope)
        assertEquals(RealData.Gate.SignedOut, f.real.gate.value)
    }

    @Test
    fun anotherUserInPlaceOfTheLastWaitsForThatOnesTraktToo() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val stored = Stored()
        val f = Fixture(backgroundScope, dispatcher, local = stored)
        // A's credentials stop opening; nobody signs out. Trakt cannot be reached when B signs in.
        f.account.value = noUser
        f.traktCannotBeReached = true
        f.account.value = signedInAs("user-b")
        advanceTimeBy(10_000L)
        runCurrent()

        assertFalse("B is not let in next to A's Trakt", f.real.accountKnown)
        assertEquals(RealData.Gate.FinishingSignOut, f.real.gate.value)
        assertEquals(0, stored.wipes)
        assertEquals("nobody was logged out: there was no sign-out", 0, f.signOutCalls.count { it.startsWith("signOutStremio") })

        f.traktCannotBeReached = false
        f.real.retryPending()
        runCurrent()
        assertTrue(f.real.accountKnown)
        assertTrue(f.real.localStoresOpen)
        assertEquals(RealData.Gate.SignedIn, f.real.gate.value)
    }

    @Test
    fun aStepIsOnlyDoneOnceItIsOnRecord() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val stored = Stored()
        val owner = InMemoryAccountOwner()
        val f = Fixture(backgroundScope, dispatcher, local = stored, owner = owner)

        // The disk will not take "sign-out due". Nothing is done that could not be picked up after a crash.
        owner.refuses = { it == AccountOwner.SIGN_OUT_DUE }
        f.real.signOut()
        assertEquals(emptyList<String>(), f.signOutCalls)
        assertEquals(RealData.Gate.FinishingSignOut, f.real.gate.value)

        // It takes that one, but not "Trakt due": the account is logged out, and Trakt is not
        // touched while that step is not on record.
        owner.refuses = { it == AccountOwner.TRAKT_DUE }
        f.real.retryPending()
        assertEquals(1, f.signOutCalls.count { it.startsWith("signOutStremio") })
        assertEquals(0, f.signOutCalls.count { it.startsWith("disconnectTrakt") })
        assertEquals(AccountOwner.SIGN_OUT_DUE, owner.scope)
        assertEquals(RealData.Gate.FinishingSignOut, f.real.gate.value)

        // Nor does it move on from Trakt to the wipe. The logout is not done a second time.
        owner.refuses = { it == AccountOwner.WIPE_DUE }
        f.real.retryPending()
        assertEquals(1, f.signOutCalls.count { it.startsWith("signOutStremio") })
        assertEquals(1, f.signOutCalls.count { it.startsWith("disconnectTrakt") })
        assertEquals(0, stored.wipes)
        assertEquals(AccountOwner.TRAKT_DUE, owner.scope)
        assertEquals(RealData.Gate.FinishingSignOut, f.real.gate.value)

        // The disk recovers; the rest goes through.
        owner.refuses = { false }
        f.real.retryPending()
        assertEquals(1, stored.wipes)
        assertNull(owner.scope)
        assertEquals(RealData.Gate.SignedOut, f.real.gate.value)
    }

    @Test
    fun theGateFollowsTheAccount() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        assertEquals(RealData.Gate.SignedIn, Fixture(backgroundScope, dispatcher).real.gate.value)
        assertEquals(RealData.Gate.SignedOut, Fixture(backgroundScope, dispatcher, startAs = noUser).real.gate.value)
        // Before the first report nothing is known, and no screen is chosen.
        assertEquals(RealData.Gate.Starting, Fixture(backgroundScope, StandardTestDispatcher(testScheduler)).real.gate.value)

        val f = Fixture(backgroundScope, dispatcher)
        f.real.signOut()
        assertEquals(RealData.Gate.SignedOut, f.real.gate.value)
    }

    @Test
    fun anotherUserInPlaceOfOneThatCouldNoLongerBeReadHasTraktDisconnectedToo() = runTest {
        val f = Fixture(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        // A's credentials stop opening; nobody signs out. Then B signs in.
        f.account.value = noUser
        assertEquals(emptyList<String>(), f.signOutCalls)
        f.account.value = signedInAs("user-b")

        assertEquals(listOf("disconnectTrakt with ${AccountOwner.TRAKT_DUE} on record"), f.signOutCalls)
        assertTrue(f.real.localStoresOpen)
    }

    @Test
    fun aRecordThatCannotBeWrittenDoesNotCountAsWritten() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val stored = Stored()
        val owner = InMemoryAccountOwner().apply { scope = "scope-of-user-a" }
        // B is found in A's place and everything works, except that the new owner cannot be written down.
        owner.refuses = { it != null && it !in setOf(AccountOwner.SIGN_OUT_DUE, AccountOwner.TRAKT_DUE, AccountOwner.WIPE_DUE) }
        val f = Fixture(backgroundScope, dispatcher, local = stored, owner = owner, startAs = signedInAs("user-b"))
        advanceTimeBy(10_000L)
        runCurrent()

        assertTrue("the wipe itself worked, each time", stored.wipes >= 1)
        assertFalse("B cannot be admitted without persisting who is browsing under WIPE_DUE", f.real.accountKnown)
        assertFalse("and the stores stay shut", f.real.localStoresOpen)
        assertEquals(RealData.Gate.FinishingSignOut, f.real.gate.value)

        // The disk recovers.
        owner.refuses = { false }
        advanceTimeBy(5 * 60_000L)
        runCurrent()
        assertTrue(f.real.accountKnown)
        assertTrue(f.real.localStoresOpen)
        assertTrue(owner.scope != null && owner.scope != "scope-of-user-a" && owner.scope != AccountOwner.WIPE_DUE)

        // The same on a TV that held nobody's data: its first owner is only admitted once persisted.
        val blank = InMemoryAccountOwner().apply { refusesWrites = true }
        val first = Fixture(backgroundScope, dispatcher, owner = blank)
        assertFalse(first.real.accountKnown)
        assertFalse(first.real.localStoresOpen)
        assertEquals(RealData.Gate.FinishingSignOut, first.real.gate.value)
        blank.refusesWrites = false
        advanceTimeBy(5 * 60_000L)
        runCurrent()
        assertTrue(first.real.accountKnown)
        assertTrue(first.real.localStoresOpen)
    }

    @Test
    fun theSameUserReportedAgainWithOtherDetailsIsNotABoundary() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        // B took A's place and A's data cannot be wiped yet: the state in which every report used to start a new boundary.
        val stored = Stored().apply { fails = true }
        val f = Fixture(backgroundScope, dispatcher, local = stored)
        f.account.value = signedInAs("user-b")
        advanceTimeBy(10_000L)
        val wipes = stored.wipes
        val session = f.real.sessionNumber

        // The data layer reports B again: a sync finished, addons were counted.
        f.account.value = signedInAs("user-b").copy(lastSyncEpochMs = 1_800_000_000_000L)
        f.account.value = signedInAs("user-b").copy(lastSyncEpochMs = 1_800_000_060_000L, installedAddonsCount = 7)
        advanceTimeBy(10_000L)

        assertEquals("no wipe is tried because of it", wipes, stored.wipes)
        assertEquals("and B's session goes on: nothing B has open or stored is dropped", session, f.real.sessionNumber)

        // The same holds on a healthy TV.
        val healthy = Fixture(backgroundScope, dispatcher, local = Stored().also { stored.fails = false })
        val before = healthy.real.sessionNumber
        healthy.account.value = signedInAs("user-a").copy(lastSyncEpochMs = 1_800_000_000_000L)
        assertEquals(before, healthy.real.sessionNumber)
    }

    @Test
    fun unpinningAListRemovesItFromHomeButKeepsItsPostersOnLists() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val f = Fixture(backgroundScope, dispatcher)
        val home = mutableListOf<List<HomeRow>>()
        val lists = mutableListOf<List<HomeRow>>()
        backgroundScope.launch(dispatcher) { f.real.data.home.rows(Section.Home).collect { home += it } }
        backgroundScope.launch(dispatcher) { f.real.data.home.rows(Section.Lists).collect { lists += it } }
        runCurrent()
        val pinned = home.last().single { it.id == "list:list_4k_ref" } as HomeRow.Posters
        assertEquals("4K Reference Cinema", pinned.heading)
        assertEquals(2, pinned.items.size)

        f.real.traktLists.setPersonalListEnabledOnHome("list_4k_ref", false)
        runCurrent()
        assertTrue(home.last().none { it.id == pinned.id })
        assertEquals(listOf(pinned), lists.last())

        f.real.signOut()
        runCurrent()
        assertTrue(lists.last().isEmpty())
    }

    @Test
    fun theTraktListsScreenIsHandedNothingWhileNobodyIsLetIn() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val f = Fixture(backgroundScope, dispatcher)
        val lists = mutableListOf<List<PersonalList>>()
        backgroundScope.launch(dispatcher) { f.real.traktLists.observePersonalLists().collect { lists += it } }
        runCurrent()
        assertTrue("a signed-in account sees its lists", lists.last().isNotEmpty())
        val one = lists.last().first()

        // The account signs out and its Trakt cannot be disconnected: the data layer still holds the lists.
        f.traktCannotBeReached = true
        f.real.signOut()
        runCurrent()
        assertEquals(emptyList<PersonalList>(), lists.last())

        // Nor can a list be switched while nobody is let in.
        f.real.traktLists.setPersonalListEnabledOnHome(one.id, !one.enabledOnHome)
        assertEquals(one.enabledOnHome, f.fake.watchlist.observePersonalLists().first().first { it.id == one.id }.enabledOnHome)
    }

    @Test
    fun theFinishingScreenIsDueFromTheMomentASignOutStarts() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val f = Fixture(backgroundScope, dispatcher)
        // The logout is slow. While it runs nothing of the old screens may be usable.
        f.logoutGate = CompletableDeferred()
        val signOut = backgroundScope.launch(dispatcher) { f.real.signOut() }

        assertEquals(RealData.Gate.FinishingSignOut, f.real.gate.value)

        f.logoutGate!!.complete(Unit)
        signOut.join()
        assertEquals(RealData.Gate.SignedOut, f.real.gate.value)
    }

    @Test
    fun oneAccountInPlaceOfAnotherIsAnotherRoot() = runTest {
        val f = Fixture(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val rootOfA = f.real.root.value
        assertEquals(RealData.Gate.SignedIn, rootOfA.gate)

        // B is reported straight after A. The gate reads "signed in" before and after.
        f.account.value = signedInAs("user-b")

        assertEquals(RealData.Gate.SignedIn, f.real.gate.value)
        assertNotEquals("what A had open does not belong to B's root", rootOfA, f.real.root.value)

        // The same user reported again is the same root: nothing is rebuilt under the viewer.
        val rootOfB = f.real.root.value
        f.account.value = signedInAs("user-b").copy(lastSyncEpochMs = 1_800_000_000_000L)
        assertEquals(rootOfB, f.real.root.value)
    }

    @Test
    fun aTitleOutsideTheLibraryShowsItsSavedWatchedFlagAndCanTakeItBack() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val f = Fixture(backgroundScope, dispatcher)
        // A catalog title the account never added to its library.
        val id = "movie:tt7654321"
        val seen = mutableListOf<Boolean>()
        backgroundScope.launch(dispatcher) { f.real.data.titles.watch(id).collect { seen += it.watched } }
        runCurrent()
        assertEquals(false, seen.last())

        assertEquals(WriteOutcome.Saved, f.real.data.watchState.setWatched(id, true))
        runCurrent()
        // The flag is saved on a row that is not a library member, so the library's set does not hold it...
        assertFalse(id in f.real.data.watchState.watched.value)
        // ...and the title's own state, which the button and its indicator read, does.
        assertEquals(true, seen.last())

        // So the button, sending the opposite of what it shows, takes the mark back.
        assertEquals(WriteOutcome.Saved, f.real.data.watchState.setWatched(id, !seen.last()))
        runCurrent()
        assertEquals(false, seen.last())
    }

    // ---- the launcher row ----

    @Test
    fun workBegunBeforeASignOutCannotFillTheLauncherAgain() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val f = Fixture(backgroundScope, dispatcher)
        f.continueWatchingHeldStill()
        val published = mutableListOf<List<ContinueItem>>()
        backgroundScope.launch(dispatcher) { f.real.watchNext.collect { published += it } }
        f.real.sync()
        assertTrue("a signed-in account's titles are published", published.last().isNotEmpty())

        // A sync begins for this account and is still on its way when the account signs out.
        val oldSync = CompletableDeferred<Unit>()
        val newSync = CompletableDeferred<Unit>()
        f.library.syncGates += listOf(oldSync, newSync)
        f.real.sync()
        f.real.signOut()
        assertEquals(emptyList<ContinueItem>(), published.last())

        // Someone signs in; their own sync starts and waits. The old sync ends only now, and
        // must not publish what it found.
        f.account.value = signedInAs("user-b")
        oldSync.complete(Unit)
        assertEquals(emptyList<ContinueItem>(), published.last())

        // The new account's own sync does publish.
        newSync.complete(Unit)
        assertTrue(published.last().isNotEmpty())
    }

    // ---- what the screens show ----

    @Test
    fun aNewSubscriberNeverSeesThePreviousAccountsCatalogWhileTheNextOnesIsOnItsWay() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val f = Fixture(backgroundScope, dispatcher)
        val home = f.real.data.home
        // Someone is already looking at Home, so the shared load stays alive.
        val seen = mutableListOf<List<Title>>()
        backgroundScope.launch(dispatcher) { home.featured.collect { seen += it } }
        runCurrent()
        assertTrue("the first account's catalog is shown", seen.last().isNotEmpty())

        // Another account takes over; its list of catalogs has not arrived yet.
        f.catalogsArrived.value = false
        f.account.value = signedInAs("user-b")
        // The shared load has not even noticed the change yet: what it holds is still the
        // first account's. A screen opened at this very moment must not be handed it.
        assertEquals("a screen opened before the load switched", emptyList<Title>(), home.featured.first())
        runCurrent()

        assertEquals("a screen opened now", emptyList<Title>(), home.featured.first())
        assertEquals("the screen that was open", emptyList<Title>(), seen.last())

        // Once it arrives, the new account's rows are shown.
        f.catalogsArrived.value = true
        runCurrent()
        assertTrue(home.featured.first { it.isNotEmpty() }.isNotEmpty())
        assertTrue(seen.last().isNotEmpty())
    }

    @Test
    fun aSectionOfTheAccountsOwnRowsComesUpWholeNotRowByRow() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val f = Fixture(backgroundScope, dispatcher)
        f.continueWatchingHeldStill()
        val shown = mutableListOf<List<HomeRow>>()
        backgroundScope.launch(dispatcher) { f.real.data.home.rows(Section.Library).collect { shown += it } }
        runCurrent()

        val withRows = shown.filter { it.isNotEmpty() }
        assertTrue("Library has Continue Watching and the Series and Movies grids", withRows.last().size >= 3)
        // The screen puts focus on the first row of the first rows it is given. Rows arriving
        // one at a time would leave focus on whichever came first, with the others above it.
        assertEquals("the first rows shown are all of them, top row first", withRows.last(), withRows.first())
        assertTrue(withRows.first().first() is HomeRow.ContinueWatching)
    }

    @Test
    fun whileNoAccountIsKnownEveryBrowsingSectionIsEmpty() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val f = Fixture(backgroundScope, dispatcher)
        f.continueWatchingHeldStill()
        val shown = Section.entries.associateWith { mutableListOf<List<HomeRow>>() }
        Section.entries.forEach { section ->
            backgroundScope.launch(dispatcher) { f.real.data.home.rows(section).collect { shown.getValue(section) += it } }
        }
        runCurrent()
        Section.entries.forEach { assertTrue("$it shows rows for a signed-in account", shown.getValue(it).last().isNotEmpty()) }
        assertTrue(shown.getValue(Section.Home).last().any { it is HomeRow.ContinueWatching })
        assertTrue(f.real.data.watchState.watchlist.value.isNotEmpty())

        // No user can be read any more. Nobody signed out, and the data layer still offers everything.
        f.account.value = noUser
        runCurrent()

        Section.entries.forEach { assertEquals("$it", emptyList<HomeRow>(), shown.getValue(it).last()) }
        assertEquals(emptySet<String>(), f.real.data.watchState.watchlist.value)
        assertEquals(emptySet<String>(), f.real.data.watchState.watched.value)

        // The same user is readable again: the rows are back.
        f.account.value = signedInAs("user-a")
        runCurrent()
        Section.entries.forEach { assertTrue("$it", shown.getValue(it).last().isNotEmpty()) }
    }

    @Test
    fun whileNoAccountIsKnownATitleShowsNoProgressAndPlaysFromTheStart() = runTest {
        val f = Fixture(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val inProgress = f.fake.library.observeContinueWatching().first().first { it.progressFraction > 0f && it.state.timeOffsetMs > 0L }
        val id = ContentKey(inProgress.type, inProgress.id).titleId
        val titles = f.real.data.titles
        assertTrue("signed in, Details shows how far the title was watched", titles.details(id)?.progress != null)
        assertTrue("and Play resumes there", (titles.playback(id, null, null)?.startPositionMs ?: 0L) > 0L)

        // Nobody is known to be signed in, and the data layer still holds the library item.
        f.account.value = noUser

        // The title can still be opened, from Search for one, and played from the beginning.
        assertNull(titles.details(id)?.progress)
        val play = titles.playback(id, null, null)
        assertEquals(0L, play?.startPositionMs)
        assertEquals(0L, play?.startPositionAtMs)
    }

    @Test
    fun aQueuedWatchlistChangeTraktRefusedLaterIsMentionedOnce() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val f = Fixture(backgroundScope, dispatcher)
        val said = mutableListOf<String>()
        backgroundScope.launch(dispatcher) { f.real.messages.collect { said += it } }

        // A sync that flushes the queue with nothing refused says nothing.
        f.real.sync()
        assertEquals(emptyList<String>(), said)

        // The next one finds that Trakt turned a queued change down for good.
        f.traktRejectedWhileFlushing = 1
        f.real.sync()
        assertEquals(listOf("Trakt refused a watchlist change made earlier"), said)
    }

    // ---- sources ----

    @Test
    fun aMovieAndAnEpisodeWithTheSameAddonIdDoNotShareSources() = runTest {
        val f = Fixture(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val titles = f.real.data.titles
        val movie = titles.sources("movie:shared-id", null, null)
        val series = titles.sources("series:shared-id", null, null)
        assertTrue(movie.isNotEmpty() && series.isNotEmpty())
        assertNotEquals(
            movie.mapNotNull { it.stream }.map(::sourceFingerprint),
            series.mapNotNull { it.stream }.map(::sourceFingerprint),
        )
        // Asked again, each still gets its own.
        assertEquals(movie, titles.sources("movie:shared-id", null, null))
    }

    @Test
    fun theNextAccountGetsItsOwnSourcesNotTheOnesLoadedForTheLast() = runTest {
        val f = Fixture(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val titles = f.real.data.titles
        val forA = titles.sources("movie:tt0000001", null, null).mapNotNull { it.stream }.map(::sourceFingerprint)
        assertTrue(forA.isNotEmpty())

        // B takes over; B's addons answer the same title with other streams.
        f.streamsVariant = "-of-b"
        f.account.value = signedInAs("user-b")
        val forB = titles.sources("movie:tt0000001", null, null).mapNotNull { it.stream }.map(::sourceFingerprint)

        assertTrue(forB.isNotEmpty())
        assertNotEquals(forA, forB)
    }

    @Test
    fun aSourceLookupAnsweredAfterTheAccountChangedIsNotKeptForTheNextOne() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val f = Fixture(backgroundScope, dispatcher)
        val titles = f.real.data.titles
        // A opens a title; the addons take their time.
        f.streamsGate = CompletableDeferred()
        val forA = backgroundScope.async(dispatcher) { titles.sources("movie:tt0000001", null, null) }

        // Meanwhile B takes over. Only then does A's answer arrive.
        f.account.value = signedInAs("user-b")
        f.streamsVariant = "-of-b"
        f.streamsGate!!.complete(Unit)
        val lateForA = forA.await().mapNotNull { it.stream }.map(::sourceFingerprint)
        assertTrue(lateForA.isNotEmpty())

        // B opens the same title and must get B's own answer, not what was just read for A.
        f.streamsGate = null
        val forB = titles.sources("movie:tt0000001", null, null).mapNotNull { it.stream }.map(::sourceFingerprint)
        assertTrue(forB.isNotEmpty())
        assertNotEquals(lateForA, forB)
    }

    @Test
    fun titleDetailsAnsweredAfterTheAccountChangedAreNotKeptForTheNextOne() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val f = Fixture(backgroundScope, dispatcher)
        val titles = f.real.data.titles
        val id = f.fake.library.observeLibrary().first().first().let { ContentKey(it.type, it.id).titleId }
        // A opens a title; the addon takes its time.
        f.metaGate = CompletableDeferred()
        val forA = backgroundScope.async(dispatcher) { titles.details(id) }

        // Meanwhile B takes over, whose addons describe the title differently. Only then does A's answer arrive.
        f.account.value = signedInAs("user-b")
        f.metaVariant = " (B)"
        f.metaGate!!.complete(Unit)
        val lateForA = forA.await()!!.title.name
        assertFalse(lateForA.endsWith(" (B)"))

        f.metaGate = null
        assertEquals("$lateForA (B)", titles.details(id)?.title?.name)
    }

    @Test
    fun aSearchAnsweredAfterTheAccountChangedLeavesNothingBehindForTheNextOne() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val f = Fixture(backgroundScope, dispatcher)
        // Found without the gate first, to know a title the search returns.
        val found = f.real.data.search.search("a").last().let { it.top + it.more }.first()
        // The addons cannot describe titles, so Details can only show what a row or a search remembered.
        f.noDetails = true
        assertEquals("a title the account searched for can be opened", found.name, f.real.data.titles.details(found.id)?.title?.name)

        // A searches again; the answer is slow. B takes over, and only then does it arrive.
        f.searchGate = CompletableDeferred()
        val lateForA = backgroundScope.async(dispatcher) { f.real.data.search.search("a").last() }
        f.account.value = signedInAs("user-b")
        f.searchGate!!.complete(Unit)
        assertTrue(lateForA.await().let { it.top + it.more }.any { it.id == found.id })

        // B never saw that title anywhere. Nothing A's late answer held is there for B.
        assertNull(f.real.data.titles.details(found.id))
    }

    // ---- changes the viewer makes ----

    @Test
    fun aWatchedChangeThatWasNotSavedLeavesTheTitleAsItWasAndSaysWhy() = runTest {
        val f = Fixture(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val watch = f.real.data.watchState
        val item = f.fake.library.observeLibrary().first().first { !it.isWatched }
        val id = ContentKey(item.type, item.id).titleId

        f.library.markAnswer = LibraryWriteResult.Offline
        runCurrent()
        val lost = watch.setWatched(id, true)
        runCurrent()
        assertEquals(WriteOutcome.NotSaved, lost)
        assertEquals("Not saved, no connection", lost.notice)
        assertFalse("the title is not shown as watched", id in watch.watched.value)

        f.library.markAnswer = LibraryWriteResult.NotSaved("credentials_unreadable")
        val refused = watch.setWatched(id, true)
        assertEquals("Not saved", refused.notice)
        assertFalse(id in watch.watched.value)

        // The account holds another title of another type under this id: that is what the viewer is told.
        f.library.markAnswer = LibraryWriteResult.NotSaved("type_conflict")
        val conflict = watch.setWatched(id, true)
        assertEquals(WriteOutcome.TypeConflict, conflict)
        assertEquals("This title conflicts with another one in your library", conflict.notice)
        assertFalse(id in watch.watched.value)

        // The same call, saved, does mark it: the path under test is the one that changes the set.
        f.library.markAnswer = null
        assertEquals(WriteOutcome.Saved, watch.setWatched(id, true))
        runCurrent()
        assertTrue(id in watch.watched.value)
    }

    @Test
    fun aWatchlistChangeThatWasNotSavedLeavesTheListAsItWasAndSaysWhy() = runTest {
        val f = Fixture(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val watch = f.real.data.watchState
        val id = "movie:tt7777777"
        assertFalse(id in watch.watchlist.value)

        f.watchlist.answer = WatchlistToggleResult.Offline
        val lost = watch.setOnWatchlist(id, true)
        runCurrent()
        assertEquals(WriteOutcome.NotSaved, lost)
        assertEquals("Not saved, no connection", lost.notice)
        assertFalse("the title is not shown on the watchlist", id in watch.watchlist.value)

        f.watchlist.answer = WatchlistToggleResult.NotSaved("credentials_unreadable")
        assertEquals("Not saved", watch.setOnWatchlist(id, true).notice)
        assertFalse(id in watch.watchlist.value)

        f.watchlist.answer = WatchlistToggleResult.NotSaved("type_conflict")
        assertEquals("This title conflicts with another one in your library", watch.setOnWatchlist(id, true).notice)
        assertFalse(id in watch.watchlist.value)

        // The same call, saved, does put it there.
        f.watchlist.answer = null
        assertEquals(WriteOutcome.Saved, watch.setOnWatchlist(id, true))
        runCurrent()
        assertTrue(id in watch.watchlist.value)

        // Trakt refuses for good, and the data layer takes the change back: the title is not
        // shown on the list, and the viewer is told who said no.
        f.watchlist.answer = WatchlistToggleResult.RejectedByTrakt("tt8888888", "account_limit")
        val refused = watch.setOnWatchlist("movie:tt8888888", true)
        runCurrent()
        assertEquals(WriteOutcome.RefusedByTrakt, refused)
        assertEquals("Trakt refused this", refused.notice)
        assertFalse("movie:tt8888888" in watch.watchlist.value)

        // Queued for Trakt is its own message.
        f.watchlist.answer = WatchlistToggleResult.QueuedOffline
        assertEquals("Will sync to Trakt", watch.setOnWatchlist(id, false).notice)
    }


    @Test
    fun aSeriesMarkedWatchedSaysNothingAboutTheMovieWithTheSameId() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val f = Fixture(backgroundScope, dispatcher)
        val movie = mutableListOf<Boolean>()
        val series = mutableListOf<Boolean>()
        backgroundScope.launch(dispatcher) { f.real.data.titles.watch("movie:tt7654322").collect { movie += it.watched } }
        backgroundScope.launch(dispatcher) { f.real.data.titles.watch("series:tt7654322").collect { series += it.watched } }
        runCurrent()

        // The account marks the series. The data layer finds its row by the id the two share.
        assertEquals(WriteOutcome.Saved, f.real.data.watchState.setWatched("series:tt7654322", true))
        runCurrent()

        assertEquals(true, series.last())
        assertEquals("the movie is another title", false, movie.last())
    }

    @Test
    fun aTitleWithAResumePointAndNoKnownLengthIsInContinueWatchingAndOnTheLauncher() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val f = Fixture(backgroundScope, dispatcher)
        // As the data layer holds a title played from an addon that never said how long it is.
        f.library.continuing.value = listOf(
            StremioLibraryItem(
                id = "tt7654323", name = "No Length", type = "movie", removed = true, temp = true, mtimeEpochMs = 5L,
                state = LibraryItemState(timeOffsetMs = 90_000L, durationMs = 0L),
            ),
        )
        val home = mutableListOf<List<HomeRow>>()
        backgroundScope.launch(dispatcher) { f.real.data.home.rows(Section.Home).collect { home += it } }
        val published = mutableListOf<List<ContinueItem>>()
        backgroundScope.launch(dispatcher) { f.real.watchNext.collect { published += it } }
        f.real.sync()
        runCurrent()

        val row = home.last().filterIsInstance<HomeRow.ContinueWatching>().single()
        assertEquals(listOf("movie:tt7654323"), row.items.map { it.title.id })
        assertNull("with no time left to state and no bar to draw", row.items.single().progress.remainingMinutes)
        assertEquals(listOf("movie:tt7654323"), published.last().map { it.title.id })
    }

    @Test
    fun oneAccountStraightAfterAnotherNeverShowsTheFirstOnesWatchlistMarks() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        // A's data cannot be wiped, so the next account is let in to browse with the stores shut.
        val stored = Stored().apply { fails = true }
        val f = Fixture(backgroundScope, dispatcher, local = stored)
        f.account.value = signedInAs("user-b")
        advanceTimeBy(10_000L)
        runCurrent()
        assertTrue(f.real.accountKnown)
        assertEquals(WriteOutcome.Saved, f.real.data.watchState.setOnWatchlist("movie:tt7654324", true))
        // And marks a film of the library watched.
        assertEquals(WriteOutcome.Saved, f.real.data.watchState.setWatched("movie:tt9000001", true))
        runCurrent()
        assertTrue("movie:tt7654324" in f.real.data.watchState.watchlist.value)
        assertTrue("movie:tt9000001" in f.real.data.watchState.watched.value)

        // C takes B's place with no stretch of nobody in between, and C's list and library are still being read.
        // Switching accounts during a pending wipe disconnects B's Trakt and runs settle retries before admitting C.
        f.watchlist.arrives.value = false
        f.library.arrives.value = false
        f.account.value = signedInAs("user-c")
        advanceTimeBy(10_000L)
        runCurrent()

        assertTrue(f.real.accountKnown)
        assertEquals("B's bookmarks are not shown as C's", emptySet<String>(), f.real.data.watchState.watchlist.value)
        assertEquals("nor B's watched marks", emptySet<String>(), f.real.data.watchState.watched.value)

        // Once C's own list has been read it is shown (B's Trakt was disconnected on switch, so B's item is gone).
        f.fake.watchlist.toggleWatchlist(MetaPreview("tt7654325", "movie", "C's Film"), add = true)
        f.watchlist.arrives.value = true
        runCurrent()
        assertEquals(setOf("movie:tt7654325"), f.real.data.watchState.watchlist.value)
    }


    @Test
    fun aSeriesAnAddonCallsAShowIsOneTitleInEveryRowAndCanBeBookmarkedAndTakenOffAgain() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val f = Fixture(backgroundScope, dispatcher)
        f.showCatalog = CatalogRef("fixture.shows", "Fixture Shows", "https://example.invalid/shows/manifest.json", type = "show", catalogId = "top", name = "Shows")
        val seriesTab = mutableListOf<List<HomeRow>>()
        backgroundScope.launch(dispatcher) { f.real.data.home.rows(Section.Series).collect { seriesTab += it } }
        val library = mutableListOf<List<HomeRow>>()
        backgroundScope.launch(dispatcher) { f.real.data.home.rows(Section.Library).collect { library += it } }
        runCurrent()

        // The Series tab has the addon's catalog, and the title in it is known as a series.
        val shown = seriesTab.last().filterIsInstance<HomeRow.Posters>().flatMap { it.items }.single { it.name == "Fixture Show" }
        assertEquals("series:tt7700001", shown.id)
        assertEquals(com.velvet.feature.api.TitleKind.Series, shown.kind)

        // Bookmarked from that row, it is on the watchlist under the id the screen holds...
        val watch = f.real.data.watchState
        assertEquals(WriteOutcome.Saved, watch.setOnWatchlist(shown.id, true))
        runCurrent()
        assertTrue(shown.id in watch.watchlist.value)
        // ...and a library row that carries the addon's word is in the library's Series grid.
        f.library.alsoInLibrary.value = listOf(StremioLibraryItem(id = "tt7700001", name = "Fixture Show", type = "show", mtimeEpochMs = 9L))
        runCurrent()
        assertTrue(library.last().filterIsInstance<HomeRow.Grid>().single { it.id == "library:series" }.items.any { it.id == shown.id })

        // So the button, which adds when the id is not on the list, now removes.
        assertEquals(WriteOutcome.Saved, watch.setOnWatchlist(shown.id, shown.id !in watch.watchlist.value))
        runCurrent()
        assertFalse(shown.id in watch.watchlist.value)

        // The addon is still asked in its own word, or it would not answer.
        f.real.data.titles.details(shown.id)
        f.real.data.titles.sources(shown.id, 1, 1)
        assertEquals("the word of the catalog it came from is the first one asked", "show", f.metaAskedWith.first())
        assertEquals(listOf("show"), f.streamsAskedWith)
    }

    @Test
    fun aFilmInProgressDoesNotMakeTheSeriesWithTheSameIdResume() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val f = Fixture(backgroundScope, dispatcher)
        // The account holds a film, 45 minutes in. A series has the same id.
        val titles = f.real.data.titles
        assertEquals(2_700_000L, titles.playback("movie:tt9000001", null, null)!!.startPositionMs)
        assertTrue(titles.details("movie:tt9000001")!!.progress != null)

        assertNull("the series has nothing to resume", titles.details("series:tt9000001")!!.progress)
        assertEquals("and its first episode plays from the start", 0L, titles.playback("series:tt9000001", 1, 1)!!.startPositionMs)
    }


    @Test
    fun aTitleKnownOnlyByItsKeyIsAskedForInTheOtherWordWhenTheFirstBringsNothing() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val f = Fixture(backgroundScope, dispatcher)
        // The account's addon calls its series "show". A launcher card names the series only by its key.
        f.addonsWord = "show"
        val titles = f.real.data.titles

        assertTrue("the episode has sources", titles.sources("series:tt9000101", 1, 1).isNotEmpty())
        // The title's episode list is asked for first: in the key's word, then once in the other.
        assertEquals(listOf("series", "show"), f.metaAskedWith)
        assertEquals("by then the word is known, and the streams are asked for in it", listOf("show"), f.streamsAskedWith)
        assertTrue("and the title is described", titles.details("series:tt9000101") != null)

        // The word that answered is the one asked from then on.
        f.streamsAskedWith.clear()
        assertTrue(titles.sources("series:tt9000101", 1, 2).isNotEmpty())
        assertEquals(listOf("show"), f.streamsAskedWith)

        // A film has one word. Nothing found is nothing found, asked once.
        f.streamsAskedWith.clear()
        assertEquals(emptyList<Any>(), titles.sources("movie:tt9000001", null, null))
        assertEquals(listOf("movie"), f.streamsAskedWith)
    }

    @Test
    fun streamsAreAskedForInTheOtherWordTooWhenNoAddonDescribesTheTitle() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val f = Fixture(backgroundScope, dispatcher)
        f.addonsWord = "show"
        // No addon can describe the title, so nothing has taught the word yet.
        f.noDetails = true
        assertTrue(f.real.data.titles.sources("series:tt9000101", 1, 1).isNotEmpty())
        assertEquals("asked in the key's word, then once in the other", listOf("series", "show"), f.streamsAskedWith)
    }

    @Test
    fun aSeriesNoAddonHasInEitherWordIsAskedForTwiceAndNoMore() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val f = Fixture(backgroundScope, dispatcher)
        f.addonsWord = "channel"
        assertEquals(emptyList<Any>(), f.real.data.titles.sources("series:tt9000101", 1, 1))
        assertEquals(listOf("series", "show"), f.streamsAskedWith)
    }

    @Test
    fun aSavedPositionComesWithTheLengthTheAccountMeasuredForThatVideo() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val f = Fixture(backgroundScope, dispatcher)
        // The account holds this film 45 minutes in, and measured it at 128 minutes.
        val held = f.real.data.titles.playback("movie:tt9000001", null, null)!!
        assertEquals(2_700_000L, held.startPositionMs)
        assertEquals(7_680_000L, held.startMeasuredMs)

        // A title the account has never played has neither.
        val fresh = f.real.data.titles.playback("series:tt9000101", 1, 1)!!
        assertEquals(0L, fresh.startPositionMs)
        assertEquals("the catalog's runtime is not passed off as a measured length", 0L, fresh.startMeasuredMs)
    }

    @Test
    fun traktConnectedDuringFailingWipeIsDisconnectedBeforeANewViewerAfterUnreadableCredentials() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val stored = Stored().apply { fails = true }
        val f = Fixture(backgroundScope, dispatcher, local = stored)
        // A signs out: logout and Trakt disconnect succeed, but the wipe keeps failing.
        f.real.signOut()
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(AccountOwner.WIPE_DUE, f.owner.scope)
        val disconnectsBeforeB = f.signOutCalls.count { it.startsWith("disconnectTrakt") }

        // B is let in to browse while only the wipe is due (and may connect Trakt during this session).
        f.account.value = signedInAs("user-b")
        runCurrent()
        assertTrue("B may browse while only the wipe is due", f.real.accountKnown)
        assertFalse("stores stay shut until wipe finishes", f.real.localStoresOpen)

        // B's credentials become unreadable, then C signs in while Trakt cannot be reached.
        f.account.value = noUser
        runCurrent()
        f.traktCannotBeReached = true
        f.account.value = signedInAs("user-c")
        advanceTimeBy(10_000L)
        runCurrent()

        assertTrue(
            "B's Trakt must be disconnected before C is admitted",
            f.signOutCalls.count { it.startsWith("disconnectTrakt") } > disconnectsBeforeB,
        )
        assertFalse("C must not be admitted while B's Trakt is still connected", f.real.accountKnown)
        assertEquals(RealData.Gate.FinishingSignOut, f.real.gate.value)

        // Once Trakt disconnects and the wipe works, C is admitted and the stores open.
        f.traktCannotBeReached = false
        stored.fails = false
        f.real.retryPending()
        runCurrent()
        assertTrue("C is admitted after Trakt disconnect and wipe", f.real.accountKnown)
        assertTrue("stores open only after wipe succeeds", f.real.localStoresOpen)
        assertEquals(RealData.Gate.SignedIn, f.real.gate.value)
    }

    @Test
    fun coldStartWithPendingBoundaryShowsFinishingSignOutBeforeFirstSettleCompletes() = runTest {
        // 1. Before ANY scheduler advance (first frame), persisted blocking markers must already
        //    expose FinishingSignOut on both gate and root, while clean startup stays Starting.
        val deferredIo = StandardTestDispatcher(testScheduler)
        val signOutOwner = InMemoryAccountOwner().apply { scope = AccountOwner.SIGN_OUT_DUE }
        val signOutFixture = Fixture(backgroundScope, deferredIo, local = Stored(), owner = signOutOwner, startAs = signedInAs("user-a"))
        assertEquals(RealData.Gate.FinishingSignOut, signOutFixture.real.gate.value)
        assertEquals(RealData.Root(RealData.Gate.FinishingSignOut, 0), signOutFixture.real.root.value)
        assertFalse(signOutFixture.real.accountKnown)
        assertFalse(signOutFixture.real.localStoresOpen)

        val traktOwner = InMemoryAccountOwner().apply { scope = AccountOwner.TRAKT_DUE }
        val traktFixture = Fixture(backgroundScope, deferredIo, local = Stored(), owner = traktOwner, startAs = signedInAs("user-a"))
        assertEquals(RealData.Gate.FinishingSignOut, traktFixture.real.gate.value)
        assertEquals(RealData.Root(RealData.Gate.FinishingSignOut, 0), traktFixture.real.root.value)
        assertFalse(traktFixture.real.accountKnown)
        assertFalse(traktFixture.real.localStoresOpen)

        val legacyWipeOwner = InMemoryAccountOwner().apply {
            scope = AccountOwner.WIPE_DUE
            wipeViewer = AccountOwner.WipeViewer.Unknown
        }
        val legacyWipeFixture = Fixture(backgroundScope, deferredIo, local = Stored(), owner = legacyWipeOwner, startAs = signedInAs("user-a"))
        assertEquals(RealData.Gate.FinishingSignOut, legacyWipeFixture.real.gate.value)
        assertEquals(RealData.Root(RealData.Gate.FinishingSignOut, 0), legacyWipeFixture.real.root.value)
        assertFalse(legacyWipeFixture.real.accountKnown)
        assertFalse(legacyWipeFixture.real.localStoresOpen)

        // Clean startup and non-legacy WIPE_DUE stay Starting until account state is observed.
        val cleanFixture = Fixture(backgroundScope, deferredIo, local = Stored(), owner = InMemoryAccountOwner(), startAs = signedInAs("user-a"))
        assertEquals(RealData.Gate.Starting, cleanFixture.real.gate.value)
        assertEquals(RealData.Root(RealData.Gate.Starting, 0), cleanFixture.real.root.value)
        assertFalse(cleanFixture.real.accountKnown)
        assertFalse(cleanFixture.real.localStoresOpen)

        val knownWipeOwner = InMemoryAccountOwner().apply {
            scope = AccountOwner.WIPE_DUE
            wipeViewer = AccountOwner.WipeViewer.None
        }
        val knownWipeFixture = Fixture(backgroundScope, deferredIo, local = Stored(), owner = knownWipeOwner, startAs = signedInAs("user-a"))
        assertEquals(RealData.Gate.Starting, knownWipeFixture.real.gate.value)
        assertEquals(RealData.Root(RealData.Gate.Starting, 0), knownWipeFixture.real.root.value)

        // 2. While the first settle attempt stays suspended in Trakt disconnect, gate & root stay FinishingSignOut.
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val traktGate = CompletableDeferred<Unit>()
        val heldOwner = InMemoryAccountOwner().apply { scope = AccountOwner.TRAKT_DUE }
        val base = Fixture(backgroundScope, dispatcher, local = Stored(), owner = InMemoryAccountOwner(), startAs = signedInAs("user-a"))
        base.traktGate = traktGate
        val heldReal = RealData(base.client, backgroundScope, io = deferredIo, work = deferredIo, local = Stored(), owner = heldOwner)
        assertEquals(RealData.Root(RealData.Gate.FinishingSignOut, 0), heldReal.root.value)
        runCurrent()
        assertEquals(
            "cold start with TRAKT_DUE must keep FinishingSignOut while first settle runs",
            RealData.Root(RealData.Gate.FinishingSignOut, 0),
            heldReal.root.value,
        )
        traktGate.complete(Unit)
        runCurrent()
        assertEquals(RealData.Gate.SignedIn, heldReal.gate.value)
    }

    @Test
    fun restartDuringFailingWipeStillDisconnectsPriorBrowsersTraktBeforeNewViewer() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val owner = InMemoryAccountOwner()
        val stored = Stored().apply { fails = true }
        val first = Fixture(backgroundScope, dispatcher, local = stored, owner = owner)

        // A signs out, wipe keeps failing, then B browses on WIPE_DUE (and may connect Trakt).
        first.real.signOut()
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(AccountOwner.WIPE_DUE, owner.scope)
        first.account.value = signedInAs("user-b")
        runCurrent()
        assertTrue(first.real.accountKnown)

        // Process restarts on the same persisted owner while wipe still fails and B's credentials are unreadable.
        val restarted = Fixture(backgroundScope, dispatcher, local = stored, owner = owner, startAs = noUser)
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(AccountOwner.WIPE_DUE, owner.scope)
        val disconnectsBeforeC = restarted.signOutCalls.count { it.startsWith("disconnectTrakt") }

        // Viewer C signs in while Trakt cannot be reached: B's Trakt must be disconnected before C is admitted.
        restarted.traktCannotBeReached = true
        restarted.account.value = signedInAs("user-c")
        advanceTimeBy(10_000L)
        runCurrent()
        assertTrue(
            "restart during WIPE_DUE must still disconnect B's Trakt before admitting C",
            restarted.signOutCalls.count { it.startsWith("disconnectTrakt") } > disconnectsBeforeC,
        )
        assertFalse("C must not be admitted while B's Trakt is still connected", restarted.real.accountKnown)
        assertEquals(RealData.Gate.FinishingSignOut, restarted.real.gate.value)

        // Even if the wipe succeeds on restart while credentials are unreadable, B is recorded as owner
        // so C signing in afterwards still disconnects B's Trakt before admission.
        val owner2 = InMemoryAccountOwner()
        val stored2 = Stored().apply { fails = true }
        val run1 = Fixture(backgroundScope, dispatcher, local = stored2, owner = owner2)
        run1.real.signOut()
        advanceTimeBy(10_000L)
        runCurrent()
        run1.account.value = signedInAs("user-b")
        runCurrent()
        assertTrue(run1.real.accountKnown)

        stored2.fails = false
        val run2 = Fixture(backgroundScope, dispatcher, local = stored2, owner = owner2, startAs = noUser)
        advanceTimeBy(10_000L)
        runCurrent()
        run2.traktCannotBeReached = true
        run2.account.value = signedInAs("user-c")
        advanceTimeBy(10_000L)
        runCurrent()
        assertTrue(
            "wipe completing during unreadable-credentials restart must keep B as owner so C disconnects B's Trakt",
            run2.signOutCalls.any { it.startsWith("disconnectTrakt") },
        )
        assertFalse(run2.real.accountKnown)
    }

    @Test
    fun directAccountSwitchWithFailingWipePersistsViewerSoRestartDisconnectsTheirTraktBeforeNextViewer() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val owner = InMemoryAccountOwner()
        val stored = Stored().apply { fails = true }
        val first = Fixture(backgroundScope, dispatcher, local = stored, owner = owner)

        // Direct A -> B switch with no prior sign-out while wipe fails: B is admitted under WIPE_DUE
        // and B's identity MUST be persisted on disk before admission.
        first.account.value = signedInAs("user-b")
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(AccountOwner.WIPE_DUE, owner.scope)
        assertTrue("B is admitted to browse while wipe fails", first.real.accountKnown)
        assertFalse("stores stay shut until wipe succeeds", first.real.localStoresOpen)
        assertTrue("B must be persisted as browsingDuringWipe before admission", owner.browsingDuringWipe != null)
        val persistedB = owner.browsingDuringWipe

        // Process restarts while wipe still fails and credentials are unreadable; C signs in while Trakt is unreachable.
        val restarted = Fixture(backgroundScope, dispatcher, local = stored, owner = owner, startAs = noUser)
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(AccountOwner.WIPE_DUE, owner.scope)
        assertEquals(persistedB, owner.browsingDuringWipe)
        val disconnectsBeforeC = restarted.signOutCalls.count { it.startsWith("disconnectTrakt") }

        restarted.traktCannotBeReached = true
        restarted.account.value = signedInAs("user-c")
        advanceTimeBy(10_000L)
        runCurrent()
        assertTrue(
            "restart after direct switch during failing wipe must disconnect B's Trakt before admitting C",
            restarted.signOutCalls.count { it.startsWith("disconnectTrakt") } > disconnectsBeforeC,
        )
        assertFalse("C must not be admitted while B's Trakt disconnect fails", restarted.real.accountKnown)
        assertEquals(RealData.Gate.FinishingSignOut, restarted.real.gate.value)

        // Trakt recovers while wipe STILL fails: C is admitted and persisted as browsingDuringWipe.
        restarted.traktCannotBeReached = false
        restarted.real.retryPending()
        advanceTimeBy(10_000L)
        runCurrent()
        assertTrue("C is admitted once B's Trakt disconnects", restarted.real.accountKnown)
        assertTrue("C must be persisted as browsingDuringWipe too", owner.browsingDuringWipe != null && owner.browsingDuringWipe != persistedB)

        // Another restart while wipe still fails: D signing in must disconnect C's Trakt first.
        val restartedAgain = Fixture(backgroundScope, dispatcher, local = stored, owner = owner, startAs = noUser)
        advanceTimeBy(10_000L)
        runCurrent()
        val disconnectsBeforeD = restartedAgain.signOutCalls.count { it.startsWith("disconnectTrakt") }
        restartedAgain.traktCannotBeReached = true
        restartedAgain.account.value = signedInAs("user-d")
        advanceTimeBy(10_000L)
        runCurrent()
        assertTrue(
            "restart after B -> C under WIPE_DUE must disconnect C's Trakt before admitting D",
            restartedAgain.signOutCalls.count { it.startsWith("disconnectTrakt") } > disconnectsBeforeD,
        )
        assertFalse("D must not be admitted while C's Trakt disconnect fails", restartedAgain.real.accountKnown)
    }

    @Test
    fun viewerIsNotAdmittedUnderWipeDueWhenBrowsingViewerCannotBePersisted() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)

        // 1. Direct switch A -> B where wipe fails and disk refuses persisting B's viewer scope.
        val owner1 = InMemoryAccountOwner()
        val stored1 = Stored().apply { fails = true }
        val f1 = Fixture(backgroundScope, dispatcher, local = stored1, owner = owner1)
        owner1.refuses = { it != null && it !in setOf(AccountOwner.SIGN_OUT_DUE, AccountOwner.TRAKT_DUE, AccountOwner.WIPE_DUE) }
        f1.account.value = signedInAs("user-b")
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(AccountOwner.WIPE_DUE, owner1.scope)
        assertNull("failed viewer write must not appear persisted", owner1.browsingDuringWipe)
        assertFalse("B must NOT be admitted when browsingDuringWipe cannot be persisted", f1.real.accountKnown)
        assertEquals(RealData.Gate.FinishingSignOut, f1.real.gate.value)

        // Disk recovers (even while wipe still fails): retryPending persists B and admits B with stores shut.
        owner1.refuses = { false }
        f1.real.retryPending()
        runCurrent()
        assertTrue("B is admitted once browsingDuringWipe persists", f1.real.accountKnown)
        assertFalse("stores stay shut while wipe still fails", f1.real.localStoresOpen)
        assertTrue("B is now persisted on disk", owner1.browsingDuringWipe != null)
        assertEquals(RealData.Gate.SignedIn, f1.real.gate.value)

        // 2. Sign-out -> failing wipe -> B arrives while disk refuses persisting B's viewer scope.
        val owner2 = InMemoryAccountOwner()
        val stored2 = Stored().apply { fails = true }
        val f2 = Fixture(backgroundScope, dispatcher, local = stored2, owner = owner2)
        f2.real.signOut()
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(AccountOwner.WIPE_DUE, owner2.scope)
        owner2.refuses = { it != null && it !in setOf(AccountOwner.SIGN_OUT_DUE, AccountOwner.TRAKT_DUE, AccountOwner.WIPE_DUE) }

        f2.account.value = signedInAs("user-b")
        runCurrent()
        assertNull(owner2.browsingDuringWipe)
        assertFalse("B must NOT be admitted after sign-out wipe failure if browsingDuringWipe write fails", f2.real.accountKnown)
        assertEquals(RealData.Gate.FinishingSignOut, f2.real.gate.value)

        owner2.refuses = { false }
        f2.real.retryPending()
        runCurrent()
        assertTrue(f2.real.accountKnown)
        assertTrue(owner2.browsingDuringWipe != null)
        assertEquals(RealData.Gate.SignedIn, f2.real.gate.value)
    }

    @Test
    fun legacyWipeDueRecordWithoutViewerDisconnectsTraktOnColdStartBeforeNextViewer() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)

        fun legacyWipeDuePrefs(): android.content.SharedPreferences {
            val map = HashMap<String, String?>().apply {
                put("scope", AccountOwner.WIPE_DUE)
                // Legacy build never wrote "wipe_viewer": B may have browsed and connected Trakt.
            }
            return object : android.content.SharedPreferences {
                override fun getString(key: String, defValue: String?): String? = map[key] ?: defValue
                override fun contains(key: String): Boolean = map.containsKey(key)
                override fun getAll(): MutableMap<String, *> = map
                override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = defValues
                override fun getInt(key: String, defValue: Int): Int = defValue
                override fun getLong(key: String, defValue: Long): Long = defValue
                override fun getFloat(key: String, defValue: Float): Float = defValue
                override fun getBoolean(key: String, defValue: Boolean): Boolean = defValue
                override fun registerOnSharedPreferenceChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener) = Unit
                override fun unregisterOnSharedPreferenceChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener) = Unit
                override fun edit(): android.content.SharedPreferences.Editor = object : android.content.SharedPreferences.Editor {
                    private val edits = HashMap<String, String?>()
                    private val removals = HashSet<String>()
                    override fun putString(key: String, value: String?) = apply {
                        if (value == null) removals.add(key) else edits[key] = value
                    }
                    override fun remove(key: String) = apply { removals.add(key); edits.remove(key) }
                    override fun clear() = apply { map.clear() }
                    override fun commit(): Boolean {
                        removals.forEach { map.remove(it) }
                        map.putAll(edits)
                        return true
                    }
                    override fun apply() { commit() }
                    override fun putStringSet(key: String, values: MutableSet<String>?) = this
                    override fun putInt(key: String, value: Int) = this
                    override fun putLong(key: String, value: Long) = this
                    override fun putFloat(key: String, value: Float) = this
                    override fun putBoolean(key: String, value: Boolean) = this
                }
            }
        }

        // Case 1: Legacy WIPE_DUE on disk, wipe keeps failing, cold start with unreadable credentials,
        // then C signs in while Trakt is unreachable: MUST disconnect Trakt before admitting C.
        val legacyOwner1 = com.velvet.tv.app.StoredAccountOwner(legacyWipeDuePrefs())
        val stored1 = Stored().apply { fails = true }
        val f1 = Fixture(backgroundScope, dispatcher, local = stored1, owner = legacyOwner1, startAs = noUser)
        // Cold start already disconnected Trakt before anyone could enter (or holds FinishingSignOut if unreachable).
        advanceTimeBy(10_000L)
        runCurrent()
        assertTrue(
            "legacy WIPE_DUE without wipe_viewer must disconnect Trakt on cold start",
            f1.signOutCalls.any { it.startsWith("disconnectTrakt") },
        )

        // Case 2: Legacy WIPE_DUE on disk, wipe SUCCEEDS on cold start, Trakt is unreachable:
        // MUST NOT wipe to clean and admit C without disconnecting Trakt first.
        val legacyOwner2 = com.velvet.tv.app.StoredAccountOwner(legacyWipeDuePrefs())
        val stored2 = Stored().apply { fails = false }
        val traktBlocked = CompletableDeferred<Unit>()
        val base = Fixture(backgroundScope, dispatcher, local = Stored(), owner = InMemoryAccountOwner(), startAs = noUser)
        base.traktCannotBeReached = true
        val real2 = RealData(base.client, backgroundScope, io = dispatcher, work = dispatcher, local = stored2, owner = legacyOwner2)
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals("legacy WIPE_DUE with unreachable Trakt must show FinishingSignOut", RealData.Gate.FinishingSignOut, real2.gate.value)
        assertEquals("wipe must not run before legacy Trakt disconnect succeeds", 0, stored2.wipes)

        base.account.value = signedInAs("user-c")
        advanceTimeBy(10_000L)
        runCurrent()
        assertFalse("C must not be admitted while legacy WIPE_DUE Trakt disconnect is pending", real2.accountKnown)
        assertEquals(RealData.Gate.FinishingSignOut, real2.gate.value)

        // Once Trakt disconnects, wipe runs and C is admitted cleanly.
        base.traktCannotBeReached = false
        real2.retryPending()
        runCurrent()
        assertTrue(real2.accountKnown)
        assertTrue(real2.localStoresOpen)
        assertEquals(RealData.Gate.SignedIn, real2.gate.value)
        assertTrue(traktBlocked.complete(Unit))
    }
}
