package com.velvet.player

import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request

/**
 * HTTP/1.1 keep-alive OkHttp Call.Factory that attaches optional per-stream request headers
 * (never logged) and tracks active calls so close/seek/switch can abort them cleanly.
 */
class AbortableCallFactory(
    baseClient: OkHttpClient = defaultHttp11Client(),
    @Volatile private var requestHeaders: Map<String, String> = emptyMap(),
) : Call.Factory {
    private val client: OkHttpClient = baseClient.newBuilder()
        .protocols(listOf(Protocol.HTTP_1_1))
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

    fun abortAll() {
        val snapshot = activeCalls.toList()
        for (call in snapshot) {
            runCatching { call.cancel() }
        }
        activeCalls.clear()
    }

    private class TrackedCall(
        private val delegate: Call,
        private val activeCalls: MutableSet<Call>,
    ) : Call by delegate {
        override fun execute(): okhttp3.Response {
            return try {
                delegate.execute()
            } finally {
                activeCalls.remove(delegate)
            }
        }

        override fun enqueue(responseCallback: okhttp3.Callback) {
            delegate.enqueue(
                object : okhttp3.Callback {
                    override fun onFailure(call: Call, e: java.io.IOException) {
                        activeCalls.remove(delegate)
                        responseCallback.onFailure(call, e)
                    }

                    override fun onResponse(call: Call, response: okhttp3.Response) {
                        activeCalls.remove(delegate)
                        responseCallback.onResponse(call, response)
                    }
                },
            )
        }

        override fun cancel() {
            activeCalls.remove(delegate)
            delegate.cancel()
        }

        override fun clone(): Call = TrackedCall(delegate.clone(), activeCalls)
    }

    companion object {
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
