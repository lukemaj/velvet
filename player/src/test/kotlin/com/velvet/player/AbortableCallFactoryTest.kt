package com.velvet.player

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Request
import org.junit.Assert.assertNull
import org.junit.Test

class AbortableCallFactoryTest {
    @Test
    fun abortAllSurvivesCallsFinishingConcurrently() {
        // A loader thread keeps adding and finishing (removing) one call while abortAll runs.
        // A size-then-read copy of the tracked set throws NoSuchElementException here.
        val factory = AbortableCallFactory()
        val request = Request.Builder().url("http://127.0.0.1:9/x").build()
        val stop = AtomicBoolean(false)
        val loader = Thread {
            while (!stop.get()) factory.newCall(request).cancel()
        }
        val failure = AtomicReference<Throwable?>(null)
        loader.start()
        try {
            val end = System.nanoTime() + 1_000_000_000L
            while (System.nanoTime() < end && failure.get() == null) {
                try {
                    factory.abortAll()
                } catch (t: Throwable) {
                    failure.set(t)
                }
            }
        } finally {
            stop.set(true)
            loader.join()
        }
        assertNull("abortAll threw ${failure.get()}", failure.get())
    }

    @Test
    fun defaultCallFactoriesShareOneConnectionPoolAndDispatcher() {
        val first = AbortableCallFactory()
        val second = AbortableCallFactory()
        org.junit.Assert.assertSame(
            "shared ConnectionPool across players",
            first.clientForTest.connectionPool,
            second.clientForTest.connectionPool,
        )
        org.junit.Assert.assertSame(
            "shared Dispatcher across players",
            first.clientForTest.dispatcher,
            second.clientForTest.dispatcher,
        )
    }
}

class AbortableCallFactoryTrackingTest {
    private val server = okhttp3.mockwebserver.MockWebServer()

    @org.junit.After
    fun tearDown() = server.shutdown()

    private fun request(): Request {
        server.enqueue(okhttp3.mockwebserver.MockResponse().setBody("x".repeat(1024)))
        return Request.Builder().url(server.url("/media")).build()
    }

    @Test
    fun aCallStaysTrackedWhileItsBodyIsOpenAndUntrackedOnceClosed() {
        server.start()
        val factory = AbortableCallFactory()
        val call = factory.newCall(request())
        val response = call.execute() // headers received; the data source now reads the body
        factory.abortAll()
        org.junit.Assert.assertTrue("abortAll reaches a transfer in progress", call.isCanceled())
        response.close()

        val next = factory.newCall(request())
        next.execute().close()
        factory.abortAll()
        org.junit.Assert.assertFalse("a finished transfer is no longer tracked", next.isCanceled())
    }

    @Test
    fun aClonedCallIsTracked() {
        server.start()
        val factory = AbortableCallFactory()
        val clone = factory.newCall(request()).clone()
        factory.abortAll()
        org.junit.Assert.assertTrue(clone.isCanceled())
    }

    @Test
    fun theEnqueuePathTracksUntilTheBodyClosesAndTracksCallbackClones() {
        server.start()
        val factory = AbortableCallFactory()
        val got = java.util.concurrent.CompletableFuture<Pair<okhttp3.Call, okhttp3.Response>>()
        factory.newCall(request()).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) { got.completeExceptionally(e) }
            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) { got.complete(call to response) }
        })
        val (call, response) = got.get(10, java.util.concurrent.TimeUnit.SECONDS)
        val clone = call.clone() // a clone of the call the callback received
        factory.abortAll()
        org.junit.Assert.assertTrue("open body still tracked on the enqueue path", call.isCanceled())
        org.junit.Assert.assertTrue("callback clone tracked", clone.isCanceled())
        response.close()

        val done = java.util.concurrent.CompletableFuture<okhttp3.Call>()
        val next = factory.newCall(request())
        next.enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) { done.completeExceptionally(e) }
            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) { response.close(); done.complete(call) }
        })
        done.get(10, java.util.concurrent.TimeUnit.SECONDS)
        factory.abortAll()
        org.junit.Assert.assertFalse("closed body untracked on the enqueue path", next.isCanceled())
    }

    @Test
    fun closingTheBodysByteStreamUntracksTheCall() {
        server.start()
        val factory = AbortableCallFactory()
        val call = factory.newCall(request())
        call.execute().body!!.byteStream().close() // how a data source closes it
        factory.abortAll()
        org.junit.Assert.assertFalse(call.isCanceled())
    }
}
