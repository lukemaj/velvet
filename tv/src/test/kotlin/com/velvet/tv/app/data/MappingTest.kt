package com.velvet.tv.app.data

import com.velvet.core.model.StreamBehaviorHints
import com.velvet.core.model.StreamSource
import com.velvet.core.model.AddonStream
import com.velvet.core.model.LibraryItemState
import com.velvet.core.model.MetaItem
import com.velvet.core.model.MetaPreview
import com.velvet.core.model.StremioLibraryItem
import com.velvet.core.model.StremioWatchedBitfield
import com.velvet.core.model.VideoEpisode
import com.velvet.feature.api.TitleKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.velvet.core.data.LibraryWriteResult
import com.velvet.core.data.WatchlistToggleResult
import com.velvet.core.data.episodeWatchedOrder
import com.velvet.feature.api.EpisodeRef
import com.velvet.feature.api.WriteOutcome
import com.velvet.feature.api.notice

class MappingTest {
    @Test
    fun aTitleIdSplitsAtTheFirstColonOnly() {
        assertEquals(ContentKey("series", "kitsu:55"), ContentKey.parse("series:kitsu:55"))
        assertEquals("movie:tt0000001", ContentKey("movie", "tt0000001").titleId)
        assertNull(ContentKey.parse("tt0000001"))
        assertNull(ContentKey.parse("movie:"))
    }

    @Test
    fun aBareCatalogItemStillBecomesATitleWithArtwork() {
        val t = MetaPreview(id = "tt0000001", type = "series", name = "Fixture").toTitle()
        assertEquals("series:tt0000001", t.id)
        assertEquals(TitleKind.Series, t.kind)
        assertEquals("https://images.metahub.space/background/medium/tt0000001/img", t.backdrop)
        assertEquals("https://images.metahub.space/logo/medium/tt0000001/img", t.logoUrl)
        assertNull(t.year)
    }

    @Test
    fun anAddonsOwnArtworkWinsAndUnknownIdsGetNoGuessedArtwork() {
        val t = MetaPreview(id = "custom:9", type = "movie", name = "Fixture", poster = "https://example.invalid/p.jpg").toTitle()
        assertEquals("https://example.invalid/p.jpg", t.poster)
        assertNull(t.backdrop)
        assertNull(t.logoUrl)
    }

    @Test
    fun runtimeTextBecomesMinutes() {
        assertEquals(52, parseRuntimeMinutes("52 min"))
        assertEquals(124, parseRuntimeMinutes("2h 4min"))
        assertEquals(118, parseRuntimeMinutes("1 h 58 min"))
        assertEquals(95, parseRuntimeMinutes("95"))
        assertNull(parseRuntimeMinutes("N/A"))
        assertNull(parseRuntimeMinutes(null))
    }

    @Test
    fun seasonAndEpisodeComeFromTheEndOfAVideoId() {
        assertEquals(2 to 4, seasonEpisodeOf("tt0000001:2:4"))
        // Other id schemes are not season and episode: kitsu:55:12 is title 55, episode 12.
        assertNull(seasonEpisodeOf("kitsu:55:12"))
        assertNull(seasonEpisodeOf("tt0000001"))
        assertNull(seasonEpisodeOf(null))
    }

    @Test
    fun continueWatchingShowsWhatIsLeftOfTheEpisodeInProgress() {
        val item = StremioLibraryItem(
            id = "tt0000001", name = "Fixture", type = "series", mtimeEpochMs = 1L,
            state = LibraryItemState(timeOffsetMs = 30 * 60_000L, durationMs = 50 * 60_000L, videoId = "tt0000001:3:2"),
        )
        val p = item.toProgress()
        assertEquals(3, p.season)
        assertEquals(2, p.episode)
        assertEquals(20, p.remainingMinutes)
        assertEquals(0.6f, p.fraction, 0.001f)
        // No play time recorded: the item's last change stands in for it.
        assertEquals(1L, p.lastWatchedEpochMs)
        val played = item.copy(state = item.state.copy(lastWatchedEpochMs = 1_700_000_000_000L)).toProgress()
        assertEquals(1_700_000_000_000L, played.lastWatchedEpochMs)
    }

    @Test
    fun specialsComeAfterTheNumberedSeasons() {
        val videos = listOf(0, 2, 1, 2).mapIndexed { i, s -> VideoEpisode(id = "v$i", season = s, episode = i + 1) }
        assertEquals(listOf(1, 2, 0), seasonsOf(videos))
        assertEquals(listOf(2, 4), episodesOf(videos, 2).map { it.number })
    }

    @Test
    fun streamTextIsReadIntoTheFactsTheSourceListShows() {
        val a = streamLabels("Fixture.2160p.UHD.BluRay.DV.HDR.TrueHD.7.1.Atmos.x265 \n 61.2 GB")
        assertEquals("4K", a.quality)
        assertEquals("Dolby Vision", a.dynamicRange)
        assertEquals("TrueHD 7.1 Atmos", a.audio)
        assertEquals("61.2 GB", a.size)
        assertTrue(a.decodesToPcm)

        val b = streamLabels("1080p WEB-DL DDP5.1 H.264", sizeBytes = 6_549_825_946L)
        assertEquals("1080p", b.quality)
        assertEquals("", b.dynamicRange)
        assertEquals("E-AC-3 5.1", b.audio)
        // A gigabyte is a thousand megabytes, in the label as in the count the ranking uses.
        assertEquals("6.5 GB", b.size)
        assertEquals(6_549_825_946L, b.sizeBytes)
        assertEquals(61_200_000_000L, a.sizeBytes)
        // A size written in the 1024 kind is counted as such, and shown like every other.
        val c = streamLabels("Fixture 2160p \n 52.4 GiB")
        assertEquals(56_264_071_578L, c.sizeBytes)
        assertEquals("56.3 GB", c.size)
        assertEquals("862 MB", streamLabels("1080p 862.74 MB").size)
        assertEquals("", streamLabels("1080p").size)
        assertNull(streamLabels("1080p").sizeBytes)
        assertFalse(b.decodesToPcm)

        assertEquals("HDR10+", streamLabels("4K HDR10+ DTS-HD MA 5.1").dynamicRange)
        assertTrue(streamLabels("4K HDR10+ DTS-HD MA 5.1").decodesToPcm)
    }

    @Test
    fun unstatedStreamFactsStayBlank() {
        val none = streamLabels("Some Release Name")
        assertEquals("", none.quality)
        assertEquals("", none.dynamicRange)
        assertEquals("", none.audio)
        assertEquals("", none.size)
    }

