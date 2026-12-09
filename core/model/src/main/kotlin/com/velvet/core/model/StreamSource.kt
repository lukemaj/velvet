package com.velvet.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Closed set of stream sources supported by Velvet.
 * Local on-device P2P torrent playback is intentionally unrepresentable.
 */
@Serializable
sealed interface StreamSource {
    val bingeGroup: String?

    @Serializable
    @SerialName("direct_http")
    data class DirectHttp(
        val url: String,
        val requestHeaders: Map<String, String> = emptyMap(),
        val notWebReady: Boolean = false,
        override val bingeGroup: String? = null,
    ) : StreamSource {
        init {
            val trimmed = url.trim()
            require(
                trimmed.startsWith("http://", ignoreCase = true) ||
                    trimmed.startsWith("https://", ignoreCase = true),
            ) {
                "DirectHttp url must use http or https scheme"
            }
        }

        override fun toString(): String =
            "DirectHttp(url=${TelemetryRedactor.redactUrl(url)}, headerCount=${requestHeaders.size}, notWebReady=$notWebReady)"
    }

    @Serializable
    @SerialName("remote_torrent")
    data class RemoteTorrent(
        val infoHash: String,
        val fileIdx: Int? = null,
        val sources: List<String> = emptyList(),
        val seriesInfo: SeriesInfo? = null,
        override val bingeGroup: String? = null,
    ) : StreamSource {
        init {
            require(infoHash.isNotBlank()) { "RemoteTorrent infoHash must not be blank" }
            if (fileIdx != null) {
                require(fileIdx >= 0) { "RemoteTorrent fileIdx must be non-negative" }
            }
        }

        override fun toString(): String =
            "RemoteTorrent(infoHash=${TelemetryRedactor.hashToken(infoHash)}, fileIdx=$fileIdx, sourceCount=${sources.size}, seriesInfo=$seriesInfo)"
    }
}

@Serializable
data class SeriesInfo(
    val season: Int? = null,
    val episode: Int? = null,
) {
    init {
        if (season != null) require(season >= 0) { "season must be non-negative" }
        if (episode != null) require(episode >= 0) { "episode must be non-negative" }
    }
}
