package com.velvet.tv.app.data

import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.StreamSource
import com.velvet.feature.player.TorrentProgress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.net.HttpURLConnection
import java.net.URL

/**
 * How one torrent is doing, read from the streaming server's list of the
 * torrents it has open. Null when the list does not hold it, or is not a list.
 * Only peers and bytes are taken; nothing of the list is kept or logged.
 */
fun parseTorrentProgress(statsJson: String, infoHash: String): TorrentProgress? {
    val all = runCatching { Json.parseToJsonElement(statsJson) }.getOrNull() as? JsonObject ?: return null
    val engine = all.entries.firstOrNull { it.key.equals(infoHash, ignoreCase = true) }?.value as? JsonObject ?: return null
    fun count(name: String): Int = runCatching { engine[name]?.jsonPrimitive?.intOrNull }.getOrNull() ?: 0
    val downloaded = runCatching { engine["downloaded"]?.jsonPrimitive?.longOrNull }.getOrNull() ?: 0L
    // The server counts peers it has found and peers it is connected to under several names.
    return TorrentProgress(peers = maxOf(count("peers"), count("unchoked"), count("swarmConnections")), downloadedBytes = downloaded)
}

/**
 * Asks the streaming server how [torrent] is coming along. It reads the list
 * of open torrents, which opens none: a request that names a torrent can make
 * the server start one. Null when no server is set, it does not answer in
 * [timeoutMs], or it does not have the torrent open.
 */
suspend fun readTorrentProgress(server: RemoteServerConfig?, torrent: StreamSource.RemoteTorrent, timeoutMs: Int = 3_000): TorrentProgress? {
    val base = server?.baseUrl ?: return null
    return withContext(Dispatchers.IO) {
        runCatching {
            val connection = URL("$base/stats.json").openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = timeoutMs
                connection.readTimeout = timeoutMs
                if (connection.responseCode != 200) null
                else parseTorrentProgress(connection.inputStream.bufferedReader().use { it.readText() }, torrent.infoHash)
            } finally {
                connection.disconnect()
            }
        }.getOrNull()
    }
}
