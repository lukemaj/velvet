package com.velvet.core.model.subtitles

import com.velvet.core.model.StreamSource
import java.security.MessageDigest

/**
 * What a subtitle timing adjustment belongs to: one title, one of its videos (the episode id for a
 * series, the title id again for a movie), one stream source and one subtitle track. Stremio keeps
 * its `subtitle_delay` per stream of a video (stremio-core `StreamsItem::adjusted_state`,
 * `types/streams/streams_item.rs` @feff147) and re-applies it when the track changes, but its web
 * player shifts only addon subtitles. Velvet shifts embedded tracks too, and an addon file and the
 * embedded track of the same stream usually need different offsets, so the track is part of the
 * key. [sourceKey] and an addon [trackKey] are hashes, so no stream URL, infoHash or subtitle URL is
 * stored in clear.
 */
data class SubtitleOffsetKey(val titleId: String, val videoId: String, val sourceKey: String, val trackKey: String) {
    companion object {
        fun of(titleId: String, videoId: String, source: StreamSource, trackKey: String): SubtitleOffsetKey =
            SubtitleOffsetKey(titleId, videoId, sourceKey(source), trackKey)

        fun sourceKey(source: StreamSource): String = when (source) {
            is StreamSource.RemoteTorrent -> "torrent:" + sha256("${source.infoHash.lowercase()}/${source.fileIdx ?: "auto"}")
            is StreamSource.DirectHttp -> "http:" + sha256(source.url.trim())
        }

        /** An embedded track by its container track id (stable within one source). */
        fun embeddedTrack(trackId: String): String = "embedded:$trackId"

        /** An addon subtitle by its id or URL, hashed. */
        fun addonTrack(subtitleIdOrUrl: String): String = "addon:" + sha256(subtitleIdOrUrl.trim())

        private fun sha256(value: String): String =
            MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
                .joinToString("") { "%02x".format(it) }
    }
}