    @Test
    fun aRowKeepsTheFirstOfARepeatedTitle() {
        val a = MetaPreview(id = "tt0000001", type = "movie", name = "First").toTitle()
        val again = MetaPreview(id = "tt0000001", type = "movie", name = "Repeat").toTitle()
        val b = MetaPreview(id = "tt0000002", type = "movie", name = "Second").toTitle()
        assertEquals(listOf("First", "Second"), listOf(a, again, b).uniqueTitles().map { it.name })
        // The same id under another type is a different title.
        val series = MetaPreview(id = "tt0000001", type = "series", name = "Series").toTitle()
        assertEquals(2, listOf(a, series).uniqueTitles().size)
    }

    @Test
    fun anEpisodeInProgressIsNamedByTheTitlesOwnEpisodeList() {
        val item = StremioLibraryItem(
            id = "kitsu:55", name = "Fixture", type = "series", mtimeEpochMs = 1L,
            state = LibraryItemState(timeOffsetMs = 60_000L, durationMs = 1_440_000L, videoId = "kitsu:55:12"),
        )
        // Without the list nothing is guessed.
        assertNull(item.toProgress().season)
        val videos = listOf(VideoEpisode(id = "kitsu:55:11", season = 1, episode = 11), VideoEpisode(id = "kitsu:55:12", season = 1, episode = 12))
        val p = item.toProgress(videos)
        assertEquals(1, p.season)
        assertEquals(12, p.episode)
    }

    @Test
    fun jocIsAtmosInDolbyDigitalPlus() {
        assertEquals("E-AC-3 5.1 Atmos", streamLabels("2160p DV DDP 5.1 JOC").audio)
        // Part of another word is not the marker.
        assertEquals("E-AC-3 5.1", streamLabels("2160p DDP 5.1 Jocelyn").audio)
    }

    @Test
    fun aVideoIdIsLookedUpInTheEpisodeListNotReadAsNumbers() {
        val videos = listOf(
            VideoEpisode(id = "kitsu:55:11", season = 1, episode = 11),
            VideoEpisode(id = "kitsu:55:12", season = 1, episode = 12),
        )
        assertEquals(EpisodeRef(1, 12), episodeOfVideo(videos, "kitsu:55:12"))
        assertNull(episodeOfVideo(videos, "kitsu:55:99"))
    }

    @Test
    fun aPlaysVideoIsTheMovieItselfOrTheEpisodeNeverTheSeries() {
        val movie = ContentKey("movie", "tt1")
        assertEquals("tt1", playVideoId(movie, videoIdOf(null, movie, null, null)))
        // The data layer takes only the movie's own id for a movie, whatever else is said.
        assertEquals("tt1", playVideoId(movie, videoIdOf(null, movie, 1, 2)))

        val series = ContentKey("series", "tt2")
        assertEquals("tt2:1:2", playVideoId(series, videoIdOf(null, series, 1, 2)))
        assertNull(playVideoId(series, videoIdOf(null, series, null, null)))
        // Addons also type a series "show"; the data layer holds it to the same rule.
        assertNull(playVideoId(ContentKey("show", "tt2"), videoIdOf(null, ContentKey("show", "tt2"), null, null)))
        assertEquals("tt2:1:2", playVideoId(ContentKey("Show", "tt2"), videoIdOf(null, ContentKey("Show", "tt2"), 1, 2)))

        // An addon that lists an episode under the series' own id names no episode.
        val listed = MetaItem(id = "tt2", type = "series", name = "S", videos = listOf(VideoEpisode(id = "tt2", season = 1, episode = 1)))
        assertNull(playVideoId(series, videoIdOf(listed, series, 1, 1)))

        // A kind the data layer has no rule for keeps its own id.
        assertEquals("ch1", playVideoId(ContentKey("channel", "ch1"), videoIdOf(null, ContentKey("channel", "ch1"), null, null)))
    }

    @Test
    fun libraryAnswersBecomeWhatTheScreenSays() {
        assertEquals(WriteOutcome.Saved, libraryOutcome(LibraryWriteResult.Saved))
        // Kept without the per-episode marks is kept: nothing to tell the viewer.
        assertNull(libraryOutcome(LibraryWriteResult.SavedWithoutEpisodeBitfield("episode_order_unavailable")).notice)
        // Turned down for a reason that is not the network: no claim about the connection.
        assertEquals("Not saved", libraryOutcome(LibraryWriteResult.NotSaved("credentials")).notice)
        assertEquals(WriteOutcome.NotSaved, libraryOutcome(LibraryWriteResult.Offline))
        assertEquals("Not saved, no connection", libraryOutcome(LibraryWriteResult.Offline).notice)
        assertNull(libraryOutcome(LibraryWriteResult.Saved).notice)
    }

    @Test
    fun aQueuedTraktChangeIsToldApartFromOneThatWasLost() {
        assertEquals(WriteOutcome.Saved, watchlistOutcome(WatchlistToggleResult.Synced))
        assertEquals("Will sync to Trakt", watchlistOutcome(WatchlistToggleResult.QueuedOffline).notice)
        assertEquals(WriteOutcome.NotOnTrakt, watchlistOutcome(WatchlistToggleResult.UnmappedForTrakt("x")))
        assertEquals("Not saved, no connection", watchlistOutcome(WatchlistToggleResult.Offline).notice)
        assertEquals("Not saved", watchlistOutcome(WatchlistToggleResult.NotSaved("credentials")).notice)
    }

    private val threeEpisodes = listOf(
        VideoEpisode(id = "tt1:1:2", season = 1, episode = 2),
        VideoEpisode(id = "tt1:1:1", season = 1, episode = 1),
        VideoEpisode(id = "tt1:1:3", season = 1, episode = 3),
    )

    private fun seriesRow(videoId: String, marks: String?) = StremioLibraryItem(
        id = "tt1", name = "Fixture", type = "series", mtimeEpochMs = 1L,
        state = LibraryItemState(timeOffsetMs = 60_000L, durationMs = 1_440_000L, videoId = videoId, watchedBitfield = marks),
    )

    @Test
    fun anEpisodeIsWatchedOnlyWhenItsOwnMarkIsSet() {
        // Episode 2 is in progress and nothing is marked: episode 1 was skipped, not watched.
        val skipped = titleWatch(seriesRow("tt1:1:2", marks = null), threeEpisodes)
        assertEquals(EpisodeRef(1, 2), skipped.progress?.let { EpisodeRef(it.season!!, it.episode!!) })
        assertEquals(emptySet<EpisodeRef>(), skipped.watchedEpisodes)

        // With the mark of episode 1 set, in the order the marks are kept in, it is watched; no other is.
        val order = episodeWatchedOrder(threeEpisodes)
        assertEquals(listOf("tt1:1:1", "tt1:1:2", "tt1:1:3"), order)
        val marks = StremioWatchedBitfield.constructEmpty(order).apply { setVideo("tt1:1:1", true) }.serialize()
        assertEquals(setOf(EpisodeRef(1, 1)), titleWatch(seriesRow("tt1:1:2", marks), threeEpisodes).watchedEpisodes)
    }

