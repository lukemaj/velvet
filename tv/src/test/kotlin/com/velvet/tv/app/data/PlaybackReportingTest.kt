package com.velvet.tv.app.data

import com.velvet.core.data.LibraryWriteResult
import com.velvet.feature.api.PlaybackMoment
import com.velvet.feature.api.PlaybackReport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the data layer is told while a film plays, through the real adapter
 * and its one ordered consumer. The library below records calls; everything
 * else is Milestone 2's own fake client.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackReportingTest {
    private val film = 7_200_000L

    private fun report(moment: PlaybackMoment, positionMs: Long, seeked: Boolean = false, season: Int? = null, episode: Int? = null) =
        PlaybackReport("movie:tt0000001".takeIf { season == null } ?: "series:tt0000002", season, episode, moment, positionMs, film, seeked)

    // ---- what is written, and when ----

    @Test
    fun aPlayIsWrittenAtOnceWhereItStartsAndFinishedOnce() = runTest {
        val f = adapter(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val send = f.real.data.playback
        send.report(report(PlaybackMoment.Started, 0L))
        send.report(report(PlaybackMoment.Progress, 10_000L))
        send.report(report(PlaybackMoment.Progress, 40_000L))
        send.report(report(PlaybackMoment.Finished, film))
        // A late progress report from the closing player belongs to no play.
        send.report(report(PlaybackMoment.Progress, film))

        assertEquals(
            listOf(
                "record pos=0 seek=false new=true video=null",
                "record pos=40000 seek=false new=false video=null",
                "finish pos=$film video=null",
            ),
            f.library.calls,
        )
    }

    @Test
    fun twelveSecondsOfANewEpisodeAreSavedUnderThatEpisode() = runTest {
        val f = adapter(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val send = f.real.data.playback
        send.report(report(PlaybackMoment.Started, 0L, season = 2, episode = 4))
        send.report(report(PlaybackMoment.Progress, 10_000L, season = 2, episode = 4))
        send.report(report(PlaybackMoment.Stopped, 12_000L, season = 2, episode = 4))

        // The data layer hears which episode this is before it is asked to settle it.
        assertEquals(
            listOf("record pos=0 seek=false new=true video=tt0000002:2:4", "finish pos=12000 video=tt0000002:2:4"),
            f.library.calls,
        )
    }

    @Test
    fun aRewindIsWrittenAtOnceAsAJumpEvenToTheVeryStart() = runTest {
        val f = adapter(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val send = f.real.data.playback
        send.report(report(PlaybackMoment.Started, 3_000_000L))
        // Ten seconds back: far less than the 30 s write interval, still written, as a seek.
        send.report(report(PlaybackMoment.Progress, 2_990_000L, seeked = true))
        send.report(report(PlaybackMoment.Progress, 0L, seeked = true))
        send.report(report(PlaybackMoment.Stopped, 0L))

        assertEquals(
            listOf(
                "record pos=3000000 seek=false new=true video=null",
                "record pos=2990000 seek=true new=false video=null",
                "record pos=0 seek=true new=false video=null",
                "finish pos=0 video=null",
            ),
            f.library.calls,
        )
    }

    @Test
    fun playingAgainAfterFinishingIsANewPlay() = runTest {
        val f = adapter(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val send = f.real.data.playback
        send.report(report(PlaybackMoment.Started, 0L))
        send.report(report(PlaybackMoment.Finished, film))
        send.report(report(PlaybackMoment.Started, 0L))
        send.report(report(PlaybackMoment.Paused, 60_000L))

        assertEquals(
            listOf(
                "record pos=0 seek=false new=true video=null",
                "finish pos=$film video=null",
                "record pos=0 seek=false new=true video=null",
                "record pos=60000 seek=false new=false video=null",
            ),
            f.library.calls,
        )
    }

    // ---- order ----

    @Test
    fun aSlowWriteHoldsBackEveryReportBehindIt() = runTest {
        val f = adapter(backgroundScope, StandardTestDispatcher(testScheduler))
        // The adapter first has to learn who is signed in.
        runCurrent()
        f.library.recordTakesMs = 1_000L
        val send = f.real.data.playback
        send.report(report(PlaybackMoment.Started, 0L))
        send.report(report(PlaybackMoment.Paused, 20_000L))
        // Finishing takes no time here. Handled out of turn it would land first.
        send.report(report(PlaybackMoment.Stopped, 20_000L))

        runCurrent()
        assertEquals("nothing may overtake the first write", emptyList<String>(), f.library.calls)
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(listOf("record pos=0 seek=false new=true video=null"), f.library.calls)
        // The adapter works in the background scope, which only moves when time is moved for it.
        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(
            listOf(
                "record pos=0 seek=false new=true video=null",
                "record pos=20000 seek=false new=false video=null",
                "finish pos=20000 video=null",
            ),
            f.library.calls,
        )
    }

    // ---- writes that fail ----

    @Test
    fun aWriteThatWasNotSavedIsTriedAgainWithoutCallingThePlayNewAgain() = runTest {
        val f = adapter(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        f.library.answers += LibraryWriteResult.Offline
        val send = f.real.data.playback
        send.report(report(PlaybackMoment.Started, 0L))
        // Ten seconds on: not due by the clock, but nothing has been saved for this play yet.
        send.report(report(PlaybackMoment.Progress, 10_000L))
        send.report(report(PlaybackMoment.Progress, 20_000L))

        assertEquals(
            // Only the report that starts the play says "new". The retry is an ordinary write.
            listOf("record pos=0 seek=false new=true video=null -> Offline", "record pos=10000 seek=false new=false video=null"),
            f.library.calls,
        )
    }

    @Test
    fun onlyAStopThatWasLostIsMentionedToTheViewer() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val f = adapter(backgroundScope, dispatcher)
        val said = mutableListOf<String>()
        backgroundScope.launch(dispatcher) { f.real.messages.collect { said += it } }
        val send = f.real.data.playback

        // A progress write lost on the way says nothing.
        f.library.answers += listOf(LibraryWriteResult.Saved, LibraryWriteResult.Offline, LibraryWriteResult.Saved)
        send.report(report(PlaybackMoment.Started, 0L))
        send.report(report(PlaybackMoment.Progress, 40_000L))
        send.report(report(PlaybackMoment.Stopped, 50_000L))
        assertEquals(emptyList<String>(), said)

        f.library.answers += listOf(LibraryWriteResult.Saved, LibraryWriteResult.Offline)
        send.report(report(PlaybackMoment.Started, 50_000L))
        send.report(report(PlaybackMoment.Stopped, 60_000L))
        assertEquals(listOf("Progress not saved, no connection"), said)
    }

    // ---- an account that leaves ----

    @Test
    fun reportsStillWaitingWhenTheAccountLeavesReachNothing() = runTest {
        val f = adapter(backgroundScope, StandardTestDispatcher(testScheduler))
        runCurrent()
        val send = f.real.data.playback
        // Both are queued: the consumer has not run yet.
        send.report(report(PlaybackMoment.Started, 0L))
        send.report(report(PlaybackMoment.Stopped, 50_000L))
        f.real.signOut()
        // The adapter works in the background scope, which only moves when time is moved for it.
        advanceTimeBy(60_000L)
        runCurrent()
        assertTrue(f.library.calls.toString(), f.library.calls.isEmpty())

        // The path itself works: the same two reports under the account now present are written.
        f.account.value = Fixture.signedInAs("user-b")
        advanceTimeBy(1_000L)
        runCurrent()
        send.report(report(PlaybackMoment.Started, 0L))
        send.report(report(PlaybackMoment.Stopped, 50_000L))
        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(listOf("record pos=0 seek=false new=true video=null", "finish pos=50000 video=null"), f.library.calls)
    }

    @Test
    fun aPlayOpenWhenTheAccountLeavesIsNotFinishedForTheNextOne() = runTest {
        val f = adapter(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val send = f.real.data.playback
        send.report(report(PlaybackMoment.Started, 0L))
        f.real.signOut()
        send.report(report(PlaybackMoment.Stopped, 50_000L))

        assertEquals(listOf("record pos=0 seek=false new=true video=null"), f.library.calls)
    }

    @Test
    fun aPlayWatchedWhileNobodyIsKnownToBeSignedInIsNotReportedAnywhere() = runTest {
        val f = adapter(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val send = f.real.data.playback
        // Nobody signed out; the account simply cannot be read. A title is played from Search.
        f.account.value = Fixture.noUser
        send.report(report(PlaybackMoment.Started, 0L))
        send.report(report(PlaybackMoment.Paused, 60_000L))
        send.report(report(PlaybackMoment.Stopped, 60_000L))
        assertEquals(emptyList<String>(), f.library.calls)

        // The same reports once the account is back are written.
        f.account.value = Fixture.signedInAs("user-a")
        send.report(report(PlaybackMoment.Started, 0L))
        send.report(report(PlaybackMoment.Stopped, 60_000L))
        assertEquals(listOf("record pos=0 seek=false new=true video=null", "finish pos=60000 video=null"), f.library.calls)
    }

    @Test
    fun aWriteKeptWithoutTheEpisodeMarksIsNotTriedAgain() = runTest {
        val f = adapter(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        f.library.answers += LibraryWriteResult.SavedWithoutEpisodeBitfield("episode_order_unavailable")
        val send = f.real.data.playback
        send.report(report(PlaybackMoment.Started, 0L, season = 1, episode = 2))
        // Ten seconds on. The opening write was kept, so this is not due yet.
        send.report(report(PlaybackMoment.Progress, 10_000L, season = 1, episode = 2))

        assertEquals(1, f.library.calls.size)
    }
}
