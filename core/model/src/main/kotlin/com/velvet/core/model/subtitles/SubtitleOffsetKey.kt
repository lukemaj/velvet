package com.velvet.core.model.subtitles

import com.velvet.core.model.StreamSource
import java.security.MessageDigest

/** Hashed key for per-(title, video, source, subtitle track) timing offsets; stores no raw URLs or infoHashes. */
data class SubtitleOffsetKey(val titleId: String, val videoId: String, val sourceKey: String, val trackKey: String) {
    companion object {
        fun of(titleId: String, videoId: String, source: StreamSource, trackKey: String): SubtitleOffsetKey =
            SubtitleOffsetKey(titleId, videoId, sourceKey(source), trackKey)

        fun sourceKey(source: StreamSource): String = when (source) {
            is StreamSource.RemoteTorrent -> "torrent:" + sha256("${source.infoHash.lowercase()}/${source.fileIdx ?: "auto"}")
            is StreamSource.DirectHttp -> "http:" + sha256(source.url.trim())
        }

        fun embeddedTrack(trackId: String): String = "embedded:$trackId"
        fun addonTrack(subtitleIdOrUrl: String): String = "addon:" + sha256(subtitleIdOrUrl.trim())

        private fun sha256(value: String): String =
            MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
