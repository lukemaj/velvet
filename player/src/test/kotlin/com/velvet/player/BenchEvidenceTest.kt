package com.velvet.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BenchEvidenceTest {

    @Test
    fun endOfStreamBeforeTheConfiguredWindowIsNotAComplete() {
        assertFalse(ScoredWindowCoverage.isComplete(coveredMs = 41_000L, windowSec = 90))
        assertFalse(ScoredWindowCoverage.isComplete(coveredMs = -1L, windowSec = 90))
        assertTrue(ScoredWindowCoverage.isComplete(coveredMs = 90_002L, windowSec = 90))
        // Any shortfall fails: 89.8 s of a 90 s window is not complete.
        assertFalse(ScoredWindowCoverage.isComplete(coveredMs = 89_800L, windowSec = 90))
        assertTrue(ScoredWindowCoverage.isComplete(coveredMs = 90_000L, windowSec = 90))
    }

    @Test
    fun opensAreAttributedToEachSeekSoMoreThanOneGetPerSeekIsVisible() {
        val excluded = booleanArrayOf(false)
        val listener = RedactedTransferListener(isExcludedWindow = { excluded[0] })
        listener.recordOpen(excluded = false, position = 0L) // startup open, before any seek
        listener.onSeekOrSwitchStarted()
        listener.recordOpen(excluded = true, position = 1_000L)
        listener.onSeekOrSwitchStarted()
        listener.recordOpen(excluded = true, position = 9_000L)
        listener.recordOpen(excluded = true, position = 9_500L) // second GET for the same seek
        listener.recordOpen(excluded = false, position = 12_000L) // steady open, not a seek open

        assertEquals(listOf(1, 2), listener.opensPerSeek())
        assertEquals(3, listener.snapshot().excludedOpens)
        assertEquals(2, listener.snapshot().steadyStateOpens)
    }

    @Test
    fun failedHttpOpensAreCountedInSeekOpens() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes 1000-1003/2000")
                .setBody("abcd"),
        )
        server.start()
        try {
            val listener = RedactedTransferListener(isExcludedWindow = { true })
            val callFactory = AbortableCallFactory(networkInterceptors = listOf(listener.networkInterceptor()))
            val source = OkHttpDataSource.Factory(callFactory)
                .setTransferListener(listener)
                .createDataSource()
            val spec = DataSpec.Builder()
                .setUri(Uri.parse(server.url("/stream.mkv").toString()))
                .setPosition(1_000L)
                .build()

            listener.onSeekOrSwitchStarted()
            val failed = runCatching { source.open(spec) }.exceptionOrNull()
            assertTrue("first open fails with HTTP 503", failed is HttpDataSource.InvalidResponseCodeException)
            source.close()

            source.open(spec)
            source.close()

            assertEquals("both the failed 503 and succeeded 206 GETs are counted", listOf(2), listener.opensPerSeek())
            assertEquals(2, listener.snapshot().totalOpens)
            assertEquals(2, listener.snapshot().excludedOpens)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun okHttpInternalRetryIsCountedAsASecondGetInSeekOpens() {
        val server = MockWebServer()
        // OkHttp retries 503 + Retry-After: 0 internally within a single Call.execute().
        server.enqueue(
            MockResponse()
                .setResponseCode(503)
                .setHeader("Retry-After", "0"),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes 1000-1003/2000")
                .setBody("abcd"),
        )
        server.start()
        try {
            val listener = RedactedTransferListener(isExcludedWindow = { true })
            val callFactory = AbortableCallFactory(networkInterceptors = listOf(listener.networkInterceptor()))
            val source = OkHttpDataSource.Factory(callFactory)
                .setTransferListener(listener)
                .createDataSource()
            val spec = DataSpec.Builder()
                .setUri(Uri.parse(server.url("/stream.mkv").toString()))
                .setPosition(1_000L)
                .build()

            listener.onSeekOrSwitchStarted()
            source.open(spec)
            source.close()

            assertEquals("OkHttp sent two GETs on the wire", 2, server.requestCount)
            assertEquals("internal retry counts as a second GET in opensPerSeek", listOf(2), listener.opensPerSeek())
            assertEquals(2, listener.snapshot().totalOpens)
            assertEquals(2, listener.snapshot().excludedOpens)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun pcmRetryRebuildDoesNotPollutePriorSeekOpensAndCountsRebuiltExclusionsSeparately() {
        val listener = RedactedTransferListener(isExcludedWindow = { true })
        // Initial player: one seek with 1 open.
        listener.onSeekOrSwitchStarted()
        listener.recordOpen(excluded = true, position = 10_000L)
        assertEquals(listOf(1), listener.opensPerSeek())

        // One-shot PCM retry rebuilds the player: restart exclusion opens 1 GET, then steady open,
        // then two seek/switch exclusions on the rebuilt player (2 GETs and 1 GET).
        listener.onPlayerRebuilt()
        listener.recordOpen(excluded = true, position = 10_000L)
        listener.recordOpen(excluded = false, position = 12_000L)
        listener.onSeekOrSwitchStarted()
        listener.recordOpen(excluded = true, position = 50_000L)
        listener.recordOpen(excluded = true, position = 50_500L)
        listener.onSeekOrSwitchStarted()
        listener.recordOpen(excluded = true, position = 80_000L)

        assertEquals("initial player's seekOpens must not be polluted by rebuilt player", listOf(1), listener.opensPerSeek())
        assertEquals(
            "rebuilt player restart and post-rebuild seeks must be counted separately",
            listOf(1, 2, 1),
            listener.rebuiltOpensPerExclusion(),
        )
        assertEquals(listOf(1, 2, 1), listener.snapshot().pcmRetryExclusionOpens)
    }
}
