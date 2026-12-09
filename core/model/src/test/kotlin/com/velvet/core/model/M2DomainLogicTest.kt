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
    fun libraryProgressCalculator_matchesStremioCoreThresholdsUnloadSeekAndVideoSwitch() {
        val duration = 100_000L
        var state = LibraryItemState()
        var lastPos: Long? = null
        val ordered = listOf("tt100:1:1", "tt100:1:2")

        // Play from 0s -> 20s -> 40s -> 60s -> 75s (crosses 0.7 threshold: 75s > 70s).
        for (pos in listOf(0L, 20_000L, 40_000L, 60_000L, 75_000L)) {
            val res = LibraryProgressCalculator.applyProgress(
                prevState = state,
                previousPlaybackPositionMs = lastPos,
                positionMs = pos,
                durationMs = duration,
                videoId = "tt100:1:1",
                nowEpochMs = pos,
                orderedVideoIds = ordered,
            )
            state = res.state
            lastPos = res.lastPlaybackPositionMs
        }
        assertEquals(75_000L, state.timeWatchedMs)
        assertEquals(75_000L, state.timeOffsetMs) // NOT reset to 0 mid-playback!
        assertEquals(1, state.timesWatched)
        assertEquals(1, state.flaggedWatched)
        assertNotNull(state.watchedBitfield)
        assertTrue(StremioWatchedBitfield.constructAndResize(state.watchedBitfield, ordered).getVideo("tt100:1:1"))

        // Reviewer probe: unloading at 75% after automatic 70% completion KEEPS resume offset 75_000L!
        val unloadAt75 = LibraryProgressCalculator.applyPlaybackEnded(state, 75_000L, duration, 76_000L)
        assertEquals(75_000L, unloadAt75.timeOffsetMs)

        // Reviewer probe: tick at 86s then 87s -> adds only 11s + 1s (87s total, NOT 173s!), timesWatched stays 1.
        val r86 = LibraryProgressCalculator.applyProgress(state, lastPos, 86_000L, duration, "tt100:1:1", 86_000L, ordered)
        val r87 = LibraryProgressCalculator.applyProgress(r86.state, r86.lastPlaybackPositionMs, 87_000L, duration, "tt100:1:1", 87_000L, ordered)
        assertEquals(87_000L, r87.state.timeWatchedMs)
        assertEquals(87_000L, r87.state.timeOffsetMs)
        assertEquals(1, r87.state.timesWatched)

        // Unloading at 87% (still <= 0.9) keeps 87_000L; unloading past 90% (> 0.9) OR when explicitly marked watched clears to 0.
        val unloadAt87 = LibraryProgressCalculator.applyPlaybackEnded(r87.state, 87_000L, duration, 88_000L)
        assertEquals(87_000L, unloadAt87.timeOffsetMs)

        val unloadExplicitMark = LibraryProgressCalculator.applyPlaybackEnded(
            prevState = r87.state,
            positionMs = 87_000L,
            durationMs = duration,
            nowEpochMs = 89_000L,
            explicitlyMarkedWatchedInPlay = true,
        )
        assertEquals(0L, unloadExplicitMark.timeOffsetMs)

        val ended = LibraryProgressCalculator.applyPlaybackEnded(r87.state, 92_000L, duration, 92_000L)
        assertEquals(0L, ended.timeOffsetMs)

        // Reviewer probe: switching to next episode resuming at 40:00 (2_400_000ms) adds 0ms elapsed time!
        val ep2Resume = LibraryProgressCalculator.applyProgress(
            prevState = ended,
            previousPlaybackPositionMs = null,
            positionMs = 2_400_000L,
            durationMs = 3_600_000L,
            videoId = "tt100:1:2",
            nowEpochMs = 100_000L,
            orderedVideoIds = ordered,
        )
        assertEquals(0L, ep2Resume.state.timeWatchedMs)
        assertEquals(2_400_000L, ep2Resume.state.timeOffsetMs)
        assertEquals(0, ep2Resume.state.flaggedWatched)

        // Seek adds 0ms elapsed time.
        val afterSeek = LibraryProgressCalculator.applyProgress(
            prevState = ep2Resume.state,
            previousPlaybackPositionMs = ep2Resume.lastPlaybackPositionMs,
            positionMs = 3_000_000L,
            durationMs = 3_600_000L,
            videoId = "tt100:1:2",
            nowEpochMs = 105_000L,
            orderedVideoIds = ordered,
            isSeek = true,
        )
        assertEquals(0L, afterSeek.state.timeWatchedMs)
        assertEquals(3_000_000L, afterSeek.state.timeOffsetMs)

        // Rewatch in a new play session resets flaggedWatched so completion counts again once.
        val rewatchStart = LibraryProgressCalculator.applyProgress(
            prevState = ended,
            previousPlaybackPositionMs = null,
            positionMs = 0L,
            durationMs = duration,
            videoId = "tt100:1:1",
            nowEpochMs = 200_000L,
            orderedVideoIds = ordered,
            isNewPlaySession = true,
        )
        assertEquals(0, rewatchStart.state.flaggedWatched)
        val rewatchDone = LibraryProgressCalculator.applyProgress(
            prevState = rewatchStart.state,
            previousPlaybackPositionMs = rewatchStart.lastPlaybackPositionMs,
            positionMs = 75_000L,
            durationMs = duration,
            videoId = "tt100:1:1",
            nowEpochMs = 275_000L,
            orderedVideoIds = ordered,
        )
        assertEquals(2, rewatchDone.state.timesWatched)
    }

    @Test
    fun stremioWatchedBitfield_roundTripsAppendsAndRefusesAnyPreAnchorShift() {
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

        // Appending new episodes after the anchor keeps offset == 0 and preserves watched bits.
        val appendedEpisodes = listOf("tt500:1:1", "tt500:1:2", "tt500:1:3", "tt500:1:4")
        val appended = StremioWatchedBitfield.tryConstructAndResize(wire, appendedEpisodes)
        assertNotNull(appended)
        assertTrue(appended!!.getVideo("tt500:1:1"))
        assertFalse(appended.getVideo("tt500:1:2"))
        assertTrue(appended.getVideo("tt500:1:3"))
        assertFalse(appended.getVideo("tt500:1:4"))

        // Round 9 Fix #3: Prepending or inserting before the anchor produces offset != 0 and MUST refuse!
        val prependedEpisodes = listOf("tt500:0:1", "tt500:1:1", "tt500:1:2", "tt500:1:3", "tt500:1:4")
        assertEquals(null, StremioWatchedBitfield.tryConstructAndResize(wire, prependedEpisodes))

        // GPT probe: [1, 2, 4, 5] -> [1, 2, 3, 4, 5] inserts before anchor (offset < 0) -> null!
        val gptWire = StremioWatchedBitfield.constructEmpty(listOf("e1", "e2", "e4", "e5")).apply {
            setVideo("e1", true)
            setVideo("e5", true)
        }.serialize()!!
        assertEquals(null, StremioWatchedBitfield.tryConstructAndResize(gptWire, listOf("e1", "e2", "e3", "e4", "e5")))

        // Claude probe: [1, 3, 4] -> [1, 2, 3, 4] inserts before anchor (offset < 0) -> null!
        val claudeWire = StremioWatchedBitfield.constructEmpty(listOf("e1", "e3", "e4")).apply {
            setVideo("e1", true)
            setVideo("e4", true)
        }.serialize()!!
        assertEquals(null, StremioWatchedBitfield.tryConstructAndResize(claudeWire, listOf("e1", "e2", "e3", "e4")))

        // Playback completion path leaves remote bitfield unchanged when offset != 0, while saving progress!
        val completionWithShift = LibraryProgressCalculator.applyProgress(
            prevState = LibraryItemState(videoId = "e2", watchedBitfield = claudeWire, durationMs = 100_000L),
            previousPlaybackPositionMs = 0L,
            positionMs = 80_000L,
            durationMs = 100_000L,
            videoId = "e2",
            nowEpochMs = 80_000L,
            orderedVideoIds = listOf("e1", "e2", "e3", "e4"),
        )
        assertEquals(1, completionWithShift.state.timesWatched)
        assertEquals(1, completionWithShift.state.flaggedWatched)
        assertEquals("Playback completion must leave shifted remote bitfield unchanged", claudeWire, completionWithShift.state.watchedBitfield)

        // Fix #6: Partial episode order missing anchor OR dropping an already-set bit returns null!
        val ep1OnlyWire = StremioWatchedBitfield.constructEmpty(originalEpisodes).apply {
            setVideo("tt500:1:1", true)
        }.serialize()!!
        assertEquals(null, StremioWatchedBitfield.tryConstructAndResize(ep1OnlyWire, listOf("tt500:1:2", "tt500:1:3")))
        // Even if anchor (tt500:1:3) IS present, omitting tt500:1:1 when its bit is set must also return null!
        assertEquals(null, StremioWatchedBitfield.tryConstructAndResize(wire, listOf("tt500:1:2", "tt500:1:3")))
        assertNotNull(StremioWatchedBitfield.tryConstructAndResize(ep1OnlyWire, originalEpisodes))

        // Round 8 Fix #3: Shrinking pre-anchor prefix (offset > 0) shifts episode identities and must return null.
        val fourEps = listOf("tt500:1:1", "tt500:1:2", "tt500:1:3", "tt500:1:4")
        val ep2And4Wire = StremioWatchedBitfield.constructEmpty(fourEps).apply {
            setVideo("tt500:1:2", true)
            setVideo("tt500:1:4", true)
        }.serialize()!!
        assertEquals(null, StremioWatchedBitfield.tryConstructAndResize(ep2And4Wire, listOf("tt500:1:1", "tt500:1:3", "tt500:1:4")))
        assertNotNull(StremioWatchedBitfield.tryConstructAndResize(ep2And4Wire, fourEps))
    }

    @Test
    fun libraryProgressCalculator_applyPlaybackEndedSwitchesEpisodeAndResetsPriorOffset() {
        val remoteEp1 = LibraryItemState(
            videoId = "tt999:1:1",
            timeOffsetMs = 60_000L,
            timeWatchedMs = 60_000L,
            overallTimeWatchedMs = 60_000L,
            durationMs = 3_600_000L,
            flaggedWatched = 1,
            timesWatched = 1,
        )
        val finishedEp2 = LibraryProgressCalculator.applyPlaybackEnded(
            prevState = remoteEp1,
            positionMs = 20_000L,
            durationMs = 3_600_000L,
            nowEpochMs = 500_000L,
            videoId = "tt999:1:2",
            additionalElapsedMs = 20_000L,
        )
        assertEquals("tt999:1:2", finishedEp2.videoId)
        assertEquals(20_000L, finishedEp2.timeOffsetMs)
        assertEquals(20_000L, finishedEp2.timeWatchedMs)
        assertEquals(80_000L, finishedEp2.overallTimeWatchedMs)
        assertEquals(0, finishedEp2.flaggedWatched)
    }

    @Test
    fun libraryProgressCalculator_keepsHigherRemoteTimeWatchedAndOverallTimeWatched() {
        val higherRemote = LibraryItemState(
            videoId = "tt_max_1",
            timeOffsetMs = 120_000L,
            timeWatchedMs = 120_000L,
            overallTimeWatchedMs = 200_000L,
            durationMs = 300_000L,
            flaggedWatched = 0,
            timesWatched = 0,
        )

        val progress = LibraryProgressCalculator.applyProgress(
            prevState = higherRemote,
            previousPlaybackPositionMs = 50_000L,
            positionMs = 80_000L,
            durationMs = 300_000L,
            videoId = "tt_max_1",
            nowEpochMs = 500_000L,
            sessionTimeWatchedTargetMs = 80_000L,
            sessionOverallTimeWatchedTargetMs = 150_000L,
        )
        assertEquals("Higher remote timeWatched must be kept over lower session target", 120_000L, progress.state.timeWatchedMs)
        assertEquals("Higher remote overallTimeWatched must be kept over lower session target", 200_000L, progress.state.overallTimeWatchedMs)

        val ended = LibraryProgressCalculator.applyPlaybackEnded(
            prevState = higherRemote,
            positionMs = 80_000L,
            durationMs = 300_000L,
            nowEpochMs = 510_000L,
            videoId = "tt_max_1",
            sessionTimeWatchedTargetMs = 80_000L,
            sessionOverallTimeWatchedTargetMs = 150_000L,
        )
        assertEquals("Higher remote timeWatched must be kept on playback end", 120_000L, ended.timeWatchedMs)
        assertEquals("Higher remote overallTimeWatched must be kept on playback end", 200_000L, ended.overallTimeWatchedMs)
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

    @Test
    fun round14_applyMarkEpisodeWatchedFirstMarkSetsFlaggedWatchedAndPendingSeekAllowsLowerOffset() {
        val episodes = listOf("tt_r14_m:1:1", "tt_r14_m:1:2")
        val firstMarked = LibraryProgressCalculator.applyMarkEpisodeWatched(
            prevState = LibraryItemState(),
            videoId = "tt_r14_m:1:1",
            orderedVideoIds = episodes,
            watched = true,
            nowEpochMs = 1_000L,
        )
        assertEquals("tt_r14_m:1:1", firstMarked.videoId)
        assertEquals(1, firstMarked.flaggedWatched)
        assertEquals(0L, firstMarked.timeOffsetMs)
        assertEquals(1, firstMarked.timesWatched)
        assertTrue(StremioWatchedBitfield.constructAndResize(firstMarked.watchedBitfield, episodes).getVideo("tt_r14_m:1:1"))

        val playingEp1 = LibraryItemState(
            videoId = "tt_r14_m:1:1",
            flaggedWatched = 0,
            timeOffsetMs = 30_000L,
            durationMs = 100_000L,
        )
        val markedOtherEp = LibraryProgressCalculator.applyMarkEpisodeWatched(
            prevState = playingEp1,
            videoId = "tt_r14_m:1:2",
            orderedVideoIds = episodes,
            watched = true,
            nowEpochMs = 2_000L,
        )
        assertEquals("tt_r14_m:1:1", markedOtherEp.videoId)
        assertEquals(0, markedOtherEp.flaggedWatched)
        assertEquals(30_000L, markedOtherEp.timeOffsetMs)
        assertTrue(StremioWatchedBitfield.constructAndResize(markedOtherEp.watchedBitfield, episodes).getVideo("tt_r14_m:1:2"))

        val priorRemote = LibraryItemState(
            videoId = "tt_r14_seek",
            timeOffsetMs = 60_000L,
            durationMs = 200_000L,
        )
        val withoutPendingSeek = LibraryProgressCalculator.applyPlaybackEnded(
            prevState = priorRemote,
            positionMs = 40_000L,
            durationMs = 200_000L,
            nowEpochMs = 3_000L,
            videoId = "tt_r14_seek",
            hasPendingSeek = false,
        )
        assertEquals(60_000L, withoutPendingSeek.timeOffsetMs)

        val withPendingSeek = LibraryProgressCalculator.applyPlaybackEnded(
            prevState = priorRemote,
            positionMs = 40_000L,
            durationMs = 200_000L,
            nowEpochMs = 3_000L,
            videoId = "tt_r14_seek",
            hasPendingSeek = true,
        )
        assertEquals(40_000L, withPendingSeek.timeOffsetMs)
    }

    @Test
    fun round15_watchlistCanonicalKeyIsTypeAndOneIdAndTraktRowsMapToExactlyOneKey() {
        // A movie and a show sharing TMDB number 550 are different keys.
        assertFalse(WatchlistKey.of("movie", "tmdb:550") == WatchlistKey.of("series", "tmdb:550"))
        assertEquals(WatchlistKey.of("series", "tt1"), WatchlistKey.of("show", "tt1"))

        val movieRow = WatchlistItem(
            id = "placeholder",
            type = "movie",
            title = "Movie",
            ids = TraktMediaIds(imdb = "tt0137523", tmdb = 550L, trakt = 100L, slug = "synthetic-movie"),
        )
        val showRow = WatchlistItem(
            id = "placeholder",
            type = "series",
            title = "Show",
            ids = TraktMediaIds(tmdb = 550L, trakt = 200L, slug = "synthetic-show"),
        )
        val slugOnly = WatchlistItem(id = "x", type = "movie", title = "Slug", ids = TraktMediaIds(slug = "only-slug"))
        val mapped = WatchlistSyncEngine.canonicalizeTraktWatchlist(
            traktRows = listOf(movieRow, showRow, slugOnly),
            knownLocal = emptyList(),
        )
        assertEquals(
            listOf(WatchlistKey.of("movie", "tt0137523"), WatchlistKey.of("series", "tmdb:550")),
            mapped.map { it.key },
        )
        // Trakt ids are kept as send data on the canonical row.
        assertEquals(100L, mapped.first().ids.trakt)

        // A Velvet-known entry bookmarked under tmdb:550 keeps that id when exactly one same-type
        // local entry was sent with ids naming the Trakt row; the show is unaffected.
        val localTmdbMovie = WatchlistItem(id = "tmdb:550", type = "movie", title = "Movie", ids = TraktMediaIds(tmdb = 550L))
        val learned = WatchlistSyncEngine.canonicalizeTraktWatchlist(
            traktRows = listOf(movieRow, showRow),
            knownLocal = listOf(localTmdbMovie),
        )
        assertEquals(
            listOf(WatchlistKey.of("movie", "tmdb:550"), WatchlistKey.of("series", "tmdb:550")),
            learned.map { it.key },
        )
        // Two local entries naming the same row: the one the user bookmarked in Velvet wins, then
        // the newest, then the smallest id; never a key the user did not use.
        val localImdbMovie = WatchlistItem(
            id = "tt0137523", type = "movie", title = "Movie",
            ids = TraktMediaIds(imdb = "tt0137523", tmdb = 550L), listedAtEpochMs = 5_000L,
        )
        val bookmarkedTmdb = WatchlistSyncEngine.canonicalizeTraktWatchlist(
            traktRows = listOf(movieRow),
            knownLocal = listOf(localImdbMovie, localTmdbMovie),
            velvetBookmarkedKeys = setOf(WatchlistKey.of("movie", "tmdb:550")),
        )
        assertEquals(listOf(WatchlistKey.of("movie", "tmdb:550")), bookmarkedTmdb.map { it.key })
        val newest = WatchlistSyncEngine.canonicalizeTraktWatchlist(
            traktRows = listOf(movieRow),
            knownLocal = listOf(localTmdbMovie, localImdbMovie),
        )
        assertEquals(listOf(WatchlistKey.of("movie", "tt0137523")), newest.map { it.key })
        val swapped = WatchlistSyncEngine.canonicalizeTraktWatchlist(
            traktRows = listOf(movieRow),
            knownLocal = listOf(localImdbMovie, localTmdbMovie),
        )
        assertEquals("Order of local rows must not change the choice", newest.map { it.key }, swapped.map { it.key })

        // Equal on both: the smallest id wins, whatever the input order.
        val sameTimeImdb = localImdbMovie.copy(listedAtEpochMs = 0L)
        for (locals in listOf(listOf(localTmdbMovie, sameTimeImdb), listOf(sameTimeImdb, localTmdbMovie))) {
            assertEquals(
                listOf(WatchlistKey.of("movie", "tmdb:550")),
                WatchlistSyncEngine.canonicalizeTraktWatchlist(traktRows = listOf(movieRow), knownLocal = locals).map { it.key },
            )
        }
    }
}
