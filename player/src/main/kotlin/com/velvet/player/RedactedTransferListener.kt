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
    private var lastEndOffsetBytes: Long = -1L

    @Synchronized
    override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
        // Counted on transfer start once HTTP connection actually opens.
    }

    @Synchronized
    override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
        if (!isNetwork) return
        val excluded = isExcludedWindow()
        totalOpens++
        if (excluded) {
            excludedOpens++
        } else {
            steadyStateOpens++
        }
        val position = dataSpec.position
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
        totalBytesTransferred += bytesTransferred.toLong()
        if (lastEndOffsetBytes >= 0L) {
            lastEndOffsetBytes += bytesTransferred.toLong()
        }
    }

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
