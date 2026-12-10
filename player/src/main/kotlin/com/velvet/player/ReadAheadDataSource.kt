package com.velvet.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.HttpUtil
import androidx.media3.datasource.TransferListener
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/** Serves small extractor reads from a read-ahead buffer and treats at-or-past-EOF HTTP 416 as EOF. */
@OptIn(UnstableApi::class)
internal class ReadAheadDataSource(
    private val upstream: DataSource,
    chunkBytes: Int = DEFAULT_CHUNK_BYTES,
    private val onReset: (() -> Unit)? = null,
) : DataSource {
    private val buffer = ByteArray(chunkBytes)
    private var start = 0
    private var end = 0
    private var eof = false

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        resetBuffer()
        return try {
            upstream.open(dataSpec)
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            if (isAtOrPastKnownEnd(e, dataSpec.position)) { eof = true; 0L } else throw e
        }
    }

    override fun read(target: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (eof) return C.RESULT_END_OF_INPUT
        if (start == end) {
            if (length >= buffer.size) return upstream.read(target, offset, length)
            val n = upstream.read(buffer, 0, buffer.size)
            if (n == C.RESULT_END_OF_INPUT) return C.RESULT_END_OF_INPUT
            start = 0; end = n
        }
        val n = minOf(length, end - start)
        System.arraycopy(buffer, start, target, offset, n)
        start += n
        return n
    }

    override fun getUri(): Uri? = upstream.uri
    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        resetBuffer()
        upstream.close()
    }

    private fun resetBuffer() {
        start = 0; end = 0; eof = false
        onReset?.invoke()
    }

    class Factory(private val upstream: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = ReadAheadDataSource(upstream.createDataSource())
    }

    companion object {
        const val DEFAULT_CHUNK_BYTES = 32 * 1024

        private fun isAtOrPastKnownEnd(e: HttpDataSource.InvalidResponseCodeException, requestedPosition: Long): Boolean {
            if (e.responseCode != 416) return false
            val cr = e.headerFields.entries.firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }?.value?.firstOrNull()
            val docSize = HttpUtil.getDocumentSize(cr)
            return docSize != C.LENGTH_UNSET.toLong() && requestedPosition >= docSize
        }
    }
}

/**
 * Turns a streaming server's HTTP 200 full-body fallback for an at-or-past-EOF Range request into
 * an immediate 416 and closes the HTTP/1.x socket so OkHttp never drains the full body.
 */
internal class EofRange200Interceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        if (response.code != 200) return response
        val rangeStart = RedactedTransferListener.parseRangeStart(request.header("Range")) ?: return response
        val contentLength = response.body?.contentLength()?.takeIf { it >= 0L }
            ?: response.header("Content-Length")?.toLongOrNull()?.takeIf { it >= 0L } ?: return response
        if (rangeStart < contentLength) return response

        if (response.protocol == Protocol.HTTP_1_1 || response.protocol == Protocol.HTTP_1_0) {
            runCatching { chain.connection()?.socket()?.close() }
        }
        response.close()
        return Response.Builder()
            .request(request).protocol(response.protocol).code(416).message("Range Not Satisfiable")
            .header("Content-Range", "bytes */$contentLength")
            .body(ByteArray(0).toResponseBody(null))
            .build()
    }
}
