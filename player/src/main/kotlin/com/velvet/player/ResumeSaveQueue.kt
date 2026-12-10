package com.velvet.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Process-lifetime FIFO queue for resume writes with per-write timeout and read barrier. */
internal object ResumeSaveQueue {
    private val writes = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    internal const val DEFAULT_WRITE_TIMEOUT_MS = 5_000L
    @Volatile internal var writeTimeoutMs: Long = DEFAULT_WRITE_TIMEOUT_MS

    init {
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            for (write in writes) withTimeoutOrNull(writeTimeoutMs) { runCatching { write() } }
        }
    }

    fun enqueue(write: suspend () -> Unit) { writes.trySend(write) }

    suspend fun <T> afterPendingWrites(read: suspend () -> T): T {
        val barrier = CompletableDeferred<Unit>()
        writes.trySend { barrier.complete(Unit) }
        barrier.await()
        return read()
    }
}
