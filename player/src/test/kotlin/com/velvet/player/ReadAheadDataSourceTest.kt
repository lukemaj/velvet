package com.velvet.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReadAheadDataSourceTest {
    private val data = ByteArray(100_000) { (it * 31 + 7).toByte() }

    /** Counts the reads that reach the upstream (network) source. */
    private class CountingSource(private val d: DataSource) : DataSource by d {
        var reads = 0
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            reads++
            return d.read(buffer, offset, length)
        }
        override fun addTransferListener(transferListener: TransferListener) = d.addTransferListener(transferListener)
    }

    private fun spec(position: Long = 0) = DataSpec.Builder().setUri(Uri.parse("data://x")).setPosition(position).build()

    @Test
    fun smallReadsAreServedFromLargeUpstreamReadsWithIdenticalBytes() {
        val upstream = CountingSource(ByteArrayDataSource(data))
        val source = ReadAheadDataSource(upstream)
        source.open(spec())
        val out = ByteArray(data.size)
        var n = 0
        while (n < data.size) {
            val r = source.read(out, n, 1 + (n % 3)) // 1-3 bytes at a time, as an EBML reader does
            if (r == C.RESULT_END_OF_INPUT) break
            n += r
        }
        assertArrayEquals(data, out)
        assertTrue("about ${data.size / ReadAheadDataSource.DEFAULT_CHUNK_BYTES + 1} upstream reads, was ${upstream.reads}", upstream.reads <= 6)
        assertEquals(C.RESULT_END_OF_INPUT, source.read(ByteArray(1), 0, 1))
    }

    @Test
    fun aReopenDropsBufferedBytesAndLargeReadsBypassTheBuffer() {
        val upstream = CountingSource(ByteArrayDataSource(data))
        val source = ReadAheadDataSource(upstream)
        source.open(spec())
        source.read(ByteArray(4), 0, 4) // fills the buffer from 0
        source.close()
        source.open(spec(position = 50_000))
        val b = ByteArray(2)
        source.read(b, 0, 2)
        assertArrayEquals("bytes come from the new position", data.copyOfRange(50_000, 50_002), b)
        source.close()

        source.open(spec())
        val big = ByteArray(2 * ReadAheadDataSource.DEFAULT_CHUNK_BYTES)
        val before = upstream.reads
        val r = source.read(big, 0, big.size)
        assertEquals(1, upstream.reads - before)
        assertTrue("a large read goes straight upstream (not capped at the buffer size): $r", r > ReadAheadDataSource.DEFAULT_CHUNK_BYTES)
        assertArrayEquals(data.copyOfRange(0, r), big.copyOfRange(0, r))
    }

    @Test
    fun anOpenWithoutACloseStillDropsBufferedBytes() {
        val source = ReadAheadDataSource(ByteArrayDataSource(data))
        source.open(spec())
        source.read(ByteArray(4), 0, 4) // buffer filled from 0
        source.open(spec(position = 70_000)) // reopened without close()
        val b = ByteArray(3)
        source.read(b, 0, 3)
        assertArrayEquals(data.copyOfRange(70_000, 70_003), b)
    }

    @Test
    fun rangeAtOrPastEofWith200FullBodyClosesImmediatelyAndReportsEofWhileInBoundsKeepsBytes() {
        val server = MockWebServer()
        // Simulate a server that falls back to 200 OK + full file from byte 0 on Range requests.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Accept-Ranges", "bytes")
                    .setBody(Buffer().write(data))
        }
        server.start()
        try {
            val listener = RedactedTransferListener(isExcludedWindow = { false })
            val callFactory = AbortableCallFactory(
                networkInterceptors = listOf(listener.networkInterceptor(), EofRange200Interceptor()),
            )
            val httpFactory = OkHttpDataSource.Factory(callFactory).setTransferListener(listener)
            val source = ReadAheadDataSource(httpFactory.createDataSource())
            val uri = Uri.parse(server.url("/cached.mkv").toString())

            // Exact EOF (bytes=<size>-): closes immediately and reports EOF with 0 body bytes read.
            val exactLen = source.open(DataSpec.Builder().setUri(uri).setPosition(data.size.toLong()).build())
            assertEquals(0L, exactLen)
            assertEquals(C.RESULT_END_OF_INPUT, source.read(ByteArray(16), 0, 16))
            source.close()
            assertEquals("no body bytes transferred on exact-EOF 200", 0L, listener.snapshot().totalBytesTransferred)

            // Strictly past EOF (bytes=<size+500>-): also reports EOF with 0 body bytes read.
            val pastLen = source.open(DataSpec.Builder().setUri(uri).setPosition(data.size.toLong() + 500L).build())
            assertEquals(0L, pastLen)
            assertEquals(C.RESULT_END_OF_INPUT, source.read(ByteArray(16), 0, 16))
            source.close()
            assertEquals("no body bytes transferred on past-EOF 200", 0L, listener.snapshot().totalBytesTransferred)

            // Offset strictly below known length: keeps playable bytes (must not be treated as EOF).
            val tailOffset = data.size - 16
            source.open(DataSpec.Builder().setUri(uri).setPosition(tailOffset.toLong()).build())
            val tail = ByteArray(16)
            var got = 0
            while (got < tail.size) {
                val n = source.read(tail, got, tail.size - got)
                if (n == C.RESULT_END_OF_INPUT) break
                got += n
            }
            source.close()
            assertEquals("all 16 playable tail bytes returned", 16, got)
            assertArrayEquals(data.copyOfRange(tailOffset, data.size), tail)
        } finally {
            server.shutdown()
        }
    }
}
