package com.velvet.tv.app.data

import com.velvet.core.data.LibraryWriteResult
import com.velvet.core.data.WatchlistToggleResult
import com.velvet.feature.api.ContinueItem
import com.velvet.feature.api.HomeRow
import com.velvet.feature.api.Section
import com.velvet.feature.api.Title
import com.velvet.feature.api.WriteOutcome
import com.velvet.feature.api.notice
import com.velvet.feature.api.sourceFingerprint
import com.velvet.tv.app.data.Fixture.Companion.noUser
import com.velvet.tv.app.data.Fixture.Companion.signedInAs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the adapter shows, keeps and deletes as accounts come and go, and how changes the viewer makes are answered. */
@OptIn(ExperimentalCoroutinesApi::class)
class AccountSessionTest {
    // ---- the launcher row ----

    @Test
    fun signingOutEmptiesWatchNextAndWorkFromBeforeCannotFillItAgain() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val f = Fixture(backgroundScope, dispatcher)
        // Held still: whatever the data layer does on sign-out, these titles stay offered to
        // the adapter, so only the adapter can keep them off the launcher.
        f.library.continuing.value = f.fake.library.observeContinueWatching().first().filter { it.progressFraction > 0f }
        assertTrue("the fixture needs something in Continue Watching", f.library.continuing.value.isNotEmpty())
        val published = mutableListOf<List<ContinueItem>>()
        backgroundScope.launch(dispatcher) { f.real.watchNext.collect { published += it } }

        f.real.sync()
        assertTrue("a signed-in account's titles are published", published.last().isNotEmpty())

        // A sync begins for this account and is still on its way when the account signs out.
        val oldSync = CompletableDeferred<Unit>()
        val newSync = CompletableDeferred<Unit>()
        f.library.syncGates += listOf(oldSync, newSync)
        f.real.sync()
        f.account.value = noUser
        f.real.signedOut()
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

    @Test
    fun anotherUserFoundAtStartEmptiesTheLauncherBeforeItsOwnSyncHasRun() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        // The TV last held user A's data. The app starts and finds user B signed in.
        val owner = InMemoryAccountOwner().apply { scope = "scope-of-user-a" }
        val f = Fixture(backgroundScope, dispatcher, owner = owner, startAs = signedInAs("user-b"))
        f.library.continuing.value = f.fake.library.observeContinueWatching().first().filter { it.progressFraction > 0f }
        val published = mutableListOf<List<ContinueItem>>()
        backgroundScope.launch(dispatcher) { f.real.watchNext.collect { published += it } }

        // B's first sync is on its way and has not finished.
        val firstSync = CompletableDeferred<Unit>()
        f.library.syncGates += firstSync
        f.real.sync()
        assertEquals("A's cards are taken off without waiting for B's sync", listOf(emptyList<ContinueItem>()), published)

