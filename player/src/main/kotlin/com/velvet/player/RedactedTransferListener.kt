package com.velvet.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import com.velvet.core.model.HttpTransferSummary
import okhttp3.Interceptor

/**
 * Counts HTTP GET requests sent on the wire (via [networkInterceptor]), byte offsets, and
 * backward Range jumps without ever storing or logging raw URLs, hosts, infoHashes, or headers.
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
    private var rebuilt: Boolean = false
    private val rebuiltOpensPerExclusion = mutableListOf<Int>()

    /**
     * Resets stream-offset tracking on a player rebuild (PCM retry) while keeping all run totals.
     * Subsequent exclusion-window opens are counted in [rebuiltOpensPerExclusion] instead of
     * polluting [opensPerSeek] from the pre-rebuild session.
     */
    @Synchronized
    internal fun onPlayerRebuilt() {
        lastEndOffsetBytes = -1L
        rebuilt = true
        rebuiltOpensPerExclusion.add(0)
    }

    /** Starts counting network opens for a new seek or track switch (spec: <= 1 per seek/switch). */
    @Synchronized
    internal fun onSeekOrSwitchStarted() {
        if (rebuilt) {
            rebuiltOpensPerExclusion.add(0)
        } else {
            opensPerSeek.add(0)
        }
    }

    /** Network opens made during each pre-rebuild seek/switch exclusion window, in seek order. */
    @Synchronized
    internal fun opensPerSeek(): List<Int> = opensPerSeek.toList()

    /**
     * Network opens made during the PCM-retry rebuild exclusion window and any subsequent
     * seek/switch exclusion windows after rebuild, in order.
     */
    @Synchronized
    internal fun rebuiltOpensPerExclusion(): List<Int> = rebuiltOpensPerExclusion.toList()

    /**
     * OkHttp network interceptor that counts every HTTP request actually sent on the wire,
     * including failed opens and OkHttp-internal retries (such as `503` with `Retry-After: 0`
     * or connection-failure retries).
     */
    fun networkInterceptor(): Interceptor = Interceptor { chain ->
        val request = chain.request()
        val position = parseRangeStart(request.header("Range")) ?: 0L
        recordOpen(isExcludedWindow(), position)
        chain.proceed(request)
    }

    @Synchronized
    override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit

    @Synchronized
    override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit

    /** Counts one network open at byte [position]; [excluded] is true inside a seek/switch exclusion. */
    @Synchronized
    internal fun recordOpen(excluded: Boolean, position: Long) {
        totalOpens++
        // Opens inside an exclusion window belong to either the active rebuilt bucket or the active seek.
        if (excluded) {
            if (rebuilt) {
                if (rebuiltOpensPerExclusion.isNotEmpty()) {
                    rebuiltOpensPerExclusion[rebuiltOpensPerExclusion.lastIndex] = rebuiltOpensPerExclusion.last() + 1
                }
            } else if (opensPerSeek.isNotEmpty()) {
                opensPerSeek[opensPerSeek.lastIndex] = opensPerSeek.last() + 1
            }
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
        pcmRetryExclusionOpens = rebuiltOpensPerExclusion.toList(),
    )

    companion object {
        /** Parses the start offset from an HTTP `Range: bytes=<start>-...` header, or null if absent/invalid. */
        internal fun parseRangeStart(rangeHeader: String?): Long? {
            if (rangeHeader == null || !rangeHeader.startsWith("bytes=", ignoreCase = true)) return null
            val dash = rangeHeader.indexOf('-', startIndex = 6)
            if (dash <= 6) return null
            return rangeHeader.substring(6, dash).trim().toLongOrNull()?.takeIf { it >= 0L }
        }
    }
}
