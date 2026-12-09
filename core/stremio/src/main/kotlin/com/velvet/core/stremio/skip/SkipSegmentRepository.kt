package com.velvet.core.stremio.skip

import com.velvet.core.model.skip.KitsuMalCache
import com.velvet.core.model.skip.SkipEvidence
import com.velvet.core.model.skip.SkipQuery
import com.velvet.core.model.skip.SkipSegmentMerger
import com.velvet.core.model.skip.SkipSegments
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient

/**
 * Asks every source at once, each under its own [perSourceTimeoutMs], combines container chapters
 * from [SkipQuery.chapters], and merges all answers with [SkipSegmentMerger]. A source that times
 * out or throws [SkipSourceException] is reported in [SkipSegments.failedSources] and the others
 * still count.
 */
class SkipSegmentRepository(
    private val sources: List<SkipSegmentSource>,
    private val perSourceTimeoutMs: Long = 4_000L,
) {
    suspend fun load(query: SkipQuery): SkipSegments = coroutineScope {
        if (!query.isDurationKnown) return@coroutineScope SkipSegments(emptyList())
        val chapterEvidence = SkipSegmentMerger.chapterEvidence(query.chapters, query.durationMs)
        val results = sources.map { source ->
            async { source.source to fetchOrNull(source, query) }
        }.awaitAll()
        val evidence = chapterEvidence + results.flatMap { (_, found) -> found.orEmpty() }
        SkipSegments(
            segments = SkipSegmentMerger.merge(evidence, query.durationMs),
            failedSources = results.filter { (_, found) -> found == null }.map { it.first }.toSet(),
            protectedStartsMs = SkipSegmentMerger.protectedSceneStartsMs(evidence),
        )
    }

    private suspend fun fetchOrNull(source: SkipSegmentSource, query: SkipQuery): List<SkipEvidence>? =
        try {
            withTimeout(perSourceTimeoutMs) { source.fetch(query) }
        } catch (e: TimeoutCancellationException) {
            null
        } catch (e: SkipSourceException) {
            null
        }

    companion object {
        /** IntroDB, TheIntroDB and AniSkip (with cached Kitsu-to-MAL mapping) over [http]; none needs a key. */
        fun withPublicSources(
            http: OkHttpClient,
            kitsuMalCache: KitsuMalCache? = null,
        ): SkipSegmentRepository =
            SkipSegmentRepository(
                listOf(
                    TheIntroDbSource(http),
                    IntroDbSource(http),
                    AniSkipSource(
                        http = http,
                        kitsuResolver = KitsuEdgeMalResolver(
                            http = http,
                            cache = kitsuMalCache ?: InMemoryKitsuMalCache(),
                        ),
                    ),
                ),
            )
    }
}
