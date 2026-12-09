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

    /** Production upper bound for one write. */
    internal const val DEFAULT_WRITE_TIMEOUT_MS = 5_000L

    /** Upper bound for one write (tests shorten it, then restore [DEFAULT_WRITE_TIMEOUT_MS]). */
    @Volatile internal var writeTimeoutMs: Long = DEFAULT_WRITE_TIMEOUT_MS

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
