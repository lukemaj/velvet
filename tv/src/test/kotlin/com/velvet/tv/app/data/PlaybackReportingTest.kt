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
                "record pos=0 seek=false",
                "record pos=40000 seek=false",
                "finish pos=$film",
            ),
            f.library.calls,
        )
        // One play, opened once, as a new one: it began at the very start.
        assertEquals(listOf("new=true video=tt0000001"), f.library.opens)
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
            listOf("record pos=0 seek=false", "finish pos=12000"),
            f.library.calls,
        )
        assertEquals(listOf("new=true video=tt0000002:2:4"), f.library.opens)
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
                "record pos=3000000 seek=false",
                "record pos=2990000 seek=true",
                "record pos=0 seek=true",
                "finish pos=0",
            ),
            f.library.calls,
        )
        // It began in the middle: a resumed play, whose time already watched is kept.
        assertEquals(listOf("new=false video=tt0000001"), f.library.opens)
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
                "record pos=0 seek=false",
                "finish pos=$film",
                "record pos=0 seek=false",
                "record pos=60000 seek=false",
            ),
            f.library.calls,
        )
        // Each play has its own handle.
        assertEquals(listOf("new=true video=tt0000001", "new=true video=tt0000001"), f.library.opens)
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
        assertEquals(listOf("record pos=0 seek=false"), f.library.calls)
        // The adapter works in the background scope, which only moves when time is moved for it.
        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(
            listOf(
                "record pos=0 seek=false",
                "record pos=20000 seek=false",
                "finish pos=20000",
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
            listOf("record pos=0 seek=false -> Offline", "record pos=10000 seek=false"),
            f.library.calls,
        )
        // The write is tried again on the play that is already open: it is not opened, and so
        // not called new, a second time.
        assertEquals(listOf("new=true video=tt0000001"), f.library.opens)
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
        assertEquals(listOf("record pos=0 seek=false", "finish pos=50000"), f.library.calls)
    }

    @Test
    fun aPlayOpenWhenTheAccountLeavesIsNotFinishedForTheNextOne() = runTest {
        val f = adapter(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val send = f.real.data.playback
        send.report(report(PlaybackMoment.Started, 0L))
        f.real.signOut()
        send.report(report(PlaybackMoment.Stopped, 50_000L))

        assertEquals(listOf("record pos=0 seek=false"), f.library.calls)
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
        assertEquals(listOf("record pos=0 seek=false", "finish pos=60000"), f.library.calls)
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

    @Test
    fun aPlayThatCouldNotBeOpenedIsOpenedByTheNextWrite() = runTest {
        val f = adapter(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        f.library.opensThatFail = 1
        val send = f.real.data.playback
        send.report(report(PlaybackMoment.Started, 0L))
        assertEquals(emptyList<String>(), f.library.calls)
        send.report(report(PlaybackMoment.Progress, 10_000L))
        send.report(report(PlaybackMoment.Stopped, 15_000L))

        // Still a new play, as it began: the failed attempt changes nothing about that.
        assertEquals(listOf("new=true video=tt0000001"), f.library.opens)
        assertEquals(listOf("record pos=10000 seek=false", "finish pos=15000"), f.library.calls)
    }

    @Test
    fun aPlayTheDataLayerHasClosedGetsNoMoreWritesAndNoComplaint() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val f = adapter(backgroundScope, dispatcher)
        val said = mutableListOf<String>()
        backgroundScope.launch(dispatcher) { f.real.messages.collect { said += it } }
        val send = f.real.data.playback
        send.report(report(PlaybackMoment.Started, 0L))
        // Another play of the same title took this one's place, on this TV or by a second player.
        f.library.answers += LibraryWriteResult.NotSaved("play_session_closed")
        send.report(report(PlaybackMoment.Progress, 40_000L))
        send.report(report(PlaybackMoment.Progress, 80_000L))
        send.report(report(PlaybackMoment.Paused, 90_000L))
        send.report(report(PlaybackMoment.Stopped, 90_000L))

        assertEquals(
            listOf("record pos=0 seek=false", "record pos=40000 seek=false -> NotSaved(reason=play_session_closed)"),
            f.library.calls,
        )
        assertEquals("it is not an error, and the viewer is not told of one", emptyList<String>(), said)

        // The same when it is the stop itself that finds the play closed.
        send.report(report(PlaybackMoment.Started, 0L))
        f.library.answers += LibraryWriteResult.NotSaved("play_session_closed")
        send.report(report(PlaybackMoment.Stopped, 30_000L))
        assertEquals("finish pos=30000 -> NotSaved(reason=play_session_closed)", f.library.calls.last())
        assertEquals(emptyList<String>(), said)
    }

    @Test
    fun aStopTheDataLayerRefusedForAnotherReasonIsMentioned() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val f = adapter(backgroundScope, dispatcher)
        val said = mutableListOf<String>()
        backgroundScope.launch(dispatcher) { f.real.messages.collect { said += it } }
        val send = f.real.data.playback
        f.library.answers += listOf(LibraryWriteResult.Saved, LibraryWriteResult.NotSaved("meta_unreachable"))
        send.report(report(PlaybackMoment.Started, 0L))
        send.report(report(PlaybackMoment.Stopped, 60_000L))
        assertEquals(listOf("Progress not saved"), said)
    }

    @Test
    fun aPlayThatNeverShowedAPictureReachesNeitherTheLibraryNorTrakt() = runTest {
        val f = adapter(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val send = f.real.data.playback
        val nearTheEnd = film * 85 / 100
        // Resume at 85 percent; the viewer backs out while the first frame is still loading.
        send.report(report(PlaybackMoment.Started, nearTheEnd).copy(played = false))
        send.report(report(PlaybackMoment.Stopped, nearTheEnd).copy(played = false))

        // Nothing was watched, so the account hears nothing: Trakt no start it would later have
        // to take back, the library no write and not even a play opened. The title keeps the
        // episode to resume, its position and its place in Continue Watching.
        assertEquals(emptyList<String>(), f.scrobbles)
        assertEquals(emptyList<String>(), f.library.calls)
        assertEquals(emptyList<String>(), f.library.opensAskedFor)

        // The same after a picture was shown is a real stop.
        f.scrobbles.clear()
        send.report(report(PlaybackMoment.Started, nearTheEnd))
        send.report(report(PlaybackMoment.Stopped, nearTheEnd))
        assertEquals(listOf("START at 85%", "STOP at 85%"), f.scrobbles)
        assertEquals(listOf("record pos=$nearTheEnd seek=false", "finish pos=$nearTheEnd"), f.library.calls)
    }

    @Test
    fun aSeriesPlayedWithoutAnEpisodeNamedOpensNoPlay() = runTest {
        val f = adapter(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val send = f.real.data.playback
        // A series id alone is no video. The data layer refuses it; it is not sent.
        send.report(PlaybackReport("series:tt0000002", null, null, PlaybackMoment.Started, 0L, film))
        send.report(PlaybackReport("series:tt0000002", null, null, PlaybackMoment.Stopped, 30_000L, film))
        assertEquals("the data layer is not even asked", emptyList<String>(), f.library.opensAskedFor)
        assertEquals(emptyList<String>(), f.library.calls)

        // With the episode named, the play is opened under the episode's id.
        send.report(PlaybackReport("series:tt0000002", 1, 3, PlaybackMoment.Started, 0L, film))
        assertEquals(listOf("tt0000002:1:3"), f.library.opensAskedFor)
    }

    @Test
    fun aTitleWhoseIdIsTakenByAnotherTypeIsSaidOncePerPlay() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val f = adapter(backgroundScope, dispatcher)
        val said = mutableListOf<String>()
        backgroundScope.launch(dispatcher) { f.real.messages.collect { said += it } }
        val send = f.real.data.playback
        // The account holds a series under this movie's id: every write of the play is refused.
        repeat(4) { f.library.answers += LibraryWriteResult.NotSaved("type_conflict") }
        send.report(report(PlaybackMoment.Started, 0L))
        assertEquals("said as soon as it is known, not only at the end", listOf("This title conflicts with another one in your library"), said)
        send.report(report(PlaybackMoment.Progress, 10_000L))
        send.report(report(PlaybackMoment.Progress, 20_000L))
        send.report(report(PlaybackMoment.Stopped, 25_000L))

        assertEquals("and not again", listOf("This title conflicts with another one in your library"), said)
        // Trakt knows a title by its id too. A play the library refused as another title is
        // not sent there as this one: no start, no stop.
        assertEquals(emptyList<String>(), f.scrobbles)
    }


    @Test
    fun aPlayThatShowedItsFirstPictureAfterItStartedIsSettledAtItsEnd() = runTest {
        val f = adapter(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val send = f.real.data.playback
        // As the player reports it: the start is known before the first frame is on screen.
        send.report(report(PlaybackMoment.Started, 0L).copy(played = false))
        assertEquals("nothing yet", emptyList<String>(), f.library.opensAskedFor + f.scrobbles)
        // The first frame is on screen two seconds in, and the player says so at once.
        send.report(report(PlaybackMoment.Progress, 2_000L))
        send.report(report(PlaybackMoment.Progress, 40_000L))
        send.report(report(PlaybackMoment.Stopped, 50_000L))
        // The play is opened with the first picture, as the new play it is, and written from there.
        assertEquals(listOf("new=true video=tt0000001"), f.library.opens)
        assertEquals(listOf("record pos=2000 seek=false", "record pos=40000 seek=false", "finish pos=50000"), f.library.calls)
        // Trakt hears the start with the first picture too, and then the stop.
        assertEquals(listOf("START at 0%", "STOP at 0%"), f.scrobbles)
    }

    @Test
    fun aConflictFoundOnlyWhenThePlayIsSettledStillKeepsTheStopFromTrakt() = runTest {
        val f = adapter(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val send = f.real.data.playback
        send.report(report(PlaybackMoment.Started, 0L))
        // The other title arrived on the account while this one played.
        f.library.answers += LibraryWriteResult.NotSaved("type_conflict")
        send.report(report(PlaybackMoment.Stopped, film * 95 / 100))
        assertEquals(listOf("START at 0%"), f.scrobbles)
    }


    @Test
    fun sourcesThatNeverStartLeaveTheEpisodeToResumeAlone() = runTest {
        val f = adapter(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val send = f.real.data.playback
        // Episode 2 is opened; three sources are tried and none shows a picture; the viewer backs out.
        send.report(report(PlaybackMoment.Started, 0L, season = 1, episode = 2).copy(played = false))
        send.report(report(PlaybackMoment.Progress, 0L, seeked = true, season = 1, episode = 2).copy(played = false))
        send.report(report(PlaybackMoment.Progress, 0L, seeked = true, season = 1, episode = 2).copy(played = false))
        send.report(report(PlaybackMoment.Paused, 0L, season = 1, episode = 2).copy(played = false))
        send.report(report(PlaybackMoment.Stopped, 0L, season = 1, episode = 2).copy(played = false))
        // Nothing names episode 2 to the account: episode 1 at its saved position is still the one to resume.
        assertEquals(emptyList<String>(), f.library.opensAskedFor)
        assertEquals(emptyList<String>(), f.library.calls)
        assertEquals(emptyList<String>(), f.scrobbles)
    }


    @Test
    fun aStopWhileAReplacementSourceStillLoadsSettlesThePlayWithTheLengthItHad() = runTest {
        val f = adapter(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val send = f.real.data.playback
        val nearTheEnd = film * 95 / 100
        send.report(report(PlaybackMoment.Started, 0L))
        send.report(report(PlaybackMoment.Progress, nearTheEnd, seeked = true))
        f.library.calls.clear()
        f.scrobbles.clear()

        // Another source is chosen at 95 percent. Its stream has not been read, and the addon
        // gave the title no runtime: the reports now carry no length. The viewer backs out.
        send.report(report(PlaybackMoment.Progress, nearTheEnd, seeked = true).copy(durationMs = 0L))
        send.report(report(PlaybackMoment.Stopped, nearTheEnd).copy(durationMs = 0L))

        // The play is settled where it stood, against the length it was known to have.
        assertEquals("finish pos=$nearTheEnd", f.library.calls.last())
        assertEquals(listOf("STOP at 95%"), f.scrobbles)
    }

    @Test
    fun aPlayWhoseLengthWasNeverLearnedWritesNothingItCannotMeasure() = runTest {
        val f = adapter(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val send = f.real.data.playback
        send.report(report(PlaybackMoment.Started, 0L).copy(durationMs = 0L))
        send.report(report(PlaybackMoment.Progress, 20_000L).copy(durationMs = 0L))
        send.report(report(PlaybackMoment.Stopped, 30_000L).copy(durationMs = 0L))
        assertEquals(emptyList<String>(), f.library.calls)
        assertEquals(emptyList<String>(), f.scrobbles)
    }
}