    @Test
    fun specialsAndUnnumberedVideosShareSingleEpisodeWatchedOrder() {
        val mixed = listOf(
            VideoEpisode(id = "tt1:unnumbered:late", season = null, episode = null, releasedIso = "2024-02-01T00:00:00.000Z"),
            VideoEpisode(id = "tt1:1:1", season = 1, episode = 1, releasedIso = "2024-01-10T00:00:00.000Z"),
            VideoEpisode(id = "tt1:0:1", season = 0, episode = 1, releasedIso = "2024-01-01T00:00:00.000Z"),
            VideoEpisode(id = "tt1:unnumbered:early", season = null, episode = null, releasedIso = "2024-01-05T00:00:00.000Z"),
        )
        val order = episodeWatchedOrder(mixed)
        assertEquals(
            listOf("tt1:unnumbered:early", "tt1:unnumbered:late", "tt1:0:1", "tt1:1:1"),
            order,
        )
        val marks = StremioWatchedBitfield.constructEmpty(order).apply {
            setVideo("tt1:0:1", true)
            setVideo("tt1:1:1", true)
        }.serialize()
        assertEquals(
            setOf(EpisodeRef(0, 1), EpisodeRef(1, 1)),
            titleWatch(seriesRow("tt1:1:1", marks), mixed).watchedEpisodes,
        )
    }

    @Test
    fun closedPlayIsNotMatchedByFreeTextReason() {
        assertTrue(
            "the typed PlaySessionClosed result must be recognized as playIsOver",
            LibraryWriteResult.PlaySessionClosed.playIsOver,
        )
        assertFalse(
            "a free-text NotSaved reason must not be treated as a closed play session",
            LibraryWriteResult.NotSaved("play_session_closed").playIsOver,
        )
    }

    @Test
    fun theWatchedFlagIsReadFromTheRowWhetherOrNotItIsInTheLibrary() {
        val outside = StremioLibraryItem(
            id = "tt2", name = "Fixture", type = "movie", removed = true, temp = true, mtimeEpochMs = 1L,
            state = LibraryItemState(timesWatched = 1),
        )
        assertFalse(outside.isInLibrary)
        assertTrue(titleWatch(outside, null).watched)
        assertFalse(titleWatch(outside.copy(state = LibraryItemState()), null).watched)
        assertFalse("no row, nothing saved", titleWatch(null, null).watched)
    }


    @Test
    fun anAddonsShowIsASeriesOnEveryScreen() {
        assertEquals(TitleKind.Series, kindOf("show"))
        assertEquals(TitleKind.Series, kindOf("series"))
        assertEquals(TitleKind.Movie, kindOf("movie"))
        assertEquals(TitleKind.Series, MetaPreview(id = "tt2", type = "show", name = "S").toTitle().kind)
        // Its row in the library names the episode in progress, as a series' row does.
        val row = StremioLibraryItem(
            id = "tt2", name = "S", type = "show", mtimeEpochMs = 1L,
            state = LibraryItemState(timeOffsetMs = 60_000L, durationMs = 600_000L, videoId = "tt2:1:2"),
        )
        val progress = row.toProgress()
        assertEquals(1 to 2, progress.season to progress.episode)
        assertEquals("tt2:1:2", progress.videoId)
    }

    @Test
    fun aRowOfAnotherKindUnderTheSameIdIsNotThisTitles() {
        val seriesRow = StremioLibraryItem(id = "tt5", name = "S", type = "series", mtimeEpochMs = 1L)
        assertFalse(seriesRow.isRowOf(ContentKey("movie", "tt5")))
        assertTrue(seriesRow.isRowOf(ContentKey("series", "tt5")))
        assertTrue("a show is a series", seriesRow.isRowOf(ContentKey("show", "tt5")))
        assertFalse((null as StremioLibraryItem?).isRowOf(ContentKey("movie", "tt5")))
    }

    @Test
    fun aResumePointWithNoLengthIsProgressWithNothingToMeasure() {
        val row = StremioLibraryItem(
            id = "tt6", name = "F", type = "movie", removed = true, temp = true, mtimeEpochMs = 1L,
            state = LibraryItemState(timeOffsetMs = 90_000L, durationMs = 0L),
        )
        assertTrue("the data layer has it in Continue Watching", row.isInContinueWatching)
        val progress = row.toProgress()
        assertNull(progress.remainingMinutes)
        assertEquals(90_000L, progress.positionMs)
        // And the title screen offers Resume for it.
        assertEquals(progress, titleWatch(row, null).progress)
    }


    @Test
    fun theSeederCountIsReadFromWhatTheAddonWrites() {
        assertEquals(55, seedersIn("Fixture.S01E01.1080p.WEB\n\uD83D\uDC64 55 \uD83D\uDCBE 862.74 MB \u2699\uFE0F Relay"))
        assertEquals(12, seedersIn("1080p WEB | Seeders: 12 | 2.1 GB"))
        assertEquals(0, seedersIn("\uD83D\uDC64 0"))
        assertNull("a size or a year is not a seeder count", seedersIn("Fixture 2024 1080p 2.1 GB"))
    }

    @Test
    fun aTorrentSourceCarriesItsSeederCountAndADirectOneHasNone() {
        val text = "Fixture.S01E01.1080p.WEB\n\uD83D\uDC64 55 \uD83D\uDCBE 862.74 MB"
        val torrent = AddonStream("relay", "Relay", name = "Relay 1080p", description = text, source = StreamSource.RemoteTorrent(infoHash = "a".repeat(40), fileIdx = 0))
        assertEquals(55, torrent.toSourceOption(0).seeders)
        assertEquals("the size the ranking counts with is the one read here", 862_740_000L, torrent.toSourceOption(0).sizeBytes)
        val direct = torrent.copy(source = StreamSource.DirectHttp(url = "https://example.invalid/file"))
        assertNull("the same words on a directly served file count for nothing", direct.toSourceOption(0).seeders)
    }


    @Test
    fun aSeriesHasOneKeyWhateverItsAddonCallsIt() {
        assertEquals("series:tt2", ContentKey.of("show", "tt2").titleId)
        assertEquals(ContentKey.of("series", "tt2"), ContentKey.parse("show:tt2"))
        assertEquals("the title a screen shows and the bookmark the account holds are the same title",
            MetaPreview(id = "tt2", type = "show", name = "S").toTitle().id, ContentKey.of("series", "tt2").titleId)
        assertEquals("movie:tt1", ContentKey.of("movie", "tt1").titleId)
    }

