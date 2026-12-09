package com.velvet.core.stremio.skip

import com.velvet.core.model.skip.SkipEvidence
import com.velvet.core.model.skip.SkipQuery
import com.velvet.core.model.skip.SkipSegmentType.CREDITS
import com.velvet.core.model.skip.SkipSegmentType.INTRO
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
        val evidence = IntroDbSource(http, base()).fetch(SkipQuery("tt0000001", SkipQuery.Episode(1, 1)))
        assertEquals("/segments?imdb_id=tt0000001&season=1&episode=1", server.takeRequest().path)
        assertEquals(listOf(SkipEvidence.Segment(INTRO_DB, CREDITS, 3_431_000, 3_500_000)), evidence)
    }

    @Test
    fun introDbMovieWithPostCreditsScene() = runBlocking {
        respond(200, "introdb-movie-post-credits.json")
        val evidence = IntroDbSource(http, base()).fetch(SkipQuery("tt0000002"))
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
        assertEquals(emptyList<SkipEvidence>(), source.fetch(SkipQuery("tt0000003", SkipQuery.Episode(1, 1))))
        // Specials (season 0), non-IMDb ids and anime-only queries never reach the network.
        assertEquals(emptyList<SkipEvidence>(), source.fetch(SkipQuery("tt0000003", SkipQuery.Episode(0, 1))))
        assertEquals(emptyList<SkipEvidence>(), source.fetch(SkipQuery("kitsu:1", SkipQuery.Episode(1, 1))))
        assertEquals(emptyList<SkipEvidence>(), source.fetch(SkipQuery(null, anime = SkipQuery.AnimeEpisode(1, 1))))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun introDbErrorsFail() {
        respond(500)
        assertFails { IntroDbSource(http, base()).fetch(SkipQuery("tt0000001")) }
        server.enqueue(MockResponse().setBody("<html>busy</html>"))
        assertFails { IntroDbSource(http, base()).fetch(SkipQuery("tt0000001")) }
    }

    @Test
    fun theIntroDbEpisodeSendsDurationAndReadsOpenEndedSpans() = runBlocking {
        respond(200, "theintrodb-episode.json")
        val evidence = TheIntroDbSource(http, base("v4"))
            .fetch(SkipQuery("tt0000001", SkipQuery.Episode(1, 1), durationMs = 1_400_000))
        assertEquals("/v4/media?imdb_id=tt0000001&season=1&episode=1&duration_ms=1400000", server.takeRequest().path)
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
        val evidence = TheIntroDbSource(http, base("v4")).fetch(SkipQuery("tt0000002"))
        assertEquals("/v4/media?imdb_id=tt0000002", server.takeRequest().path)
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
        assertEquals(emptyList<SkipEvidence>(), TheIntroDbSource(http, base("v4")).fetch(SkipQuery("tt0000003")))
        respond(429)
        assertFails { TheIntroDbSource(http, base("v4")).fetch(SkipQuery("tt0000003")) }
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
        assertEquals(emptyList<SkipEvidence>(), source.fetch(SkipQuery(null, anime = SkipQuery.AnimeEpisode(1, 9999))))
        assertTrue(server.takeRequest().path!!.endsWith("episodeLength=0"))
        assertEquals(emptyList<SkipEvidence>(), source.fetch(SkipQuery("tt0000001", SkipQuery.Episode(1, 1))))
        assertEquals(1, server.requestCount)
    }
}
