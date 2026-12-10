package com.velvet.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackSessionFlowsTest {

    @Test
    fun stopDuringTheRoomWriteKeepsRecoveryFromPreparingTheReleasedPlayer() = runTest {
        val guard = PlaybackSessionGuard()
        val token = guard.begin()
        val applied = mutableListOf<String>()
        val flow = ExpiredUrlRecoveryFlow(
            guard = guard,
            savedPosition = { 16_000L },
            resolveUrl = { "fresh" },
            persist = { _, _ -> guard.end() }, // onStop() lands while the Room write is suspended
            apply = { url, _ -> applied.add(url); true },
        )
        assertFalse(flow.run(token))
        assertTrue(applied.isEmpty())
    }

    @Test
    fun recoveryAppliesTheFreshUrlAtTheSavedPositionWhenStillCurrent() = runTest {
        val guard = PlaybackSessionGuard()
        val token = guard.begin()
        val applied = mutableListOf<Pair<String, Long>>()
        val flow = ExpiredUrlRecoveryFlow(guard, { 16_000L }, { "fresh" }, { _, _ -> }, { u, p -> applied.add(u to p); true })
        assertTrue(flow.run(token))
        assertEquals(listOf("fresh" to 16_000L), applied)
    }

    @Test
    fun aNewerStartWhileTheOldOneAwaitsItsResumeLookupWinsAlone() = runTest {
        val guard = PlaybackSessionGuard()
        val built = mutableListOf<String>()
        val lookupA = CompletableDeferred<Long?>()
        val resolved = mutableListOf<String>()
        val tokenA = guard.begin()
        val a = async {
            StartFlow(guard, { lookupA.await() }, { resolved.add("A"); "url-A" }, { url, _ -> built.add(url) }).run(tokenA)
        }
        // Request B starts while A is suspended in its Room lookup.
        val tokenB = guard.begin()
        val b = StartFlow<Long>(guard, { null }, { "url-B" }, { url, _ -> built.add(url) }).run(tokenB)
        lookupA.complete(0L)

        assertTrue(b)
        assertFalse(a.await())
        assertEquals(listOf("url-B"), built)
        // The superseded request must not even resolve (no server POST /create for it).
        assertTrue(resolved.isEmpty())
    }

    @Test
    fun aStopWhileResolvingPreventsTheBuild() = runTest {
        val guard = PlaybackSessionGuard()
        val token = guard.begin()
        val built = mutableListOf<String>()
        val ok = StartFlow<Long>(guard, { null }, { guard.end(); "url" }, { url, _ -> built.add(url) }).run(token)
        assertFalse(ok)
        assertTrue(built.isEmpty())
    }

    @Test
    fun aStopWhileReadingTheSavedPositionAbandonsRecoveryBeforeResolving() = runTest {
        val guard = PlaybackSessionGuard()
        val token = guard.begin()
        val calls = mutableListOf<String>()
        val flow = ExpiredUrlRecoveryFlow(
            guard = guard,
            savedPosition = { guard.end(); 16_000L },
            resolveUrl = { calls += "resolve"; "fresh" },
            persist = { _, _ -> calls += "persist" },
            apply = { _, _ -> calls += "apply"; true },
        )
        assertFalse(flow.run(token))
        assertTrue(calls.isEmpty())
    }

    @Test
    fun aStopWhileResolvingAbandonsRecoveryBeforePersisting() = runTest {
        val guard = PlaybackSessionGuard()
        val token = guard.begin()
        val calls = mutableListOf<String>()
        val flow = ExpiredUrlRecoveryFlow(
            guard = guard,
            savedPosition = { 16_000L },
            resolveUrl = { guard.end(); "fresh" },
            persist = { _, _ -> calls += "persist" },
            apply = { _, _ -> calls += "apply"; true },
        )
        assertFalse(flow.run(token))
        assertTrue(calls.isEmpty())
    }

    @Test
    fun applyingToAReplacedPlayerIsReportedAsAbandoned() = runTest {
        val guard = PlaybackSessionGuard()
        val token = guard.begin()
        val flow = ExpiredUrlRecoveryFlow(guard, { 16_000L }, { "fresh" }, { _, _ -> }, { _, _ -> false })
        assertFalse(flow.run(token))
    }

    @Test
    fun startFlowRunsResumeLookupAndUrlResolutionConcurrently() = runTest {
        val guard = PlaybackSessionGuard()
        val token = guard.begin()
        val resumeStarted = CompletableDeferred<Unit>()
        val resolveStarted = CompletableDeferred<Unit>()
        val built = mutableListOf<Pair<String, Long?>>()

        val ok = StartFlow(
            guard = guard,
            lookupResume = {
                resumeStarted.complete(Unit)
                resolveStarted.await()
                42_000L
            },
            resolveUrl = {
                resolveStarted.complete(Unit)
                resumeStarted.await()
                "https://stream.invalid/video.mkv"
            },
            build = { url, pos -> built += url to pos },
        ).run(token)

        assertTrue(ok)
        assertEquals(listOf("https://stream.invalid/video.mkv" to 42_000L), built)
    }
}
