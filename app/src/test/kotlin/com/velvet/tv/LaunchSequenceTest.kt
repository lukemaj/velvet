package com.velvet.tv

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LaunchSequenceTest {

    @Test
    fun anExplicitOpenDuringTheRelaunchLookupWins() = runTest {
        val sequence = LaunchSequence()
        val started = mutableListOf<String>()
        val lookup = CompletableDeferred<String?>()
        val relaunch = async(start = CoroutineStart.UNDISPATCHED) { sequence.resumeThenStart(lookup = { lookup.await() }, start = { started += "resume:$it" }) }
        sequence.startNow { started += "explicit" }
        lookup.complete("saved-position")

        assertFalse(relaunch.await())
        assertEquals(listOf("explicit"), started)
    }

    @Test
    fun aNewerRelaunchWinsOverAnOlderOne() = runTest {
        val sequence = LaunchSequence()
        val started = mutableListOf<String>()
        val first = CompletableDeferred<String?>()
        val older = async(start = CoroutineStart.UNDISPATCHED) { sequence.resumeThenStart(lookup = { first.await() }, start = { started += "old:$it" }) }
        val newer = sequence.resumeThenStart(lookup = { "new" }, start = { started += "new:$it" })
        first.complete("old")

        assertTrue(newer)
        assertFalse(older.await())
        assertEquals(listOf("new:new"), started)
    }

    @Test
    fun aCurrentRelaunchStartsWithTheSavedState() = runTest {
        val sequence = LaunchSequence()
        var started: String? = null
        assertTrue(sequence.resumeThenStart(lookup = { "saved" }, start = { started = it }))
        assertEquals("saved", started)
    }
}
