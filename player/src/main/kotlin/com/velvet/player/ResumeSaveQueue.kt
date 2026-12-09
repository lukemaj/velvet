package com.velvet.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Process-lifetime FIFO queue for resume writes. One consumer runs each write to completion before
 * the next, so saves apply in the order they were made on the main thread (pause at 30 s, rewind
 * to 0, leave: Room ends at 0), even though a Room write suspends. An activity's destroy neither
 * cancels nor waits for the last save. A stuck write is abandoned after [writeTimeoutMs] so later
 * saves still run. Reads that must see the latest save go through [afterPendingWrites].
 */
internal object ResumeSaveQueue {
    private val writes = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    /** Upper bound for one write (tests shorten it). */
    @Volatile internal var writeTimeoutMs: Long = 5_000L

    init {
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            for (write in writes) {
                withTimeoutOrNull(writeTimeoutMs) { runCatching { write() } }
            }
        }
    }

    fun enqueue(write: suspend () -> Unit) {
        writes.trySend(write)
    }

    /** Runs [read] once every write queued before this call has finished (or timed out). */
    suspend fun <T> afterPendingWrites(read: suspend () -> T): T {
        val barrier = CompletableDeferred<Unit>()
        writes.trySend { barrier.complete(Unit) }
        barrier.await()
        return read()
    }
}