        firstSync.complete(Unit)
        assertTrue(published.last().isNotEmpty())
    }

    @Test
    fun theSameUserFoundAtStartKeepsItsLauncherRowUntilItsSyncHasRun() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val owner = InMemoryAccountOwner()
        Fixture(backgroundScope, dispatcher, owner = owner)
        // Start again as the same user: nothing is published until there is something new to show.
        val f = Fixture(backgroundScope, dispatcher, owner = owner)
        val published = mutableListOf<List<ContinueItem>>()
        backgroundScope.launch(dispatcher) { f.real.watchNext.collect { published += it } }
        assertEquals(emptyList<List<ContinueItem>>(), published)
    }

    @Test
    fun oneUserStraightAfterAnotherEmptiesTheLauncherAndDeletesTheFirstOnesData() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val deletedFor = mutableListOf<String>()
        val f = Fixture(backgroundScope, dispatcher, onAccountGone = { deletedFor += it })
        f.library.continuing.value = f.fake.library.observeContinueWatching().first().filter { it.progressFraction > 0f }
        val published = mutableListOf<List<ContinueItem>>()
        backgroundScope.launch(dispatcher) { f.real.watchNext.collect { published += it } }
        f.real.sync()
        assertTrue(published.last().isNotEmpty())
        val scopeOfA = f.real.accountScope

        // B is reported directly after A: no moment without a user in between. B's sync is held.
        val syncOfB = CompletableDeferred<Unit>()
        f.library.syncGates += syncOfB
        f.account.value = signedInAs("user-b")

        assertEquals(emptyList<ContinueItem>(), published.last())
        assertEquals("exactly A's data is deleted", listOf(scopeOfA), deletedFor)
        syncOfB.complete(Unit)
        assertTrue(published.last().isNotEmpty())
    }

    // ---- Home ----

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
    fun anOpenHomeLosesEveryRowOfTheAccountWhenItCanNoLongerBeRead() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val f = Fixture(backgroundScope, dispatcher)
        // Held still, as above: only the adapter can take these off the screen.
        f.library.continuing.value = f.fake.library.observeContinueWatching().first().filter { it.progressFraction > 0f }
        val home = mutableListOf<List<HomeRow>>()
        val library = mutableListOf<List<HomeRow>>()
        backgroundScope.launch(dispatcher) { f.real.data.home.rows(Section.Home).collect { home += it } }
        backgroundScope.launch(dispatcher) { f.real.data.home.rows(Section.Library).collect { library += it } }
        runCurrent()
        assertTrue("Home shows Continue Watching", home.last().any { it is HomeRow.ContinueWatching })
        assertTrue("and the watchlist", home.last().any { it.id == "watchlist" })
        assertTrue(library.last().isNotEmpty())
        assertTrue(f.real.data.watchState.watchlist.value.isNotEmpty())

        // No user can be read any more. Nobody signed out, and the data layer still offers the rows.
        f.account.value = noUser
        runCurrent()

        assertEquals("Home", emptyList<HomeRow>(), home.last())
        assertEquals("Library", emptyList<HomeRow>(), library.last())
        assertEquals(emptySet<String>(), f.real.data.watchState.watchlist.value)
        assertEquals(emptySet<String>(), f.real.data.watchState.watched.value)

        // The same user is readable again: the rows are back.
        f.account.value = signedInAs("user-a")
        runCurrent()
        assertTrue(home.last().any { it is HomeRow.ContinueWatching })
    }

    // ---- what is deleted, and when ----

    @Test
    fun credentialsThatCannotBeReadForAWhileHideTheAccountAndDeleteNothing() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        var deleted = 0
        val f = Fixture(backgroundScope, dispatcher, onAccountGone = { deleted++ })
        f.library.continuing.value = f.fake.library.observeContinueWatching().first().filter { it.progressFraction > 0f }
        val published = mutableListOf<List<ContinueItem>>()
        backgroundScope.launch(dispatcher) { f.real.watchNext.collect { published += it } }
        f.real.sync()
        assertTrue(published.last().isNotEmpty())
        val scopeBefore = f.real.accountScope

        // The data layer reports no user. Nobody signed out.
        f.account.value = noUser
        assertEquals("the launcher shows nothing of the account", emptyList<ContinueItem>(), published.last())
        assertNotEquals("resume records of the account are out of reach", scopeBefore, f.real.accountScope)
        assertEquals("nothing stored is deleted", 0, deleted)

        // The same user is readable again.
        f.account.value = signedInAs("user-a")
        assertEquals(0, deleted)
        assertEquals(scopeBefore, f.real.accountScope)
        assertTrue("and its titles are back on the launcher", published.last().isNotEmpty())
    }

    @Test
    fun signingOutDeletesWhatWasStoredForTheAccount() = runTest {
        var deleted = 0
        val f = Fixture(backgroundScope, UnconfinedTestDispatcher(testScheduler), onAccountGone = { deleted++ })
        f.account.value = noUser
        assertEquals(0, deleted)
        f.real.signedOut()
        assertEquals(1, deleted)
        // The same person signing in again finds nothing to delete a second time.
        f.account.value = signedInAs("user-a")
        assertEquals(1, deleted)
    }

    @Test
    fun anotherUserInPlaceOfTheLastKnownOneDeletesThatOnesData() = runTest {
        var deleted = 0
        val owner = InMemoryAccountOwner()
        val f = Fixture(backgroundScope, UnconfinedTestDispatcher(testScheduler), onAccountGone = { deleted++ }, owner = owner)
        // Unreadable in between, so no sign-out was ever seen.
        f.account.value = noUser
        f.account.value = signedInAs("user-b")
        assertEquals(1, deleted)

        // The same holds across a restart: the TV remembers whose data it holds.
        var deletedAfterRestart = 0
        Fixture(backgroundScope, UnconfinedTestDispatcher(testScheduler), onAccountGone = { deletedAfterRestart++ }, owner = owner, startAs = signedInAs("user-c"))
        assertEquals(1, deletedAfterRestart)
        var deletedForSameUser = 0
        Fixture(backgroundScope, UnconfinedTestDispatcher(testScheduler), onAccountGone = { deletedForSameUser++ }, owner = owner, startAs = signedInAs("user-c"))
        assertEquals(0, deletedForSameUser)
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

        // The same call, saved, does put it there.
        f.watchlist.answer = null
        assertEquals(WriteOutcome.Saved, watch.setOnWatchlist(id, true))
        runCurrent()
        assertTrue(id in watch.watchlist.value)

        // Queued for Trakt is its own message.
        f.watchlist.answer = WatchlistToggleResult.QueuedOffline
        assertEquals("Will sync to Trakt", watch.setOnWatchlist(id, false).notice)
    }
}