    @Test
    fun skipIdsAndMergedSegmentsTranslateForThePlayer() {
        assertEquals("tt1234567", imdbIdOf("tt1234567"))
        assertEquals("tt123456789", imdbIdOf("tt123456789:1:2"))
        assertNull(imdbIdOf("kitsu:55:12"))
        assertEquals(42L, malIdOf("mal:42:3"))
        assertNull(malIdOf("tt1234567"))

        val intro = com.velvet.core.model.skip.SkipSegment(
            com.velvet.core.model.skip.SkipSegmentType.INTRO, 10_000L, 90_000L, com.velvet.core.model.skip.SkipSource.THE_INTRO_DB,
        ).toUiSkipSegment(3_600_000L)
        assertEquals("Skip intro", intro?.label)
        assertEquals(10_000L, intro?.startMs)
        assertEquals(90_000L, intro?.endMs)

        val recap = com.velvet.core.model.skip.SkipSegment(
            com.velvet.core.model.skip.SkipSegmentType.RECAP, 0L, 30_000L, com.velvet.core.model.skip.SkipSource.INTRO_DB,
        ).toUiSkipSegment(3_600_000L)
        assertEquals("Skip recap", recap?.label)

        val credits = com.velvet.core.model.skip.SkipSegment(
            com.velvet.core.model.skip.SkipSegmentType.CREDITS, 3_300_000L, null, com.velvet.core.model.skip.SkipSource.THE_INTRO_DB,
        ).toUiSkipSegment(3_600_000L)
        assertEquals("Skip credits", credits?.label)
        assertEquals(3_600_000L, credits?.endMs)
    }

    @Test
    fun kitsuVideoAndContentIdsExtractKitsuIdAndEpisode() {
        assertEquals(
            com.velvet.core.model.skip.SkipQuery.KitsuEpisode(55L, 12),
            kitsuEpisodeOf(videoId = "kitsu:55:12", contentId = "kitsu:55"),
        )
        // Video id wins over content id when a multi-season Kitsu addon uses a season-specific id.
        assertEquals(
            com.velvet.core.model.skip.SkipQuery.KitsuEpisode(200L, 3),
            kitsuEpisodeOf(videoId = "kitsu:200:3", contentId = "kitsu:100"),
        )
        // Four-part synthesized fallback `kitsu:<id>:<season>:<episode>` means the addon lacked an
        // exact episode mapping; return null rather than reusing another season's Kitsu id.
        assertNull(kitsuEpisodeOf(videoId = "kitsu:100:2:4", contentId = "kitsu:100", fallbackEpisode = 4))
        assertNull(kitsuEpisodeOf(videoId = "kitsu:55:2:12", contentId = "kitsu:55"))
        // Never fall back to a series-level contentId when videoId is non-Kitsu or an episode was requested without videoId.
        assertNull(kitsuEpisodeOf(videoId = "tt1234567:2:4", contentId = "kitsu:100", fallbackEpisode = 4))
        assertNull(kitsuEpisodeOf(videoId = null, contentId = "kitsu:100", fallbackEpisode = 4))
        // Bare movie/OVA id defaults to fallbackEpisode or 1.
        assertEquals(
            com.velvet.core.model.skip.SkipQuery.KitsuEpisode(99L, 1),
            kitsuEpisodeOf(videoId = "kitsu:99", contentId = "kitsu:99"),
        )
        assertEquals(
            com.velvet.core.model.skip.SkipQuery.KitsuEpisode(99L, 4),
            kitsuEpisodeOf(videoId = "kitsu:99", contentId = "kitsu:99", fallbackEpisode = 4),
        )
        // Invalid or non-Kitsu ids return null.
        assertNull(kitsuEpisodeOf(videoId = "tt1234567:1:1", contentId = "tt1234567"))
        assertNull(kitsuEpisodeOf(videoId = "kitsu:0:1"))
        assertNull(kitsuEpisodeOf(videoId = "kitsu:abc:1"))
    }

    @Test
    fun streamSubtitlesAreCarriedOnSourceOptionAndMergedWithAddonSubtitles() {
        val streamSub = com.velvet.core.model.ExternalSubtitle(
            id = "s1",
            lang = "en",
            url = "https://stream.invalid/en.srt",
            label = "Stream EN",
        )
        val duplicateUrlSub = com.velvet.core.model.ExternalSubtitle(
            id = "addon-dup",
            lang = "en",
            url = "https://stream.invalid/en.srt",
            addonId = "subs.addon",
        )
        val addonSub = com.velvet.core.model.ExternalSubtitle(
            id = "s1",
            lang = "pl",
            url = "https://addon.invalid/pl.srt",
            addonId = "subs.addon",
        )
        val stream = AddonStream(
            addonId = "stream.addon",
            addonName = "StreamAddon",
            name = "1080p",
            source = StreamSource.DirectHttp(url = "https://stream.invalid/video.mkv"),
            subtitles = listOf(streamSub),
        )

        val option = stream.toSourceOption(0)
        assertEquals(1, option.externalSubtitles.size)
        assertEquals("stream.addon", option.externalSubtitles.single().addonId)

        val merged = com.velvet.feature.api.mergeExternalSubtitles(option.externalSubtitles, listOf(duplicateUrlSub, addonSub))
        assertEquals(listOf("https://stream.invalid/en.srt", "https://addon.invalid/pl.srt"), merged.map { it.url })
        assertEquals("stream subtitle keeps priority over duplicate URL", "stream.addon", merged[0].addonId)
        assertEquals("same id from another URL is preserved", "subs.addon", merged[1].addonId)
    }

