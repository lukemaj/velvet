package com.velvet.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class M2DomainLogicTest {

    @Test
    fun librarySyncMerger_twoDeviceCompletionBeatsStaleProgress() {
        val deviceA = StremioLibraryItem(
            id = "tt1000001",
            name = "Fixture Movie",
            type = "movie",
            removed = false,
            temp = false,
            mtimeEpochMs = 1_000L,
            state = LibraryItemState(timeOffsetMs = 1_800_000L, durationMs = 7_200_000L, timesWatched = 0),
        )
        val deviceBCompleted = deviceA.copy(
            mtimeEpochMs = 2_000L,
            state = LibraryItemState(timeOffsetMs = 0L, durationMs = 7_200_000L, timesWatched = 1, flaggedWatched = 1),
        )

        val result = LibrarySyncMerger.merge(
            localItems = mapOf(deviceA.id to deviceA),
            remoteItems = mapOf(deviceBCompleted.id to deviceBCompleted),
        )

        val winner = result.merged.getValue("tt1000001")
        assertEquals(1, winner.state.timesWatched)
        assertEquals(0L, winner.state.timeOffsetMs)
        assertFalse(winner.isInContinueWatching)
        assertEquals(listOf(deviceBCompleted), result.updatedLocally)
        assertTrue(result.toPushRemote.isEmpty())
    }

    @Test
    fun librarySyncMerger_rewindToEarlierPositionWinsByNewerMtime() {
        val olderFarther = StremioLibraryItem(
            id = "tt1000002",
            name = "Fixture Rewind",
            type = "movie",
            removed = false,
            temp = false,
            mtimeEpochMs = 5_000L,
            state = LibraryItemState(timeOffsetMs = 3_600_000L, durationMs = 7_200_000L),
        )
        val newerRewound = olderFarther.copy(
            mtimeEpochMs = 6_000L,
            state = LibraryItemState(timeOffsetMs = 600_000L, durationMs = 7_200_000L),
        )

        val result = LibrarySyncMerger.merge(
            localItems = mapOf(newerRewound.id to newerRewound),
            remoteItems = mapOf(olderFarther.id to olderFarther),
        )

        val winner = result.merged.getValue("tt1000002")
        assertEquals(600_000L, winner.state.timeOffsetMs)
        assertEquals(listOf(newerRewound), result.toPushRemote)
    }

    @Test
    fun librarySyncMerger_tombstonePreventsResurrectionIncludingOnEqualMtime() {
        val active = StremioLibraryItem(
            id = "tt1000003",
            name = "Fixture Deleted",
            type = "movie",
            removed = false,
            temp = false,
            mtimeEpochMs = 10_000L,
        )
        val deletedNewer = active.copy(removed = true, mtimeEpochMs = 11_000L)
        val deletedEqual = active.copy(removed = true, mtimeEpochMs = 10_000L)

        val newerWinner = LibrarySyncMerger.resolveConflict(local = active, remote = deletedNewer)
        assertTrue(newerWinner.removed)

        val staleRemoteActive = LibrarySyncMerger.resolveConflict(local = deletedNewer, remote = active)
        assertTrue(staleRemoteActive.removed)

        val tieWinner = LibrarySyncMerger.resolveConflict(local = deletedEqual, remote = active)
        assertTrue(tieWinner.removed)

        // Explicit re-add with strictly newer mtime revives the item.
        val reAdded = active.copy(removed = false, mtimeEpochMs = 12_000L)
        val revivedWinner = LibrarySyncMerger.resolveConflict(local = deletedNewer, remote = reAdded)
        assertFalse(revivedWinner.removed)
    }

    @Test
    fun traktScrobblePolicy_blocksLinkedStremioByDefaultAndDeduplicatesReplay() {
        val stopRequest = TraktScrobbleRequest(
            action = TraktScrobbleAction.STOP,
            mediaType = TraktMediaType.MOVIE,
            ids = TraktMediaIds(imdb = "tt1000004"),
            progressPercent = 92.0,
            sessionId = "session-1",
            occurredAtEpochMs = 100_000L,
        )

        val linkedBlocked = TraktScrobblePolicy.evaluate(
            traktConnected = true,
            stremioTraktLinked = true,
            overrideDirectScrobbleWhenStremioLinked = false,
            request = stopRequest,
            completedSessionKeys = emptySet(),
        )
        assertTrue(linkedBlocked is ScrobbleDecision.Skip)

        val linkedOverride = TraktScrobblePolicy.evaluate(
            traktConnected = true,
            stremioTraktLinked = true,
            overrideDirectScrobbleWhenStremioLinked = true,
            request = stopRequest,
            completedSessionKeys = emptySet(),
        )
        assertEquals(ScrobbleDecision.SendDirectToTrakt, linkedOverride)

        val unlinkedFirst = TraktScrobblePolicy.evaluate(
            traktConnected = true,
            stremioTraktLinked = false,
            overrideDirectScrobbleWhenStremioLinked = false,
            request = stopRequest,
            completedSessionKeys = emptySet(),
        )
        assertEquals(ScrobbleDecision.SendDirectToTrakt, unlinkedFirst)

        val replayDuplicate = TraktScrobblePolicy.evaluate(
            traktConnected = true,
            stremioTraktLinked = false,
            overrideDirectScrobbleWhenStremioLinked = false,
            request = stopRequest,
            completedSessionKeys = setOf(stopRequest.idempotencyKey),
        )
        assertTrue(replayDuplicate is ScrobbleDecision.Skip)
    }

    @Test
    fun watchlistSyncEngine_preservesStremioWatchedHistoryOnExternalTraktRemoval() {
        val unwatchedMirror = StremioLibraryItem(
            id = "tt2000001",
            name = "Unwatched Mirror",
            type = "movie",
            removed = false,
            temp = false,
            mtimeEpochMs = 1_000L,
            state = LibraryItemState(timesWatched = 0, timeOffsetMs = 0L),
        )
        val watchedMirror = StremioLibraryItem(
            id = "tt2000002",
            name = "Watched Auto-Removed",
            type = "movie",
            removed = false,
            temp = false,
            mtimeEpochMs = 1_500L,
            state = LibraryItemState(timesWatched = 1, timeOffsetMs = 0L),
        )

        val reconciliation = WatchlistSyncEngine.reconcileExternalTraktWatchlist(
            traktWatchlist = emptyList(),
            localLibrary = mapOf(
                unwatchedMirror.id to unwatchedMirror,
                watchedMirror.id to watchedMirror,
            ),
            velvetAddedMirrorIds = setOf(unwatchedMirror.id, watchedMirror.id),
            nowEpochMs = 5_000L,
        )

        assertEquals(1, reconciliation.stremioMirrorRemovals.size)
        assertEquals("tt2000001", reconciliation.stremioMirrorRemovals.single().id)
        assertTrue(reconciliation.stremioMirrorRemovals.single().removed)
        assertTrue(reconciliation.remainingVelvetMirrorIds.isEmpty())
    }

    @Test
    fun subtitleParser_parsesSrtAndWebVttCuesBeforeAndAfterSeekAndFailsGracefullyOnUnsupported() {
        val srt = "\uFEFF1\r\n00:00:01,500 --> 00:00:04,000\r\n<i>First cue</i>\r\n\r\n2\r\n00:02:00,000 --> 00:02:05,500\r\nAfter seek cue\r\n"
        val srtResult = SubtitleParser.parseExternal(srt, SubtitleFormat.SRT)
        assertTrue(srtResult is SubtitleParseResult.Supported)
        val srtTrack = (srtResult as SubtitleParseResult.Supported).track
        assertEquals(listOf("First cue"), srtTrack.cuesAt(2_000L).map { it.text })
        assertEquals(listOf("After seek cue"), srtTrack.cuesAt(122_000L).map { it.text })
        assertEquals(listOf("First cue"), srtTrack.cuesAt(2_500L).map { it.text })

        val vtt = """
            WEBVTT

            NOTE comment block ignored

            00:01.000 --> 00:03.500 align:center
            VTT opening cue

            00:05:10.000 --> 00:05:14.000
            VTT post-seek cue
        """.trimIndent()
        val vttResult = SubtitleParser.parseExternal(vtt, SubtitleFormat.WEBVTT)
        assertTrue(vttResult is SubtitleParseResult.Supported)
        val vttTrack = (vttResult as SubtitleParseResult.Supported).track
        assertEquals(listOf("VTT opening cue"), vttTrack.cuesAt(1_500L).map { it.text })
        assertEquals(listOf("VTT post-seek cue"), vttTrack.cuesAt(311_000L).map { it.text })

        val unsupported = SubtitleParser.parseExternal("BINARY\u0000PAYLOAD", SubtitleFormat.UNSUPPORTED)
        assertTrue(unsupported is SubtitleParseResult.UnsupportedGraceful)
    }

    @Test
    fun subtitleTrackPolicy_autoEnablesForcedTrackWhenAudioMatchesPreferredAndIgnoresUnsupported() {
        val tracks = listOf(
            SubtitleTrackDescriptor(id = "bad", language = "eng", mimeType = "application/x-vobsub", isForced = true),
            SubtitleTrackDescriptor(id = "forced_en", language = "eng", mimeType = "application/x-quicktime-tx3g", isForced = true),
            SubtitleTrackDescriptor(id = "full_en", language = "eng", mimeType = "text/x-ssa", isForced = false),
            SubtitleTrackDescriptor(id = "pgs_pl", language = "pol", mimeType = "application/pgs", isForced = false),
        )

        val forcedResult = SubtitleTrackPolicy.selectTrack(
            availableTracks = tracks,
            subtitlesEnabledByUser = false,
            preferredSubtitleLanguage = "en",
            activeAudioLanguage = "en-US",
            preferredAudioLanguage = "eng",
        )
        assertTrue(forcedResult is SubtitleSelectionResult.Selected)
        assertEquals("forced_en", (forcedResult as SubtitleSelectionResult.Selected).track.id)

        val mismatchedAudioResult = SubtitleTrackPolicy.selectTrack(
            availableTracks = tracks,
            subtitlesEnabledByUser = false,
            preferredSubtitleLanguage = "en",
            activeAudioLanguage = "ja",
            preferredAudioLanguage = "en",
        )
        assertTrue(mismatchedAudioResult is SubtitleSelectionResult.Disabled)

        val onlyUnsupported = SubtitleTrackPolicy.selectTrack(
            availableTracks = listOf(tracks.first()),
            subtitlesEnabledByUser = true,
            preferredSubtitleLanguage = "en",
            activeAudioLanguage = "en",
            preferredAudioLanguage = "en",
        )
        assertTrue(onlyUnsupported is SubtitleSelectionResult.Disabled)
    }

    @Test
    fun sensitiveModelsRedactSecretsInToString() {
        val creds = TraktClientCredentials("secret-client-id-999", "secret-client-secret-888")
        assertFalse(creds.toString().contains("secret-client"))

        val token = TraktToken("access-xyz", "refresh-abc", 3600L, 1_700_000_000L)
        assertFalse(token.toString().contains("access-xyz"))
        assertFalse(token.toString().contains("refresh-abc"))

        val hints = StreamBehaviorHints(
            notWebReady = true,
            bingeGroup = "group-1",
            proxyHeadersRequest = mapOf("Authorization" to "Bearer top-secret-token"),
        )
        assertFalse(hints.toString().contains("top-secret-token"))

        val addon = AddonDescriptor(
            transportUrl = "https://private.addon.example/token-12345/manifest.json",
            manifest = AddonManifest(id = "a1", version = "1.0.0", name = "A1"),
        )
        assertFalse(addon.toString().contains("token-12345"))
    }
}
