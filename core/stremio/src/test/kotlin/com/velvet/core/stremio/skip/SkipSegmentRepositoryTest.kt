package com.velvet.core.stremio.skip

import com.velvet.core.model.skip.ContainerChapter
import com.velvet.core.model.skip.SkipEvidence
import com.velvet.core.model.skip.SkipQuery
import com.velvet.core.model.skip.SkipSegment
import com.velvet.core.model.skip.SkipSegmentType.CREDITS
import com.velvet.core.model.skip.SkipSegmentType.INTRO
import com.velvet.core.model.skip.SkipSegments
import com.velvet.core.model.skip.SkipSource
import com.velvet.core.model.skip.SkipSource.ANI_SKIP
import com.velvet.core.model.skip.SkipSource.CHAPTERS
import com.velvet.core.model.skip.SkipSource.INTRO_DB
import com.velvet.core.model.skip.SkipSource.THE_INTRO_DB
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class SkipSegmentRepositoryTest {
    private val introDb = MockWebServer().apply { start() }
    private val theIntroDb = MockWebServer().apply { start() }
    private val aniSkip = MockWebServer().apply { start() }
    private val kitsu = MockWebServer().apply { start() }
    private val http = OkHttpClient()

    @After
    fun tearDown() {
        introDb.shutdown()
        theIntroDb.shutdown()
        aniSkip.shutdown()
        kitsu.shutdown()
    }

    private fun MockWebServer.respond(code: Int, fixtureName: String? = null) {
        val body = fixtureName?.let { requireNotNull(javaClass.getResource("/skip/$it")).readText() } ?: ""
        enqueue(MockResponse().setResponseCode(code).setBody(body))
    }

    private fun repository(kitsuCache: InMemoryKitsuMalCache = InMemoryKitsuMalCache()) = SkipSegmentRepository(
        listOf(
            TheIntroDbSource(http, theIntroDb.url("v4").toString().trimEnd('/')),
            IntroDbSource(http, introDb.url("").toString().trimEnd('/')),
            AniSkipSource(
                http = http,
                baseUrl = aniSkip.url("v2").toString().trimEnd('/'),
                kitsuResolver = KitsuEdgeMalResolver(
                    http = http,
                    cache = kitsuCache,
                    baseUrl = kitsu.url("api/edge").toString().trimEnd('/'),
                ),
            ),
        ),
    )

    @Test
    fun skipCreditsStopsAtThePostCreditsSceneInTheRecordedMovie() = runBlocking {
        // Recorded movie fixture: TheIntroDB splits the credits around a scene at 7512 s;
        // IntroDB times one credits span to 7540 s, a post-credits scene 7540-7580 s and a
        // mistimed "intro" inside the scene.
        theIntroDb.respond(200, "theintrodb-movie-post-credits.json")
        introDb.respond(200, "introdb-movie-post-credits.json")

        val result = repository().load(SkipQuery("tt0000002", durationMs = 7_600_000))

        assertEquals(
            SkipSegments(
                segments = listOf(SkipSegment(CREDITS, 7_039_000, 7_512_000, THE_INTRO_DB)),
                protectedIntervals = listOf(
                    com.velvet.core.model.skip.ProtectedInterval(7_512_000L, 7_546_000L),
                    com.velvet.core.model.skip.ProtectedInterval(7_540_000L, 7_580_000L),
                ),
            ),
            result,
        )
        assertEquals(0, aniSkip.requestCount)
    }

    @Test
    fun episodeMergesSourcesAndReportsTheFailedOne() = runBlocking {
        theIntroDb.respond(200, "theintrodb-episode.json")
        introDb.respond(200, "introdb-untimed.json")
        aniSkip.respond(500)

        val result = repository().load(
            SkipQuery(
                imdbId = "tt0000001",
                episode = SkipQuery.Episode(1, 1),
                anime = SkipQuery.AnimeEpisode(1, 1),
                durationMs = 1_400_000,
            ),
        )

        assertEquals(
            SkipSegments(
                segments = listOf(
                    SkipSegment(INTRO, 0, 23_346, THE_INTRO_DB),
                    SkipSegment(CREDITS, 1_332_115, 1_400_000, THE_INTRO_DB),
                ),
                failedSources = setOf(ANI_SKIP),
            ),
            result,
        )
    }

    @Test
    fun noCreditsMarkerNeverSkipsTheWholeTitle() = runBlocking {
        // TheIntroDB's "no credits" value (start 0, end null) once became credits over the title.
        theIntroDb.enqueue(MockResponse().setBody("""{"tvdb_id":3,"type":"movie","credits":[{"start_ms":0,"end_ms":null}]}"""))
        introDb.respond(200, "introdb-untimed.json")
        val result = repository().load(SkipQuery("tt0000003", durationMs = 120_000))
        assertEquals(SkipSegments(emptyList()), result)
    }

    @Test
    fun unknownDurationGivesNoSkipsAndAsksNoSource() = runBlocking {
        for (unknown in listOf(0L, -1L, Long.MIN_VALUE + 1)) {
            assertEquals(SkipSegments(emptyList()), repository().load(SkipQuery("tt0000001", SkipQuery.Episode(1, 1), durationMs = unknown)))
        }
        assertEquals(0, theIntroDb.requestCount + introDb.requestCount + aniSkip.requestCount)
    }

    private class GatedSource(
        override val source: SkipSource,
        private val started: MutableList<SkipSource>,
        private val allStarted: CompletableDeferred<Unit>,
        private val evidence: List<SkipEvidence>,
    ) : SkipSegmentSource {
        override suspend fun fetch(query: SkipQuery): List<SkipEvidence> {
            started += source
            if (started.size == 3) allStarted.complete(Unit)
            allStarted.await()
            return evidence
        }
    }

    @Test
    fun sourcesRunInParallel() = runTest {
        // Each source waits until all three have started: run one after another, the first would
        // wait out its timeout and be reported failed.
        val started = mutableListOf<SkipSource>()
        val gate = CompletableDeferred<Unit>()
        val repository = SkipSegmentRepository(
            listOf(
                GatedSource(THE_INTRO_DB, started, gate, emptyList()),
                GatedSource(INTRO_DB, started, gate, listOf(SkipEvidence.Segment(INTRO_DB, INTRO, 10_000, 70_000))),
                GatedSource(ANI_SKIP, started, gate, emptyList()),
            ),
        )
        val result = repository.load(SkipQuery("tt0000001", durationMs = 1_000_000))
        assertEquals(SkipSegments(listOf(SkipSegment(INTRO, 10_000, 70_000, INTRO_DB))), result)
        assertEquals(setOf(THE_INTRO_DB, INTRO_DB, ANI_SKIP), started.toSet())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aSlowSourceTimesOutAndTheOthersStillCount() = runTest {
        val hanging = object : SkipSegmentSource {
            override val source = THE_INTRO_DB
            override suspend fun fetch(query: SkipQuery): List<SkipEvidence> = awaitCancellation()
        }
        val answering = object : SkipSegmentSource {
            override val source = INTRO_DB
            override suspend fun fetch(query: SkipQuery) = listOf(SkipEvidence.Segment(INTRO_DB, CREDITS, 900_000, null))
        }
        val result = SkipSegmentRepository(listOf(hanging, answering), perSourceTimeoutMs = 4_000)
            .load(SkipQuery("tt0000001", durationMs = 1_000_000))
        assertEquals(SkipSegments(listOf(SkipSegment(CREDITS, 900_000, 1_000_000, INTRO_DB)), setOf(THE_INTRO_DB)), result)
        assertEquals(4_000L, testScheduler.currentTime)
    }

    @Test
    fun containerChaptersMergeWithHighestPriorityAndWorkWithoutRemoteIds() = runBlocking {
        val chapters = listOf(
            ContainerChapter.fromMs("Opening", 0, 90_000),
            ContainerChapter.fromMs("Episode", 90_000, 1_200_000),
            ContainerChapter.fromMs("End Credits", 1_200_000, 1_300_000),
            ContainerChapter.fromMs("Post-Credits Scene", 1_300_000, 1_340_000),
        )
        // Without any remote IDs, chapters alone still produce skip segments with zero HTTP requests.
        val chaptersOnly = repository().load(
            SkipQuery(imdbId = null, durationMs = 1_400_000, chapters = chapters),
        )
        assertEquals(
            SkipSegments(
                segments = listOf(
                    SkipSegment(INTRO, 0, 90_000, CHAPTERS),
                    SkipSegment(CREDITS, 1_200_000, 1_300_000, CHAPTERS),
                ),
                protectedIntervals = listOf(
                    com.velvet.core.model.skip.ProtectedInterval(1_300_000L, 1_340_000L),
                ),
            ),
            chaptersOnly,
        )
        assertEquals(0, theIntroDb.requestCount + introDb.requestCount + aniSkip.requestCount)

        // When remote sources also answer, overlapping chapters intersect conservatively with the
        // winning remote span (max start, min end) and their Post-Credits Scene protects remote credits.
        theIntroDb.respond(200, "theintrodb-episode.json")
        introDb.respond(200, "introdb-untimed.json")
        val merged = repository().load(
            SkipQuery(
                imdbId = "tt0000001",
                episode = SkipQuery.Episode(1, 1),
                durationMs = 1_400_000,
                chapters = listOf(
                    ContainerChapter.fromMs("Opening", 5_000, 85_000),
                    ContainerChapter.fromMs("Episode", 85_000, 1_360_000),
                    ContainerChapter.fromMs("Post-Credits Scene", 1_360_000, 1_390_000),
                ),
            ),
        )
        assertEquals(
            SkipSegments(
                segments = listOf(
                    SkipSegment(INTRO, 5_000, 23_346, CHAPTERS),
                    SkipSegment(CREDITS, 1_332_115, 1_360_000, THE_INTRO_DB),
                ),
                protectedIntervals = listOf(
                    com.velvet.core.model.skip.ProtectedInterval(1_360_000L, 1_390_000L),
                ),
            ),
            merged,
        )
    }

    @Test
    fun kitsuEpisodeMapsToMalIdForAniSkipAndReusesCachedMappingAcrossEpisodes() = runBlocking {
        val cache = InMemoryKitsuMalCache()
        val repo = repository(cache)

        kitsu.respond(200, "kitsu-mapping-found.json")
        aniSkip.respond(200, "aniskip-found.json")
        val ep1 = repo.load(
            SkipQuery(
                imdbId = null,
                durationMs = 1_480_155,
                kitsu = SkipQuery.KitsuEpisode(kitsuId = 12L, episode = 1),
            ),
        )
        assertEquals(
            SkipSegments(
                listOf(
                    SkipSegment(INTRO, 57_397, 145_737, ANI_SKIP),
                    SkipSegment(CREDITS, 1_357_923, 1_480_000, ANI_SKIP),
                ),
            ),
            ep1,
        )
        assertEquals("/v2/skip-times/21/1?types=op&types=ed&types=recap&episodeLength=1480", aniSkip.takeRequest().path)
        assertEquals(1, kitsu.requestCount)

        // Episode 2 of the same Kitsu series reuses the cached MAL id (zero extra Kitsu requests).
        aniSkip.respond(200, "aniskip-found.json")
        val ep2 = repo.load(
            SkipQuery(
                imdbId = null,
                durationMs = 1_480_155,
                kitsu = SkipQuery.KitsuEpisode(kitsuId = 12L, episode = 2),
            ),
        )
        assertEquals(2, ep2.segments.size)
        assertEquals("/v2/skip-times/21/2?types=op&types=ed&types=recap&episodeLength=1480", aniSkip.takeRequest().path)
        assertEquals(1, kitsu.requestCount)
    }

    @Test
    fun failedOrEmptyKitsuLookupLeavesOtherSourcesWorkingAndReportsAniSkipState() = runBlocking {
        // Kitsu 500 -> AniSkip reported failed; TheIntroDB still answers.
        theIntroDb.respond(200, "theintrodb-episode.json")
        introDb.respond(200, "introdb-untimed.json")
        kitsu.respond(500)
        val failed = repository().load(
            SkipQuery(
                imdbId = "tt0000001",
                episode = SkipQuery.Episode(1, 1),
                durationMs = 1_400_000,
                kitsu = SkipQuery.KitsuEpisode(kitsuId = 12L, episode = 1),
            ),
        )
        assertEquals(
            SkipSegments(
                segments = listOf(
                    SkipSegment(INTRO, 0, 23_346, THE_INTRO_DB),
                    SkipSegment(CREDITS, 1_332_115, 1_400_000, THE_INTRO_DB),
                ),
                failedSources = setOf(ANI_SKIP),
            ),
            failed,
        )
        assertEquals(0, aniSkip.requestCount)

        // Kitsu empty mapping -> AniSkip empty (not failed); TheIntroDB still answers.
        theIntroDb.respond(200, "theintrodb-episode.json")
        introDb.respond(200, "introdb-untimed.json")
        kitsu.respond(200, "kitsu-mapping-empty.json")
        val empty = repository().load(
            SkipQuery(
                imdbId = "tt0000001",
                episode = SkipQuery.Episode(1, 1),
                durationMs = 1_400_000,
                kitsu = SkipQuery.KitsuEpisode(kitsuId = 99L, episode = 1),
            ),
        )
        assertEquals(
            SkipSegments(
                segments = listOf(
                    SkipSegment(INTRO, 0, 23_346, THE_INTRO_DB),
                    SkipSegment(CREDITS, 1_332_115, 1_400_000, THE_INTRO_DB),
                ),
                failedSources = emptySet(),
            ),
            empty,
        )
        assertEquals(0, aniSkip.requestCount)
    }

    @Test
    fun directMalIdSkipsKitsuLookup() = runBlocking {
        aniSkip.respond(200, "aniskip-found.json")
        val result = repository().load(
            SkipQuery(
                imdbId = null,
                anime = SkipQuery.AnimeEpisode(malId = 1L, episode = 1),
                durationMs = 1_480_155,
                kitsu = SkipQuery.KitsuEpisode(kitsuId = 12L, episode = 1),
            ),
        )
        assertEquals(2, result.segments.size)
        assertEquals(0, kitsu.requestCount)
    }
}