    @Test
    fun ratingsMapInPreferredOrderWithCinemetaFallbackAndHideMissingOrInvalid() {
        val allFive = MetaItem(
            id = "tt1234567",
            type = "movie",
            name = "Fixture",
            imdbRating = "9.3",
            traktRating = 8.742,
            traktVotes = 14200,
            mdbListRatings = com.velvet.core.model.MdbListRatings(
                trakt = 8.1,
                traktVotes = 9000,
                rtCritics = 94,
                rtAudience = 91,
                imdb = 9.2,
                metacritic = 84,
            ),
        ).toTitle()
        assertEquals(
            "direct Trakt API beats MDBList trakt; chip order: Trakt, Tomatometer, Popcornmeter, IMDb, Metacritic",
            listOf("Trakt 8.7", "Tomatometer 94%", "Popcornmeter 91%", "IMDb 9.2", "Metacritic 84"),
            allFive.ratings.chips(),
        )
        assertEquals(14200, allFive.ratings.traktVotes)

        // When no direct Trakt client ID is configured, Trakt score falls back to MDBList "trakt".
        val mdbTraktFallback = MetaPreview(
            id = "tt0133093",
            type = "movie",
            name = "MDBList Trakt Fallback",
            imdbRating = "8.7",
            mdbListRatings = com.velvet.core.model.MdbListRatings(
                trakt = 8.7,
                traktVotes = 63034,
                rtCritics = 83,
                rtAudience = 85,
                imdb = 8.7,
                metacritic = 73,
            ),
        ).toTitle()
        assertEquals(
            listOf("Trakt 8.7", "Tomatometer 83%", "Popcornmeter 85%", "IMDb 8.7", "Metacritic 73"),
            mdbTraktFallback.ratings.chips(),
        )
        assertEquals(63034, mdbTraktFallback.ratings.traktVotes)

        // Without MDBList configured, IMDb falls back to Cinemeta's imdbRating and other chips stay hidden.
        val cinemetaFallback = MetaPreview(
            id = "tt1234568",
            type = "series",
            name = "Fixture",
            imdbRating = "9",
        ).toTitle()
        assertEquals(listOf("IMDb 9.0"), cinemetaFallback.ratings.chips())

        // 0% Tomatometer, 0% Popcornmeter, and 0 Metacritic are valid scores and must render.
        val zeroScores = MetaPreview(
            id = "tt0000000",
            type = "movie",
            name = "Zero Percent Fixture",
            mdbListRatings = com.velvet.core.model.MdbListRatings(
                rtCritics = 0,
                rtAudience = 0,
                metacritic = 0,
            ),
        ).toTitle()
        assertEquals(
            listOf("Tomatometer 0%", "Popcornmeter 0%", "Metacritic 0"),
            zeroScores.ratings.chips(),
        )

        val missingAndInvalid = listOf(
            MetaPreview(id = "tt1", type = "movie", name = "A", imdbRating = null, traktRating = null, traktVotes = null),
            MetaPreview(id = "tt2", type = "movie", name = "B", imdbRating = "N/A", traktRating = 8.5, traktVotes = 0),
            MetaPreview(
                id = "tt3", type = "movie", name = "C", imdbRating = "0.0", traktRating = 0.0, traktVotes = 100,
                mdbListRatings = com.velvet.core.model.MdbListRatings(rtCritics = -1, rtAudience = 105, imdb = 0.0, metacritic = -5),
            ),
            MetaPreview(id = "tt4", type = "movie", name = "D", imdbRating = "11.5", traktRating = 12.0, traktVotes = 50),
        )
        missingAndInvalid.forEach { preview ->
            assertEquals("invalid/missing ratings hide all chips for ${preview.id}", emptyList<String>(), preview.toTitle().ratings.chips())
        }
    }

    @Test
    fun originalLanguageResolvesOnlyFromExplicitMetadataAndStreamsCarryAudioLanguages() {
        // 1. MDBList originalLanguage wins over meta language.
        val fromMdbList = MetaItem(
            id = "tt2560140",
            type = "series",
            name = "Anime",
            originalLanguage = "en",
            mdbListRatings = com.velvet.core.model.MdbListRatings(originalLanguage = "ja"),
        ).toTitle()
        assertEquals("ja", fromMdbList.originalLanguage)

        // 2. Meta addon originalLanguage (code or full name) is used when MDBList is absent.
        assertEquals("de", MetaItem(id = "tt0405094", type = "movie", name = "German Film", originalLanguage = "de").toTitle().originalLanguage)
        assertEquals("ja", MetaItem(id = "tt1", type = "series", name = "Anime", originalLanguage = "Japanese").toTitle().originalLanguage)
        assertEquals("no", MetaItem(id = "tt2", type = "movie", name = "Nordic", originalLanguage = "nb").toTitle().originalLanguage)
        assertEquals("no", MetaItem(id = "tt3", type = "movie", name = "Nordic 2", originalLanguage = "Norwegian").toTitle().originalLanguage)

        // 3. Explicit meta language beats country fallbacks; country fallback sets originalLanguageInferred=true.
        val explicitOverCountry = MetaItem(
            id = "tt3a",
            type = "movie",
            name = "Explicit Meta Over Country",
            originalLanguage = "en",
            countryLanguage = "ja",
            mdbListRatings = com.velvet.core.model.MdbListRatings(countryLanguage = "ja"),
        ).toTitle()
        assertEquals("en", explicitOverCountry.originalLanguage)
        assertFalse(explicitOverCountry.originalLanguageInferred)

        val metaCountryFallback = MetaItem(
            id = "tt3b",
            type = "series",
            name = "Meta Country Fallback",
            originalLanguage = null,
            countryLanguage = "ja",
        ).toTitle()
        assertEquals("ja", metaCountryFallback.originalLanguage)
        assertTrue(metaCountryFallback.originalLanguageInferred)

        val mdbCountryFallback = MetaItem(
            id = "tt3c",
            type = "series",
            name = "MDBList Country Fallback",
            originalLanguage = null,
            mdbListRatings = com.velvet.core.model.MdbListRatings(countryLanguage = "ja"),
        ).toTitle()
        assertEquals("ja", mdbCountryFallback.originalLanguage)
        assertTrue(mdbCountryFallback.originalLanguageInferred)

        // Ambiguous full-meta country list suppresses MDBList single-country fallback on Details too,
        // while an explicit MDBList spoken language still wins.
        val ambiguousMetaSuppressesMdbCountry = MetaItem(
            id = "tt3d",
            type = "movie",
            name = "Ambiguous CoProd With MDBList Country",
            originalLanguage = null,
            countryLanguage = null,
            countryMetadataPresent = true,
            mdbListRatings = com.velvet.core.model.MdbListRatings(countryLanguage = "ja"),
        ).toTitle()
        assertNull(ambiguousMetaSuppressesMdbCountry.originalLanguage)
        assertFalse(ambiguousMetaSuppressesMdbCountry.originalLanguageInferred)

        val ambiguousMetaWithExplicitMdb = MetaItem(
            id = "tt3e",
            type = "movie",
            name = "Ambiguous CoProd With Explicit MDBList",
            originalLanguage = null,
            countryLanguage = null,
            countryMetadataPresent = true,
            mdbListRatings = com.velvet.core.model.MdbListRatings(originalLanguage = "ja", countryLanguage = "ja"),
        ).toTitle()
        assertEquals("ja", ambiguousMetaWithExplicitMdb.originalLanguage)
        assertFalse(ambiguousMetaWithExplicitMdb.originalLanguageInferred)

        // Conflicting addon country ("ja") and MDBList country ("en") with no explicit language stays unknown;
        // agreeing countries keep inferred "ja".
        val conflictingCountries = MetaItem(
            id = "tt3f",
            type = "movie",
            name = "Conflicting Addon And MDBList Country",
            originalLanguage = null,
            countryLanguage = "ja",
            countryMetadataPresent = true,
            mdbListRatings = com.velvet.core.model.MdbListRatings(countryLanguage = "en"),
        ).toTitle()
        assertNull(conflictingCountries.originalLanguage)
        assertFalse(conflictingCountries.originalLanguageInferred)

        val agreeingCountries = MetaItem(
            id = "tt3g",
            type = "movie",
            name = "Agreeing Addon And MDBList Country",
            originalLanguage = null,
            countryLanguage = "ja",
            countryMetadataPresent = true,
            mdbListRatings = com.velvet.core.model.MdbListRatings(countryLanguage = "ja"),
        ).toTitle()
        assertEquals("ja", agreeingCountries.originalLanguage)
        assertTrue(agreeingCountries.originalLanguageInferred)

        val ambiguousMdbCountryClearsAddonCountry = MetaItem(
            id = "tt3h",
            type = "movie",
            name = "Ambiguous MDBList Country Clears Addon Fallback",
            originalLanguage = null,
            countryLanguage = "ja",
            countryMetadataPresent = true,
            mdbListRatings = com.velvet.core.model.MdbListRatings(countryLanguage = null, countryMetadataPresent = true),
        ).toTitle()
        assertNull(ambiguousMdbCountryClearsAddonCountry.originalLanguage)
        assertFalse(ambiguousMdbCountryClearsAddonCountry.originalLanguageInferred)

        // 4. Unknown/placeholder metadata stays null.
        assertNull(MetaItem(id = "tt4", type = "movie", name = "Unknown").toTitle().originalLanguage)
        assertNull(MetaItem(id = "tt5", type = "movie", name = "TMDB xx", originalLanguage = "xx").toTitle().originalLanguage)
        assertNull(MetaItem(id = "tt6", type = "movie", name = "Und", originalLanguage = "und").toTitle().originalLanguage)
        assertNull(MetaItem(id = "tt7", type = "movie", name = "Junk", originalLanguage = "not-a-lang").toTitle().originalLanguage)

        // 4. AddonStream.toSourceOption carries conservatively parsed audio languages.
        val rusStream = AddonStream(
            addonId = "torrentio",
            addonName = "Torrentio",
            name = "Torrentio\n4K",
            description = "Audio: RUS | Subtitles: JPN",
            source = StreamSource.RemoteTorrent("a".repeat(40), 0),
        ).toSourceOption(0)
        assertEquals(setOf("ru"), rusStream.languages)

        val jpnStream = AddonStream(
            addonId = "torrentio",
            addonName = "Torrentio",
            name = "Torrentio\n1080p",
            description = "[SubsPlease] Anime - 01 (1080p) [JPN]\n🇯🇵",
            source = StreamSource.RemoteTorrent("b".repeat(40), 0),
        ).toSourceOption(1)
        assertEquals(setOf("ja"), jpnStream.languages)
    }

