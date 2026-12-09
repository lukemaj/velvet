package com.velvet.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener

/**
 * Serves small reads from a read-ahead buffer filled in large chunks from [upstream]. Extractors
 * read element headers a few bytes at a time (Matroska Cues: about one byte per call); without
 * this every one of those is a full HTTP data source read with its transfer callbacks.
 */
@OptIn(UnstableApi::class)
internal class ReadAheadDataSource(
    private val upstream: DataSource,
    chunkBytes: Int = DEFAULT_CHUNK_BYTES,
    private val onReset: (() -> Unit)? = null,
) : DataSource {
    private val buffer = ByteArray(chunkBytes)
    private var start = 0
    private var end = 0

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        // A new request never serves bytes buffered from a previous one.
        start = 0
        end = 0
        onReset?.invoke()
        return upstream.open(dataSpec)
    }

    override fun read(target: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (start == end) {
            // Large reads bypass the buffer; small ones refill it with one upstream read.
            if (length >= buffer.size) return upstream.read(target, offset, length)
            val n = upstream.read(buffer, 0, buffer.size)
            if (n == C.RESULT_END_OF_INPUT) return C.RESULT_END_OF_INPUT
            start = 0
            end = n
        }
        val n = minOf(length, end - start)
        System.arraycopy(buffer, start, target, offset, n)
        start += n
        return n
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        // Buffered bytes belong to the closed request: a reopen (seek) must not serve them.
        start = 0
        end = 0
        onReset?.invoke()
        upstream.close()
    }

    class Factory(private val upstream: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = ReadAheadDataSource(upstream.createDataSource())
    }

    companion object {
        const val DEFAULT_CHUNK_BYTES = 32 * 1024
    }
}
