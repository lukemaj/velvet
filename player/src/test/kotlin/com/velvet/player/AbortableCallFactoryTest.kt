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
}