    @Test
    fun toSourceOptionParsesAudioLanguagesPerFieldNotJoined() {
        val jpnWithSubsDesc = AddonStream(
            addonId = "torrentio",
            addonName = "Torrentio",
            name = "Torrentio\n1080p",
            description = "Show.S01E01\nSubs: EN",
            source = StreamSource.RemoteTorrent("c".repeat(40), 0),
            behaviorHints = com.velvet.core.model.StreamBehaviorHints(filename = "Show.S01E01.1080p.JPN.mkv"),
        ).toSourceOption(0)
        assertEquals(setOf("ja"), jpnWithSubsDesc.languages)

        val rusWithSubsDesc = AddonStream(
            addonId = "torrentio",
            addonName = "Torrentio",
            name = "Torrentio\n4K",
            description = "Show.S01E01\nSubs: EN",
            source = StreamSource.RemoteTorrent("d".repeat(40), 0),
            behaviorHints = com.velvet.core.model.StreamBehaviorHints(filename = "Show.S01E01.2160p.RUS.mkv"),
        ).toSourceOption(1)
        assertEquals(setOf("ru"), rusWithSubsDesc.languages)

        val audioDescWithItFilename = AddonStream(
            addonId = "torrentio",
            addonName = "Torrentio",
            name = "Torrentio\n1080p",
            description = "Movie\nAudio: RUS",
            source = StreamSource.RemoteTorrent("e".repeat(40), 0),
            behaviorHints = com.velvet.core.model.StreamBehaviorHints(filename = "IT.2017.1080p.mkv"),
        ).toSourceOption(2)
        assertEquals(setOf("ru"), audioDescWithItFilename.languages)
    }

    @Test
    fun duplicateSeasonEpisodeVideosAreDeduplicatedConsistentlyWithVideoIdOf() {
        val videos = listOf(
            VideoEpisode(id = "tt9:0:0:a", title = "Special A", season = 0, episode = 0),
            VideoEpisode(id = "tt9:0:0:b", title = "Special B", season = 0, episode = 0),
            VideoEpisode(id = "tt9:0:0:c", title = "Special C", season = 0, episode = 0),
            VideoEpisode(id = "tt9:1:2:first", title = "Episode 2 Cut 1", season = 1, episode = 2),
            VideoEpisode(id = "tt9:1:2:second", title = "Episode 2 Cut 2", season = 1, episode = 2),
            VideoEpisode(id = "tt9:1:1", title = "Pilot", season = 1, episode = 1),
        )
        val meta = MetaItem(id = "tt9", type = "series", name = "Show", videos = videos)
        val key = ContentKey("series", "tt9")

        val specials = episodesOf(videos, 0)
        assertEquals(1, specials.size)
        assertEquals(0, specials.single().number)
        assertEquals("Special A", specials.single().name)
        assertEquals("tt9:0:0:a", videoIdOf(meta, key, 0, 0))

        val season1 = episodesOf(videos, 1)
        assertEquals(listOf(1, 2), season1.map { it.number })
        assertEquals(listOf("Pilot", "Episode 2 Cut 1"), season1.map { it.name })
        assertEquals("tt9:1:2:first", videoIdOf(meta, key, 1, 2))
    }

