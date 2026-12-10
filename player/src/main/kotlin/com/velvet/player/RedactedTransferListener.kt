package com.velvet.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import com.velvet.core.model.HttpTransferSummary
import okhttp3.Interceptor

/** Counts wire HTTP GETs, bytes, and backward Range jumps without ever storing or logging raw URLs/headers. */
@OptIn(UnstableApi::class)
class RedactedTransferListener(private val isExcludedWindow: () -> Boolean) : TransferListener {
    private var totalOpens = 0
    private var excludedOpens = 0
    private var steadyStateOpens = 0
    private var backwardJumps = 0
    private var maxBackwardJumpBytes = 0L
    private var totalBytesTransferred = 0L
    private var networkReads = 0L
    private var lastEndOffsetBytes = -1L
    private val opensPerSeek = mutableListOf<Int>()
    private var rebuilt = false
    private val rebuiltOpensPerExclusion = mutableListOf<Int>()

    @Synchronized
    internal fun onPlayerRebuilt() {
        lastEndOffsetBytes = -1L
        rebuilt = true
        rebuiltOpensPerExclusion.add(0)
    }

    @Synchronized
    internal fun onSeekOrSwitchStarted() {
        (if (rebuilt) rebuiltOpensPerExclusion else opensPerSeek).add(0)
    }

    @Synchronized internal fun opensPerSeek(): List<Int> = opensPerSeek.toList()
    @Synchronized internal fun rebuiltOpensPerExclusion(): List<Int> = rebuiltOpensPerExclusion.toList()
    @Synchronized internal fun networkReads(): Long = networkReads

    fun networkInterceptor(): Interceptor = Interceptor { chain ->
        val req = chain.request()
        recordOpen(isExcludedWindow(), parseRangeStart(req.header("Range")) ?: 0L)
        chain.proceed(req)
    }

    @Synchronized override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
    @Synchronized override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
    @Synchronized override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit

    @Synchronized
    internal fun recordOpen(excluded: Boolean, position: Long) {
        totalOpens++
        if (excluded) {
            val bucket = if (rebuilt) rebuiltOpensPerExclusion else opensPerSeek
            if (bucket.isNotEmpty()) bucket[bucket.lastIndex] = bucket.last() + 1
            excludedOpens++
        } else {
            steadyStateOpens++
            if (lastEndOffsetBytes > 0L && position < lastEndOffsetBytes) {
                backwardJumps++
                maxBackwardJumpBytes = maxOf(maxBackwardJumpBytes, lastEndOffsetBytes - position)
            }
        }
        if (position >= 0L) lastEndOffsetBytes = position
    }

    @Synchronized
    override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
        if (!isNetwork || bytesTransferred <= 0) return
        networkReads++
        totalBytesTransferred += bytesTransferred.toLong()
        if (lastEndOffsetBytes >= 0L) lastEndOffsetBytes += bytesTransferred.toLong()
    }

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
        internal fun parseRangeStart(rangeHeader: String?): Long? {
            if (rangeHeader == null || !rangeHeader.startsWith("bytes=", ignoreCase = true)) return null
            val dash = rangeHeader.indexOf('-', startIndex = 6)
            return if (dash <= 6) null else rangeHeader.substring(6, dash).trim().toLongOrNull()?.takeIf { it >= 0L }
        }
    }
}
