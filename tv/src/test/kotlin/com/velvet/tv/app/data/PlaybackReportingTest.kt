package com.velvet.tv.app.data

import com.velvet.core.data.LibraryRepository
import com.velvet.core.data.VelvetDataClient
import com.velvet.core.data.fake.FakeVelvetDataClient
import com.velvet.core.model.MetaPreview
import com.velvet.feature.api.PlaybackMoment
import com.velvet.feature.api.PlaybackReport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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
        val calls = mutableListOf<String>()

        override suspend fun recordPlaybackProgress(
            item: MetaPreview, positionMs: Long, durationMs: Long, videoId: String?, isSeek: Boolean, isNewPlaySession: Boolean,
        ) {
            calls += "record pos=$positionMs seek=$isSeek new=$isNewPlaySession video=$videoId"
        }

        override suspend fun finishPlaybackSession(item: MetaPreview, positionMs: Long, durationMs: Long, videoId: String?) {
            calls += "finish pos=$positionMs video=$videoId"
        }
    }

    private val film = 7_200_000L

    private fun report(moment: PlaybackMoment, positionMs: Long, seeked: Boolean = false, season: Int? = null, episode: Int? = null) =
        PlaybackReport("movie:tt0000001".takeIf { season == null } ?: "series:tt0000002", season, episode, moment, positionMs, film, seeked)

    private fun adapter(scope: kotlinx.coroutines.CoroutineScope, dispatcher: kotlinx.coroutines.CoroutineDispatcher): Pair<RealData, RecordingLibrary> {
        val fake = FakeVelvetDataClient()
        val library = RecordingLibrary(fake.library)
        val client = object : VelvetDataClient by fake {
            override val library: LibraryRepository = library
        }
        return RealData(client, scope, io = dispatcher, work = dispatcher) to library
    }

    @Test
    fun watchingToTheEndFinishesTheSessionOnceAndWritesNothingAfter() = runTest {
        val (real, library) = adapter(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val send = real.data.playback
        send.report(report(PlaybackMoment.Started, 0L))
        send.report(report(PlaybackMoment.Progress, 10_000L))
        send.report(report(PlaybackMoment.Progress, 40_000L))
        send.report(report(PlaybackMoment.Finished, film))
        // A late progress report from the closing player belongs to no session.
        send.report(report(PlaybackMoment.Progress, film))

        assertEquals(listOf("record pos=40000 seek=false new=true video=null", "finish pos=$film video=null"), library.calls)
    }

    @Test
    fun aRewindIsWrittenAtOnceAndMarkedAsAJump() = runTest {
        val (real, library) = adapter(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val send = real.data.playback
        send.report(report(PlaybackMoment.Started, 3_000_000L))
        send.report(report(PlaybackMoment.Progress, 3_040_000L))
        // Ten seconds back: far less than the 30 s write interval, still written, as a seek.
        send.report(report(PlaybackMoment.Progress, 3_030_000L, seeked = true))

        assertEquals(
            listOf("record pos=3040000 seek=false new=true video=null", "record pos=3030000 seek=true new=false video=null"),
            library.calls,
        )
    }

    @Test
    fun playingAgainAfterFinishingIsANewSession() = runTest {
        val (real, library) = adapter(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val send = real.data.playback
        send.report(report(PlaybackMoment.Started, 0L))
        send.report(report(PlaybackMoment.Finished, film))
        send.report(report(PlaybackMoment.Started, 0L))
        send.report(report(PlaybackMoment.Paused, 60_000L))

        assertEquals(listOf("finish pos=$film video=null", "record pos=60000 seek=false new=true video=null"), library.calls)
    }

    @Test
    fun pauseResumeAndStopReachTheLibraryInTheOrderTheyHappened() = runTest {
        val (real, library) = adapter(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val send = real.data.playback
        send.report(report(PlaybackMoment.Started, 0L))
        send.report(report(PlaybackMoment.Paused, 20_000L))
        send.report(report(PlaybackMoment.Resumed, 20_000L))
        send.report(report(PlaybackMoment.Paused, 35_000L))
        send.report(report(PlaybackMoment.Stopped, 35_000L))

        assertEquals(
            listOf(
                "record pos=20000 seek=false new=true video=null",
                "record pos=35000 seek=false new=false video=null",
                "finish pos=35000 video=null",
            ),
            library.calls,
        )
    }

    @Test
    fun anEpisodeIsReportedUnderItsOwnVideoId() = runTest {
        val (real, library) = adapter(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val send = real.data.playback
        send.report(report(PlaybackMoment.Started, 0L, season = 2, episode = 4))
        send.report(report(PlaybackMoment.Stopped, 90_000L, season = 2, episode = 4))

        assertEquals(1, library.calls.size)
        assertTrue(library.calls.single(), library.calls.single().endsWith("video=tt0000002:2:4"))
    }

    @Test
    fun signingOutForgetsWhatWasLookedUpForTheAccount() = runTest {
        val (real, library) = adapter(backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val send = real.data.playback
        send.report(report(PlaybackMoment.Started, 0L))
        real.forgetAccount()
        // The session belonged to the account that left: its later reports go nowhere.
        send.report(report(PlaybackMoment.Stopped, 50_000L))

        assertTrue(library.calls.toString(), library.calls.isEmpty())
    }
}
