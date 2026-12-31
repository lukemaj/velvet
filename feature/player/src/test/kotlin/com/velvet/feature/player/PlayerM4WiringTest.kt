package com.velvet.feature.player

import androidx.media3.common.MimeTypes
import com.velvet.core.model.StreamSource
import com.velvet.core.model.skip.ContainerChapter
import com.velvet.core.model.skip.SkipQuery
import com.velvet.core.model.skip.SkipSegmentMerger
import com.velvet.core.model.skip.SkipSegmentType
import com.velvet.core.model.subtitles.SubtitleOffsetKey
import com.velvet.core.model.tracks.AudioOutput
import com.velvet.core.model.tracks.AudioTrackCandidate
import com.velvet.core.model.tracks.AudioMemory
import com.velvet.core.model.tracks.LiveAudioTrack
import com.velvet.core.model.tracks.LiveTextTrack
import com.velvet.core.model.tracks.PlayerTracks
import com.velvet.core.model.tracks.SubtitleMemory
import com.velvet.core.model.tracks.TextTrackCandidate
import com.velvet.core.model.tracks.TitleTrackMemory
import com.velvet.core.model.tracks.TrackPreferences
import com.velvet.core.model.tracks.TrackRef
import com.velvet.core.model.tracks.TrackSelectionEngine
import com.velvet.feature.api.Episode
import com.velvet.feature.api.HomeRepository
import com.velvet.feature.api.HomeRow
import com.velvet.feature.api.InMemorySubtitleOffsetRepository
import com.velvet.feature.api.InMemoryTrackMemoryRepository
import com.velvet.feature.api.InMemoryTrackPreferencesRepository
import com.velvet.feature.api.OriginalLanguage
import com.velvet.feature.api.PlaybackItem
import com.velvet.feature.api.PlaybackMoment
import com.velvet.feature.api.PlaybackReport
import com.velvet.feature.api.PlaybackReporter
import com.velvet.feature.api.SearchRepository
import com.velvet.feature.api.SearchResults
import com.velvet.feature.api.Section
import com.velvet.feature.api.SkipSegment
import com.velvet.feature.api.SkipSegmentLoader
import com.velvet.feature.api.SourceOption
import com.velvet.feature.api.Title
import com.velvet.feature.api.TitleDetails
import com.velvet.feature.api.TitleKind
import com.velvet.feature.api.TitleRatings
import com.velvet.feature.api.TitleRepository
import com.velvet.feature.api.TitleWatch
import com.velvet.feature.api.TrackMemoryRepository
import com.velvet.feature.api.VelvetData
import com.velvet.feature.api.WatchStateRepository
import com.velvet.feature.api.WriteOutcome
import com.velvet.ui.KeyTarget
import com.velvet.ui.RemoteKey
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlayerM4WiringTest {

    private class FakeEngine(
        override var durationMs: Long = 3_600_000L,
        override var measuredDurationMs: Long = 0L,
        initialTracks: PlayerTracks = PlayerTracks(),
        var posMs: Long = 0L,
        override val endsOnStop: Boolean = false,
        private val deferSubtitleTrackUpdate: Boolean = false,
    ) : PlayerEngine {
        override var playing: Boolean = true
        override var ended: Boolean = false
        override val startMeasuredMs: Long = 0L
        override val startRecordAtMs: Long = 0L
        override val decodingToPcm: Boolean? = null
        override var buffering: Boolean = false
        override var hasPlayed: Boolean = true
        override val error: String? = null
        override val video: VideoOutput? = null
        override var tracks: PlayerTracks = initialTracks
        override var chapters: List<ContainerChapter> = emptyList()

        val selectedAudio = mutableListOf<TrackRef>()
        val selectedSubtitles = mutableListOf<TrackRef?>()
        val appliedOffsets = mutableListOf<Long>()
        val seeks = mutableListOf<Long>()

        override suspend fun awaitStart(): Long = posMs
        override fun bufferedMs(): Long? = null
        override fun positionMs(): Long = posMs
        override fun togglePlay() { playing = !playing }
        override fun seekTo(positionMs: Long) {
            posMs = positionMs
            seeks += positionMs
        }
        override fun setSubtitlesEnabled(enabled: Boolean) = Unit
        override fun selectAudioTrack(ref: TrackRef) {
            selectedAudio += ref
            tracks = tracks.copy(audio = tracks.audio.map { it.copy(selected = it.ref == ref) })
        }
        override fun selectSubtitleTrack(ref: TrackRef?) {
            selectedSubtitles += ref
            if (!deferSubtitleTrackUpdate) {
                tracks = tracks.copy(text = tracks.text.map { it.copy(selected = it.ref == ref) })
            }
        }
        override fun setSubtitleOffsetMs(offsetMs: Long) {
            appliedOffsets += offsetMs
        }
        override fun onStop() = Unit
        override fun release() = Unit
    }

    private val streamA = StreamSource.DirectHttp("https://media.invalid/cut-a.mkv")
    private val streamB = StreamSource.DirectHttp("https://media.invalid/cut-b.mkv")

    private val sampleAudio = listOf(
        LiveAudioTrack(
            TrackRef(0, 0),
            AudioTrackCandidate(
                ref = TrackRef(0, 0), language = "en", label = "DDP 5.1 Atmos",
                output = AudioOutput.PASSTHROUGH, isAtmos = true, channelCount = 6, codec = MimeTypes.AUDIO_E_AC3,
            ),
            selected = true,
        ),
        LiveAudioTrack(
            TrackRef(1, 0),
            AudioTrackCandidate(
                ref = TrackRef(1, 0), language = "pl", label = "TrueHD 7.1",
                output = AudioOutput.DECODED, isAtmos = false, channelCount = 8, codec = MimeTypes.AUDIO_TRUEHD,
            ),
            selected = false,
        ),
    )

    private val srtTrack = LiveTextTrack(
        ref = TrackRef(2, 0),
        candidate = TextTrackCandidate(ref = TrackRef(2, 0), language = "en", label = "English", external = false),
        selected = true,
        offsetAdjustable = true,
        offsetTrackKey = SubtitleOffsetKey.embeddedTrack("sub-en"),
        mimeType = MimeTypes.APPLICATION_SUBRIP,
    )

    private val addonSrtTrack = LiveTextTrack(
        ref = TrackRef(3, 0),
        candidate = TextTrackCandidate(ref = TrackRef(3, 0), language = "pl", label = "Polish SDH", flaggedHearingImpaired = true, external = true),
        selected = false,
        offsetAdjustable = true,
        offsetTrackKey = SubtitleOffsetKey.addonTrack("addon-pl-1"),
        mimeType = MimeTypes.APPLICATION_SUBRIP,
    )

    private val pgsTrack = LiveTextTrack(
        ref = TrackRef(4, 0),
        candidate = TextTrackCandidate(ref = TrackRef(4, 0), language = "en", label = "English PGS", external = false),
        selected = false,
        offsetAdjustable = false,
        offsetTrackKey = SubtitleOffsetKey.embeddedTrack("sub-pgs"),
        mimeType = MimeTypes.APPLICATION_PGS,
    )

    private val sampleTracks = PlayerTracks(audio = sampleAudio, text = listOf(srtTrack, addonSrtTrack, pgsTrack))

    private fun sampleItem(
        imdbId: String? = "tt0000001",
        skipSegments: List<SkipSegment> = emptyList(),
    ) = PlaybackItem(
        title = Title("series:tt0000001", "Fixture Show", TitleKind.Series),
        episode = Episode(1, 2, "Episode 2"),
        durationMs = 3_600_000L,
        startPositionMs = 0L,
        sources = listOf(
            SourceOption("s0", "4K", "Dolby Vision", "E-AC-3 Atmos", 10_000_000_000L, "AddonA", stream = streamA),
            SourceOption("s1", "1080p", "SDR", "AC-3 5.1", 4_000_000_000L, "AddonB", stream = streamB),
        ),
        audioTracks = emptyList(),
        subtitleTracks = emptyList(),
        skipSegments = skipSegments,
        videoId = "tt0000001:1:2",
        imdbId = imdbId,
    )

    private fun TestScope.makePlayer(
        item: PlaybackItem = sampleItem(),
        engineFactory: (Int, StreamSource?) -> PlayerEngine,
        trackPrefs: InMemoryTrackPreferencesRepository = InMemoryTrackPreferencesRepository(),
        trackMemory: com.velvet.feature.api.TrackMemoryRepository = InMemoryTrackMemoryRepository(),
        offsets: com.velvet.feature.api.SubtitleOffsetRepository = InMemorySubtitleOffsetRepository(),
        skipLoader: SkipSegmentLoader = SkipSegmentLoader { emptyList() },
        onReport: (PlaybackReport) -> Unit = {},
    ): PlayerState {
        var count = 0
        val data = VelvetData(
            home = object : HomeRepository {
                override val featured: Flow<List<Title>> = emptyFlow()
                override fun rows(section: Section): Flow<List<HomeRow>> = emptyFlow()
            },
            watchState = object : WatchStateRepository {
                override val watchlist: StateFlow<Set<String>> = MutableStateFlow(emptySet())
                override val watched: StateFlow<Set<String>> = MutableStateFlow(emptySet())
                override suspend fun setOnWatchlist(titleId: String, on: Boolean) = WriteOutcome.Saved
                override suspend fun setWatched(titleId: String, watched: Boolean) = WriteOutcome.Saved
            },
            titles = object : TitleRepository {
                override suspend fun details(titleId: String): TitleDetails? = null
                override suspend fun episodes(titleId: String, season: Int): List<Episode> = emptyList()
                override suspend fun sources(titleId: String, season: Int?, episode: Int?): List<SourceOption> = item.sources
                override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem = item
                override fun watch(titleId: String): Flow<TitleWatch> = flowOf(TitleWatch())
            },
            search = object : SearchRepository {
                override suspend fun trending() = SearchResults("", emptyList(), emptyList())
                override fun search(query: String) = kotlinx.coroutines.flow.flowOf(SearchResults(query, emptyList(), emptyList()))
            },
            playback = PlaybackReporter(onReport),
            trackPreferences = trackPrefs,
            trackMemory = trackMemory,
            subtitleOffsets = offsets,
            skipSegments = skipLoader,
        )
        val nav = object : PlayerNavigator {
            override fun close(screen: KeyTarget) = Unit
            override fun message(text: String) = Unit
            override fun playNext(titleId: String, season: Int, episode: Int, sourceIndex: Int) = Unit
            override fun notAvailable(what: String) = Unit
        }
        return PlayerState(
            titleId = item.title.id,
            season = item.episode?.season,
            episode = item.episode?.number,
            initialSourceIndex = 0,
            data = data,
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, stream, _, _, _, _ -> engineFactory(count++, stream) },
        )
    }

    @Test
    fun audioAndSubtitleMenusListLiveTracksAndRememberManualPicks() = runTest {
        val engine = FakeEngine(measuredDurationMs = 3_600_000L, initialTracks = sampleTracks)
        val memory = InMemoryTrackMemoryRepository()
        val state = makePlayer(engineFactory = { _, _ -> engine }, trackMemory = memory)
        runCurrent()

        // Move from TIMELINE up to OPTIONS (Audio = 0) and open Audio menu.
        state.onRemoteKey(RemoteKey.Up)
        state.onRemoteKey(RemoteKey.Enter)
        val audioMenu = state.menu.menu
        assertNotNull(audioMenu)
        assertEquals("Audio", audioMenu!!.title)
        assertEquals(2, audioMenu.items.size)
        assertEquals("English", audioMenu.items[0].label)
        assertEquals("E-AC-3 Atmos · 5.1", audioMenu.items[0].detail)
        assertEquals("Polish", audioMenu.items[1].label)
        assertEquals("PCM 7.1", audioMenu.items[1].tag)
        assertEquals(0, audioMenu.selected)

        // Pick Polish audio -> engine updated and remembered for the series.
        state.onRemoteKey(RemoteKey.Down)
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertEquals(listOf(TrackRef(1, 0)), engine.selectedAudio)
        assertEquals("pl", memory.get("series:tt0000001")?.audio?.language)

        // Move right to Subtitles (index 1) and open Subtitles menu.
        state.onRemoteKey(RemoteKey.Right)
        state.onRemoteKey(RemoteKey.Enter)
        val subMenu = state.menu.menu!!
        assertEquals("Subtitles", subMenu.title)
        assertEquals(listOf("Timing", "Off", "English", "Polish", "English"), subMenu.items.map { it.label })
        assertTrue("Timing enabled for adjustable SRT track", subMenu.items[0].enabled)
        assertEquals("SDH · SRT · Addon", subMenu.items[3].detail)
        assertEquals(2, subMenu.selected)

        // Pick Polish addon subtitle -> engine updated and remembered.
        state.onRemoteKey(RemoteKey.Down)
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertEquals(listOf(TrackRef(3, 0)), engine.selectedSubtitles)
        val rememberedSub = memory.get("series:tt0000001")?.subtitle as SubtitleMemory.Track
        assertEquals("pl", rememberedSub.language)
        assertTrue(rememberedSub.external)
        assertTrue(rememberedSub.hearingImpaired)

        // Turn subtitles Off -> remembered as SubtitleMemory.Off.
        state.onRemoteKey(RemoteKey.Enter) // reopen Subtitles menu (focus on index 3)
        state.onRemoteKey(RemoteKey.Up)    // index 2 (English)
        state.onRemoteKey(RemoteKey.Up)    // index 1 (Off)
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertEquals(null, engine.selectedSubtitles.last())
        assertEquals(SubtitleMemory.Off, memory.get("series:tt0000001")?.subtitle)
    }

    @Test
    fun holdingLeftOrRightOnTheTimelineSeeksFurtherTheLongerItIsHeld() = runTest {
        val engine = FakeEngine(measuredDurationMs = 3 * 3_600_000L, posMs = 3_600_000L)
        val state = makePlayer(engineFactory = { _, _ -> engine })
        runCurrent()
        if (!state.hudVisible) state.onRemoteKey(RemoteKey.Right, repeatCount = 0, heldForMs = 0L)
        assertEquals(TIMELINE, state.focus.zoneId)
        fun step(key: RemoteKey, repeatCount: Int, heldForMs: Long): Long {
            val before = engine.posMs
            state.onRemoteKey(key, repeatCount, heldForMs)
            return engine.posMs - before
        }

        assertEquals("a single press seeks 10 s", 10_000L, step(RemoteKey.Right, 0, 0L))
        assertEquals("early repeats keep 10 s", 10_000L, step(RemoteKey.Right, 3, 500L))
        val late = step(RemoteKey.Right, 40, 6_000L)
        assertTrue("a long hold moves further per repeat (moved $late ms)", late >= 60_000L)
        assertEquals("a fresh press starts at 10 s again", 10_000L, step(RemoteKey.Right, 0, 0L))
        assertEquals("Left mirrors Right", -late, step(RemoteKey.Left, 40, 6_000L))
    }

    @Test
    fun timingIsDisabledForReplaceModeTracksAndOff() = runTest {
        val replaceSelected = sampleTracks.copy(
            text = listOf(srtTrack.copy(selected = false), addonSrtTrack, pgsTrack.copy(selected = true)),
        )
        val engine = FakeEngine(measuredDurationMs = 3_600_000L, initialTracks = replaceSelected)
        val state = makePlayer(engineFactory = { _, _ -> engine })
        runCurrent()

        // Open Subtitles menu (OPTIONS index 1).
        state.onRemoteKey(RemoteKey.Up)
        state.onRemoteKey(RemoteKey.Right)
        state.onRemoteKey(RemoteKey.Enter)
        val menu = state.menu.menu!!
        assertFalse("Timing disabled for PGS replace-mode track (D-e)", menu.items[0].enabled)
        assertEquals("Not adjustable for PGS image subtitles", menu.items[0].detail)

        // Pressing Enter on disabled Timing item keeps menu open and does not open timing panel.
        repeat(4) { state.onRemoteKey(RemoteKey.Up) }
        assertEquals(0, state.focus.index)
        state.onRemoteKey(RemoteKey.Enter)
        assertTrue(state.menu.isOpen)
        assertFalse(state.timingOpen)
    }

    @Test
    fun timingStepperAdjustsAcceleratesResetsAndPersistsPerTrackAndStream() = runTest {
        val offsets = InMemorySubtitleOffsetRepository()
        val keyEn = SubtitleOffsetKey.of("series:tt0000001", "tt0000001:1:2", streamA, srtTrack.offsetTrackKey)
        val keyPl = SubtitleOffsetKey.of("series:tt0000001", "tt0000001:1:2", streamA, addonSrtTrack.offsetTrackKey)
        offsets.set(keyEn, 400L)
        offsets.set(keyPl, -200L)

        val engine = FakeEngine(measuredDurationMs = 3_600_000L, initialTracks = sampleTracks)
        val state = makePlayer(engineFactory = { _, _ -> engine }, offsets = offsets)
        runCurrent()

        // Stored offset for initial active track is loaded automatically on startup.
        assertEquals(400L, state.subtitleOffsetMs)
        assertEquals(400L, engine.appliedOffsets.last())

        // Open Subtitles menu -> move to Timing -> open Timing panel.
        state.onRemoteKey(RemoteKey.Up)
        state.onRemoteKey(RemoteKey.Right)
        state.onRemoteKey(RemoteKey.Enter)
        state.onRemoteKey(RemoteKey.Up)
        state.onRemoteKey(RemoteKey.Up)
        state.onRemoteKey(RemoteKey.Enter)
        assertTrue(state.timingOpen)
        assertEquals(TIMING, state.focus.zoneId)
        assertEquals(0, state.focus.index)

        // Single press Right: +100 ms -> 500 ms.
        state.onRemoteKey(RemoteKey.Right, repeatCount = 0, heldForMs = 0L)
        runCurrent()
        assertEquals(500L, state.subtitleOffsetMs)
        assertEquals(500L, engine.appliedOffsets.last())
        assertEquals(500L, offsets.get(keyEn))

        // Held Right for 1.5 s (multiplier 4 -> +400 ms) -> 900 ms.
        state.onRemoteKey(RemoteKey.Right, repeatCount = 5, heldForMs = 1_500L)
        runCurrent()
        assertEquals(900L, state.subtitleOffsetMs)
        assertEquals(900L, offsets.get(keyEn))

        // Single press Left: -100 ms -> 800 ms.
        state.onRemoteKey(RemoteKey.Left, repeatCount = 0, heldForMs = 0L)
        runCurrent()
        assertEquals(800L, state.subtitleOffsetMs)

        // Down to Reset, Enter -> 0 ms.
        state.onRemoteKey(RemoteKey.Down)
        assertEquals(1, state.focus.index)
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertEquals(0L, state.subtitleOffsetMs)
        assertEquals(0L, offsets.get(keyEn))

        // Back closes timing and returns focus cleanly to Subtitles option.
        state.onRemoteKey(RemoteKey.Back)
        assertFalse(state.timingOpen)
        assertEquals(OPTIONS, state.focus.zoneId)
        assertEquals(1, state.focus.index)

        // Switching to Polish addon track loads its own stored -200 ms offset.
        state.onRemoteKey(RemoteKey.Enter) // open Subtitles menu (focused on index 2)
        state.onRemoteKey(RemoteKey.Down)  // index 3 (Polish addon)
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertEquals(-200L, state.subtitleOffsetMs)
        assertEquals(-200L, engine.appliedOffsets.last())
    }

    @Test
    fun skipSegmentsLoadOnlyOnceDurationIsKnownAndStandalonePromptRespectsFocus() = runTest {
        val queries = mutableListOf<SkipQuery>()
        val engine = FakeEngine(measuredDurationMs = 0L, initialTracks = sampleTracks, posMs = 10_000L)
        val state = makePlayer(
            engineFactory = { _, _ -> engine },
            skipLoader = { query ->
                queries += query
                listOf(SkipSegment(50_000L, 120_000L, "Skip intro"), SkipSegment(3_200_000L, 3_480_000L, "Skip credits"))
            },
        )
        runCurrent()

        // Duration is still unknown (0): skip loader must not be called.
        assertTrue("no skip lookup before duration is known", queries.isEmpty())
        assertTrue(state.skipSegments.isEmpty())

        // Duration becomes known -> skips load once.
        engine.measuredDurationMs = 3_600_000L
        state.syncPlaybackMetadata()
        runCurrent()
        assertEquals(1, queries.size)
        assertEquals("tt0000001", queries[0].imdbId)
        assertEquals(SkipQuery.Episode(1, 2), queries[0].episode)
        assertEquals(3_600_000L, queries[0].durationMs)
        assertEquals(2, state.skipSegments.size)

        // Let HUD auto-hide while playing outside any segment.
        advanceTimeBy(HUD_HIDE_MS + 100L)
        runCurrent()
        assertFalse(state.hudVisible)

        // Playback enters the intro segment while HUD is hidden -> standalone Skip prompt appears.
        engine.posMs = 55_000L
        state.hiddenPoll()
        assertTrue(state.skipPromptVisible)
        assertFalse(state.skipPromptFocused)
        assertFalse("HUD stays hidden while standalone Skip pill shows", state.hudVisible)
        assertEquals("Skip intro", state.segment?.label)

        // One press focuses it and cancels auto-hide.
        state.onRemoteKey(RemoteKey.Up)
        assertTrue(state.skipPromptFocused)
        advanceTimeBy(SKIP_HIDE_MS + 1_000L)
        runCurrent()
        assertTrue("focused Skip button never auto-hides", state.skipPromptVisible)

        // Pressing Enter skips to the segment's end.
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(120_000L, engine.seeks.last())
        assertFalse(state.skipPromptVisible)
        assertNull(state.segment)

        // Enter credits segment without touching the remote -> auto-hides after SKIP_HIDE_MS.
        engine.posMs = 3_210_000L
        state.hiddenPoll()
        assertTrue(state.skipPromptVisible)
        assertEquals("Skip credits", state.segment?.label)
        advanceTimeBy(SKIP_HIDE_MS + 100L)
        runCurrent()
        assertFalse("unfocused Skip button auto-hides", state.skipPromptVisible)
    }

    @Test
    fun kitsuPlaybackItemPassesKitsuEpisodeToSkipLoaderWithoutImdbOrMalId() = runTest {
        val queries = mutableListOf<SkipQuery>()
        val kitsuItem = sampleItem(imdbId = null).copy(
            title = Title("series:kitsu:12", "Fixture Anime", TitleKind.Series),
            episode = Episode(1, 5, "Episode 5"),
            videoId = "kitsu:12:5",
            imdbId = null,
            malId = null,
            kitsuId = 12L,
            kitsuEpisode = 5,
        )
        val engine = FakeEngine(measuredDurationMs = 1_440_000L, initialTracks = sampleTracks)
        val state = makePlayer(
            item = kitsuItem,
            engineFactory = { _, _ -> engine },
            skipLoader = { query ->
                queries += query
                listOf(SkipSegment(57_000L, 145_000L, "Skip intro"))
            },
        )
        runCurrent()

        assertEquals(1, queries.size)
        assertNull(queries[0].imdbId)
        assertNull(queries[0].anime)
        assertEquals(SkipQuery.KitsuEpisode(kitsuId = 12L, episode = 5), queries[0].kitsu)
        assertEquals(1_440_000L, queries[0].durationMs)
        assertEquals(listOf(SkipSegment(57_000L, 145_000L, "Skip intro")), state.skipSegments)
    }

    @Test
    fun containerChaptersLoadWithoutRemoteIdsStopBeforePostCreditsAndNeverSeekBackward() = runTest {
        val chapters = listOf(
            ContainerChapter.fromMs("Opening", 0L, 4_000L),
            ContainerChapter.fromMs("Episode", 4_000L, 12_000L),
            ContainerChapter.fromMs("End Credits", 12_000L, 16_000L),
            ContainerChapter.fromMs("Post-Credits Scene", 16_000L, 18_000L),
            ContainerChapter.fromMs("Credits", 18_000L, 20_000L),
        )
        val localItem = sampleItem(imdbId = null).copy(imdbId = null, malId = null, kitsuId = null, kitsuEpisode = null)
        val engine = FakeEngine(measuredDurationMs = 20_000L, initialTracks = sampleTracks, posMs = 1_000L).apply {
            this.chapters = chapters
        }
        val state = makePlayer(
            item = localItem,
            engineFactory = { _, _ -> engine },
            skipLoader = { query ->
                SkipSegmentMerger.merge(
                    SkipSegmentMerger.chapterEvidence(query.chapters, query.durationMs),
                    query.durationMs,
                ).mapNotNull { seg ->
                    val end = seg.endMs ?: query.durationMs
                    if (end <= seg.startMs) return@mapNotNull null
                    val label = when (seg.type) {
                        SkipSegmentType.INTRO -> "Skip intro"
                        SkipSegmentType.RECAP -> "Skip recap"
                        SkipSegmentType.CREDITS -> "Skip credits"
                        SkipSegmentType.PREVIEW -> "Skip preview"
                    }
                    SkipSegment(seg.startMs, end, label)
                }
            },
        )
        runCurrent()

        assertEquals(
            listOf(
                SkipSegment(0L, 4_000L, "Skip intro"),
                SkipSegment(12_000L, 16_000L, "Skip credits"),
                SkipSegment(18_000L, 20_000L, "Skip credits"),
            ),
            state.skipSegments,
        )

        // Hide HUD and verify Skip intro jumps to 4_000 (never into Episode content).
        advanceTimeBy(HUD_HIDE_MS + 100L)
        runCurrent()
        engine.posMs = 1_500L
        state.hiddenPoll()
        assertTrue(state.skipPromptVisible)
        assertEquals("Skip intro", state.segment?.label)
        state.onRemoteKey(RemoteKey.Up)
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(4_000L, engine.seeks.last())

        // Enter End Credits -> Skip credits stops at 16_000 (Post-Credits Scene start).
        engine.posMs = 13_000L
        state.hiddenPoll()
        assertTrue(state.skipPromptVisible)
        assertEquals("Skip credits", state.segment?.label)
        state.onRemoteKey(RemoteKey.Up)
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(16_000L, engine.seeks.last())

        // Inside Post-Credits Scene -> no Skip button shown.
        engine.posMs = 16_500L
        state.hiddenPoll()
        assertFalse(state.skipPromptVisible)
        assertNull(state.segment)

        // Focus Skip inside Credits, advance past end before pressing Enter -> never seeks backward.
        engine.posMs = 18_500L
        state.hiddenPoll()
        state.onRemoteKey(RemoteKey.Up)
        assertTrue(state.skipPromptFocused)
        engine.posMs = 20_000L
        val seeksBefore = engine.seeks.size
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals("stale chapter Skip button must never seek backward", seeksBefore, engine.seeks.size)
    }

    @Test
    fun lateArrivingChaptersTriggerSkipReload() = runTest {
        val queries = mutableListOf<SkipQuery>()
        val localItem = sampleItem(imdbId = null).copy(imdbId = null, malId = null, kitsuId = null, kitsuEpisode = null)
        val engine = FakeEngine(measuredDurationMs = 20_000L, initialTracks = sampleTracks, posMs = 500L)
        val state = makePlayer(
            item = localItem,
            engineFactory = { _, _ -> engine },
            skipLoader = { query ->
                queries += query
                if (query.chapters.isEmpty()) emptyList() else listOf(SkipSegment(0L, 4_000L, "Skip intro"))
            },
        )
        runCurrent()
        assertTrue("no remote ids and no chapters yet -> skip loader not called", queries.isEmpty())

        engine.chapters = listOf(ContainerChapter.fromMs("Opening", 0L, 4_000L), ContainerChapter.fromMs("Episode", 4_000L, 20_000L))
        state.syncPlaybackMetadata()
        runCurrent()
        assertEquals(1, queries.size)
        assertEquals(2, queries[0].chapters.size)
        assertEquals(listOf(SkipSegment(0L, 4_000L, "Skip intro")), state.skipSegments)
    }

    @Test
    fun formattersProduceShortReadableStrings() {
        assertEquals("English", languageDisplayName("eng"))
        assertEquals("Polish", languageDisplayName("pl"))
        assertEquals("Portuguese (Brazil)", languageDisplayName("pt-BR"))
        assertEquals("Unknown", languageDisplayName("und"))

        assertEquals("0.0 s", formatSubtitleOffset(0L))
        assertEquals("+0.1 s", formatSubtitleOffset(100L))
        assertEquals("−1.2 s", formatSubtitleOffset(-1_200L))
        assertEquals("+250 ms", formatSubtitleOffset(250L))

        val tx3g = pgsTrack.copy(mimeType = MimeTypes.APPLICATION_TX3G)
        assertEquals("Not adjustable for tx3g tracks", timingDisabledReason(tx3g))
        assertEquals("Turn on subtitles to adjust timing", timingDisabledReason(null))
    }

    @Test
    fun formattersNeverRepeatLanguageFormatOrChannelTokensInDetail() {
        val enPgs = pgsTrack.copy(candidate = pgsTrack.candidate.copy(language = "en", label = "English PGS"))
        val pgsItem = subtitleTrackMenuItem(enPgs)
        assertEquals("English", pgsItem.label)
        assertEquals("PGS", pgsItem.detail)

        val signsAss = srtTrack.copy(
            candidate = srtTrack.candidate.copy(language = "en", label = "Signs & Songs"),
            mimeType = MimeTypes.TEXT_SSA,
        )
        val signsItem = subtitleTrackMenuItem(signsAss)
        assertEquals("English", signsItem.label)
        assertEquals("Signs & Songs · ASS", signsItem.detail)

        val plAc3 = LiveAudioTrack(
            ref = TrackRef(1, 0),
            candidate = AudioTrackCandidate(
                ref = TrackRef(1, 0),
                language = "pl",
                label = "Polish 5.1",
                output = AudioOutput.PASSTHROUGH,
                channelCount = 6,
                codec = MimeTypes.AUDIO_AC3,
            ),
            selected = false,
        )
        val audioItem = audioTrackMenuItem(plAc3)
        assertEquals("Polish", audioItem.label)
        assertEquals("AC-3 · 5.1", audioItem.detail)
    }

    @Test
    fun offsetChangesSerializeWithTrackSwitchesMidSave() = runTest {
        val writeGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val backing = HashMap<SubtitleOffsetKey, Long>()
        val gatedOffsets = object : com.velvet.feature.api.SubtitleOffsetRepository {
            override suspend fun get(key: SubtitleOffsetKey): Long = backing[key] ?: 0L
            override suspend fun set(key: SubtitleOffsetKey, offsetMs: Long) {
                writeGate.await()
                backing[key] = offsetMs
            }
        }
        val engine = FakeEngine(measuredDurationMs = 3_600_000L, initialTracks = sampleTracks)
        val state = makePlayer(engineFactory = { _, _ -> engine }, offsets = gatedOffsets)
        runCurrent()

        // Open Subtitles menu -> Timing -> press Right (+100 ms) while storage write is suspended.
        state.onRemoteKey(RemoteKey.Up)
        state.onRemoteKey(RemoteKey.Right)
        state.onRemoteKey(RemoteKey.Enter)
        state.onRemoteKey(RemoteKey.Up)
        state.onRemoteKey(RemoteKey.Up)
        state.onRemoteKey(RemoteKey.Enter)
        state.onRemoteKey(RemoteKey.Right, repeatCount = 0, heldForMs = 0L)
        runCurrent()
        assertEquals(100L, state.subtitleOffsetMs)
        assertEquals(100L, engine.appliedOffsets.last())

        // Close timing, switch to Polish addon track, then switch back to English track while set() is still suspended.
        state.onRemoteKey(RemoteKey.Back)
        state.onRemoteKey(RemoteKey.Enter) // Subtitles menu (focused on index 2 = English)
        state.onRemoteKey(RemoteKey.Down)  // index 3 = Polish addon
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()

        state.onRemoteKey(RemoteKey.Enter) // Subtitles menu (focused on index 3 = Polish)
        state.onRemoteKey(RemoteKey.Up)    // index 2 = English
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()

        // Renderer must immediately show +100 ms, never reverting to stale 0 ms from storage.
        assertEquals(100L, state.subtitleOffsetMs)
        assertEquals(100L, engine.appliedOffsets.last())

        // Release suspended storage write: renderer and storage both agree on 100 ms.
        writeGate.complete(Unit)
        runCurrent()
        val keyEn = SubtitleOffsetKey.of("series:tt0000001", "tt0000001:1:2", streamA, srtTrack.offsetTrackKey)
        assertEquals(100L, backing[keyEn])
        assertEquals(100L, state.subtitleOffsetMs)
        assertEquals(100L, engine.appliedOffsets.last())
    }

    @Test
    fun leavingAppWithTimingOrMenuOpenRestoresFocusToVisibleControlOnReturn() = runTest {
        var created = 0
        val state = makePlayer(
            engineFactory = { _, _ ->
                created++
                FakeEngine(measuredDurationMs = 3_600_000L, initialTracks = sampleTracks, endsOnStop = true)
            },
        )
        runCurrent()
        assertEquals(1, created)

        // Open Timing panel, leave app (onStop), return (onStart).
        state.onRemoteKey(RemoteKey.Up)
        state.onRemoteKey(RemoteKey.Right)
        state.onRemoteKey(RemoteKey.Enter)
        state.onRemoteKey(RemoteKey.Up)
        state.onRemoteKey(RemoteKey.Up)
        state.onRemoteKey(RemoteKey.Enter)
        assertTrue(state.timingOpen)
        assertEquals(TIMING, state.focus.zoneId)

        state.onStop()
        state.onStart()
        runCurrent()

        assertEquals("engine rebuilt after endsOnStop", 2, created)
        assertFalse("timing panel closed after backgrounding", state.timingOpen)
        assertFalse("menu closed after backgrounding", state.menu.isOpen)
        assertNull("focus trap cleared", state.focus.trap)
        assertTrue("focus restored to a visible control", state.focus.zoneId in setOf(TIMELINE, OPTIONS, SKIP))

        // Repeat with Subtitles menu open during onStop/onStart.
        state.focus.focus(OPTIONS, 1)
        state.onRemoteKey(RemoteKey.Enter)
        assertTrue(state.menu.isOpen)

        state.onStop()
        state.onStart()
        runCurrent()

        assertFalse("menu closed after backgrounding", state.menu.isOpen)
        assertNull("focus trap cleared", state.focus.trap)
        assertTrue("focus restored to a visible control", state.focus.zoneId in setOf(TIMELINE, OPTIONS, SKIP))
    }

    @Test
    fun rewindingIntoSkippedSegmentShowsSkipButtonAgain() = runTest {
        val engine = FakeEngine(measuredDurationMs = 3_600_000L, initialTracks = sampleTracks, posMs = 10_000L)
        val state = makePlayer(
            engineFactory = { _, _ -> engine },
            skipLoader = { listOf(SkipSegment(50_000L, 120_000L, "Skip intro")) },
        )
        runCurrent()

        advanceTimeBy(HUD_HIDE_MS + 100L)
        runCurrent()
        assertFalse(state.hudVisible)

        // Enter intro, focus Skip, press Enter to skip past endMs.
        engine.posMs = 55_000L
        state.hiddenPoll()
        assertTrue(state.skipPromptVisible)
        state.onRemoteKey(RemoteKey.Up)
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(120_000L, engine.seeks.last())
        assertFalse(state.skipPromptVisible)
        assertNull(state.segment)

        // Rewind back into the skipped intro with HUD hidden -> Skip button shows again.
        engine.posMs = 60_000L
        state.hiddenPoll()
        assertTrue("rewinding into a skipped segment shows the Skip button again", state.skipPromptVisible)
        assertEquals("Skip intro", state.segment?.label)
    }

    @Test
    fun staleSkipButtonNeverSeeksBackwardWhenSegmentAlreadyEnded() = runTest {
        val engine = FakeEngine(measuredDurationMs = 3_600_000L, initialTracks = sampleTracks, posMs = 10_000L)
        val state = makePlayer(
            engineFactory = { _, _ -> engine },
            skipLoader = { listOf(SkipSegment(50_000L, 120_000L, "Skip intro")) },
        )
        runCurrent()

        advanceTimeBy(HUD_HIDE_MS + 100L)
        runCurrent()
        assertFalse(state.hudVisible)

        // Enter intro and focus the standalone Skip button.
        engine.posMs = 55_000L
        state.hiddenPoll()
        state.onRemoteKey(RemoteKey.Up)
        assertTrue(state.skipPromptVisible)
        assertTrue(state.skipPromptFocused)

        // Playback advances past the intro end before the next poll; pressing Enter must NOT seek backward.
        engine.posMs = 125_000L
        state.onRemoteKey(RemoteKey.Enter)
        assertTrue("stale Skip button must never seek backward", engine.seeks.isEmpty())
        assertFalse(state.skipPromptVisible)
        assertNull(state.segment)
    }

    @Test
    fun previewEngineManualAudioSwitchRerunsSubtitleRuleUnlessManualSubChosen() {
        val enAudio = sampleTracks.audio[0].copy(selected = false)
        val jaAudio = LiveAudioTrack(
            ref = TrackRef(1, 0),
            candidate = AudioTrackCandidate(
                ref = TrackRef(1, 0),
                language = "ja",
                output = AudioOutput.DECODED,
                channelCount = 2,
                codec = MimeTypes.AUDIO_AAC,
            ),
            selected = false,
        )
        val enSub = srtTrack.copy(selected = false)
        val preview = PreviewEngine(
            durationMs = 3_600_000L,
            startPositionMs = 0L,
            initialTracks = PlayerTracks(audio = listOf(enAudio, jaAudio), text = listOf(enSub)),
            trackPreferences = TrackPreferences(audioLanguages = listOf("en", "pl")),
            clock = { 0L },
        )
        // Spoken English starts with subtitles off.
        assertEquals(enAudio.ref, preview.tracks.audio.first { it.selected }.ref)
        assertNull(preview.tracks.selectedTextTrack)

        // Manual Japanese audio turns English subtitles on.
        preview.selectAudioTrack(jaAudio.ref)
        assertEquals(enSub.ref, preview.tracks.selectedTextTrack?.ref)

        // Manual subtitle Off sticks across subsequent manual audio switches.
        preview.selectSubtitleTrack(null)
        preview.selectAudioTrack(enAudio.ref)
        preview.selectAudioTrack(jaAudio.ref)
        assertNull(preview.tracks.selectedTextTrack)
    }

    @Test
    fun demoModePcmBadgeUsesSelectedTrackDecodingNotIndexZero() {
        val pcmSource = SourceOption(
            id = "s0", quality = "4K", dynamicRange = "Dolby Vision", audio = "TrueHD 7.1 Atmos",
            sizeBytes = 60_000_000_000L, addonName = "Demo", decodesToPcm = true,
        )
        val ddpPassthrough = LiveAudioTrack(
            ref = TrackRef(0, 0),
            candidate = AudioTrackCandidate(
                ref = TrackRef(0, 0), language = "en", output = AudioOutput.PASSTHROUGH,
                isAtmos = true, channelCount = 6, codec = MimeTypes.AUDIO_E_AC3_JOC,
            ),
            selected = false,
        )
        val trueHdDecoded = LiveAudioTrack(
            ref = TrackRef(1, 0),
            candidate = AudioTrackCandidate(
                ref = TrackRef(1, 0), language = "en", output = AudioOutput.DECODED,
                isAtmos = true, channelCount = 8, codec = MimeTypes.AUDIO_TRUEHD,
            ),
            selected = false,
        )
        val aacDecoded = LiveAudioTrack(
            ref = TrackRef(2, 0),
            candidate = AudioTrackCandidate(
                ref = TrackRef(2, 0), language = "en", output = AudioOutput.DECODED,
                channelCount = 2, codec = MimeTypes.AUDIO_AAC,
            ),
            selected = false,
        )

        // Index 0 is passthrough E-AC-3 Atmos -> badge stays hidden even though selectedAudioIndex == 0.
        assertFalse(
            showPcmBadge(
                pcmSource,
                engineDecodingToPcm = null,
                tracks = PlayerTracks(audio = listOf(ddpPassthrough.copy(selected = true), trueHdDecoded, aacDecoded)),
            ),
        )
        // Index 1 is decoded lossless TrueHD -> badge shows even though selectedAudioIndex == 1.
        assertTrue(
            showPcmBadge(
                pcmSource,
                engineDecodingToPcm = null,
                tracks = PlayerTracks(audio = listOf(ddpPassthrough, trueHdDecoded.copy(selected = true), aacDecoded)),
            ),
        )
        // AAC is always decoded -> no PCM warning badge.
        assertFalse(
            showPcmBadge(
                pcmSource,
                engineDecodingToPcm = null,
                tracks = PlayerTracks(audio = listOf(ddpPassthrough, trueHdDecoded, aacDecoded.copy(selected = true))),
            ),
        )
        // Real playback reads the actually selected audio track:
        // 1) Switching to AAC 2.0 hides the PCM badge even on a TrueHD-labelled source when the sink outputs PCM.
        assertFalse(
            "real playback must not show PCM warning badge when selected track is AAC",
            showPcmBadge(
                pcmSource,
                engineDecodingToPcm = true,
                tracks = PlayerTracks(audio = listOf(ddpPassthrough, trueHdDecoded, aacDecoded.copy(selected = true))),
            ),
        )
        // 2) Selected TrueHD track decoded to PCM shows the badge even when the source title omitted TrueHD.
        val unlabelledSource = pcmSource.copy(audio = "5.1", decodesToPcm = false)
        assertTrue(
            "real playback shows PCM badge when selected track is lossless TrueHD decoded to PCM",
            showPcmBadge(
                unlabelledSource,
                engineDecodingToPcm = true,
                tracks = PlayerTracks(audio = listOf(ddpPassthrough, trueHdDecoded.copy(selected = true))),
            ),
        )
        assertEquals(
            "PCM 7.1" to "TrueHD decoded on TV",
            pcmBadge(unlabelledSource, trueHdDecoded.copy(selected = true)),
        )
        // 3) Selected TrueHD track passed through (engineDecodingToPcm = false) hides the badge.
        assertFalse(
            showPcmBadge(
                pcmSource,
                engineDecodingToPcm = false,
                tracks = PlayerTracks(audio = listOf(trueHdDecoded.copy(selected = true))),
            ),
        )
    }

    @Test
    fun previewEngineManualAudioChangeToUnspokenLanguageTurnsSubtitlesOnWhenRememberedSubIsMissing() {
        val enAudio = LiveAudioTrack(
            ref = TrackRef(0, 0),
            candidate = AudioTrackCandidate(TrackRef(0, 0), language = "en", channelCount = 6),
            selected = false,
        )
        val jaAudio = LiveAudioTrack(
            ref = TrackRef(1, 0),
            candidate = AudioTrackCandidate(TrackRef(1, 0), language = "ja", channelCount = 6),
            selected = false,
        )
        val enSub = LiveTextTrack(
            ref = TrackRef(2, 0),
            candidate = TextTrackCandidate(TrackRef(2, 0), language = "en", label = "English"),
            selected = false,
            offsetAdjustable = true,
            offsetTrackKey = "embedded:en",
        )
        // Episode 1 remembered Polish subtitles, which Episode 2 does not carry.
        val unavailablePolishMemory = TitleTrackMemory(
            subtitle = SubtitleMemory.Track(language = "pl", forced = false, hearingImpaired = false, label = "Polish"),
        )
        val preview = PreviewEngine(
            durationMs = 3_600_000L,
            startPositionMs = 0L,
            initialTracks = PlayerTracks(audio = listOf(enAudio, jaAudio), text = listOf(enSub)),
            trackPreferences = TrackPreferences(audioLanguages = listOf("en"), subtitleLanguage = "en"),
            titleTrackMemory = unavailablePolishMemory,
            clock = { 0L },
        )
        // Starts on spoken English audio -> subtitles stay off.
        assertEquals(enAudio.ref, preview.tracks.selectedAudioTrack?.ref)
        assertNull(preview.tracks.selectedTextTrack)

        // Switching audio to unspoken Japanese must apply the subtitle rule (English subtitles on).
        preview.selectAudioTrack(jaAudio.ref)
        assertEquals(jaAudio.ref, preview.tracks.selectedAudioTrack?.ref)
        assertEquals(enSub.ref, preview.tracks.selectedTextTrack?.ref)
    }

    @Test
    fun pickSubtitleTrackSyncsOffsetDirectlyBeforeEngineTracksCatchUp() = runTest {
        val offsets = InMemorySubtitleOffsetRepository()
        val keyEn = SubtitleOffsetKey.of("series:tt0000001", "tt0000001:1:2", streamA, srtTrack.offsetTrackKey)
        val keyPl = SubtitleOffsetKey.of("series:tt0000001", "tt0000001:1:2", streamA, addonSrtTrack.offsetTrackKey)
        offsets.set(keyEn, 400L)
        offsets.set(keyPl, -300L)

        // Simulate ControllerEngine where selectSubtitleTrack updates tracks asynchronously.
        val engine = FakeEngine(
            measuredDurationMs = 3_600_000L,
            initialTracks = sampleTracks,
            deferSubtitleTrackUpdate = true,
        )
        val state = makePlayer(engineFactory = { _, _ -> engine }, offsets = offsets)
        runCurrent()
        assertEquals(400L, state.subtitleOffsetMs)

        // Pick Polish addon subtitle from Subtitles menu while engine.tracks still reports English.
        state.onRemoteKey(RemoteKey.Up)
        state.onRemoteKey(RemoteKey.Right)
        state.onRemoteKey(RemoteKey.Enter) // Subtitles menu (focused on index 2 = English)
        state.onRemoteKey(RemoteKey.Down)  // index 3 = Polish addon
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()

        assertEquals("engine.tracks is still stale (English)", srtTrack.ref, engine.tracks.selectedTextTrack?.ref)
        assertEquals("offset sync uses picked Polish track directly", -300L, state.subtitleOffsetMs)
        assertEquals(-300L, engine.appliedOffsets.last())

        // An intervening refresh() before engine.tracks catches up must not revert to stale English offset.
        state.refresh()
        runCurrent()
        assertEquals(-300L, state.subtitleOffsetMs)
        assertEquals(-300L, engine.appliedOffsets.last())

        // Once engine.tracks catches up to Polish, offset stays -300 ms.
        engine.tracks = engine.tracks.copy(text = engine.tracks.text.map { it.copy(selected = it.ref == addonSrtTrack.ref) })
        state.refresh()
        runCurrent()
        assertEquals(-300L, state.subtitleOffsetMs)
    }

    @Test
    fun playerUsesScopedTrackMemoryHandleSoAccountSwitchDropsManualPicks() = runTest {
        var activeSession = 1
        val persisted = InMemoryTrackMemoryRepository()
        val sessionAware = object : com.velvet.feature.api.TrackMemoryRepository {
            override suspend fun get(titleId: String) = persisted.get(titleId)
            override suspend fun rememberAudio(titleId: String, memory: AudioMemory) = persisted.rememberAudio(titleId, memory)
            override suspend fun rememberSubtitle(titleId: String, memory: SubtitleMemory) = persisted.rememberSubtitle(titleId, memory)
            override fun scoped(): com.velvet.feature.api.TrackMemoryRepository {
                val bound = activeSession
                return object : com.velvet.feature.api.TrackMemoryRepository {
                    override suspend fun get(titleId: String) = if (activeSession == bound) persisted.get(titleId) else null
                    override suspend fun rememberAudio(titleId: String, memory: AudioMemory) {
                        if (activeSession == bound) persisted.rememberAudio(titleId, memory)
                    }
                    override suspend fun rememberSubtitle(titleId: String, memory: SubtitleMemory) {
                        if (activeSession == bound) persisted.rememberSubtitle(titleId, memory)
                    }
                }
            }
        }
        val engine = FakeEngine(measuredDurationMs = 3_600_000L, initialTracks = sampleTracks)
        val state = makePlayer(engineFactory = { _, _ -> engine }, trackMemory = sessionAware)
        runCurrent()

        // Account switches while the player is still open.
        activeSession = 2

        // Manual audio pick and subtitle pick from the old player session must be dropped by the scoped handle.
        state.onRemoteKey(RemoteKey.Up)
        state.onRemoteKey(RemoteKey.Enter) // Audio menu
        state.onRemoteKey(RemoteKey.Down)
        state.onRemoteKey(RemoteKey.Enter) // Pick Polish audio
        state.onRemoteKey(RemoteKey.Right)
        state.onRemoteKey(RemoteKey.Enter) // Subtitles menu
        state.onRemoteKey(RemoteKey.Down)
        state.onRemoteKey(RemoteKey.Enter) // Pick Polish addon subtitle
        runCurrent()

        assertNull("manual picks after account switch must not persist to the new account", persisted.get("series:tt0000001"))
    }

    @Test
    fun playerUsesLatestCachedOriginalLanguageForInitialPickAndNextEpisodeAutoplay() = runTest {
        val rus4k = SourceOption(
            id = "rus-4k",
            quality = "4K",
            dynamicRange = "Dolby Vision",
            audio = "E-AC-3 5.1 Atmos",
            sizeBytes = 12_000_000_000L,
            addonName = "AddonA",
            stream = streamA,
            bingeGroup = "anime-pack",
            languages = setOf("ru"),
        )
        val jpn1080 = SourceOption(
            id = "jpn-1080",
            quality = "1080p",
            dynamicRange = "",
            audio = "AAC 2.0",
            sizeBytes = 1_400_000_000L,
            addonName = "AddonB",
            stream = streamB,
            bingeGroup = "anime-pack",
            languages = setOf("ja"),
        )
        val ep1Item = PlaybackItem(
            title = Title("series:tt9999001", "Anime Fixture", TitleKind.Series, originalLanguage = null),
            episode = Episode(1, 1, "Episode 1"),
            durationMs = 1_440_000L,
            startPositionMs = 0L,
            sources = listOf(rus4k, jpn1080),
            audioTracks = emptyList(),
            subtitleTracks = emptyList(),
            skipSegments = emptyList(),
            videoId = "tt9999001:1:1",
            imdbId = "tt9999001",
        )
        val ep2Sources = listOf(
            rus4k.copy(id = "ep2-rus"),
            jpn1080.copy(id = "ep2-jpn"),
        )

        var cachedLang: String? = null
        val playbackGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val playNextCalls = mutableListOf<List<Any>>()

        fun buildData(waitForGate: Boolean) = VelvetData(
            home = object : HomeRepository {
                override val featured: Flow<List<Title>> = emptyFlow()
                override fun rows(section: Section): Flow<List<HomeRow>> = emptyFlow()
            },
            watchState = object : WatchStateRepository {
                override val watchlist: StateFlow<Set<String>> = MutableStateFlow(emptySet())
                override val watched: StateFlow<Set<String>> = MutableStateFlow(emptySet())
                override suspend fun setOnWatchlist(titleId: String, on: Boolean) = WriteOutcome.Saved
                override suspend fun setWatched(titleId: String, watched: Boolean) = WriteOutcome.Saved
            },
            titles = object : TitleRepository {
                override suspend fun details(titleId: String): TitleDetails? = null
                override suspend fun episodes(titleId: String, season: Int): List<Episode> =
                    listOf(Episode(1, 1, "Episode 1"), Episode(1, 2, "Episode 2"))
                override suspend fun sources(titleId: String, season: Int?, episode: Int?): List<SourceOption> =
                    if (episode == 2) ep2Sources else ep1Item.sources
                override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem {
                    if (waitForGate) playbackGate.await()
                    return ep1Item
                }
                override fun watch(titleId: String): Flow<TitleWatch> = flowOf(TitleWatch())
                override fun cachedOriginalLanguage(titleId: String): String? = cachedLang
            },
            search = object : SearchRepository {
                override suspend fun trending() = SearchResults("", emptyList(), emptyList())
                override fun search(query: String) = kotlinx.coroutines.flow.flowOf(SearchResults(query, emptyList(), emptyList()))
            },
        )
        val nav = object : PlayerNavigator {
            override fun close(screen: KeyTarget) = Unit
            override fun message(text: String) = Unit
            override fun playNext(titleId: String, season: Int, episode: Int, sourceIndex: Int) {
                playNextCalls += listOf(titleId, season, episode, sourceIndex)
            }
            override fun notAvailable(what: String) = Unit
        }

        // Part 1: Playback starts before Details finishes language lookup. Language caches while
        // playback() is in flight, and playback() still returns originalLanguage == null.
        val initialPlayer = PlayerState(
            titleId = ep1Item.title.id,
            season = 1,
            episode = 1,
            initialSourceIndex = null,
            data = buildData(waitForGate = true),
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, _, _, _, _, _ -> FakeEngine(measuredDurationMs = 1_440_000L) },
        )
        runCurrent()
        cachedLang = "ja"
        playbackGate.complete(Unit)
        runCurrent()

        assertEquals("ja", initialPlayer.item?.title?.originalLanguage)
        assertEquals(
            "initial automatic pick uses latest cached original language (1080p Japanese over 4K Russian)",
            "jpn-1080",
            initialPlayer.source?.id,
        )

        // Part 2: Episode 1 started cold (originalLanguage == null), and language caches before
        // episode 1 ends. Next-episode autoplay must read the latest cached language.
        cachedLang = null
        val coldEngine = FakeEngine(measuredDurationMs = 1_440_000L)
        val coldPlayer = PlayerState(
            titleId = ep1Item.title.id,
            season = 1,
            episode = 1,
            initialSourceIndex = 0,
            data = buildData(waitForGate = false),
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, _, _, _, _, _ -> coldEngine },
        )
        runCurrent()
        assertNull(coldPlayer.item?.title?.originalLanguage)

        cachedLang = "ja"
        coldEngine.ended = true
        coldPlayer.refresh()
        runCurrent()

        assertEquals(
            "next-episode autoplay uses latest cached original language (index 1 = ep2-jpn)",
            listOf(listOf(ep1Item.title.id, 1, 2, 1)),
            playNextCalls,
        )
    }

    @Test
    fun retryAndSourceSwitchCarryLatestCachedOriginalLanguageIntoEngine() = runTest {
        val enAudio = LiveAudioTrack(
            ref = TrackRef(0, 0),
            candidate = AudioTrackCandidate(
                ref = TrackRef(0, 0),
                language = "en",
                label = "English 5.1",
                output = AudioOutput.PASSTHROUGH,
                channelCount = 6,
                codec = MimeTypes.AUDIO_E_AC3,
            ),
            selected = false,
        )
        val jaAudio = LiveAudioTrack(
            ref = TrackRef(1, 0),
            candidate = AudioTrackCandidate(
                ref = TrackRef(1, 0),
                language = "ja",
                label = "Japanese 5.1",
                output = AudioOutput.PASSTHROUGH,
                channelCount = 6,
                codec = MimeTypes.AUDIO_E_AC3,
            ),
            selected = false,
        )
        val enSub = LiveTextTrack(
            ref = TrackRef(2, 0),
            candidate = TextTrackCandidate(ref = TrackRef(2, 0), language = "en", label = "English"),
            selected = false,
            offsetAdjustable = true,
            offsetTrackKey = "embedded:en",
        )
        val dualAudioTracks = PlayerTracks(audio = listOf(enAudio, jaAudio), text = listOf(enSub))
        val trackPrefs = InMemoryTrackPreferencesRepository(
            TrackPreferences(audioLanguages = listOf("en", "pl"), subtitleLanguage = "en"),
        )

        val unmarked4k = SourceOption(
            id = "unmarked-4k",
            quality = "4K",
            dynamicRange = "Dolby Vision",
            audio = "E-AC-3 5.1 Atmos",
            sizeBytes = 12_000_000_000L,
            addonName = "AddonA",
            stream = streamA,
        )
        val rus4k = SourceOption(
            id = "rus-4k",
            quality = "4K",
            dynamicRange = "HDR10",
            audio = "E-AC-3 5.1",
            sizeBytes = 10_000_000_000L,
            addonName = "AddonB",
            stream = StreamSource.DirectHttp("https://media.invalid/rus.mkv"),
            languages = setOf("ru"),
        )
        val jpn1080 = SourceOption(
            id = "jpn-1080",
            quality = "1080p",
            dynamicRange = "",
            audio = "E-AC-3 5.1",
            sizeBytes = 3_000_000_000L,
            addonName = "AddonC",
            stream = streamB,
            languages = setOf("ja"),
        )
        val coldItem = PlaybackItem(
            title = Title("movie:tt9999002", "Anime Film", TitleKind.Movie, originalLanguage = null),
            episode = null,
            durationMs = 5_400_000L,
            startPositionMs = 0L,
            sources = listOf(unmarked4k, rus4k, jpn1080),
            audioTracks = emptyList(),
            subtitleTracks = emptyList(),
            skipSegments = emptyList(),
            videoId = "tt9999002",
            imdbId = "tt9999002",
        )

        var cachedLang: String? = null
        val data = VelvetData(
            home = object : HomeRepository {
                override val featured: Flow<List<Title>> = emptyFlow()
                override fun rows(section: Section): Flow<List<HomeRow>> = emptyFlow()
            },
            watchState = object : WatchStateRepository {
                override val watchlist: StateFlow<Set<String>> = MutableStateFlow(emptySet())
                override val watched: StateFlow<Set<String>> = MutableStateFlow(emptySet())
                override suspend fun setOnWatchlist(titleId: String, on: Boolean) = WriteOutcome.Saved
                override suspend fun setWatched(titleId: String, watched: Boolean) = WriteOutcome.Saved
            },
            titles = object : TitleRepository {
                override suspend fun details(titleId: String): TitleDetails? = null
                override suspend fun episodes(titleId: String, season: Int): List<Episode> = emptyList()
                override suspend fun sources(titleId: String, season: Int?, episode: Int?): List<SourceOption> = coldItem.sources
                override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem = coldItem
                override fun watch(titleId: String): Flow<TitleWatch> = flowOf(TitleWatch())
                override fun cachedOriginalLanguage(titleId: String): String? = cachedLang
            },
            search = object : SearchRepository {
                override suspend fun trending() = SearchResults("", emptyList(), emptyList())
                override fun search(query: String) = kotlinx.coroutines.flow.flowOf(SearchResults(query, emptyList(), emptyList()))
            },
            trackPreferences = trackPrefs,
        )
        val nav = object : PlayerNavigator {
            override fun close(screen: KeyTarget) = Unit
            override fun message(text: String) = Unit
            override fun playNext(titleId: String, season: Int, episode: Int, sourceIndex: Int) = Unit
            override fun notAvailable(what: String) = Unit
        }

        // Part 1 (retry after source 1 fails): start cold (originalLanguage == null), cache "ja",
        // fail source 1 -> replacement picks jpn-1080 AND its engine selects Japanese audio over English.
        var failingError: String? = null
        val createdEngines = mutableListOf<PlayerEngine>()
        val createdLanguages = mutableListOf<String?>()
        val retryPlayer = PlayerState(
            titleId = coldItem.title.id,
            season = null,
            episode = null,
            initialSourceIndex = null,
            data = data,
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, _, loadedItem, _, _, _ ->
                createdLanguages += loadedItem.title.originalLanguage
                if (createdEngines.isEmpty()) {
                    object : PlayerEngine {
                        override val playing: Boolean = true
                        override val ended: Boolean = false
                        override val durationMs: Long = 5_400_000L
                        override val measuredDurationMs: Long = 0L
                        override val startMeasuredMs: Long = 0L
                        override val startRecordAtMs: Long = 0L
                        override val decodingToPcm: Boolean? = null
                        override val buffering: Boolean = true
                        override val hasPlayed: Boolean = false
                        override val endsOnStop: Boolean = false
                        override val error: String? get() = failingError
                        override val video: VideoOutput? = null
                        override val tracks: PlayerTracks = PlayerTracks()
                        override suspend fun awaitStart(): Long = 0L
                        override fun bufferedMs(): Long? = null
                        override fun positionMs(): Long = 0L
                        override fun togglePlay() = Unit
                        override fun seekTo(positionMs: Long) = Unit
                        override fun setSubtitlesEnabled(enabled: Boolean) = Unit
                        override fun onStop() = Unit
                        override fun release() = Unit
                    }.also { createdEngines += it }
                } else {
                    PreviewEngine(
                        durationMs = loadedItem.durationMs,
                        startPositionMs = 0L,
                        initialTracks = dualAudioTracks,
                        trackPreferences = trackPrefs.preferences.value,
                        originalLanguage = loadedItem.title.originalLanguage,
                        clock = { 0L },
                    ).also { createdEngines += it }
                }
            },
        )
        runCurrent()
        assertEquals("unmarked-4k", retryPlayer.source?.id)
        assertEquals(listOf<String?>(null), createdLanguages)

        // Language caches while source 1 is loading; source 1 then fails.
        cachedLang = "ja"
        failingError = "Decoder failed"
        advanceTimeBy(WATCH_STEP_MS)
        runCurrent()

        assertEquals("retry picks Japanese 1080p over 4K Russian", "jpn-1080", retryPlayer.source?.id)
        assertEquals(listOf(null, "ja"), createdLanguages)
        assertEquals("ja", retryPlayer.item?.title?.originalLanguage)
        val replacement = createdEngines.last()
        assertEquals(
            "replacement engine must select Japanese original audio over English",
            jaAudio.ref,
            replacement.tracks.selectedAudioTrack?.ref,
        )
        assertEquals(
            "English subtitles must turn on for Japanese original audio",
            enSub.ref,
            replacement.tracks.selectedTextTrack?.ref,
        )

        // Part 2 (manual source switch): start cold (originalLanguage == null), cache "ja",
        // switch source from menu -> new engine also receives "ja" and selects Japanese audio.
        cachedLang = null
        val switchEngines = mutableListOf<PreviewEngine>()
        val switchPlayer = PlayerState(
            titleId = coldItem.title.id,
            season = null,
            episode = null,
            initialSourceIndex = 0,
            data = data,
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, _, loadedItem, _, _, _ ->
                PreviewEngine(
                    durationMs = loadedItem.durationMs,
                    startPositionMs = 0L,
                    initialTracks = dualAudioTracks,
                    trackPreferences = trackPrefs.preferences.value,
                    originalLanguage = loadedItem.title.originalLanguage,
                    clock = { 0L },
                ).also { switchEngines += it }
            },
        )
        runCurrent()
        assertEquals("cold start selects English before language is known", enAudio.ref, switchEngines.last().tracks.selectedAudioTrack?.ref)

        cachedLang = "ja"
        // Open Source menu (TIMELINE -> Up to OPTIONS -> Right x2 to Source -> Enter -> Down to index 1 -> Enter).
        switchPlayer.onRemoteKey(RemoteKey.Up)
        switchPlayer.onRemoteKey(RemoteKey.Right)
        switchPlayer.onRemoteKey(RemoteKey.Right)
        switchPlayer.onRemoteKey(RemoteKey.Enter)
        switchPlayer.onRemoteKey(RemoteKey.Down)
        switchPlayer.onRemoteKey(RemoteKey.Enter)
        runCurrent()

        assertEquals("ja", switchPlayer.item?.title?.originalLanguage)
        assertEquals(
            "switched source engine must select Japanese original audio",
            jaAudio.ref,
            switchEngines.last().tracks.selectedAudioTrack?.ref,
        )
    }

    @Test
    fun resumeBeforeFirstAutomaticStartReranksWhenOriginalLanguageCachesWhileAway() = runTest {
        val rus4k = SourceOption(
            id = "rus-4k",
            quality = "4K",
            dynamicRange = "Dolby Vision",
            audio = "E-AC-3 5.1 Atmos",
            sizeBytes = 12_000_000_000L,
            addonName = "AddonA",
            stream = streamA,
            languages = setOf("ru"),
        )
        val jpn1080 = SourceOption(
            id = "jpn-1080",
            quality = "1080p",
            dynamicRange = "",
            audio = "AAC 2.0",
            sizeBytes = 2_000_000_000L,
            addonName = "AddonB",
            stream = streamB,
            languages = setOf("ja"),
        )
        val coldItem = PlaybackItem(
            title = Title("movie:tt9999003", "Deferred Anime", TitleKind.Movie, originalLanguage = null),
            episode = null,
            durationMs = 5_400_000L,
            startPositionMs = 0L,
            sources = listOf(rus4k, jpn1080),
            audioTracks = emptyList(),
            subtitleTracks = emptyList(),
            skipSegments = emptyList(),
            videoId = "tt9999003",
            imdbId = "tt9999003",
        )

        var cachedLang: String? = null
        val playbackGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        fun buildData(gate: kotlinx.coroutines.CompletableDeferred<Unit>?) = VelvetData(
            home = object : HomeRepository {
                override val featured: Flow<List<Title>> = emptyFlow()
                override fun rows(section: Section): Flow<List<HomeRow>> = emptyFlow()
            },
            watchState = object : WatchStateRepository {
                override val watchlist: StateFlow<Set<String>> = MutableStateFlow(emptySet())
                override val watched: StateFlow<Set<String>> = MutableStateFlow(emptySet())
                override suspend fun setOnWatchlist(titleId: String, on: Boolean) = WriteOutcome.Saved
                override suspend fun setWatched(titleId: String, watched: Boolean) = WriteOutcome.Saved
            },
            titles = object : TitleRepository {
                override suspend fun details(titleId: String): TitleDetails? = null
                override suspend fun episodes(titleId: String, season: Int): List<Episode> = emptyList()
                override suspend fun sources(titleId: String, season: Int?, episode: Int?): List<SourceOption> = coldItem.sources
                override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem {
                    gate?.await()
                    return coldItem
                }
                override fun watch(titleId: String): Flow<TitleWatch> = flowOf(TitleWatch())
                override fun cachedOriginalLanguage(titleId: String): String? = cachedLang
            },
            search = object : SearchRepository {
                override suspend fun trending() = SearchResults("", emptyList(), emptyList())
                override fun search(query: String) = kotlinx.coroutines.flow.flowOf(SearchResults(query, emptyList(), emptyList()))
            },
        )
        val nav = object : PlayerNavigator {
            override fun close(screen: KeyTarget) = Unit
            override fun message(text: String) = Unit
            override fun playNext(titleId: String, season: Int, episode: Int, sourceIndex: Int) = Unit
            override fun notAvailable(what: String) = Unit
        }

        // Case 1: Viewer leaves BEFORE playback() returns (startWhenVisible defers first start).
        // Original language caches while away; onStart() must re-rank to jpn-1080 before starting.
        val startedStreams = mutableListOf<StreamSource?>()
        val startedLanguages = mutableListOf<String?>()
        val deferredPlayer = PlayerState(
            titleId = coldItem.title.id,
            season = null,
            episode = null,
            initialSourceIndex = null,
            data = buildData(playbackGate),
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, stream, loadedItem, _, _, _ ->
                startedStreams += stream
                startedLanguages += loadedItem.title.originalLanguage
                FakeEngine(measuredDurationMs = 5_400_000L)
            },
        )
        runCurrent()
        deferredPlayer.onStop()
        playbackGate.complete(Unit)
        runCurrent()
        assertTrue("no engine starts while app is stopped", startedStreams.isEmpty())
        assertEquals("before return, cold pick was 4K Russian", "rus-4k", deferredPlayer.source?.id)

        // Language caches while away, then viewer returns.
        cachedLang = "ja"
        deferredPlayer.onStart()
        runCurrent()

        assertEquals("resume before first start must re-rank to Japanese 1080p", "jpn-1080", deferredPlayer.source?.id)
        assertEquals(listOf<StreamSource?>(streamB), startedStreams)
        assertEquals(listOf<String?>("ja"), startedLanguages)

        // Case 2: Viewer made an explicit manual pick (initialSourceIndex = 0) and leaves before
        // first start; returning must preserve the viewer's pick (rus-4k) while still refreshing language.
        cachedLang = null
        val manualGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val manualStreams = mutableListOf<StreamSource?>()
        val manualPlayer = PlayerState(
            titleId = coldItem.title.id,
            season = null,
            episode = null,
            initialSourceIndex = 0,
            sourceChosenByViewer = true,
            data = buildData(manualGate),
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, stream, _, _, _, _ ->
                manualStreams += stream
                FakeEngine(measuredDurationMs = 5_400_000L)
            },
        )
        runCurrent()
        manualPlayer.onStop()
        manualGate.complete(Unit)
        runCurrent()

        cachedLang = "ja"
        manualPlayer.onStart()
        runCurrent()

        assertEquals("manual pick must NOT be overwritten on resume", "rus-4k", manualPlayer.source?.id)
        assertEquals(listOf<StreamSource?>(streamA), manualStreams)
        assertEquals("ja", manualPlayer.item?.title?.originalLanguage)

        // Case 3: Engine already played (hasPlayed == true) before onStop/onStart with endsOnStop=true:
        // returning must keep the already-playing source rather than switching mid-play.
        cachedLang = null
        val playedStreams = mutableListOf<StreamSource?>()
        val playedPlayer = PlayerState(
            titleId = coldItem.title.id,
            season = null,
            episode = null,
            initialSourceIndex = null,
            data = buildData(null),
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, stream, _, _, _, _ ->
                playedStreams += stream
                FakeEngine(measuredDurationMs = 5_400_000L, endsOnStop = true)
            },
        )
        runCurrent()
        assertEquals("rus-4k", playedPlayer.source?.id)

        playedPlayer.onStop()
        cachedLang = "ja"
        playedPlayer.onStart()
        runCurrent()

        assertEquals("already-played source must not switch on resume", "rus-4k", playedPlayer.source?.id)
        assertEquals(listOf<StreamSource?>(streamA, streamA), playedStreams)
        assertEquals("ja", playedPlayer.item?.title?.originalLanguage)
    }

    @Test
    fun originalLanguageArrivingDuringTrackMemoryLoadStillRanksOriginalSource() = runTest {
        val rusStream = StreamSource.DirectHttp("https://cdn.invalid/rus-4k.mkv")
        val jpnStream = StreamSource.DirectHttp("https://cdn.invalid/jpn-1080.mkv")
        val rus4k = SourceOption("rus-4k", "4K", "Dolby Vision", "E-AC-3 5.1", 12_000_000_000L, "AddonA", stream = rusStream, languages = setOf("ru"))
        val jpn1080 = SourceOption("jpn-1080", "1080p", "", "AAC 2.0", 2_000_000_000L, "AddonB", stream = jpnStream, languages = setOf("ja"))
        val coldItem = PlaybackItem(
            title = Title("movie:tt9999004", "Track Memory Race Anime", TitleKind.Movie, originalLanguage = null),
            episode = null,
            durationMs = 5_400_000L,
            startPositionMs = 0L,
            sources = listOf(rus4k, jpn1080),
            audioTracks = emptyList(),
            subtitleTracks = emptyList(),
            skipSegments = emptyList(),
            videoId = "tt9999004",
            imdbId = "tt9999004",
        )

        var cachedLang: String? = null
        val trackMemoryGate = kotlinx.coroutines.CompletableDeferred<TitleTrackMemory?>()
        val data = VelvetData(
            home = object : HomeRepository {
                override val featured: Flow<List<Title>> = emptyFlow()
                override fun rows(section: Section): Flow<List<HomeRow>> = emptyFlow()
            },
            watchState = object : WatchStateRepository {
                override val watchlist: StateFlow<Set<String>> = MutableStateFlow(emptySet())
                override val watched: StateFlow<Set<String>> = MutableStateFlow(emptySet())
                override suspend fun setOnWatchlist(titleId: String, on: Boolean) = WriteOutcome.Saved
                override suspend fun setWatched(titleId: String, watched: Boolean) = WriteOutcome.Saved
            },
            titles = object : TitleRepository {
                override suspend fun details(titleId: String): TitleDetails? = null
                override suspend fun episodes(titleId: String, season: Int): List<Episode> = emptyList()
                override suspend fun sources(titleId: String, season: Int?, episode: Int?): List<SourceOption> = coldItem.sources
                override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem = coldItem
                override fun watch(titleId: String): Flow<TitleWatch> = flowOf(TitleWatch())
                override fun cachedOriginalLanguage(titleId: String): String? = cachedLang
            },
            search = object : SearchRepository {
                override suspend fun trending() = SearchResults("", emptyList(), emptyList())
                override fun search(query: String) = kotlinx.coroutines.flow.flowOf(SearchResults(query, emptyList(), emptyList()))
            },
            trackMemory = object : com.velvet.feature.api.TrackMemoryRepository {
                override suspend fun get(titleId: String): TitleTrackMemory? = trackMemoryGate.await()
                override suspend fun rememberAudio(titleId: String, audio: com.velvet.core.model.tracks.AudioMemory) = Unit
                override suspend fun rememberSubtitle(titleId: String, subtitle: com.velvet.core.model.tracks.SubtitleMemory) = Unit
            },
        )
        val nav = object : PlayerNavigator {
            override fun close(screen: KeyTarget) = Unit
            override fun message(text: String) = Unit
            override fun playNext(titleId: String, season: Int, episode: Int, sourceIndex: Int) = Unit
            override fun notAvailable(what: String) = Unit
        }

        val startedStreams = mutableListOf<StreamSource?>()
        val startedLanguages = mutableListOf<String?>()
        val player = PlayerState(
            titleId = coldItem.title.id,
            season = null,
            episode = null,
            initialSourceIndex = null,
            data = data,
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, stream, loadedItem, _, _, _ ->
                startedStreams += stream
                startedLanguages += loadedItem.title.originalLanguage
                FakeEngine(measuredDurationMs = 5_400_000L)
            },
        )

        // playback() completes while cachedLang is still null; init suspends on trackMemory.get().
        runCurrent()
        assertEquals(emptyList<StreamSource?>(), startedStreams)

        // Original language arrives while remembered track settings are loading.
        cachedLang = "ja"
        trackMemoryGate.complete(null)
        runCurrent()

        assertEquals("automatic ranking must pick Japanese original over 4K dub", "jpn-1080", player.source?.id)
        assertEquals(listOf<StreamSource?>(jpnStream), startedStreams)
        assertEquals(listOf<String?>("ja"), startedLanguages)
        assertEquals("ja", player.item?.title?.originalLanguage)
    }

    @Test
    fun deferredResumePreservesHandedInInitialSourceWhenSourceChosenByViewerIsFalse() = runTest {
        val rusStream = StreamSource.DirectHttp("https://cdn.invalid/rus-4k-init.mkv")
        val jpnStream = StreamSource.DirectHttp("https://cdn.invalid/jpn-1080-init.mkv")
        val rus4k = SourceOption("rus-4k", "4K", "Dolby Vision", "E-AC-3 5.1", 12_000_000_000L, "AddonA", stream = rusStream, languages = setOf("ru"))
        val jpn1080 = SourceOption("jpn-1080", "1080p", "", "AAC 2.0", 2_000_000_000L, "AddonB", stream = jpnStream, languages = setOf("ja"))
        val coldItem = PlaybackItem(
            title = Title("movie:tt9999005", "Initial Source Resume Guard", TitleKind.Movie, originalLanguage = null),
            episode = null,
            durationMs = 5_400_000L,
            startPositionMs = 0L,
            sources = listOf(rus4k, jpn1080),
            audioTracks = emptyList(),
            subtitleTracks = emptyList(),
            skipSegments = emptyList(),
            videoId = "tt9999005",
            imdbId = "tt9999005",
        )

        var cachedLang: String? = null
        val playbackGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val data = VelvetData(
            home = object : HomeRepository {
                override val featured: Flow<List<Title>> = emptyFlow()
                override fun rows(section: Section): Flow<List<HomeRow>> = emptyFlow()
            },
            watchState = object : WatchStateRepository {
                override val watchlist: StateFlow<Set<String>> = MutableStateFlow(emptySet())
                override val watched: StateFlow<Set<String>> = MutableStateFlow(emptySet())
                override suspend fun setOnWatchlist(titleId: String, on: Boolean) = WriteOutcome.Saved
                override suspend fun setWatched(titleId: String, watched: Boolean) = WriteOutcome.Saved
            },
            titles = object : TitleRepository {
                override suspend fun details(titleId: String): TitleDetails? = null
                override suspend fun episodes(titleId: String, season: Int): List<Episode> = emptyList()
                override suspend fun sources(titleId: String, season: Int?, episode: Int?): List<SourceOption> = coldItem.sources
                override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem {
                    playbackGate.await()
                    return coldItem
                }
                override fun watch(titleId: String): Flow<TitleWatch> = flowOf(TitleWatch())
                override fun cachedOriginalLanguage(titleId: String): String? = cachedLang
            },
            search = object : SearchRepository {
                override suspend fun trending() = SearchResults("", emptyList(), emptyList())
                override fun search(query: String) = kotlinx.coroutines.flow.flowOf(SearchResults(query, emptyList(), emptyList()))
            },
        )
        val nav = object : PlayerNavigator {
            override fun close(screen: KeyTarget) = Unit
            override fun message(text: String) = Unit
            override fun playNext(titleId: String, season: Int, episode: Int, sourceIndex: Int) = Unit
            override fun notAvailable(what: String) = Unit
        }

        val startedStreams = mutableListOf<StreamSource?>()
        val player = PlayerState(
            titleId = coldItem.title.id,
            season = null,
            episode = null,
            initialSourceIndex = null,
            data = data,
            nav = nav,
            scope = backgroundScope,
            deps = null,
            sourceChosenByViewer = false,
            initialSource = rus4k,
            engines = { _, stream, _, _, _, _ ->
                startedStreams += stream
                FakeEngine(measuredDurationMs = 5_400_000L)
            },
        )
        runCurrent()
        player.onStop()
        playbackGate.complete(Unit)
        runCurrent()
        assertTrue("no engine starts while stopped", startedStreams.isEmpty())

        // Original language caches while away; onStart() must keep the handed-in initialSource
        // (rus-4k) rather than re-ranking to jpn-1080.
        cachedLang = "ja"
        player.onStart()
        runCurrent()

        assertEquals("handed-in initialSource must not be overwritten on resume", "rus-4k", player.source?.id)
        assertEquals(listOf<StreamSource?>(rusStream), startedStreams)
        assertEquals("ja", player.item?.title?.originalLanguage)
    }

    @Test
    fun releaseDuringTrackMemoryLoadNeverConstructsEngine() = runTest {
        val trackMemoryGate = kotlinx.coroutines.CompletableDeferred<TitleTrackMemory?>()
        val coldItem = PlaybackItem(
            title = Title("movie:tt9999006", "Release During Track Memory", TitleKind.Movie, originalLanguage = null),
            episode = null,
            durationMs = 5_400_000L,
            startPositionMs = 0L,
            sources = listOf(SourceOption("s0", "1080p", "", "AAC 2.0", 2_000_000_000L, "AddonA", stream = streamA)),
            audioTracks = emptyList(),
            subtitleTracks = emptyList(),
            skipSegments = emptyList(),
            videoId = "tt9999006",
            imdbId = "tt9999006",
        )
        val data = VelvetData(
            home = object : HomeRepository {
                override val featured: Flow<List<Title>> = emptyFlow()
                override fun rows(section: Section): Flow<List<HomeRow>> = emptyFlow()
            },
            watchState = object : WatchStateRepository {
                override val watchlist: StateFlow<Set<String>> = MutableStateFlow(emptySet())
                override val watched: StateFlow<Set<String>> = MutableStateFlow(emptySet())
                override suspend fun setOnWatchlist(titleId: String, on: Boolean) = WriteOutcome.Saved
                override suspend fun setWatched(titleId: String, watched: Boolean) = WriteOutcome.Saved
            },
            titles = object : TitleRepository {
                override suspend fun details(titleId: String): TitleDetails? = null
                override suspend fun episodes(titleId: String, season: Int): List<Episode> = emptyList()
                override suspend fun sources(titleId: String, season: Int?, episode: Int?): List<SourceOption> = coldItem.sources
                override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem = coldItem
                override fun watch(titleId: String): Flow<TitleWatch> = flowOf(TitleWatch())
            },
            search = object : SearchRepository {
                override suspend fun trending() = SearchResults("", emptyList(), emptyList())
                override fun search(query: String) = kotlinx.coroutines.flow.flowOf(SearchResults(query, emptyList(), emptyList()))
            },
            trackMemory = object : com.velvet.feature.api.TrackMemoryRepository {
                override suspend fun get(titleId: String): TitleTrackMemory? = trackMemoryGate.await()
                override suspend fun rememberAudio(titleId: String, audio: com.velvet.core.model.tracks.AudioMemory) = Unit
                override suspend fun rememberSubtitle(titleId: String, subtitle: com.velvet.core.model.tracks.SubtitleMemory) = Unit
            },
        )
        val nav = object : PlayerNavigator {
            override fun close(screen: KeyTarget) = Unit
            override fun message(text: String) = Unit
            override fun playNext(titleId: String, season: Int, episode: Int, sourceIndex: Int) = Unit
            override fun notAvailable(what: String) = Unit
        }

        var enginesCreated = 0
        val player = PlayerState(
            titleId = coldItem.title.id,
            season = null,
            episode = null,
            initialSourceIndex = null,
            data = data,
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, _, _, _, _, _ ->
                enginesCreated++
                FakeEngine(measuredDurationMs = 5_400_000L)
            },
        )
        runCurrent()
        assertEquals(0, enginesCreated)

        player.release()
        trackMemoryGate.complete(null)
        runCurrent()

        assertEquals("released PlayerState must never construct an engine after trackMemory.get()", 0, enginesCreated)
        assertNull(player.engine)
    }

    @Test
    fun skipDuringPendingChapterRefreshUsesConservativeEndAndNeverSeeksPastChapter() = runTest {
        val refreshGate = kotlinx.coroutines.CompletableDeferred<List<SkipSegment>>()
        var loadCalls = 0
        val engine = FakeEngine(measuredDurationMs = 1_440_000L).apply { posMs = 15_000L }
        val state = makePlayer(
            engineFactory = { _, _ -> engine },
            skipLoader = SkipSegmentLoader { query ->
                loadCalls++
                if (query.chapters.isEmpty()) {
                    listOf(SkipSegment(0L, 120_000L, "Skip intro"))
                } else {
                    refreshGate.await()
                }
            },
        )
        runCurrent()
        assertEquals(1, loadCalls)
        assertEquals(SkipSegment(0L, 120_000L, "Skip intro"), state.segment)

        // Hide HUD and show the Skip prompt while remote intro (0..2:00) is active.
        advanceTimeBy(HUD_HIDE_MS + 100L)
        runCurrent()
        state.hiddenPoll()
        assertTrue(state.skipPromptVisible)

        // Container chapters arrive saying Opening ends at 1:30 (90s), while remote said 2:00 (120s).
        engine.chapters = listOf(
            ContainerChapter.fromMs("Opening", startMs = 0L),
            ContainerChapter.fromMs("Episode", startMs = 90_000L),
        )
        state.syncPlaybackMetadata()
        runCurrent()
        assertEquals(2, loadCalls)
        assertEquals("active segment must tighten to 90s while refresh is pending", 90_000L, state.segment?.endMs)

        // Pressing Skip during the pending refresh must seek to 1:30 (90s), never 2:00 (120s).
        state.onRemoteKey(RemoteKey.Up)
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals("Skip must land at chapter end (90s), never stale remote end (120s)", 90_000L, engine.posMs)

        // Also check when playback is already past the chapter end (95s) when chapters arrive and
        // the viewer presses Skip before syncPlaybackMetadata() has even run.
        val engine2 = FakeEngine(measuredDurationMs = 1_440_000L).apply { posMs = 95_000L }
        val refreshGate2 = kotlinx.coroutines.CompletableDeferred<List<SkipSegment>>()
        val state2 = makePlayer(
            engineFactory = { _, _ -> engine2 },
            skipLoader = SkipSegmentLoader { query ->
                if (query.chapters.isEmpty()) {
                    listOf(SkipSegment(0L, 120_000L, "Skip intro"))
                } else {
                    refreshGate2.await()
                }
            },
        )
        runCurrent()
        advanceTimeBy(HUD_HIDE_MS + 100L)
        runCurrent()
        state2.hiddenPoll()
        assertTrue(state2.skipPromptVisible)
        engine2.chapters = listOf(
            ContainerChapter.fromMs("Opening", startMs = 0L),
            ContainerChapter.fromMs("Episode", startMs = 90_000L),
        )
        state2.onRemoteKey(RemoteKey.Up)
        state2.onRemoteKey(RemoteKey.Enter)
        assertEquals("must not seek past 95s when chapter already ended intro at 90s", 95_000L, engine2.posMs)
        assertNull(state2.segment)

        refreshGate.cancel()
        refreshGate2.cancel()
    }

    @Test
    fun pendingChapterRefreshNeverSkipsOverRemoteProtectedSceneAndSeekGuardCapsTarget() = runTest {
        // Round-11 reproduction: 24-minute episode where the first lookup has an intro (0..90s)
        // and a remote protected scene at 23:00 (1_380_000 ms). When an open-ended End Credits
        // chapter at 21:00 (1_260_000 ms) arrives and the refreshed lookup is still pending,
        // pressing Skip at 21:10 (1_270_000 ms) must NEVER seek to 24:00 (1_440_000 ms).
        val remoteEvidence = listOf(
            com.velvet.core.model.skip.SkipEvidence.Segment(
                source = com.velvet.core.model.skip.SkipSource.THE_INTRO_DB,
                type = SkipSegmentType.INTRO,
                startMs = 0L,
                endMs = 90_000L,
            ),
            com.velvet.core.model.skip.SkipEvidence.ProtectedScene(
                source = com.velvet.core.model.skip.SkipSource.THE_INTRO_DB,
                startMs = 1_380_000L, // 23:00
                endMs = 1_410_000L, // 23:30
            ),
        )
        fun mergeUi(query: SkipQuery): List<SkipSegment> {
            val chapterEv = SkipSegmentMerger.chapterEvidence(query.chapters, query.durationMs)
            return SkipSegmentMerger.merge(remoteEvidence + chapterEv, query.durationMs).mapNotNull { seg ->
                val end = seg.endMs ?: query.durationMs
                if (end <= seg.startMs) return@mapNotNull null
                val label = when (seg.type) {
                    SkipSegmentType.INTRO -> "Skip intro"
                    SkipSegmentType.RECAP -> "Skip recap"
                    SkipSegmentType.CREDITS -> "Skip credits"
                    SkipSegmentType.PREVIEW -> "Skip preview"
                }
                SkipSegment(seg.startMs, end, label)
            }
        }

        val refreshGate = kotlinx.coroutines.CompletableDeferred<List<SkipSegment>>()
        val engine = FakeEngine(measuredDurationMs = 1_440_000L).apply { posMs = 1_270_000L } // 21:10
        val state = makePlayer(
            engineFactory = { _, _ -> engine },
            skipLoader = SkipSegmentLoader { query ->
                if (query.chapters.isEmpty()) {
                    mergeUi(query)
                } else {
                    refreshGate.await()
                }
            },
        )
        runCurrent()
        assertEquals(listOf(SkipSegment(0L, 90_000L, "Skip intro")), state.skipSegments)

        // Hide HUD before chapters arrive.
        advanceTimeBy(HUD_HIDE_MS + 100L)
        runCurrent()
        assertFalse(state.hudVisible)

        // Open-ended End Credits at 21:00 arrives; refreshed lookup is pending.
        engine.chapters = listOf(ContainerChapter.fromMs("End Credits", startMs = 1_260_000L))
        state.hiddenPoll()
        runCurrent()

        // Pressing remote keys while the refreshed lookup is pending must NOT jump to 24:00.
        assertFalse("new credits skip must stay unavailable while refresh is pending", state.skipPromptVisible)
        assertNull(state.segment)
        state.onRemoteKey(RemoteKey.Up)
        state.onRemoteKey(RemoteKey.Enter)
        assertTrue(
            "must never seek past protected scene at 23:00 during pending refresh (was ${engine.posMs})",
            engine.posMs <= 1_380_000L,
        )
        assertEquals(1_270_000L, engine.posMs)
        // Resume playback if Enter toggled play/pause on TIMELINE so the HUD auto-hides again.
        if (!engine.playing) state.onRemoteKey(RemoteKey.Play)

        // Once the refreshed lookup finishes, Skip Credits is bounded by 23:00 and seeks to 23:00.
        refreshGate.complete(mergeUi(SkipQuery(imdbId = "tt0000001", durationMs = 1_440_000L, chapters = engine.chapters)))
        runCurrent()
        advanceTimeBy(HUD_HIDE_MS + 100L)
        runCurrent()
        state.hiddenPoll()
        assertTrue(state.skipPromptVisible)
        assertEquals(SkipSegment(1_260_000L, 1_380_000L, "Skip credits"), state.segment)
        state.onRemoteKey(RemoteKey.Up)
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(1_380_000L, engine.posMs)

        // Part B: Seek-time protected-start guard caps ANY skip target at the earliest known
        // protected scene start (both via hidden-HUD prompt and visible HUD SKIP zone, and even
        // when a segment's own endMs was unclipped at 24:00).
        val guardedEngine = FakeEngine(measuredDurationMs = 1_440_000L).apply { posMs = 1_270_000L } // 21:10
        val guardedState = makePlayer(
            engineFactory = { _, _ -> guardedEngine },
            skipLoader = SkipSegmentLoader.withProtected {
                com.velvet.feature.api.LoadedSkipSegments(
                    segments = listOf(SkipSegment(1_260_000L, 1_440_000L, "Skip credits")),
                    protectedIntervals = listOf(com.velvet.core.model.skip.ProtectedInterval(1_380_000L, 1_410_000L)), // 23:00..23:30
                )
            },
        )
        runCurrent()
        // Normal HUD SKIP zone path: navigate TIMELINE -> OPTIONS -> SKIP and press Enter.
        // Seek must land at 23:00 (protected start), never 24:00.
        assertTrue(guardedState.hudVisible)
        guardedState.onRemoteKey(RemoteKey.Up)
        guardedState.onRemoteKey(RemoteKey.Up)
        assertEquals(SKIP, guardedState.focus.zoneId)
        guardedState.onRemoteKey(RemoteKey.Enter)
        assertEquals(1_380_000L, guardedEngine.posMs)

        // Pressing Skip right at the protected start (23:00) must not advance past 23:00.
        guardedState.refresh()
        val seeksAtProtected = guardedEngine.seeks.size
        if (guardedState.focus.zoneId == SKIP) {
            guardedState.onRemoteKey(RemoteKey.Enter)
        }
        assertEquals(1_380_000L, guardedEngine.posMs)
        assertEquals(seeksAtProtected, guardedEngine.seeks.size)

        // Pre-skip sync path: standalone Skip prompt is focused while HUD is hidden; a protected
        // chapter at 22:30 (1_350_000 ms) arrives on the engine right before Enter without
        // syncPlaybackMetadata() having run yet, and skipSegment() caps the seek target at 22:30.
        guardedEngine.posMs = 1_270_000L
        advanceTimeBy(HUD_HIDE_MS + 100L)
        runCurrent()
        guardedState.hiddenPoll()
        assertTrue(guardedState.skipPromptVisible)
        guardedState.onRemoteKey(RemoteKey.Up)
        assertTrue(guardedState.skipPromptFocused)
        guardedEngine.chapters = listOf(ContainerChapter.fromMs("Post-Credits Scene", startMs = 1_350_000L))
        guardedState.onRemoteKey(RemoteKey.Enter)
        assertEquals(1_350_000L, guardedEngine.posMs)
    }

    @Test
    fun failedChapterRefreshCutsSegmentAtKnownProtectedStartSoNoSkipIsOfferedInsideScene() = runTest {
        // Round-12 reproduction: 24-minute episode with a known remote protected scene (23:00..23:30).
        // Lookup 1 returns intro + protected start 23:00. When an open-ended End Credits chapter at
        // 21:00 arrives and the refreshed lookup suffers HTTP 503 (falling back to chapter-only
        // 21:00..24:00 with no remote protected starts), the credits segment itself must be cut at
        // 23:00: Skip at 21:10 lands at 23:00, and at 23:10 no Skip button is offered and pressing
        // remote keys leaves playback at 23:10 (never jumping to 24:00).
        val engine = FakeEngine(measuredDurationMs = 1_440_000L).apply { posMs = 1_270_000L } // 21:10
        val state = makePlayer(
            engineFactory = { _, _ -> engine },
            skipLoader = SkipSegmentLoader.withProtected { query ->
                if (query.chapters.isEmpty()) {
                    com.velvet.feature.api.LoadedSkipSegments(
                        segments = listOf(SkipSegment(0L, 90_000L, "Skip intro")),
                        protectedIntervals = listOf(com.velvet.core.model.skip.ProtectedInterval(1_380_000L, 1_410_000L)), // 23:00..23:30
                    )
                } else {
                    // Simulates HTTP 503 from remote source: chapter-only credits 21:00..24:00.
                    com.velvet.feature.api.LoadedSkipSegments(
                        segments = listOf(SkipSegment(1_260_000L, 1_440_000L, "Skip credits")),
                        protectedIntervals = emptyList(),
                    )
                }
            },
        )
        runCurrent()

        // End Credits chapter arrives; refreshed lookup returns chapter-only 21:00..24:00 (503).
        engine.chapters = listOf(ContainerChapter.fromMs("End Credits", startMs = 1_260_000L))
        state.syncPlaybackMetadata()
        runCurrent()
        assertEquals(
            listOf(SkipSegment(1_260_000L, 1_380_000L, "Skip credits")),
            state.skipSegments,
        )

        // Skip Credits at 21:10 lands at 23:00.
        advanceTimeBy(HUD_HIDE_MS + 100L)
        runCurrent()
        state.hiddenPoll()
        assertTrue(state.skipPromptVisible)
        state.onRemoteKey(RemoteKey.Up)
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(1_380_000L, engine.posMs)

        // Playback advances to 23:10 (inside the 23:00..23:30 protected scene): no Skip offered,
        // and neither hidden-HUD nor HUD keys may jump to 24:00.
        engine.posMs = 1_390_000L
        advanceTimeBy(HUD_HIDE_MS + 100L)
        runCurrent()
        state.hiddenPoll()
        assertNull("no Skip segment may stay active past the 23:00 cut", state.segment)
        assertFalse("no standalone Skip prompt may show at 23:10", state.skipPromptVisible)
        state.onRemoteKey(RemoteKey.Up)
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(1_390_000L, engine.posMs)

        // Also check HUD path at 23:10: SKIP zone has count 0, pressing Up/Up/Enter stays at 23:10.
        if (!engine.playing) state.onRemoteKey(RemoteKey.Play)
        state.refresh()
        assertNull(state.segment)
        state.onRemoteKey(RemoteKey.Up)
        state.onRemoteKey(RemoteKey.Up)
        assertTrue("HUD focus must not land on SKIP at 23:10", state.focus.zoneId != SKIP)
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(1_390_000L, engine.posMs)
    }

    @Test
    fun creditsStartingInsideKnownProtectedSceneIsMovedPastSceneAndBlockedInsideItOnFailedRefresh() = runTest {
        // Round-13 reproduction: 24-minute episode where Lookup 1 reports a protected scene from
        // 23:00 to 23:30. An embedded End Credits chapter starts at 23:05. When the remote source
        // fails during refresh (chapter-only 23:05..24:00), the segment shifts to 23:30..24:00:
        // at 23:10 no Skip is offered and Up then Enter leaves playback at 23:10 (never jumping
        // to 24:00), while at 23:35 (after the scene ends) Skip Credits lands at 24:00.
        val engine = FakeEngine(measuredDurationMs = 1_440_000L).apply { posMs = 1_390_000L } // 23:10
        val state = makePlayer(
            engineFactory = { _, _ -> engine },
            skipLoader = SkipSegmentLoader.withProtected { query ->
                if (query.chapters.isEmpty()) {
                    com.velvet.feature.api.LoadedSkipSegments(
                        segments = listOf(SkipSegment(0L, 90_000L, "Skip intro")),
                        protectedIntervals = listOf(
                            com.velvet.core.model.skip.ProtectedInterval(1_380_000L, 1_410_000L), // 23:00..23:30
                        ),
                    )
                } else {
                    com.velvet.feature.api.LoadedSkipSegments(
                        segments = listOf(SkipSegment(1_385_000L, 1_440_000L, "Skip credits")), // 23:05..24:00
                        protectedIntervals = emptyList(),
                    )
                }
            },
        )
        runCurrent()

        engine.chapters = listOf(ContainerChapter.fromMs("End Credits", startMs = 1_385_000L))
        state.syncPlaybackMetadata()
        runCurrent()
        assertEquals(
            listOf(SkipSegment(1_410_000L, 1_440_000L, "Skip credits")),
            state.skipSegments,
        )

        // At 23:10 (inside 23:00..23:30): no Skip offered; Up + Enter leaves playback at 23:10.
        advanceTimeBy(HUD_HIDE_MS + 100L)
        runCurrent()
        state.hiddenPoll()
        assertNull("no Skip segment may be active inside 23:00..23:30 protected scene", state.segment)
        assertFalse("no Skip prompt may be visible at 23:10", state.skipPromptVisible)
        state.onRemoteKey(RemoteKey.Up)
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(1_390_000L, engine.posMs)
        if (!engine.playing) state.onRemoteKey(RemoteKey.Play)

        // At 23:35 (after 23:30 scene end): shifted Skip Credits (23:30..24:00) is offered and seeks to 24:00.
        engine.posMs = 1_415_000L
        advanceTimeBy(HUD_HIDE_MS + 100L)
        runCurrent()
        state.hiddenPoll()
        assertTrue(state.skipPromptVisible)
        assertEquals(SkipSegment(1_410_000L, 1_440_000L, "Skip credits"), state.segment)
        state.onRemoteKey(RemoteKey.Up)
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals(1_440_000L, engine.posMs)

        // Unknown-end protected scene at 23:00 drops the 23:05..24:00 credits segment completely.
        val unknownEndEngine = FakeEngine(measuredDurationMs = 1_440_000L).apply { posMs = 1_390_000L }
        val unknownEndState = makePlayer(
            engineFactory = { _, _ -> unknownEndEngine },
            skipLoader = SkipSegmentLoader.withProtected { query ->
                if (query.chapters.isEmpty()) {
                    com.velvet.feature.api.LoadedSkipSegments(
                        segments = listOf(SkipSegment(0L, 90_000L, "Skip intro")),
                        protectedIntervals = listOf(
                            com.velvet.core.model.skip.ProtectedInterval(1_380_000L, null),
                        ),
                    )
                } else {
                    com.velvet.feature.api.LoadedSkipSegments(
                        segments = listOf(SkipSegment(1_385_000L, 1_440_000L, "Skip credits")),
                        protectedIntervals = emptyList(),
                    )
                }
            },
        )
        runCurrent()
        unknownEndEngine.chapters = listOf(ContainerChapter.fromMs("End Credits", startMs = 1_385_000L))
        unknownEndState.syncPlaybackMetadata()
        runCurrent()
        assertEquals(emptyList<SkipSegment>(), unknownEndState.skipSegments)
    }

    @Test
    fun initialSegmentGuardAppliesAfterStartEngineReplacesEngine() = runTest {
        val initialCredits = listOf(SkipSegment(1_260_000L, 1_440_000L, "Skip credits"))
        val engine1 = FakeEngine(measuredDurationMs = 0L).apply {
            chapters = listOf(ContainerChapter.fromMs("Post-Credits Scene", startMs = 1_320_000L, endMs = 1_350_000L))
        }
        val engine2 = FakeEngine(measuredDurationMs = 0L)
        val engine3 = FakeEngine(measuredDurationMs = 0L).apply {
            chapters = listOf(ContainerChapter.fromMs("Post-Credits Scene", startMs = 1_380_000L, endMs = 1_410_000L))
        }
        val item = PlaybackItem(
            title = Title("movie:tt3200001", "Initial Guard Movie", TitleKind.Movie),
            episode = null,
            durationMs = 1_440_000L,
            startPositionMs = 0L,
            sources = listOf(
                SourceOption("s0", "4K", "HDR", "E-AC-3 5.1", 10_000_000_000L, "AddonA", stream = streamA),
                SourceOption("s1", "1080p", "", "AAC 2.0", 2_000_000_000L, "AddonB", stream = streamB),
                SourceOption("s2", "720p", "", "AAC 2.0", 1_000_000_000L, "AddonC", stream = StreamSource.DirectHttp("https://cdn.invalid/s2.mkv")),
            ),
            audioTracks = emptyList(),
            subtitleTracks = emptyList(),
            skipSegments = initialCredits,
            videoId = "tt3200001",
            imdbId = null,
        )
        val enginesList = listOf(engine1, engine2, engine3)
        var created = 0
        val data = VelvetData(
            home = object : HomeRepository {
                override val featured: Flow<List<Title>> = emptyFlow()
                override fun rows(section: Section): Flow<List<HomeRow>> = emptyFlow()
            },
            watchState = object : WatchStateRepository {
                override val watchlist: StateFlow<Set<String>> = MutableStateFlow(emptySet())
                override val watched: StateFlow<Set<String>> = MutableStateFlow(emptySet())
                override suspend fun setOnWatchlist(titleId: String, on: Boolean) = WriteOutcome.Saved
                override suspend fun setWatched(titleId: String, watched: Boolean) = WriteOutcome.Saved
            },
            titles = object : TitleRepository {
                override suspend fun details(titleId: String): TitleDetails? = null
                override suspend fun episodes(titleId: String, season: Int): List<Episode> = emptyList()
                override suspend fun sources(titleId: String, season: Int?, episode: Int?): List<SourceOption> = item.sources
                override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem = item
                override fun watch(titleId: String): Flow<TitleWatch> = flowOf(TitleWatch())
            },
            search = object : SearchRepository {
                override suspend fun trending() = SearchResults("", emptyList(), emptyList())
                override fun search(query: String) = kotlinx.coroutines.flow.flowOf(SearchResults(query, emptyList(), emptyList()))
            },
        )
        val nav = object : PlayerNavigator {
            override fun close(screen: KeyTarget) = Unit
            override fun message(text: String) = Unit
            override fun playNext(titleId: String, season: Int, episode: Int, sourceIndex: Int) = Unit
            override fun notAvailable(what: String) = Unit
        }

        val state = PlayerState(
            titleId = item.title.id,
            season = null,
            episode = null,
            initialSourceIndex = 0,
            data = data,
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, _, _, _, _, _ -> enginesList[created++] },
        )
        runCurrent()
        // Initial engine1 has Post-Credits Scene at 22:00 -> initial credits clipped to 22:00.
        assertEquals(listOf(SkipSegment(1_260_000L, 1_320_000L, "Skip credits")), state.skipSegments)

        // Switch to source 1 (engine2 has NO chapters): engine1's old chapters must NOT clip engine2's initial segments.
        state.onRemoteKey(RemoteKey.Up) // TIMELINE -> OPTIONS
        state.onRemoteKey(RemoteKey.Right) // Audio -> Subtitles
        state.onRemoteKey(RemoteKey.Right) // Subtitles -> Source
        state.onRemoteKey(RemoteKey.Enter) // Open Source menu
        state.onRemoteKey(RemoteKey.Down) // Highlight source 1
        state.onRemoteKey(RemoteKey.Enter) // Pick source 1 -> replaces engine with engine2
        runCurrent()
        assertEquals(
            "replacing engine must guard initial segments against the NEW engine, not the outgoing engine",
            initialCredits,
            state.skipSegments,
        )

        // Switch to source 2 (engine3 has Post-Credits Scene at 23:00): initial credits must be clipped to 23:00 immediately.
        state.onRemoteKey(RemoteKey.Enter) // Open Source menu (focus stays on Source option)
        state.onRemoteKey(RemoteKey.Down) // Highlight source 2
        state.onRemoteKey(RemoteKey.Enter) // Pick source 2 -> replaces engine with engine3
        runCurrent()
        assertEquals(
            listOf(SkipSegment(1_260_000L, 1_380_000L, "Skip credits")),
            state.skipSegments,
        )
    }

    @Test
    fun chapterEvidenceIsCachedAcrossSteadyPlaybackTicksUntilChaptersOrDurationChange() = runTest {
        val chapters = listOf(
            ContainerChapter.fromMs("Opening", 0L, 90_000L),
            ContainerChapter.fromMs("Episode", 90_000L, 1_260_000L),
            ContainerChapter.fromMs("End Credits", 1_260_000L, 1_380_000L),
            ContainerChapter.fromMs("Post-Credits Scene", 1_380_000L, 1_410_000L),
        )
        val engine = FakeEngine(measuredDurationMs = 1_440_000L).apply {
            this.chapters = chapters
            posMs = 300_000L
        }
        val state = makePlayer(
            engineFactory = { _, _ -> engine },
            skipLoader = SkipSegmentLoader.withProtected {
                com.velvet.feature.api.LoadedSkipSegments(
                    segments = listOf(
                        SkipSegment(0L, 90_000L, "Skip intro"),
                        SkipSegment(1_260_000L, 1_380_000L, "Skip credits"),
                    ),
                )
            },
        )
        runCurrent()
        val parsesAfterStart = state.chapterEvidenceParseCount
        assertEquals("chapters must be parsed at most once on startup", 1, parsesAfterStart)

        // Simulate 20 steady playback ticks (HUD refresh + hidden polls) with unchanged chapters.
        repeat(10) {
            engine.posMs += 3_000L
            state.refresh()
            state.hiddenPoll()
            state.syncPlaybackMetadata()
        }
        assertEquals("zero chapterEvidence re-parses during steady playback ticks", parsesAfterStart, state.chapterEvidenceParseCount)

        // Updating chapters triggers exactly one re-parse.
        engine.chapters = chapters + ContainerChapter.fromMs("Credits", 1_410_000L, 1_440_000L)
        state.syncPlaybackMetadata()
        runCurrent()
        assertEquals(parsesAfterStart + 1, state.chapterEvidenceParseCount)
    }

    @Test
    fun pendingRefreshDropsStaleIntroWhenFileChaptersPlaceIntroElsewhere() = runTest {
        val refreshGate = kotlinx.coroutines.CompletableDeferred<List<SkipSegment>>()
        val engine = FakeEngine(measuredDurationMs = 1_440_000L).apply { posMs = 15_000L } // 0:15
        val state = makePlayer(
            engineFactory = { _, _ -> engine },
            skipLoader = SkipSegmentLoader { query ->
                if (query.chapters.isEmpty()) {
                    listOf(SkipSegment(0L, 90_000L, "Skip intro")) // remote intro 0:00..1:30
                } else {
                    refreshGate.await()
                }
            },
        )
        runCurrent()
        assertEquals(SkipSegment(0L, 90_000L, "Skip intro"), state.segment)

        advanceTimeBy(HUD_HIDE_MS + 100L)
        runCurrent()
        state.hiddenPoll()
        assertTrue(state.skipPromptVisible)

        // File chapters place Opening at 2:00..3:30 (contradicting remote 0:00..1:30).
        engine.chapters = listOf(
            ContainerChapter.fromMs("Cold Open", startMs = 0L),
            ContainerChapter.fromMs("Opening", startMs = 120_000L),
            ContainerChapter.fromMs("Episode", startMs = 210_000L),
        )
        state.syncPlaybackMetadata()
        runCurrent()

        assertNull("contradicted stale remote intro must be dropped while refresh is pending", state.segment)
        assertFalse(state.skipPromptVisible)
        state.onRemoteKey(RemoteKey.Up)
        state.onRemoteKey(RemoteKey.Enter)
        assertEquals("Skip at 0:15 must NOT jump 75s over story to 1:30", 15_000L, engine.posMs)
        refreshGate.cancel()
    }

    @Test
    fun terminalStoppedAndFinishedReportsLatchFirstPictureBeforeClosingSession() = runTest {
        val finishedReports = mutableListOf<PlaybackReport>()
        val finishEngine = FakeEngine(measuredDurationMs = 1_440_000L).apply {
            hasPlayed = false
            posMs = 1_435_000L
        }
        val finishState = makePlayer(
            engineFactory = { _, _ -> finishEngine },
            onReport = { finishedReports += it },
        )
        runCurrent()
        assertEquals(listOf(PlaybackMoment.Started), finishedReports.map { it.moment })
        assertFalse(finishedReports.single().played)

        // First picture appears right before playback finishes with no intermediate Progress report.
        finishEngine.hasPlayed = true
        finishEngine.ended = true
        finishState.refresh()
        runCurrent()

        val finished = finishedReports.last()
        assertEquals(PlaybackMoment.Finished, finished.moment)
        assertTrue("Finished report must latch played=true when first picture appeared just before end", finished.played)

        // Same when first picture appears right before onStop() closes the session.
        val stoppedReports = mutableListOf<PlaybackReport>()
        val stopEngine = FakeEngine(measuredDurationMs = 1_440_000L).apply {
            hasPlayed = false
            posMs = 600_000L
        }
        val stopState = makePlayer(
            engineFactory = { _, _ -> stopEngine },
            onReport = { stoppedReports += it },
        )
        runCurrent()
        assertEquals(listOf(PlaybackMoment.Started), stoppedReports.map { it.moment })
        assertFalse(stoppedReports.single().played)

        stopEngine.hasPlayed = true
        stopState.onStop()
        runCurrent()

        val stopped = stoppedReports.last()
        assertEquals(PlaybackMoment.Stopped, stopped.moment)
        assertTrue("Stopped report must latch played=true when first picture appeared just before stop", stopped.played)
    }

    @Test
    fun lateOriginalLanguageSwitchesAudioUnlessUserAlreadyPickedTrack() = runTest {
        val enAudio = LiveAudioTrack(
            ref = TrackRef(0, 0),
            candidate = AudioTrackCandidate(
                ref = TrackRef(0, 0),
                language = "en",
                label = "English",
                isDefault = true,
                output = AudioOutput.DECODED,
                channelCount = 2,
                codec = MimeTypes.AUDIO_AAC,
            ),
            selected = false,
        )
        val jaAudio = LiveAudioTrack(
            ref = TrackRef(1, 0),
            candidate = AudioTrackCandidate(
                ref = TrackRef(1, 0),
                language = "ja",
                label = "Japanese",
                output = AudioOutput.DECODED,
                channelCount = 2,
                codec = MimeTypes.AUDIO_AAC,
            ),
            selected = false,
        )
        val enSub = LiveTextTrack(
            ref = TrackRef(2, 0),
            candidate = TextTrackCandidate(ref = TrackRef(2, 0), language = "en", label = "English"),
            selected = false,
            offsetAdjustable = true,
            offsetTrackKey = "embedded:2",
        )
        val dualTracks = PlayerTracks(audio = listOf(enAudio, jaAudio), text = listOf(enSub))
        val coldItem = PlaybackItem(
            title = Title("series:tt9999051", "Fixture Anime", TitleKind.Series, originalLanguage = null),
            episode = Episode(1, 1, "Episode 1"),
            durationMs = 1_440_000L,
            startPositionMs = 0L,
            sources = listOf(SourceOption("s0", "1080p", "", "AAC 2.0", 500_000_000L, "FixtureAddon")),
            audioTracks = emptyList(),
            subtitleTracks = emptyList(),
            skipSegments = emptyList(),
            videoId = "tt9999051:1:1",
            imdbId = "tt9999051",
            previewTracks = dualTracks,
        )
        val nav = object : PlayerNavigator {
            override fun close(screen: KeyTarget) = Unit
            override fun message(text: String) = Unit
            override fun playNext(titleId: String, season: Int, episode: Int, sourceIndex: Int) = Unit
            override fun notAvailable(what: String) = Unit
        }

        val baseTitles = object : TitleRepository {
            override suspend fun details(titleId: String): TitleDetails? = null
            override suspend fun episodes(titleId: String, season: Int): List<Episode> = emptyList()
            override suspend fun sources(titleId: String, season: Int?, episode: Int?): List<SourceOption> = coldItem.sources
            override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem = coldItem
            override fun watch(titleId: String): Flow<TitleWatch> = flowOf(TitleWatch())
        }

        // Case 1: Playback starts with originalLanguage == null (English chosen); then late ratings() delivers "ja".
        val lateRatings = kotlinx.coroutines.CompletableDeferred<TitleRatings?>()
        var cachedLang: String? = null
        val data1 = VelvetData(
            home = object : HomeRepository {
                override val featured: Flow<List<Title>> = emptyFlow()
                override fun rows(section: Section): Flow<List<HomeRow>> = emptyFlow()
            },
            watchState = object : WatchStateRepository {
                override val watchlist: StateFlow<Set<String>> = MutableStateFlow(emptySet())
                override val watched: StateFlow<Set<String>> = MutableStateFlow(emptySet())
                override suspend fun setOnWatchlist(titleId: String, on: Boolean) = WriteOutcome.Saved
                override suspend fun setWatched(titleId: String, watched: Boolean) = WriteOutcome.Saved
            },
            titles = object : TitleRepository by baseTitles {
                override suspend fun ratings(titleId: String): TitleRatings? = lateRatings.await()
                override fun cachedOriginalLanguage(titleId: String): String? = cachedLang
                override fun cachedOriginalLanguageState(titleId: String): OriginalLanguage? = cachedLang?.let(OriginalLanguage::Explicit)
            },
            search = object : SearchRepository {
                override suspend fun trending() = SearchResults("", emptyList(), emptyList())
                override fun search(query: String) = flowOf(SearchResults(query, emptyList(), emptyList()))
            },
        )
        val player1 = PlayerState(
            titleId = coldItem.title.id,
            season = 1,
            episode = 1,
            initialSourceIndex = 0,
            data = data1,
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, _, loadedItem, from, _, _ ->
                PreviewEngine(
                    durationMs = loadedItem.durationMs,
                    startPositionMs = from.positionMs,
                    initialTracks = dualTracks,
                    trackPreferences = data1.trackPreferences.preferences.value,
                    titleTrackMemory = null,
                    originalLanguage = loadedItem.title.originalLanguage,
                    clock = { 0L },
                )
            },
        )
        runCurrent()
        assertNotNull("playback must start immediately without waiting on ratings", player1.engine)
        assertEquals("en", player1.engine!!.tracks.audio.firstOrNull { it.selected }?.candidate?.language)

        cachedLang = "ja"
        lateRatings.complete(TitleRatings(originalLanguage = "ja"))
        runCurrent()

        assertEquals("ja", player1.item?.title?.originalLanguage)
        assertEquals("late original language must switch audio to Japanese", "ja", player1.engine!!.tracks.audio.firstOrNull { it.selected }?.candidate?.language)
        assertEquals("switching to non-spoken Japanese audio enables English subtitles", "en", player1.engine!!.tracks.selectedTextTrack?.candidate?.language)

        // Case 2: Remembered user audio pick before playback -> late "ja" must NOT override user's pick.
        val lateRatings2 = kotlinx.coroutines.CompletableDeferred<TitleRatings?>()
        val memoryRepo = InMemoryTrackMemoryRepository()
        val rememberedEn = TrackSelectionEngine.rememberAudio(listOf(enAudio.candidate, jaAudio.candidate), enAudio.candidate)
        memoryRepo.rememberAudio(coldItem.title.id, rememberedEn)
        val data2 = VelvetData(
            home = data1.home,
            watchState = data1.watchState,
            titles = object : TitleRepository by baseTitles {
                override suspend fun ratings(titleId: String): TitleRatings? = lateRatings2.await()
            },
            search = data1.search,
            trackMemory = memoryRepo,
        )
        val player2 = PlayerState(
            titleId = coldItem.title.id,
            season = 1,
            episode = 1,
            initialSourceIndex = 0,
            data = data2,
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, _, loadedItem, from, _, _ ->
                PreviewEngine(
                    durationMs = loadedItem.durationMs,
                    startPositionMs = from.positionMs,
                    initialTracks = dualTracks,
                    trackPreferences = data2.trackPreferences.preferences.value,
                    titleTrackMemory = TitleTrackMemory(audio = rememberedEn),
                    originalLanguage = loadedItem.title.originalLanguage,
                    clock = { 0L },
                )
            },
        )
        runCurrent()
        assertEquals("en", player2.engine!!.tracks.audio.firstOrNull { it.selected }?.candidate?.language)

        lateRatings2.complete(TitleRatings(originalLanguage = "ja"))
        runCurrent()

        assertEquals("remembered user audio pick must NOT be overridden by late original language", "en", player2.engine!!.tracks.audio.firstOrNull { it.selected }?.candidate?.language)

        // Case 3: Viewer manually picks English during playback before late "ja" arrives -> must NOT override.
        val lateLangFlow = kotlinx.coroutines.flow.MutableStateFlow<OriginalLanguage>(OriginalLanguage.Unknown)
        val data3 = VelvetData(
            home = data1.home,
            watchState = data1.watchState,
            titles = object : TitleRepository by baseTitles {
                override suspend fun ratings(titleId: String): TitleRatings? = null
                override fun cachedOriginalLanguage(titleId: String): String? = lateLangFlow.value.code
                override fun cachedOriginalLanguageState(titleId: String): OriginalLanguage = lateLangFlow.value
                override fun observeOriginalLanguage(titleId: String): Flow<OriginalLanguage> = lateLangFlow
            },
            search = data1.search,
        )
        val player3 = PlayerState(
            titleId = coldItem.title.id,
            season = 1,
            episode = 1,
            initialSourceIndex = 0,
            data = data3,
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, _, loadedItem, from, _, _ ->
                PreviewEngine(
                    durationMs = loadedItem.durationMs,
                    startPositionMs = from.positionMs,
                    initialTracks = dualTracks,
                    trackPreferences = data3.trackPreferences.preferences.value,
                    titleTrackMemory = null,
                    originalLanguage = loadedItem.title.originalLanguage,
                    clock = { 0L },
                )
            },
        )
        runCurrent()
        // Open Audio menu (Up -> Options[0] -> Enter -> Enter to pick English track 0).
        player3.onRemoteKey(RemoteKey.Up)
        player3.onRemoteKey(RemoteKey.Enter)
        player3.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        lateLangFlow.value = OriginalLanguage.Explicit("ja")
        runCurrent()

        assertEquals("in-session user audio pick must NOT be overridden by late original language", "en", player3.engine!!.tracks.audio.firstOrNull { it.selected }?.candidate?.language)

        // Case 4: Direct play with country fallback (originalLanguage="ja", originalLanguageInferred=true)
        // still triggers background ratings() so a conflicting explicit MDBList language ("en") corrects it.
        val inferredItem = coldItem.copy(title = coldItem.title.copy(originalLanguage = "ja", originalLanguageInferred = true))
        val mdbCorrectionGate = kotlinx.coroutines.CompletableDeferred<TitleRatings?>()
        var inferredRatingsCalls = 0
        val data4 = VelvetData(
            home = data1.home,
            watchState = data1.watchState,
            titles = object : TitleRepository by baseTitles {
                override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem = inferredItem
                override suspend fun ratings(titleId: String): TitleRatings? {
                    inferredRatingsCalls++
                    return mdbCorrectionGate.await()
                }
            },
            search = data1.search,
        )
        val player4 = PlayerState(
            titleId = inferredItem.title.id,
            season = 1,
            episode = 1,
            initialSourceIndex = 0,
            data = data4,
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, _, loadedItem, from, _, _ ->
                PreviewEngine(
                    durationMs = loadedItem.durationMs,
                    startPositionMs = from.positionMs,
                    initialTracks = dualTracks,
                    trackPreferences = data4.trackPreferences.preferences.value,
                    titleTrackMemory = null,
                    originalLanguage = loadedItem.title.originalLanguage,
                    clock = { 0L },
                )
            },
        )
        runCurrent()
        assertEquals("direct play starts immediately on country fallback ja", "ja", player4.engine!!.tracks.audio.firstOrNull { it.selected }?.candidate?.language)
        assertEquals("inferred country fallback triggers background ratings lookup", 1, inferredRatingsCalls)

        mdbCorrectionGate.complete(TitleRatings(originalLanguage = "en"))
        runCurrent()
        assertEquals("conflicting explicit MDBList language corrects country fallback to en", "en", player4.engine!!.tracks.audio.firstOrNull { it.selected }?.candidate?.language)
        assertNull("switching to spoken en turns subtitles off", player4.engine!!.tracks.selectedTextTrack)

        // Case 5: Direct play with cached explicit original language (originalLanguageInferred=false) still
        // revalidates ratings() in the background so an expired MDBList rating can correct the audio track.
        val explicitItem = coldItem.copy(title = coldItem.title.copy(originalLanguage = "en", originalLanguageInferred = false))
        var explicitRatingsCalls = 0
        val data5 = VelvetData(
            home = data1.home,
            watchState = data1.watchState,
            titles = object : TitleRepository by baseTitles {
                override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem = explicitItem
                override suspend fun ratings(titleId: String): TitleRatings? {
                    explicitRatingsCalls++
                    return TitleRatings(originalLanguage = "ja")
                }
            },
            search = data1.search,
        )
        val player5 = PlayerState(
            titleId = explicitItem.title.id,
            season = 1,
            episode = 1,
            initialSourceIndex = 0,
            data = data5,
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, _, loadedItem, from, _, _ ->
                PreviewEngine(
                    durationMs = loadedItem.durationMs,
                    startPositionMs = from.positionMs,
                    initialTracks = dualTracks,
                    trackPreferences = data5.trackPreferences.preferences.value,
                    titleTrackMemory = null,
                    originalLanguage = loadedItem.title.originalLanguage,
                    clock = { 0L },
                )
            },
        )
        runCurrent()
        assertEquals("direct play must revalidate ratings() even when cached language was explicit", 1, explicitRatingsCalls)
        assertEquals("ja", player5.engine!!.tracks.audio.firstOrNull { it.selected }?.candidate?.language)

        // Case 6: Late failed/stale ratings() result ("ja") must NOT revert an explicit correction ("en")
        // already observed from the live cache.
        val staleRatingsGate = kotlinx.coroutines.CompletableDeferred<TitleRatings?>()
        val liveCacheFlow = kotlinx.coroutines.flow.MutableStateFlow<OriginalLanguage>(OriginalLanguage.Inferred("ja"))
        val data6 = VelvetData(
            home = data1.home,
            watchState = data1.watchState,
            titles = object : TitleRepository by baseTitles {
                override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem = inferredItem
                override suspend fun ratings(titleId: String): TitleRatings? = staleRatingsGate.await()
                override fun cachedOriginalLanguage(titleId: String): String? = liveCacheFlow.value.code
                override fun cachedOriginalLanguageState(titleId: String): OriginalLanguage = liveCacheFlow.value
                override fun observeOriginalLanguage(titleId: String): Flow<OriginalLanguage> = liveCacheFlow
            },
            search = data1.search,
        )
        val player6 = PlayerState(
            titleId = inferredItem.title.id,
            season = 1,
            episode = 1,
            initialSourceIndex = 0,
            data = data6,
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, _, loadedItem, from, _, _ ->
                PreviewEngine(
                    durationMs = loadedItem.durationMs,
                    startPositionMs = from.positionMs,
                    initialTracks = dualTracks,
                    trackPreferences = data6.trackPreferences.preferences.value,
                    titleTrackMemory = null,
                    originalLanguage = loadedItem.title.originalLanguage,
                    clock = { 0L },
                )
            },
        )
        runCurrent()
        assertEquals("ja", player6.engine!!.tracks.audio.firstOrNull { it.selected }?.candidate?.language)

        // Details receives explicit "en" and updates the cache; player switches to "en".
        liveCacheFlow.value = OriginalLanguage.Explicit("en")
        runCurrent()
        assertEquals("en", player6.engine!!.tracks.audio.firstOrNull { it.selected }?.candidate?.language)

        // Player's own ratings() subsequently finishes with stale "ja" snapshot -> must stay "en".
        staleRatingsGate.complete(TitleRatings(originalLanguage = "ja"))
        runCurrent()
        assertEquals("stale ratings response must not undo explicit English correction", "en", player6.engine!!.tracks.audio.firstOrNull { it.selected }?.candidate?.language)

        // Case 7: Playback starts on a country guess ("ja", inferred=true) and late full metadata invalidates it
        // (emits OriginalLanguage.Unknown, e.g. co-production "Japan, USA") -> switches back to preferred "en" + subs off.
        val invalidationFlow = kotlinx.coroutines.flow.MutableStateFlow<OriginalLanguage>(OriginalLanguage.Inferred("ja"))
        val data7 = VelvetData(
            home = data1.home,
            watchState = data1.watchState,
            titles = object : TitleRepository by baseTitles {
                override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem = inferredItem
                override suspend fun ratings(titleId: String): TitleRatings? = null
                override fun cachedOriginalLanguage(titleId: String): String? = invalidationFlow.value.code
                override fun cachedOriginalLanguageState(titleId: String): OriginalLanguage = invalidationFlow.value
                override fun observeOriginalLanguage(titleId: String): Flow<OriginalLanguage> = invalidationFlow
            },
            search = data1.search,
        )
        val player7 = PlayerState(
            titleId = inferredItem.title.id,
            season = 1,
            episode = 1,
            initialSourceIndex = 0,
            data = data7,
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, _, loadedItem, from, _, _ ->
                PreviewEngine(
                    durationMs = loadedItem.durationMs,
                    startPositionMs = from.positionMs,
                    initialTracks = dualTracks,
                    trackPreferences = data7.trackPreferences.preferences.value,
                    titleTrackMemory = null,
                    originalLanguage = loadedItem.title.originalLanguage,
                    clock = { 0L },
                )
            },
        )
        runCurrent()
        assertEquals("ja", player7.engine!!.tracks.audio.firstOrNull { it.selected }?.candidate?.language)
        assertEquals("en", player7.engine!!.tracks.selectedTextTrack?.candidate?.language)

        invalidationFlow.value = OriginalLanguage.Unknown
        runCurrent()
        assertEquals("invalidated country fallback must switch audio to preferred en", "en", player7.engine!!.tracks.audio.firstOrNull { it.selected }?.candidate?.language)
        assertNull("switching to preferred en must turn subtitles off", player7.engine!!.tracks.selectedTextTrack)

        // Case 8: Country guess ("ja", inferred=true) arrives while trackMemory.get() is suspended during startup.
        // withLatestOriginalLanguage must preserve inferred=true so direct play still runs ratings() and applies explicit "en".
        val trackMemoryGate = kotlinx.coroutines.CompletableDeferred<TitleTrackMemory?>()
        val startupCacheFlow = kotlinx.coroutines.flow.MutableStateFlow<OriginalLanguage>(OriginalLanguage.Unknown)
        val startupRatingsGate = kotlinx.coroutines.CompletableDeferred<TitleRatings?>()
        var startupRatingsCalls = 0
        val data8 = VelvetData(
            home = data1.home,
            watchState = data1.watchState,
            titles = object : TitleRepository by baseTitles {
                override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem = coldItem
                override suspend fun ratings(titleId: String): TitleRatings? {
                    startupRatingsCalls++
                    return startupRatingsGate.await()
                }
                override fun cachedOriginalLanguage(titleId: String): String? = startupCacheFlow.value.code
                override fun cachedOriginalLanguageState(titleId: String): OriginalLanguage = startupCacheFlow.value
                override fun observeOriginalLanguage(titleId: String): Flow<OriginalLanguage> = startupCacheFlow
            },
            search = data1.search,
            trackMemory = object : TrackMemoryRepository {
                override suspend fun get(titleId: String): TitleTrackMemory? = trackMemoryGate.await()
                override suspend fun rememberAudio(titleId: String, memory: AudioMemory) = Unit
                override suspend fun rememberSubtitle(titleId: String, memory: SubtitleMemory) = Unit
            },
        )
        val player8 = PlayerState(
            titleId = coldItem.title.id,
            season = 1,
            episode = 1,
            initialSourceIndex = 0,
            data = data8,
            nav = nav,
            scope = backgroundScope,
            deps = null,
            engines = { _, _, loadedItem, from, _, _ ->
                PreviewEngine(
                    durationMs = loadedItem.durationMs,
                    startPositionMs = from.positionMs,
                    initialTracks = dualTracks,
                    trackPreferences = data8.trackPreferences.preferences.value,
                    titleTrackMemory = null,
                    originalLanguage = loadedItem.title.originalLanguage,
                    clock = { 0L },
                )
            },
        )
        runCurrent()
        assertNull("player startup should be suspended on trackMemory.get()", player8.engine)

        // A catalog preview supplies country fallback "ja" while trackMemory.get() is suspended.
        startupCacheFlow.value = OriginalLanguage.Inferred("ja")
        trackMemoryGate.complete(null)
        runCurrent()
        assertEquals("ja", player8.engine!!.tracks.audio.firstOrNull { it.selected }?.candidate?.language)
        assertEquals("inferred language copied during startup must still trigger ratings() lookup", 1, startupRatingsCalls)

        // MDBList reports explicit "en" -> corrects the country guess.
        startupCacheFlow.value = OriginalLanguage.Explicit("en")
        startupRatingsGate.complete(TitleRatings(originalLanguage = "en"))
        runCurrent()
        assertEquals("en", player8.engine!!.tracks.audio.firstOrNull { it.selected }?.candidate?.language)
        assertNull(player8.engine!!.tracks.selectedTextTrack)
    }
}
