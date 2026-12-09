package com.velvet.core.stremio.skip

import com.velvet.core.model.skip.SkipEvidence
import com.velvet.core.model.skip.SkipQuery
import com.velvet.core.model.skip.SkipSegmentType.CREDITS
import com.velvet.core.model.skip.SkipSegmentType.INTRO
import com.velvet.core.model.skip.SkipSegmentType.PREVIEW
import com.velvet.core.model.skip.SkipSegmentType.RECAP
import com.velvet.core.model.skip.SkipSource.ANI_SKIP
import com.velvet.core.model.skip.SkipSource.INTRO_DB
import com.velvet.core.model.skip.SkipSource.THE_INTRO_DB
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Bodies under `resources/skip/` are responses recorded from the public read endpoints on
 * 2026-12-09, with media ids and skip ids replaced by placeholders; timestamps are as served.
 */
class SkipSegmentSourcesTest {
    private val server = MockWebServer().apply { start() }
    private val http = OkHttpClient()

    @After
    fun tearDown() = server.shutdown()

    private fun fixture(name: String): String =
        requireNotNull(javaClass.getResource("/skip/$name")) { "missing fixture $name" }.readText()

    private fun respond(code: Int, fixtureName: String? = null) {
        server.enqueue(MockResponse().setResponseCode(code).setBody(fixtureName?.let { fixture(it) } ?: ""))
    }

    private fun base(path: String = "") = server.url(path).toString().trimEnd('/')

    private fun assertFails(block: suspend () -> Unit) = runBlocking {
        try {
            block()
            fail("expected SkipSourceException")
        } catch (expected: SkipSourceException) {
        }
    }

    @Test
    fun introDbEpisode() = runBlocking {
        respond(200, "introdb-episode.json")
        val evidence = IntroDbSource(http, base()).fetch(SkipQuery("tt0000001", SkipQuery.Episode(1, 1), durationMs = 3_600_000))
        assertEquals("/segments?imdb_id=tt0000001&season=1&episode=1", server.takeRequest().path)
        assertEquals(listOf(SkipEvidence.Segment(INTRO_DB, CREDITS, 3_431_000, 3_500_000)), evidence)
    }

    @Test
    fun introDbMovieWithPostCreditsScene() = runBlocking {
        respond(200, "introdb-movie-post-credits.json")
        val evidence = IntroDbSource(http, base()).fetch(SkipQuery("tt0000002", durationMs = 7_600_000))
        assertEquals("/segments?imdb_id=tt0000002&is_movie=true", server.takeRequest().path)
        assertEquals(
            listOf(
                SkipEvidence.Segment(INTRO_DB, INTRO, 7_512_000, 7_545_000),
                SkipEvidence.Segment(INTRO_DB, CREDITS, 7_038_000, 7_540_000),
                SkipEvidence.ProtectedScene(INTRO_DB, 7_540_000, 7_580_000),
            ),
            evidence,
        )
    }

