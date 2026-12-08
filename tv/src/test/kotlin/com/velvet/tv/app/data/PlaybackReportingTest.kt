package com.velvet.tv.app.data

import com.velvet.core.data.LibraryRepository
import com.velvet.core.data.LibrarySyncOutcome
import com.velvet.core.data.LibraryWriteResult
import com.velvet.core.data.VelvetDataClient
import com.velvet.core.data.fake.FakeVelvetDataClient
import com.velvet.core.model.MetaPreview
import com.velvet.core.model.StremioLibraryItem
import com.velvet.feature.api.ContinueItem
import com.velvet.feature.api.PlaybackMoment
import com.velvet.feature.api.PlaybackReport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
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
    private class RecordingLibrary(private val real: LibraryRepository) : LibraryRepository by real {
        /** Each entry is added when its call returns, so a slow call shows in the order. */
        val calls = mutableListOf<String>()

        /** Answers for the writes to come, first to last. When it runs out every write is saved. */
        val answers = ArrayDeque<LibraryWriteResult>()

        /** How long each progress write takes. */
        var recordTakesMs = 0L

        /** When set, a sync waits here until the test lets it go. */
        var syncGate: CompletableDeferred<Unit>? = null

        /** Continue Watching, held still by the test so signing out of the fake does not empty it. */
        val continuing = MutableStateFlow<List<StremioLibraryItem>>(emptyList())

        override fun observeContinueWatching(): Flow<List<StremioLibraryItem>> = continuing

        override suspend fun syncWithRemote(): LibrarySyncOutcome {
            syncGate?.await()
            return LibrarySyncOutcome(0, 0)
        }

        override suspend fun recordPlaybackProgress(
            item: MetaPreview, positionMs: Long, durationMs: Long, videoId: String?, isSeek: Boolean, isNewPlaySession: Boolean,
        ): LibraryWriteResult {
            delay(recordTakesMs)
            val answer = answers.removeFirstOrNull() ?: LibraryWriteResult.Saved
            calls += "record pos=$positionMs seek=$isSeek new=$isNewPlaySession video=$videoId" + if (answer == LibraryWriteResult.Saved) "" else " -> $answer"
            return answer
        }

        override suspend fun finishPlaybackSession(item: MetaPreview, positionMs: Long, durationMs: Long, videoId: String?): LibraryWriteResult {
            val answer = answers.removeFirstOrNull() ?: LibraryWriteResult.Saved
            calls += "finish pos=$positionMs video=$videoId" + if (answer == LibraryWriteResult.Saved) "" else " -> $answer"
            return answer
        }
    }

    private class Fixture(val real: RealData, val library: RecordingLibrary, val fake: FakeVelvetDataClient)

    private val film = 7_200_000L

    private fun report(moment: PlaybackMoment, positionMs: Long, seeked: Boolean = false, season: Int? = null, episode: Int? = null) =
        PlaybackReport("movie:tt0000001".takeIf { season == null } ?: "series:tt0000002", season, episode, moment, positionMs, film, seeked)

    private fun adapter(scope: CoroutineScope, dispatcher: CoroutineDispatcher, onAccountGone: () -> Unit = {}): Fixture {
        val fake = FakeVelvetDataClient()
        val library = RecordingLibrary(fake.library)
        val client = object : VelvetDataClient by fake {
            override val library: LibraryRepository = library
        }
        return Fixture(RealData(client, scope, io = dispatcher, work = dispatcher, onAccountGone = onAccountGone), library, fake)
    }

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
    fun aWriteThatWasNotSavedIsTriedAgainAsTheOpeningWrite() = runTest {
        val f = adapter(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        f.library.answers += LibraryWriteResult.Offline
        val send = f.real.data.playback
        send.report(report(PlaybackMoment.Started, 0L))
        // Ten seconds on: not due by the clock, but nothing has been saved for this play yet.
        send.report(report(PlaybackMoment.Progress, 10_000L))
        send.report(report(PlaybackMoment.Progress, 20_000L))

        assertEquals(
            listOf("record pos=0 seek=false new=true video=null -> Offline", "record pos=10000 seek=false new=true video=null"),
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
        f.real.forgetAccount()
        // The adapter works in the background scope, which only moves when time is moved for it.
        advanceTimeBy(60_000L)
        runCurrent()
        assertTrue(f.library.calls.toString(), f.library.calls.isEmpty())

        // The path itself works: the same two reports under the account now present are written.
        send.report(report(PlaybackMoment.Started, 0L))
        send.report(report(PlaybackMoment.Stopped, 50_000L))
        // The adapter works in the background scope, which only moves when time is moved for it.
        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(listOf("record pos=0 seek=false new=true video=null", "finish pos=50000 video=null"), f.library.calls)
    }

    @Test
    fun aPlayOpenWhenTheAccountLeavesIsNotFinishedForTheNextOne() = runTest {
        val f = adapter(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val send = f.real.data.playback
        send.report(report(PlaybackMoment.Started, 0L))
        f.real.forgetAccount()
        send.report(report(PlaybackMoment.Stopped, 50_000L))

        assertEquals(listOf("record pos=0 seek=false new=true video=null"), f.library.calls)
    }

    @Test
    fun signingOutEmptiesWatchNextAndWorkFromBeforeCannotFillItAgain() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        var gone = 0
        val f = adapter(backgroundScope, dispatcher, onAccountGone = { gone++ })
        // Held still: whatever the data layer does on sign-out, these titles stay offered to
        // the adapter, so only the adapter can keep them off the launcher.
        f.library.continuing.value = f.fake.library.observeContinueWatching().first().filter { it.progressFraction > 0f }
        assertTrue("the fixture needs something in Continue Watching", f.library.continuing.value.isNotEmpty())
        val published = mutableListOf<List<ContinueItem>>()
        backgroundScope.launch(dispatcher) { f.real.watchNext.collect { published += it } }

        f.real.sync()
        assertTrue("a signed-in account's titles are published", published.last().isNotEmpty())

        // A sync begins for this account and is still on its way when the account signs out.
        f.library.syncGate = CompletableDeferred()
        f.real.sync()
        f.fake.account.signOutStremio()
        assertEquals(emptyList<ContinueItem>(), published.last())
        assertEquals(1, gone)

        // Someone signs in. The old sync ends only now, and must not publish what it found.
        f.fake.account.signInStremioWithPassword("a@example.invalid", "x")
        val gate = f.library.syncGate!!
        f.library.syncGate = null
        gate.complete(Unit)
        assertEquals(emptyList<ContinueItem>(), published.last())

        // The new account's own sync does publish.
        f.real.sync()
        assertTrue(published.last().isNotEmpty())
    }
}
