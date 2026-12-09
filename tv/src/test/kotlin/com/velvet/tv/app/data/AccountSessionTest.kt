package com.velvet.tv.app.data

import com.velvet.core.data.LibraryWriteResult
import com.velvet.core.data.WatchlistToggleResult
import com.velvet.feature.api.ContinueItem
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

    // ---- changes the viewer makes ----

    @Test
    fun aWatchedChangeThatWasNotSavedLeavesTheTitleAsItWasAndSaysWhy() = runTest {
        val f = Fixture(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val watch = f.real.data.watchState
        val item = f.fake.library.observeLibrary().first().first { !it.isWatched }
        val id = ContentKey(item.type, item.id).titleId

        f.library.markAnswer = LibraryWriteResult.Offline
        val lost = watch.setWatched(id, true)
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
        assertTrue(id in watch.watched.value)
    }

    @Test
    fun aWatchlistChangeIsAnsweredByWhatTheListShowsAfterwards() = runTest {
        val f = Fixture(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val watch = f.real.data.watchState
        val id = "movie:tt7777777"
        assertFalse(id in watch.watchlist.value)

        // Lost outright: the list is unchanged and the viewer is told.
        f.watchlist.answer = WatchlistToggleResult.Offline
        val lost = watch.setOnWatchlist(id, true)
        assertEquals("Not saved, no connection", lost.notice)
        assertFalse(id in watch.watchlist.value)

        // Trakt took it, the account's own list could not be reached: the title is on the
        // list the screen shows, so "not saved" would be untrue.
        f.watchlist.changesTheListAnyway = true
        val partly = watch.setOnWatchlist(id, true)
        assertTrue(id in watch.watchlist.value)
        assertEquals(WriteOutcome.PartlySaved, partly)
        assertEquals("Saved on Trakt only, no connection to Stremio", partly.notice)

        // Queued for Trakt is its own message.
        f.watchlist.answer = WatchlistToggleResult.QueuedOffline
        assertEquals("Will sync to Trakt", watch.setOnWatchlist(id, false).notice)
    }
}
