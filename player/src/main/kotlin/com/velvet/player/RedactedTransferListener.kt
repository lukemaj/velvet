package com.velvet.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import com.velvet.core.model.HttpTransferSummary

/**
 * Counts HTTP open() calls, byte offsets, and backward Range jumps without ever storing
 * or logging raw URLs, hosts, infoHashes, or headers.
 */
@OptIn(UnstableApi::class)
class RedactedTransferListener(
    private val isExcludedWindow: () -> Boolean,
) : TransferListener {
    private var totalOpens: Int = 0
    private var excludedOpens: Int = 0
    private var steadyStateOpens: Int = 0
    private var backwardJumps: Int = 0
    private var maxBackwardJumpBytes: Long = 0L
    private var totalBytesTransferred: Long = 0L
    /** Network read calls (one per DataSource read that reached the network source). */
    private var networkReads: Long = 0L
    private var lastEndOffsetBytes: Long = -1L
    private val opensPerSeek = mutableListOf<Int>()

    /** Starts counting network opens for a new seek or track switch (spec: <= 1 per seek/switch). */
    @Synchronized
    internal fun onSeekOrSwitchStarted() {
        opensPerSeek.add(0)
    }

    /** Network opens made during each seek/switch exclusion window, in seek order. */
    @Synchronized
    internal fun opensPerSeek(): List<Int> = opensPerSeek.toList()

    @Synchronized
    override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
        // Count every network open attempt, including opens that fail with HTTP 5xx or timeout
        // before onTransferStart() fires, so retried seeks cannot hide extra GETs.
        if (!isNetwork) return
        recordOpen(isExcludedWindow(), dataSpec.position)
    }

    @Synchronized
    override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit

    /** Counts one network open at byte [position]; [excluded] is true inside a seek/switch exclusion. */
    @Synchronized
    internal fun recordOpen(excluded: Boolean, position: Long) {
        totalOpens++
        // Opens inside a seek/switch exclusion belong to that seek; steady opens are counted separately.
        if (excluded && opensPerSeek.isNotEmpty()) {
            opensPerSeek[opensPerSeek.lastIndex] = opensPerSeek.last() + 1
        }
        if (excluded) {
            excludedOpens++
        } else {
            steadyStateOpens++
        }
        if (!excluded && lastEndOffsetBytes > 0L && position < lastEndOffsetBytes) {
            val delta = lastEndOffsetBytes - position
            backwardJumps++
            if (delta > maxBackwardJumpBytes) {
                maxBackwardJumpBytes = delta
            }
        }
        if (position >= 0L) {
            lastEndOffsetBytes = position
        }
    }

    @Synchronized
    override fun onBytesTransferred(
        source: DataSource,
        dataSpec: DataSpec,
        isNetwork: Boolean,
        bytesTransferred: Int,
    ) {
        if (!isNetwork || bytesTransferred <= 0) return
        networkReads++
        totalBytesTransferred += bytesTransferred.toLong()
        if (lastEndOffsetBytes >= 0L) {
            lastEndOffsetBytes += bytesTransferred.toLong()
        }
    }

    @Synchronized
    internal fun networkReads(): Long = networkReads

    @Synchronized
    override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit

    @Synchronized
    fun snapshot(): HttpTransferSummary = HttpTransferSummary(
        totalOpens = totalOpens,
        excludedOpens = excludedOpens,
        steadyStateOpens = steadyStateOpens,
        backwardJumps = backwardJumps,
        maxBackwardJumpBytes = maxBackwardJumpBytes,
        totalBytesTransferred = totalBytesTransferred,
    )
}