    @Test
    fun addonStreamRefreshKeySurvivesDirectUrlRotationAndDistinguishesOtherStreams() {
        val v1 = AddonStream(
            addonId = "harbor",
            addonName = "Harbor",
            name = "1080p",
            description = "Release A",
            source = StreamSource.DirectHttp("https://cdn.invalid/file.mp4?token=expired"),
            behaviorHints = StreamBehaviorHints(filename = "movie.1080p.mkv", videoSize = 4_000_000_000L),
        ).toSourceOption(0)
        val v2Reordered = AddonStream(
            addonId = "harbor",
            addonName = "Harbor",
            name = "1080p",
            description = "Release A",
            source = StreamSource.DirectHttp("https://cdn.invalid/file.mp4?token=fresh"),
            behaviorHints = StreamBehaviorHints(filename = "movie.1080p.mkv", videoSize = 4_000_000_000L),
        ).toSourceOption(3)
        val differentRelease = AddonStream(
            addonId = "harbor",
            addonName = "Harbor",
            name = "1080p",
            description = "Release B",
            source = StreamSource.DirectHttp("https://cdn.invalid/other.mp4?token=fresh"),
            behaviorHints = StreamBehaviorHints(filename = "movie.other.mkv", videoSize = 4_000_000_000L),
        ).toSourceOption(0)

        assertEquals(v1.refreshKey, v2Reordered.refreshKey)
        assertEquals(false, v1.refreshKey == differentRelease.refreshKey)
    }

    @Test
    fun duplicateStreamRowsMergeIntoOneOptionWithDeduplicatedSubtitleUnion() {
        val sharedSource = StreamSource.DirectHttp("https://cdn.invalid/movie.mp4?token=v1")
        val subEn = com.velvet.core.model.ExternalSubtitle("sub-en", "eng", "https://subs.invalid/en.srt", label = "English", addonId = "a1")
        val subEnDup = com.velvet.core.model.ExternalSubtitle("sub-en-2", "eng", "https://subs.invalid/en.srt", label = "English Copy", addonId = "a2")
        val subPl = com.velvet.core.model.ExternalSubtitle("sub-pl", "pol", "https://subs.invalid/pl.vtt", label = "Polish", addonId = "a2")
        val row0 = AddonStream(
            addonId = "harbor",
            addonName = "Harbor",
            name = "1080p",
            description = "Release A",
            source = sharedSource,
            subtitles = listOf(subEn),
            behaviorHints = StreamBehaviorHints(filename = "movie.1080p.mkv", videoSize = 4_000_000_000L),
        )
        val row1 = AddonStream(
            addonId = "harbor-subs",
            addonName = "Harbor",
            name = "1080p",
            description = "Release A",
            source = sharedSource,
            subtitles = listOf(subEnDup, subPl),
            behaviorHints = StreamBehaviorHints(filename = "movie.1080p.mkv", videoSize = 4_000_000_000L),
        )
        val other = AddonStream(
            addonId = "other",
            addonName = "Other",
            name = "720p",
            source = StreamSource.DirectHttp("https://cdn.invalid/other.mp4"),
        )

        val options = listOf(row0, row1, other).toSourceOptions()
        assertEquals("two rows sharing one stream merge into one option", 2, options.size)
        assertEquals(listOf("s0", "s1"), options.map { it.id })
        assertEquals(
            "union of subtitles deduplicated by URL keeping order",
            listOf("https://subs.invalid/en.srt", "https://subs.invalid/pl.vtt"),
            options[0].externalSubtitles.map { it.url },
        )

        // Rotated URL of the merged row still carries the same refreshKey.
        val rotated = listOf(
            other,
            row0.copy(source = StreamSource.DirectHttp("https://cdn.invalid/movie.mp4?token=v2")),
            row1.copy(source = StreamSource.DirectHttp("https://cdn.invalid/movie.mp4?token=v2")),
        ).toSourceOptions()
        assertEquals(2, rotated.size)
        assertEquals(1, com.velvet.feature.api.matchRefreshedSourceIndex(options[0], rotated, runtimeMs = 0L))
        assertEquals(
            listOf("https://subs.invalid/en.srt", "https://subs.invalid/pl.vtt"),
            rotated[1].externalSubtitles.map { it.url },
        )
    }

    @Test
    fun duplicateStreamRowsUnionAudioLanguagesAndOutrankUnmarkedHigherResolutionForOriginalLanguage() {
        val shared1080 = StreamSource.RemoteTorrent("f".repeat(40), 0)
        val unmarked4k = AddonStream(
            addonId = "addon-4k",
            addonName = "Addon4K",
            name = "4K HDR10",
            description = "Anime.S01E01.2160p.WEB-DL",
            source = StreamSource.RemoteTorrent("a".repeat(40), 0),
            behaviorHints = StreamBehaviorHints(videoSize = 8_000_000_000L),
        )
        // Row 1 lists the 1080p stream without audio language tags (subtitle-only tag must not count as audio).
        val row1Unmarked = AddonStream(
            addonId = "addon-plain",
            addonName = "PlainAddon",
            name = "1080p",
            description = "Anime.S01E01\nSubs: EN",
            source = shared1080,
            behaviorHints = StreamBehaviorHints(videoSize = 2_000_000_000L),
        )
        // Row 2 lists the exact same 1080p stream and explicitly marks Japanese audio.
        val row2Japanese = AddonStream(
            addonId = "addon-lang",
            addonName = "LangAddon",
            name = "1080p",
            description = "Anime.S01E01\nAudio: JPN",
            source = shared1080,
            behaviorHints = StreamBehaviorHints(videoSize = 2_000_000_000L),
        )

        val options = listOf(unmarked4k, row1Unmarked, row2Japanese).toSourceOptions()
        assertEquals("duplicate 1080p rows merge into one option alongside unmarked 4K", 2, options.size)
        assertEquals(emptySet<String>(), options[0].languages)
        assertEquals("merged 1080p keeps Japanese audio evidence from second row", setOf("ja"), options[1].languages)

        assertEquals(
            "for a Japanese title, merged 1080p with Japanese audio must beat unmarked 4K",
            1,
            com.velvet.feature.api.defaultSourceIndex(options, runtimeMs = 0L, originalLanguage = "ja"),
        )
    }

