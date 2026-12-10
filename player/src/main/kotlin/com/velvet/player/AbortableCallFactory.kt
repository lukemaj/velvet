package com.velvet.player

import java.io.IOException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer

/** HTTP/1.1 keep-alive OkHttp Call.Factory attaching per-stream headers and tracking active calls for abort. */
class AbortableCallFactory(
    baseClient: OkHttpClient = sharedHttp11Client,
    @Volatile private var requestHeaders: Map<String, String> = emptyMap(),
    networkInterceptors: List<Interceptor> = emptyList(),
) : Call.Factory {
    internal val clientForTest: OkHttpClient get() = client
    private val client: OkHttpClient = baseClient.newBuilder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .apply { networkInterceptors.forEach(::addNetworkInterceptor) }
        .build()

    private val activeCalls: MutableSet<Call> = Collections.newSetFromMap(ConcurrentHashMap())

    fun updateRequestHeaders(headers: Map<String, String>) {
        requestHeaders = headers.toMap()
    }

    override fun newCall(request: Request): Call {
        val headers = requestHeaders
        val finalRequest = if (headers.isEmpty()) request else request.newBuilder().apply {
            headers.forEach { (k, v) -> header(k, v) }
        }.build()
        val delegate = client.newCall(finalRequest)
        activeCalls.add(delegate)
        return TrackedCall(delegate, activeCalls)
    }

    fun abortAll() {
        val it = activeCalls.iterator()
        while (it.hasNext()) {
            val call = it.next()
            it.remove()
            runCatching { call.cancel() }
        }
    }

    private class TrackedCall(
        private val delegate: Call,
        private val activeCalls: MutableSet<Call>,
    ) : Call by delegate {
        override fun execute(): Response = try {
            untrackOnClose(delegate.execute())
        } catch (t: Throwable) {
            activeCalls.remove(delegate)
            throw t
        }

        override fun enqueue(responseCallback: Callback) {
            delegate.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        activeCalls.remove(delegate)
                        responseCallback.onFailure(this@TrackedCall, e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        responseCallback.onResponse(this@TrackedCall, untrackOnClose(response))
                    }
                },
            )
        }

        private fun untrackOnClose(response: Response): Response {
            val body = response.body ?: run { activeCalls.remove(delegate); return response }
            val call = delegate
            val source = object : ForwardingSource(body.source()) {
                override fun close() {
                    try { super.close() } finally { activeCalls.remove(call) }
                }
            }.buffer()
            val tracked = object : ResponseBody() {
                override fun contentType() = body.contentType()
                override fun contentLength() = body.contentLength()
                override fun source(): BufferedSource = source
                override fun close() {
                    try { source.close() } finally { activeCalls.remove(call) }
                }
            }
            return response.newBuilder().body(tracked).build()
        }

        override fun cancel() { activeCalls.remove(delegate); delegate.cancel() }

        override fun clone(): Call = delegate.clone().also { activeCalls.add(it) }.let { TrackedCall(it, activeCalls) }
    }

    companion object {
        private val sharedHttp11Client: OkHttpClient by lazy { defaultHttp11Client() }

        fun defaultHttp11Client(): OkHttpClient = OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
