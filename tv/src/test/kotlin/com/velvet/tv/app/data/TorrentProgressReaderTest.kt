package com.velvet.tv.app.data

import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.StreamSource
import com.velvet.feature.player.TorrentProgress
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/** How a torrent's progress is read from the streaming server's list of open torrents. */
class TorrentProgressReaderTest {
    private val hash = "a".repeat(40)
    private val list = """{"${"b".repeat(40)}":{"peers":9,"downloaded":5},"${hash.uppercase()}":{"peers":0,"unchoked":2,"swarmConnections":7,"downloaded":52428800,"name":"x"}}"""

    @Test
    fun peersAndBytesAreReadForTheTorrentAskedAbout() {
        assertEquals(TorrentProgress(peers = 7, downloadedBytes = 52_428_800L), parseTorrentProgress(list, hash))
        assertNull("a torrent the server has not opened", parseTorrentProgress(list, "c".repeat(40)))
        assertNull(parseTorrentProgress("not json", hash))
        assertNull(parseTorrentProgress("[]", hash))
        assertEquals("fields the server leaves out count as nothing", TorrentProgress(0, 0L), parseTorrentProgress("""{"$hash":{}}""", hash))
    }

    @Test
    fun theServerIsAskedOnlyForItsListWhichOpensNoTorrent() {
        val asked = mutableListOf<String>()
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val port = server.localPort
        // Answers one request with the list, then is gone.
        val serving = thread {
            server.use {
                it.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    asked += reader.readLine().substringBeforeLast(" HTTP")
                    while (reader.readLine().orEmpty().isNotEmpty()) Unit
                    val body = list.toByteArray()
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(body)
                        flush()
                    }
                }
            }
        }
        val config = RemoteServerConfig.parse("http://127.0.0.1:$port").getOrThrow()
        val torrent = StreamSource.RemoteTorrent(infoHash = hash, fileIdx = 0)
        assertEquals(TorrentProgress(7, 52_428_800L), runBlocking { readTorrentProgress(config, torrent) })
        serving.join(5_000L)
        assertEquals("one read of the list; nothing that names the torrent", listOf("GET /stats.json"), asked)

        assertNull("no server set", runBlocking { readTorrentProgress(null, torrent) })
        // A server that is gone says nothing, and nothing is thrown.
        assertNull(runBlocking { readTorrentProgress(config, torrent, timeoutMs = 500) })
    }
}
