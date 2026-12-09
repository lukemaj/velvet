package com.velvet.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * Process-lifetime FIFO queue for resume writes. One consumer runs each write to completion before
 * the next, so saves apply in the order they were made on the main thread (pause at 30 s, rewind
 * to 0, leave: Room ends at 0), even though a Room write suspends. An activity's destroy neither
 * cancels nor waits for the last save.
 */
internal object ResumeSaveQueue {
    private val writes = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    init {
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            for (write in writes) runCatching { write() }
        }
    }

    fun enqueue(write: suspend () -> Unit) {
        writes.trySend(write)
    }
}
