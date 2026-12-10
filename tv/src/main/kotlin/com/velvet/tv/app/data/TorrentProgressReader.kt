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
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

private val fallbackHttpClient by lazy { OkHttpClient() }

fun parseTorrentProgress(statsJson: String, infoHash: String): TorrentProgress? {
    val all = runCatching { Json.parseToJsonElement(statsJson) }.getOrNull() as? JsonObject ?: return null
    val engine = all.entries.firstOrNull { it.key.equals(infoHash, ignoreCase = true) }?.value as? JsonObject ?: return null
    fun count(name: String): Int = runCatching { engine[name]?.jsonPrimitive?.intOrNull }.getOrNull() ?: 0
    val downloaded = runCatching { engine["downloaded"]?.jsonPrimitive?.longOrNull }.getOrNull() ?: 0L
    return TorrentProgress(peers = maxOf(count("peers"), count("unchoked"), count("swarmConnections")), downloadedBytes = downloaded)
}

suspend fun readTorrentProgress(
    server: RemoteServerConfig?,
    torrent: StreamSource.RemoteTorrent,
    timeoutMs: Int = 3_000,
    client: OkHttpClient = fallbackHttpClient,
): TorrentProgress? {
    val base = server?.baseUrl ?: return null
    return withContext(Dispatchers.IO) {
        runCatching {
            val http = client.newBuilder()
                .connectTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
                .build()
            http.newCall(Request.Builder().url("$base/stats.json").build()).execute().use { resp ->
                if (!resp.isSuccessful) null
                else parseTorrentProgress(resp.body?.string().orEmpty(), torrent.infoHash)
            }
        }.getOrNull()
    }
}
