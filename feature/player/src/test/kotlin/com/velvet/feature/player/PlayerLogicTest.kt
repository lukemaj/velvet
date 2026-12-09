package com.velvet.feature.player

import com.velvet.feature.api.SkipSegment
import com.velvet.feature.api.SourceOption
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.StreamSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class PlayerLogicTest {
    private val intro = listOf(SkipSegment(50_000L, 181_000L, "Skip Intro"))

    @Test
    fun hiddenHudPollsEveryThreeSecondsAwayFromSegments() {
        assertEquals(3_000L, hiddenPollDelayMs(0L, intro))
        assertEquals(3_000L, hiddenPollDelayMs(100_000L, intro))
        assertEquals(3_000L, hiddenPollDelayMs(600_000L, intro))
        assertEquals(3_000L, hiddenPollDelayMs(10_000L, emptyList()))
    }

    @Test
    fun hiddenHudPollsEveryHalfSecondNearASegmentEdge() {
        assertEquals(500L, hiddenPollDelayMs(45_000L, intro))
        assertEquals(500L, hiddenPollDelayMs(52_000L, intro))
        assertEquals(500L, hiddenPollDelayMs(178_000L, intro))
        assertEquals(500L, hiddenPollDelayMs(186_000L, intro))
        assertEquals(3_000L, hiddenPollDelayMs(44_999L, intro))
    }

    @Test
    fun aSegmentIsActiveFromItsStartUntilItsEnd() {
        assertNull(activeSegment(49_999L, intro))
        assertEquals("Skip Intro", activeSegment(50_000L, intro)?.label)
        assertEquals("Skip Intro", activeSegment(180_999L, intro)?.label)
        assertNull(activeSegment(181_000L, intro))
    }

    @Test
    fun clockShowsHoursOnlyWhenThereAreAny() {
        assertEquals("2:14", clock(134_000L))
        assertEquals("49:46", clock(2_986_000L))
        assertEquals("1:02:05", clock(3_725_000L))
        assertEquals("0:00", clock(-5L))
    }

    private val film = 8_760_000L

    @Test
    fun aFreshTvResumesWhereTheAccountLeftOff() {
        assertEquals(5_310_000L, startPosition(local = null, requested = SavedPosition(5_310_000L, 1_000L), durationMs = film))
    }

    @Test
    fun theNewerRecordWinsWhicheverSideItIsOn() {
        val local = SavedPosition(600_000L, updatedAtMs = 2_000L)
        // Watched further on another device since: the account is newer.
        assertEquals(5_310_000L, startPosition(local, SavedPosition(5_310_000L, updatedAtMs = 3_000L), film))
        // This TV played last: its own record stands.
        assertEquals(600_000L, startPosition(local, SavedPosition(5_310_000L, updatedAtMs = 1_000L), film))
        // A rewind on another device is also newer, and is respected.
        assertEquals(120_000L, startPosition(local, SavedPosition(120_000L, updatedAtMs = 3_000L), film))
    }

    @Test
    fun aPositionAtTheVeryStartOrEndIsNotAResumePoint() {
        assertEquals(0L, startPosition(null, SavedPosition(2_000L, 1L), film))
        assertEquals(0L, startPosition(null, SavedPosition(film - 2_000L, 1L), film))
        assertEquals(0L, startPosition(null, null, film))
        // Duration not known yet: the position is still used.
        assertEquals(60_000L, startPosition(null, SavedPosition(60_000L, 1L), 0L))
    }

    @Test
    fun aResumeRecordBelongsToOneAccountOneSourceAndOneServer() {
        val a = StreamSource.RemoteTorrent(infoHash = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", fileIdx = 0)
        val b = StreamSource.RemoteTorrent(infoHash = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", fileIdx = 0)
        val server1 = RemoteServerConfig.requireValid("http://server-one.invalid:11470")
        val server2 = RemoteServerConfig.requireValid("http://server-two.invalid:11470")
        val key = resumeKey("movie:x", a, server1)
        assertEquals(key, resumeKey("movie:x", a, server1))
        assertNotEquals(key, resumeKey("movie:x", b, server1))
        assertNotEquals(key, resumeKey("movie:x", a, server2))
        assertNotEquals(key, resumeKey("movie:y", a, server1))
        // The key itself gives away neither the torrent nor the server.
        assertFalse("aaaaaaaa" in key)
        assertFalse("server-one" in key)
    }

    @Test
    fun aStoredSourceKeepsNoAddressHeadersOrTrackers() {
        val direct = withoutCredentials(
            StreamSource.DirectHttp(url = "https://media.invalid/file?token=secret", requestHeaders = mapOf("Authorization" to "Bearer secret")),
        ) as StreamSource.DirectHttp
        assertFalse("secret" in direct.url)
        assertTrue(direct.requestHeaders.isEmpty())
        val torrent = withoutCredentials(
            StreamSource.RemoteTorrent(infoHash = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", fileIdx = 2, sources = listOf("tracker:https://t.invalid/announce?passkey=secret")),
        ) as StreamSource.RemoteTorrent
        assertTrue(torrent.sources.isEmpty())
        assertEquals(2, torrent.fileIdx)
    }

    @Test
    fun pauseWhileLoadingSendsNothingAndIsAppliedOnceReady() {
        // Loading, viewer pressed Pause: nothing goes to the player yet.
        assertFalse(needsToggle(ready = false, wantPlaying = false, actuallyPlaying = true))
        // Ready: now the pause is sent, once.
        assertTrue(needsToggle(ready = true, wantPlaying = false, actuallyPlaying = true))
        assertFalse(needsToggle(ready = true, wantPlaying = false, actuallyPlaying = false))
        // Paused and Play pressed.
        assertTrue(needsToggle(ready = true, wantPlaying = true, actuallyPlaying = false))
    }

    @Test
    fun pcmBadgeNamesTheLayoutAndTheCodec() {
        val trueHd = SourceOption("s", "4K", "Dolby Vision", "TrueHD 7.1 Atmos", "61.2 GB", "Relay", decodesToPcm = true)
        assertEquals("PCM 7.1" to "TrueHD decoded on TV", pcmBadge(trueHd))
    }

    @Test
    fun aSourceThatNeverStartedHandsOnTheSavedPositionNotItsOwn() {
        val opened = SavedPosition(1_800_000L, updatedAtMs = 500L)
        // The default source failed: its engine sits wherever it was told to start, and
        // has no claim to be newer than what the account saved.
        assertEquals(opened, carriedPosition(enginePositionMs = 0L, engineHasPlayed = false, opened = opened, nowMs = 9_000L))
        assertEquals(opened, carriedPosition(enginePositionMs = null, engineHasPlayed = false, opened = opened, nowMs = 9_000L))
        // One that played knows where the viewer is, as of now.
        assertEquals(SavedPosition(1_900_000L, 9_000L), carriedPosition(1_900_000L, engineHasPlayed = true, opened = opened, nowMs = 9_000L))
        // And the next source then resumes there, even with an older record of its own.
        assertEquals(1_800_000L, startPosition(local = null, requested = carriedPosition(0L, false, opened, 9_000L), durationMs = 7_200_000L))
    }


    @Test
    fun aPictureIsTheFirstRenderedFrameNotAPlayerThatIsMerelyReady() {
        // Ready, at the place it starts: buffers are full and nothing has been drawn.
        assertFalse(pictureShown(already = false, status = "READY", ready = true, positionMs = 300_000L, startMs = 300_000L))
        assertFalse(pictureShown(already = false, status = "BUFFERING", ready = false, positionMs = 0L, startMs = 300_000L))
        // The controller's first-frame status.
        assertTrue(pictureShown(already = false, status = FIRST_FRAME_STATUS, ready = true, positionMs = 300_000L, startMs = 300_000L))
        // That status was replaced before it could be read, and playback has plainly moved on.
        assertTrue(pictureShown(already = false, status = "READY", ready = true, positionMs = 301_000L, startMs = 300_000L))
        assertFalse("not ready, so a position past the start proves nothing", pictureShown(already = false, status = "BUFFERING", ready = false, positionMs = 305_000L, startMs = 300_000L))
        // Once shown, shown.
        assertTrue(pictureShown(already = true, status = "BUFFERING", ready = false, positionMs = 0L, startMs = 0L))
    }
}
