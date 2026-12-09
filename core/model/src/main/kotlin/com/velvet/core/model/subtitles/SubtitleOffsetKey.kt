package com.velvet.core.model.subtitles

import com.velvet.core.model.StreamSource
import java.security.MessageDigest

/**
 * What a subtitle timing adjustment belongs to: one title, one of its videos (the episode id for a
 * series, the title id again for a movie) and one stream source, because another release of the
 * same episode has other timing. [sourceKey] is a hash, so neither a stream URL nor an infoHash is
 * stored in clear.
 */
data class SubtitleOffsetKey(val titleId: String, val videoId: String, val sourceKey: String) {
    companion object {
        fun of(titleId: String, videoId: String, source: StreamSource): SubtitleOffsetKey =
            SubtitleOffsetKey(titleId, videoId, sourceKey(source))

        fun sourceKey(source: StreamSource): String = when (source) {
            is StreamSource.RemoteTorrent -> "torrent:" + sha256("${source.infoHash.lowercase()}/${source.fileIdx ?: "auto"}")
            is StreamSource.DirectHttp -> "http:" + sha256(source.url.trim())
        }

        private fun sha256(value: String): String =
            MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
                .joinToString("") { "%02x".format(it) }
    }
}