    @Test
    fun castInfoPrefersTmdbPeopleThenAddonNamesThenNothing() {
        val tmdb = listOf(
            com.velvet.core.model.TmdbCastMember("Ines Vey", "The Surveyor", "/p1.jpg"),
            com.velvet.core.model.TmdbCastMember("Mara Solano", " ", null, guest = true),
        )
        assertEquals(
            com.velvet.feature.api.CastInfo.Credited(
                listOf(
                    com.velvet.feature.api.CastPerson("Ines Vey", "The Surveyor", "https://image.tmdb.org/t/p/w185/p1.jpg"),
                    com.velvet.feature.api.CastPerson("Mara Solano", null, null, guestStar = true),
                ),
            ),
            castInfo(tmdb, listOf("Somebody Else")),
        )
        assertEquals(
            "no TMDB key (null) or TMDB had nobody: addon names, trimmed and de-duplicated",
            com.velvet.feature.api.CastInfo.NamesOnly(listOf("Jonah Hale", "Selin Duret")),
            castInfo(null, listOf(" Jonah Hale ", "", "Selin Duret", "Jonah Hale")),
        )
        assertEquals(com.velvet.feature.api.CastInfo.NamesOnly(listOf("Jonah Hale")), castInfo(emptyList(), listOf("Jonah Hale")))
        assertNull("no metadata at all hides Cast", castInfo(null, emptyList()))
        assertNull(castInfo(emptyList(), listOf(" ", "")))
    }

    @Test
    fun resolveLanguageFromCombinesMetaPreviewAndMdbList() {
        val metaJaCountry = MetaItem(
            id = "tt9000001",
            type = "movie",
            name = "Fixture",
            countryLanguage = "ja",
            countryMetadataPresent = true,
        )
        val previewEnExplicit = MetaPreview(
            id = "tt9000001",
            type = "movie",
            name = "Fixture",
            originalLanguage = "en",
        )
        val previewAmbiguousCountry = MetaPreview(
            id = "tt9000001",
            type = "movie",
            name = "Fixture",
            countryLanguage = null,
            countryMetadataPresent = true,
        )
        val mdbFrExplicit = com.velvet.core.model.MdbListRatings(originalLanguage = "fr", countryLanguage = "ja")
        val mdbJaCountry = com.velvet.core.model.MdbListRatings(countryLanguage = "ja", countryMetadataPresent = true)
        val mdbEnCountry = com.velvet.core.model.MdbListRatings(countryLanguage = "en", countryMetadataPresent = true)
        val mdbAmbiguousCountry = com.velvet.core.model.MdbListRatings(countryLanguage = null, countryMetadataPresent = true)

        assertEquals(
            com.velvet.feature.api.OriginalLanguage.Explicit("fr"),
            resolveLanguageFrom(metaJaCountry, previewEnExplicit, mdbOverride = mdbFrExplicit),
        )
        assertEquals(
            com.velvet.feature.api.OriginalLanguage.Explicit("de"),
            resolveLanguageFrom(metaJaCountry.copy(originalLanguage = "de"), previewEnExplicit),
        )
        assertEquals(
            com.velvet.feature.api.OriginalLanguage.Explicit("en"),
            resolveLanguageFrom(metaJaCountry, previewEnExplicit),
        )
        assertEquals(
            com.velvet.feature.api.OriginalLanguage.Inferred("ja"),
            resolveLanguageFrom(metaJaCountry, preview = null, mdbOverride = mdbJaCountry),
        )
        assertEquals(
            com.velvet.feature.api.OriginalLanguage.Unknown,
            resolveLanguageFrom(metaJaCountry, previewAmbiguousCountry),
        )
        assertEquals(
            com.velvet.feature.api.OriginalLanguage.Unknown,
            resolveLanguageFrom(metaJaCountry, preview = null, mdbOverride = mdbEnCountry),
        )
        assertEquals(
            com.velvet.feature.api.OriginalLanguage.Unknown,
            resolveLanguageFrom(metaJaCountry, preview = null, mdbOverride = mdbAmbiguousCountry),
        )
        assertEquals(
            com.velvet.feature.api.OriginalLanguage.Inferred("ja"),
            resolveLanguageFrom(meta = null, preview = null, mdbOverride = mdbJaCountry),
        )
        assertEquals(
            com.velvet.feature.api.OriginalLanguage.Unknown,
            resolveLanguageFrom(meta = null, preview = null),
        )
    }

    private fun catalog(addonId: String, addonName: String, type: String, id: String, name: String) =
        com.velvet.core.model.CatalogRef(addonId, addonName, "https://addon.example/manifest.json", type, id, name)

    private val traktMovieWatchlist = catalog("org.trakt.example", "Trakt Integration", "movie", "watchlist", "Trakt Watchlist")
    private val traktSeriesCollection = catalog("org.trakt.example", "Trakt Integration", "series", "collection", "Trakt Collection")
    private val traktMovieRecs = catalog("org.trakt.example", "Trakt Integration", "movie", "recommendations", "Trakt Recommendations")
    private val traktSeriesRecs = catalog("org.trakt.example", "Trakt Integration", "series", "recommendations", "Trakt Recommendations")
    private val traktHistory = catalog("org.trakt.example", "Trakt Integration", "movie", "history", "Trakt History")

    @Test
    fun sectionsCallAJellyfinCatalogLibraryAndHideTraktsWatchlistAndCollection() {
        assertEquals("Library", sectionCatalogHeading(catalog("community.example-jellyfin.1", "Server bridge", "movie", "jfmovies", "Jellyfin Movies")))
        assertEquals("Library", sectionCatalogHeading(catalog("some.bridge", "Jellyfin Bridge", "series", "shows", "Home shows")))
        assertEquals("Library", sectionCatalogHeading(catalog("some.bridge", "Bridge", "series", "jfshows", "Jellyfin Shows")))
        assertNull(sectionCatalogHeading(traktMovieWatchlist))
        assertNull(sectionCatalogHeading(traktSeriesCollection))
        assertEquals("Trakt History", sectionCatalogHeading(traktHistory))
        // Only Trakt's watchlist goes: another addon's catalog of that name keeps its row.
        assertEquals("Watchlist", sectionCatalogHeading(catalog("other.addon", "Other", "movie", "watchlist", "Watchlist")))
        assertEquals("Popular", sectionCatalogHeading(catalog("com.linvo.cinemeta", "Cinemeta", "movie", "top", "Popular")))
    }

    @Test
    fun homePutsTraktRecommendationsForMoviesThenSeriesFirstPastTheCapAndNeverTheCollection() {
        val others = (1..12).map { catalog("catalogs.example", "Catalogs", "movie", "c$it", "Catalog $it") }
        val refs = others.take(5) + traktSeriesCollection + traktHistory + others.drop(5) + traktSeriesRecs + traktMovieRecs
        val picked = pickHomeCatalogs(refs, limit = 10)
        assertEquals(listOf(traktMovieRecs, traktSeriesRecs), picked.pinned)
        assertEquals(others.take(5) + traktHistory + others.drop(5).take(4), picked.rest)
        assertFalse(traktSeriesCollection in picked.pinned + picked.rest)
        // Without the recommendation catalogs nothing is pinned and the cap is unchanged.
        assertEquals(HomeCatalogs(emptyList(), others.take(10)), pickHomeCatalogs(others, limit = 10))
    }
}
