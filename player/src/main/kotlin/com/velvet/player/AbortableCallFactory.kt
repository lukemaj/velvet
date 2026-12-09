package com.velvet.player

import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okio.buffer

/**
 * HTTP/1.1 keep-alive OkHttp Call.Factory that attaches optional per-stream request headers
 * (never logged) and tracks active calls so close/seek/switch can abort them cleanly.
 */
class AbortableCallFactory(
    baseClient: OkHttpClient = sharedHttp11Client,
    @Volatile private var requestHeaders: Map<String, String> = emptyMap(),
    networkInterceptors: List<Interceptor> = emptyList(),
) : Call.Factory {
    internal val clientForTest: OkHttpClient get() = client
    private val client: OkHttpClient = baseClient.newBuilder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .apply { networkInterceptors.forEach { addNetworkInterceptor(it) } }
        .build()

    private val activeCalls: MutableSet<Call> = Collections.newSetFromMap(ConcurrentHashMap())

    fun updateRequestHeaders(headers: Map<String, String>) {
        requestHeaders = headers.toMap()
    }

    override fun newCall(request: Request): Call {
        val headersSnapshot = requestHeaders
        val finalRequest = if (headersSnapshot.isEmpty()) {
            request
        } else {
            val builder = request.newBuilder()
            for ((name, value) in headersSnapshot) {
                builder.header(name, value)
            }
            builder.build()
        }
        val delegate = client.newCall(finalRequest)
        activeCalls.add(delegate)
        return TrackedCall(delegate, activeCalls)
    }

    /**
     * Cancels every tracked call. Loader threads remove finished calls concurrently, so this walks
     * the concurrent set with its own iterator (weakly consistent, never throws) and removes each
     * call it cancels. A size-then-read copy such as `toList()` can see one element by size and
     * none by iteration, and throw NoSuchElementException.
     */
    fun abortAll() {
        val calls = activeCalls.iterator()
        while (calls.hasNext()) {
            val call = calls.next()
            calls.remove()
            runCatching { call.cancel() }
        }
    }

    /**
     * A call stays tracked until its response body is closed (the data source reads the body after
     * execute() returns), so abortAll() also stops a transfer in progress. Clones are tracked too.
     */
    private class TrackedCall(
        private val delegate: Call,
        private val activeCalls: MutableSet<Call>,
    ) : Call by delegate {
        override fun execute(): okhttp3.Response {
            val response = try {
                delegate.execute()
            } catch (t: Throwable) {
                activeCalls.remove(delegate)
                throw t
            }
            return untrackOnClose(response)
        }

        override fun enqueue(responseCallback: okhttp3.Callback) {
            delegate.enqueue(
                object : okhttp3.Callback {
                    // The callback gets this tracked call, so a clone it makes is tracked too.
                    override fun onFailure(call: Call, e: java.io.IOException) {
                        activeCalls.remove(delegate)
                        responseCallback.onFailure(this@TrackedCall, e)
                    }

                    override fun onResponse(call: Call, response: okhttp3.Response) {
                        responseCallback.onResponse(this@TrackedCall, untrackOnClose(response))
                    }
                },
            )
        }

        private fun untrackOnClose(response: okhttp3.Response): okhttp3.Response {
            val body = response.body ?: run {
                activeCalls.remove(delegate)
                return response
            }
            // Untracked when the body closes, whether through the body or its byte stream/source.
            val call = delegate // (inside ForwardingSource, `delegate` is the wrapped Source)
            val source = object : okio.ForwardingSource(body.source()) {
                override fun close() {
                    try {
                        super.close()
                    } finally {
                        activeCalls.remove(call)
                    }
                }
            }.buffer()
            val tracked = object : okhttp3.ResponseBody() {
                override fun contentType() = body.contentType()
                override fun contentLength() = body.contentLength()
                override fun source(): okio.BufferedSource = source
                override fun close() {
                    try {
                        source.close()
                    } finally {
                        activeCalls.remove(delegate)
                    }
                }
            }
            return response.newBuilder().body(tracked).build()
        }

        override fun cancel() {
            activeCalls.remove(delegate)
            delegate.cancel()
        }

        override fun clone(): Call {
            val copy = delegate.clone()
            activeCalls.add(copy)
            return TrackedCall(copy, activeCalls)
        }
    }

    companion object {
        /** Shared HTTP/1.1 client so rebuilt/switched players reuse one ConnectionPool and Dispatcher. */
        private val sharedHttp11Client: OkHttpClient by lazy { defaultHttp11Client() }

        fun defaultHttp11Client(): OkHttpClient =
            OkHttpClient.Builder()
                .protocols(listOf(Protocol.HTTP_1_1))
                .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
    }
}
