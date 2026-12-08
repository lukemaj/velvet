package com.velvet.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

        assertTrue(LibrarySyncMerger.resolveConflict(local = active, remote = deletedNewer).removed)
        assertTrue(LibrarySyncMerger.resolveConflict(local = deletedNewer, remote = active).removed)
        assertTrue(LibrarySyncMerger.resolveConflict(local = deletedEqual, remote = active).removed)

        val reAdded = active.copy(removed = false, mtimeEpochMs = 12_000L)
        assertFalse(LibrarySyncMerger.resolveConflict(local = deletedNewer, remote = reAdded).removed)
    }

    @Test
    fun libraryProgressCalculator_accumulatesElapsedDeltaOnlyAndCountsCompletionOnce() {
        val duration = 100_000L
        var state = LibraryItemState()

        // 5 ticks: 10s, 20s, 30s, 40s, 50s -> total elapsed must be 50s (NOT 150s!).
        for (pos in listOf(10_000L, 20_000L, 30_000L, 40_000L, 50_000L)) {
            state = LibraryProgressCalculator.applyProgress(
                prevState = state,
                positionMs = pos,
                durationMs = duration,
                videoId = "tt100:1:1",
                nowEpochMs = pos,
            )
        }
        assertEquals(50_000L, state.timeWatchedMs)
        assertEquals(50_000L, state.overallTimeWatchedMs)
        assertEquals(50_000L, state.timeOffsetMs)

        // Rewind to 20s -> offset updates to 20s, elapsed delta = 0.
        state = LibraryProgressCalculator.applyProgress(
            prevState = state,
            positionMs = 20_000L,
            durationMs = duration,
            videoId = "tt100:1:1",
            nowEpochMs = 60_000L,
        )
        assertEquals(20_000L, state.timeOffsetMs)
        assertEquals(50_000L, state.timeWatchedMs)

        // Two callbacks past 85% (86s, 92s) -> completion counted ONCE (flaggedWatched == 1).
        val ordered = listOf("tt100:1:1", "tt100:1:2")
        state = LibraryProgressCalculator.applyProgress(
            prevState = state,
            positionMs = 86_000L,
            durationMs = duration,
            videoId = "tt100:1:1",
            nowEpochMs = 70_000L,
            orderedVideoIds = ordered,
        )
        assertEquals(1, state.timesWatched)
        assertEquals(1, state.flaggedWatched)
        assertEquals(0L, state.timeOffsetMs)
        assertNotNull(state.watchedBitfield)
        assertTrue(StremioWatchedBitfield.constructAndResize(state.watchedBitfield, ordered).getVideo("tt100:1:1"))

        state = LibraryProgressCalculator.applyProgress(
            prevState = state,
            positionMs = 92_000L,
            durationMs = duration,
            videoId = "tt100:1:1",
            nowEpochMs = 75_000L,
            orderedVideoIds = ordered,
        )
        assertEquals(1, state.timesWatched)
    }

    @Test
    fun stremioWatchedBitfield_roundTripsAndResizesOnPrependedEpisode() {
        val originalEpisodes = listOf("tt500:1:1", "tt500:1:2", "tt500:1:3")
        val bf = StremioWatchedBitfield.constructEmpty(originalEpisodes)
        bf.setVideo("tt500:1:1", true)
        bf.setVideo("tt500:1:3", true)
        val wire = bf.serialize()!!
        assertTrue(wire.startsWith("tt500:1:3:3:"))

        val decoded = StremioWatchedBitfield.constructAndResize(wire, originalEpisodes)
        assertTrue(decoded.getVideo("tt500:1:1"))
        assertFalse(decoded.getVideo("tt500:1:2"))
        assertTrue(decoded.getVideo("tt500:1:3"))

        // Prepending a special episode shifts indices; anchor-based resize preserves watched bits.
        val expandedEpisodes = listOf("tt500:0:1", "tt500:1:1", "tt500:1:2", "tt500:1:3", "tt500:1:4")
        val shifted = StremioWatchedBitfield.constructAndResize(wire, expandedEpisodes)
        assertFalse(shifted.getVideo("tt500:0:1"))
        assertTrue(shifted.getVideo("tt500:1:1"))
        assertFalse(shifted.getVideo("tt500:1:2"))
        assertTrue(shifted.getVideo("tt500:1:3"))
        assertFalse(shifted.getVideo("tt500:1:4"))
    }

    @Test
    fun traktScrobblePolicy_alwaysAllowsDirectScrobbleWhenConnectedAndDeduplicatesReplay() {
        val stopRequest = TraktScrobbleRequest(
            action = TraktScrobbleAction.STOP,
            mediaType = TraktMediaType.MOVIE,
            ids = TraktMediaIds(imdb = "tt1000004"),
            progressPercent = 92.0,
            sessionId = "session-1",
            occurredAtEpochMs = 100_000L,
        )

        val firstPlay = TraktScrobblePolicy.evaluate(
            traktConnected = true,
            request = stopRequest,
            completedSessionKeys = emptySet(),
        )
        assertEquals(ScrobbleDecision.SendDirectToTrakt, firstPlay)

        val replayDuplicate = TraktScrobblePolicy.evaluate(
            traktConnected = true,
            request = stopRequest,
            completedSessionKeys = setOf(stopRequest.idempotencyKey),
        )
        assertTrue(replayDuplicate is ScrobbleDecision.Skip)

        val unmapped = TraktScrobblePolicy.evaluate(
            traktConnected = true,
            request = stopRequest.copy(ids = TraktMediaIds()),
            completedSessionKeys = emptySet(),
        )
        assertTrue(unmapped is ScrobbleDecision.Skip)
    }

    @Test
    fun traktMediaIds_mapsSupportedPrefixesAndFlagsUnmapped() {
        assertEquals("tt1234567", TraktMediaIds.fromContentId("tt1234567:1:2").imdb)
        assertEquals(550L, TraktMediaIds.fromContentId("tmdb:550").tmdb)
        assertEquals(901L, TraktMediaIds.fromContentId("trakt:901").trakt)
        assertEquals(777L, TraktMediaIds.fromContentId("tvdb:777").tvdb)
        assertFalse(TraktMediaIds.fromContentId("kitsu:12345").hasAnyTraktMappableId())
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
