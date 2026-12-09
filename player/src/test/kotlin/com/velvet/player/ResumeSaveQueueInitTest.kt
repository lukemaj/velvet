package com.velvet.player

import org.junit.Assert.assertEquals
import org.junit.Test

/** Plain JVM (not Robolectric): sees ResumeSaveQueue as freshly initialized, before any test changes it. */
class ResumeSaveQueueInitTest {
    @Test
    fun theWriteTimeoutStartsAtTheProductionValue() {
        assertEquals(5_000L, ResumeSaveQueue.writeTimeoutMs)
    }
}
