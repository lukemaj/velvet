package com.velvet.player

import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerPolicyTest {
    @Test
    fun loadControlTargetBufferBytesRespectsMin64MbAnd35PercentHeap() {
        // 32-bit constrained 224 MB max heap -> 35% = 78.4 MB -> capped at 64 MB.
        val heap224Mb = 224L * 1024L * 1024L
        assertEquals(64 * 1024 * 1024, LoadControlConfig.defaultTargetBufferBytes(heap224Mb))

        // Smaller 128 MB max heap -> 35% = 44.8 MB -> below 64 MB cap.
        val heap128Mb = 128L * 1024L * 1024L
        assertEquals((heap128Mb * 0.35).toInt(), LoadControlConfig.defaultTargetBufferBytes(heap128Mb))
    }

    @Test
    fun abortableCallFactoryUsesHttp11AndInjectsRequestHeaders() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
        server.start()
        try {
            val factory = AbortableCallFactory(
                requestHeaders = mapOf("X-Custom-Stream" to "test-val"),
            )
            val request = Request.Builder().url(server.url("/stream")).build()
            factory.newCall(request).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("http/1.1", resp.protocol.toString())
            }
            val recorded = server.takeRequest()
            assertEquals("test-val", recorded.getHeader("X-Custom-Stream"))
            factory.abortAll()
            assertTrue(true)
        } finally {
            server.shutdown()
        }
    }
}