    @Test
    fun introDbUntimedEpisodeAndQueriesItCannotServe() = runBlocking {
        respond(200, "introdb-untimed.json")
        val source = IntroDbSource(http, base())
        assertEquals(emptyList<SkipEvidence>(), source.fetch(SkipQuery("tt0000003", SkipQuery.Episode(1, 1), durationMs = 1_400_000)))
        // Specials (season 0), non-IMDb ids and anime-only queries never reach the network.
        assertEquals(emptyList<SkipEvidence>(), source.fetch(SkipQuery("tt0000003", SkipQuery.Episode(0, 1), durationMs = 1_400_000)))
        assertEquals(emptyList<SkipEvidence>(), source.fetch(SkipQuery("kitsu:1", SkipQuery.Episode(1, 1), durationMs = 1_400_000)))
        assertEquals(emptyList<SkipEvidence>(), source.fetch(SkipQuery(null, anime = SkipQuery.AnimeEpisode(1, 1), durationMs = 1_400_000)))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun introDbErrorsFail() {
        respond(500)
        assertFails { IntroDbSource(http, base()).fetch(SkipQuery("tt0000001", durationMs = 1_400_000)) }
        server.enqueue(MockResponse().setBody("<html>busy</html>"))
        assertFails { IntroDbSource(http, base()).fetch(SkipQuery("tt0000001", durationMs = 1_400_000)) }
    }

    @Test
    fun theIntroDbEpisodeSendsDurationAndReadsOpenEndedSpans() = runBlocking {
        respond(200, "theintrodb-episode.json")
        val evidence = TheIntroDbSource(http, base("v4"))
            .fetch(SkipQuery("tt0000001", SkipQuery.Episode(1, 1), durationMs = 1_400_000))
        assertEquals("/v4/media?imdb_id=tt0000001&season=1&episode=1&duration_ms=1400000&details=true", server.takeRequest().path)
        assertEquals(
            listOf(
                SkipEvidence.Segment(THE_INTRO_DB, INTRO, null, 23_346),
                SkipEvidence.Segment(THE_INTRO_DB, CREDITS, 1_332_115, null),
            ),
            evidence,
        )
    }

    @Test
    fun theIntroDbMovieSplitCredits() = runBlocking {
        respond(200, "theintrodb-movie-post-credits.json")
        val evidence = TheIntroDbSource(http, base("v4")).fetch(SkipQuery("tt0000002", durationMs = 7_600_000))
        assertEquals("/v4/media?imdb_id=tt0000002&duration_ms=7600000&details=true", server.takeRequest().path)
        assertEquals(
            listOf(
                SkipEvidence.Segment(THE_INTRO_DB, CREDITS, 7_039_000, 7_512_000),
                SkipEvidence.Segment(THE_INTRO_DB, CREDITS, 7_546_000, 7_561_000),
            ),
            evidence,
        )
    }

    @Test
    fun theIntroDbNotFoundIsEmptyAndRateLimitFails() = runBlocking {
        respond(404, "theintrodb-not-found.json")
        assertEquals(emptyList<SkipEvidence>(), TheIntroDbSource(http, base("v4")).fetch(SkipQuery("tt0000003", durationMs = 1_400_000)))
        respond(429)
        assertFails { TheIntroDbSource(http, base("v4")).fetch(SkipQuery("tt0000003", durationMs = 1_400_000)) }
    }

    @Test
    fun aniSkipFoundAskOnlyForPureOpeningEndingAndRecap() = runBlocking {
        respond(200, "aniskip-found.json")
        val evidence = AniSkipSource(http, base("v2"))
            .fetch(SkipQuery(null, anime = SkipQuery.AnimeEpisode(1, 1), durationMs = 1_480_155))
        assertEquals("/v2/skip-times/1/1?types=op&types=ed&types=recap&episodeLength=1480", server.takeRequest().path)
        assertEquals(
            listOf(
                SkipEvidence.Segment(ANI_SKIP, INTRO, 57_397, 145_737),
                SkipEvidence.Segment(ANI_SKIP, CREDITS, 1_357_923, 1_480_000),
            ),
            evidence,
        )
    }

    @Test
    fun aniSkipNotFoundAndNonAnimeQueries() = runBlocking {
        respond(404, "aniskip-not-found.json")
        val source = AniSkipSource(http, base("v2"))
        assertEquals(emptyList<SkipEvidence>(), source.fetch(SkipQuery(null, anime = SkipQuery.AnimeEpisode(1, 9999), durationMs = 1_400_000)))
        assertTrue(server.takeRequest().path!!.endsWith("episodeLength=1400"))
        assertEquals(emptyList<SkipEvidence>(), source.fetch(SkipQuery("tt0000001", SkipQuery.Episode(1, 1), durationMs = 1_400_000)))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun theIntroDbAbsenceMarkersAndMissingRequiredEndsAreNotSegments() = runBlocking {
        // Per the v4 Timestamp schema: 0 end for intro/recap, 0 start for credits/preview, or both 0
        // means "no segment"; intro/recap need an end, credits/preview a start.
        server.enqueue(
            MockResponse().setBody(
                """{"tvdb_id":1,"type":"movie",
                "intro":[{"start_ms":null,"end_ms":0},{"start_ms":5000,"end_ms":null}],
                "recap":[{"start_ms":0,"end_ms":30000}],
                "credits":[{"start_ms":0,"end_ms":null},{"start_ms":null,"end_ms":110000},{"start_ms":0,"end_ms":0}],
                "preview":[{"start_ms":0,"end_ms":0},{"start_ms":100000,"end_ms":0}]}""",
            ),
        )
        val evidence = TheIntroDbSource(http, base("v4")).fetch(SkipQuery("tt0000004", durationMs = 120_000))
        assertEquals(listOf(SkipEvidence.Segment(THE_INTRO_DB, RECAP, null, 30_000)), evidence)
    }

    @Test
    fun theIntroDbAnswerForAnotherCutIsDropped() = runBlocking {
        val body = """{"tvdb_id":2,"type":"movie","group_duration_ms":7200000,"credits":[{"start_ms":7039000,"end_ms":null,"confidence":0.9,"submission_count":4}]}"""
        server.enqueue(MockResponse().setBody(body))
        // The extended cut is 6 minutes longer: the service fell back to its most submitted cut.
        assertEquals(listOf(SkipEvidence.OtherCut(THE_INTRO_DB)), TheIntroDbSource(http, base("v4")).fetch(SkipQuery("tt0000002", durationMs = 7_560_000)))
        server.enqueue(MockResponse().setBody(body))
        assertEquals(
            listOf(SkipEvidence.Segment(THE_INTRO_DB, CREDITS, 7_039_000, null)),
            TheIntroDbSource(http, base("v4")).fetch(SkipQuery("tt0000002", durationMs = 7_210_000)),
        )
    }

    @Test
    fun aNonNumericEndDropsTheSpanInsteadOfRunningToTheEnd() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"tvdb_id":1,"type":"tv","credits":[{"start_ms":1300000,"end_ms":"soon"},{"start_ms":1310000,"end_ms":1.5e3}],
                "preview":[{"start_ms":"x","end_ms":null},{"start_ms":1350000,"end_ms":null},{"start_ms":1360000}]}""",
            ),
        )
        val evidence = TheIntroDbSource(http, base("v4")).fetch(SkipQuery("tt0000007", SkipQuery.Episode(1, 1), durationMs = 1_400_000))
        // A string end and a fractional end are dropped; JSON null and an absent end mean the end of media.
        assertEquals(
            listOf(SkipEvidence.Segment(THE_INTRO_DB, PREVIEW, 1_350_000, null), SkipEvidence.Segment(THE_INTRO_DB, PREVIEW, 1_360_000, null)),
            evidence,
        )
    }

    @Test
    fun malformedIntroAndRecapStartsDropTheSpan() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"tvdb_id":1,"type":"tv",
                "intro":[{"start_ms":"x","end_ms":20000},{"start_ms":-1,"end_ms":30000},{"start_ms":1000,"end_ms":40000}],
                "recap":[{"start_ms":-2000,"end_ms":15000},{"start_ms":"later","end_ms":15000},{"start_ms":null,"end_ms":12000}]}""",
            ),
        )
        val evidence = TheIntroDbSource(http, base("v4")).fetch(SkipQuery("tt0000008", SkipQuery.Episode(1, 1), durationMs = 1_400_000))
        assertEquals(
            listOf(SkipEvidence.Segment(THE_INTRO_DB, INTRO, 1_000, 40_000), SkipEvidence.Segment(THE_INTRO_DB, RECAP, null, 12_000)),
            evidence,
        )
    }

    @Test
    fun aniSkipNonFiniteTimesDropTheResult() = runBlocking {
        // 1e400 parses to infinity: without the finite check the end would become Long.MAX_VALUE.
        server.enqueue(MockResponse().setBody("""{"found":true,"results":[{"interval":{"startTime":10,"endTime":1e400},"skipType":"op"},{"interval":{"startTime":20,"endTime":80},"skipType":"recap"}]}"""))
        assertEquals(
            listOf(SkipEvidence.Segment(ANI_SKIP, RECAP, 20_000, 80_000)),
            AniSkipSource(http, base("v2")).fetch(SkipQuery(null, anime = SkipQuery.AnimeEpisode(1, 1), durationMs = 1_400_000)),
        )
    }

    @Test
    fun malformedSpansAreDroppedAtTheSource() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"tvdb_id":1,"type":"tv",
                "intro":[{"start_ms":-5000,"end_ms":20000},{"start_ms":30000,"end_ms":25000}],
                "recap":[{"start_ms":0,"end_ms":15000}],
                "credits":[{"start_ms":1500000,"end_ms":null}],
                "preview":[{"start_ms":1300000,"end_ms":1390000}]}""",
            ),
        )
        val tidb = TheIntroDbSource(http, base("v4")).fetch(SkipQuery("tt0000006", SkipQuery.Episode(1, 1), durationMs = 1_400_000))
        // Negative start, end before start and a start beyond the 1400 s media are dropped.
        assertEquals(
            listOf(SkipEvidence.Segment(THE_INTRO_DB, RECAP, null, 15_000), SkipEvidence.Segment(THE_INTRO_DB, PREVIEW, 1_300_000, 1_390_000)),
            tidb,
        )
        server.enqueue(
            MockResponse().setBody(
                """{"imdb_id":"tt0000006","intro":{"start_ms":-1,"end_ms":50000},"recap":{"start_ms":9000,"end_ms":9000},
                "outro":{"start_ms":1500000,"end_ms":1600000},"post_credits":{"start_ms":1380000,"end_ms":1000}}""",
            ),
        )
        val introDb = IntroDbSource(http, base()).fetch(SkipQuery("tt0000006", SkipQuery.Episode(1, 1), durationMs = 1_400_000))
        assertEquals(listOf(SkipEvidence.ProtectedScene(INTRO_DB, 1_380_000, null)), introDb)
        server.enqueue(MockResponse().setBody("""{"found":true,"results":[{"interval":{"startTime":-3,"endTime":80},"skipType":"op"},{"interval":{"startTime":1500,"endTime":1600},"skipType":"ed"}]}"""))
        assertEquals(emptyList<SkipEvidence>(), AniSkipSource(http, base("v2")).fetch(SkipQuery(null, anime = SkipQuery.AnimeEpisode(1, 1), durationMs = 1_400_000)))
    }

    @Test
    fun malformedAniSkipIntervalsAreDroppedNotFatal() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"found":true,"statusCode":200,"results":[
                {"interval":{"startTime":"NaN","endTime":10},"skipType":"op"},
                {"interval":{"startTime":5},"skipType":"recap"},
                {"interval":{"startTime":20,"endTime":10},"skipType":"op"},
                {"interval":{"startTime":1357.923,"endTime":1480},"skipType":"ed"}]}""",
            ),
        )
        val evidence = AniSkipSource(http, base("v2")).fetch(SkipQuery(null, anime = SkipQuery.AnimeEpisode(1, 1), durationMs = 1_400_000))
        assertEquals(listOf(SkipEvidence.Segment(ANI_SKIP, CREDITS, 1_357_923, 1_480_000)), evidence)
    }

    @Test
    fun introDbSpanMissingAnEndIsIgnored() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"imdb_id":"tt0000005","media_type":"tv","intro":{"start_ms":1000,"end_ms":null},"recap":null,
                "outro":{"start_ms":3431000,"end_ms":3500000},"post_credits":{"start_ms":null,"end_ms":null}}""",
            ),
        )
        val evidence = IntroDbSource(http, base()).fetch(SkipQuery("tt0000005", SkipQuery.Episode(1, 1), durationMs = 3_600_000))
        assertEquals(listOf(SkipEvidence.Segment(INTRO_DB, CREDITS, 3_431_000, 3_500_000)), evidence)
    }

    @Test
    fun nineDigitImdbIdsAreAcceptedByBothImdbSources() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"imdb_id":"tt100000001","media_type":"movie","intro":{"start_ms":1000,"end_ms":20000}}""",
            ),
        )
        server.enqueue(
            MockResponse().setBody(
                """{"tvdb_id":1,"type":"movie","intro":[{"start_ms":1000,"end_ms":20000}]}""",
            ),
        )
        assertEquals(
            listOf(SkipEvidence.Segment(INTRO_DB, INTRO, 1_000, 20_000)),
            IntroDbSource(http, base()).fetch(SkipQuery("tt100000001", durationMs = 120_000)),
        )
        assertEquals(
            listOf(SkipEvidence.Segment(THE_INTRO_DB, INTRO, 1_000, 20_000)),
            TheIntroDbSource(http, base("v4")).fetch(SkipQuery("tt100000001", durationMs = 120_000)),
        )
    }
}
