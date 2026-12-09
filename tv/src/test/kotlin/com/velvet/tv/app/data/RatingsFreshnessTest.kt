package com.velvet.tv.app.data

import com.velvet.core.model.MdbListRatings
import com.velvet.core.model.TraktRating
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Verifies [RealData] does not serve stale ratings indefinitely from its in-memory `metas` /
 * `previews` maps, and always delegates freshness to `client.meta` (whose 24 h TTL governs
 * Trakt and MDBList cache expiry).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RatingsFreshnessTest {

    @Test
    fun ratingsAlwaysDelegatesToMetaRepositoryInsteadOfServingStaleInMemoryCopies() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fixture = adapter(backgroundScope, dispatcher)
        var traktCalls = 0
        var mdbCalls = 0
        var currentTrakt = TraktRating(rating = 8.0, votes = 1000, fetchedAtMs = 1_000L)
        var currentMdb = MdbListRatings(rtCritics = 80, rtAudience = 75, imdb = 8.1, metacritic = 70, fetchedAtMs = 5_000L)

        fixture.traktRatingProvider = { _, _ ->
            traktCalls++
            currentTrakt
        }
        fixture.mdbListRatingsProvider = { _, _ ->
            mdbCalls++
            currentMdb
        }
        runCurrent()

        // Prime details (populates RealData's in-memory `metas` map) and fetch initial ratings.
        val titleId = "movie:tt9000001"
        val details = fixture.real.data.titles.details(titleId)
        assertNotNull("fixture must actually populate RealData.metas for $titleId", details)
        val first = fixture.real.data.titles.ratings(titleId)
        assertNotNull(first)
        assertEquals(
            listOf("Trakt 8.0", "Tomatometer 80%", "Popcornmeter 75%", "IMDb 8.1", "Metacritic 70"),
            first!!.chips(),
        )
        assertEquals("earliest original fetch timestamp must be propagated", 1_000L, first.fetchedAtMs)
        assertEquals(1, traktCalls)
        assertEquals(1, mdbCalls)

        // Simulate 24 h TTL expiry in client.meta returning updated Trakt and MDBList scores.
        currentTrakt = TraktRating(rating = 9.1, votes = 5000)
        currentMdb = MdbListRatings(rtCritics = 95, rtAudience = 92, imdb = 8.8, metacritic = 84)

        val refreshed = fixture.real.data.titles.ratings(titleId)
        assertNotNull(refreshed)
        assertEquals(
            "refreshed ratings from client.meta must replace cached in-memory copies",
            listOf("Trakt 9.1", "Tomatometer 95%", "Popcornmeter 92%", "IMDb 8.8", "Metacritic 84"),
            refreshed!!.chips(),
        )
        assertEquals("must call getTraktRating again rather than short-circuiting", 2, traktCalls)
        assertEquals("must call getMdbListRatings again rather than short-circuiting", 2, mdbCalls)
    }

    @Test
    fun playbackDoesNotWaitOnMdbListAndUsesAlreadyCachedOriginalLanguageOnly() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fixture = adapter(backgroundScope, dispatcher)
        var mdbCalls = 0
        val neverReturns = CompletableDeferred<MdbListRatings?>()
        fixture.mdbListRatingsProvider = { _, _ ->
            mdbCalls++
            neverReturns.await()
        }
        runCurrent()

        // Cold playback must complete immediately without calling or waiting on MDBList (0 ms delay).
        val titleId = "movie:tt9000001"
        val startVirtualMs = testScheduler.currentTime
        val cold = fixture.real.data.titles.playback(titleId, null, null)
        assertNotNull(cold)
        assertEquals("playback must not call MDBList", 0, mdbCalls)
        assertEquals("playback must not wait on an MDBList timeout", 0L, testScheduler.currentTime - startVirtualMs)
        assertNull(cold!!.title.originalLanguage)

        // Once Details / Home ratings lookup caches originalLanguage, playback reads it with zero extra MDBList calls.
        fixture.mdbListRatingsProvider = { _, _ ->
            mdbCalls++
            MdbListRatings(originalLanguage = "ja")
        }
        val enriched = fixture.real.data.titles.ratings(titleId)
        assertEquals("ja", enriched?.originalLanguage)
        assertEquals(1, mdbCalls)

        val warm = fixture.real.data.titles.playback(titleId, null, null)
        assertNotNull(warm)
        assertEquals("ja", warm!!.title.originalLanguage)
        assertEquals("warm playback must reuse cached language with zero extra MDBList calls", 1, mdbCalls)
    }

    @Test
    fun playbackPicksUpOriginalLanguageCachedWhileStreamsWereResolving() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fixture = adapter(backgroundScope, dispatcher)
        val titleId = "movie:tt9000001"
        val streamsGate = CompletableDeferred<Unit>()
        fixture.streamsGate = streamsGate
        fixture.mdbListRatingsProvider = { _, _ -> MdbListRatings(originalLanguage = "ja") }
        runCurrent()

        // User presses Play before Details finishes its MDBList language lookup.
        val playbackJob = async { fixture.real.data.titles.playback(titleId, null, null) }
        runCurrent()
        assertFalse("playback should be waiting on streams, not completed yet", playbackJob.isCompleted)
        assertNull("language is not cached yet before Details finishes", fixture.real.data.titles.cachedOriginalLanguage(titleId))

        // While streams are still resolving, Details finishes its ratings/language lookup.
        val rated = fixture.real.data.titles.ratings(titleId)
        assertEquals("ja", rated?.originalLanguage)
        assertEquals("ja", fixture.real.data.titles.cachedOriginalLanguage(titleId))

        // Streams finish: playback must read the latest cached original language after streams resolve.
        streamsGate.complete(Unit)
        val loaded = playbackJob.await()
        assertNotNull(loaded)
        assertEquals("ja", loaded!!.title.originalLanguage)
    }
}
