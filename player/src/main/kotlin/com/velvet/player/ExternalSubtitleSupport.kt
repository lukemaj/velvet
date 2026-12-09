package com.velvet.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Consumer
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Isolates external subtitle downloads from the video stream's HTTP factory so private stream
 * headers (proxyHeaders, cookies, auth tokens) are never sent to subtitle addons or third-party
 * subtitle hosts. Also captures HTTP response `Content-Type` headers for subtitle format detection.
 */
@OptIn(UnstableApi::class)
internal class HeaderIsolatingDataSourceFactory(
    private val videoFactory: DataSource.Factory,
    private val subtitleFactory: DataSource.Factory,
    private val isSubtitleUri: (Uri) -> Boolean,
    private val subtitleContentTypes: ConcurrentHashMap<String, String>,
) : DataSource.Factory {

    override fun createDataSource(): DataSource = RoutingDataSource(
        videoFactory = videoFactory,
        subtitleFactory = subtitleFactory,
        isSubtitleUri = isSubtitleUri,
        subtitleContentTypes = subtitleContentTypes,
    )

    private class RoutingDataSource(
        private val videoFactory: DataSource.Factory,
        private val subtitleFactory: DataSource.Factory,
        private val isSubtitleUri: (Uri) -> Boolean,
        private val subtitleContentTypes: ConcurrentHashMap<String, String>,
    ) : DataSource {
        private val listeners = mutableListOf<TransferListener>()
        private var active: DataSource? = null
        private var currentIsSubtitle: Boolean = false
        private var failedSubtitle: Boolean = false

        override fun addTransferListener(transferListener: TransferListener) {
            listeners += transferListener
            active?.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val isSub = isSubtitleUri(dataSpec.uri)
            currentIsSubtitle = isSub
            failedSubtitle = false
            val delegate = if (isSub) subtitleFactory.createDataSource() else videoFactory.createDataSource()
            listeners.forEach { delegate.addTransferListener(it) }
            active = delegate
            val result = try {
                delegate.open(dataSpec)
            } catch (e: IOException) {
                if (!isSub) throw e
                // A failed external subtitle (404, 5xx, timeout) becomes an empty ended text
                // track so ExoPlayer never stays READY past the end of the video.
                failedSubtitle = true
                runCatching { delegate.close() }
                active = null
                return 0L
            }
            if (isSub) {
                val contentType = delegate.responseHeaders.entries
                    .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
                    ?.value?.firstOrNull()
                if (!contentType.isNullOrBlank()) {
                    subtitleContentTypes[dataSpec.uri.toString()] = contentType
                }
            }
            return result
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (failedSubtitle) return C.RESULT_END_OF_INPUT
            val delegate = active ?: return C.RESULT_END_OF_INPUT
            return try {
                delegate.read(buffer, offset, length)
            } catch (e: IOException) {
                if (!currentIsSubtitle) throw e
                failedSubtitle = true
                C.RESULT_END_OF_INPUT
            }
        }

        override fun getUri(): Uri? = active?.uri

        override fun getResponseHeaders(): Map<String, List<String>> =
            active?.responseHeaders ?: emptyMap()

        override fun close() {
            val current = active
            active = null
            currentIsSubtitle = false
            failedSubtitle = false
            current?.close()
        }
    }
}

/**
 * Subtitle parser factory that detects extensionless addon subtitle formats from the HTTP response
 * `Content-Type` header or payload header sniff (`WEBVTT`, `[Script Info]`, else SubRip) so
 * extensionless WebVTT and SSA/ASS files show cues and stay adjustable in [ShiftedTextRenderer].
 */
@OptIn(UnstableApi::class)
internal class SniffingSubtitleParserFactory(
    private val contentTypeForFormatId: (String?) -> String?,
    private val delegate: SubtitleParser.Factory = DefaultSubtitleParserFactory(),
) : SubtitleParser.Factory {

    override fun supportsFormat(format: Format): Boolean =
        format.sampleMimeType == AUTO_SUBTITLE_MIME || delegate.supportsFormat(format)

    override fun getCueReplacementBehavior(format: Format): Int =
        if (format.sampleMimeType == AUTO_SUBTITLE_MIME) {
            Format.CUE_REPLACEMENT_BEHAVIOR_MERGE
        } else {
            delegate.getCueReplacementBehavior(format)
        }

    override fun create(format: Format): SubtitleParser {
        if (format.sampleMimeType == AUTO_SUBTITLE_MIME) {
            return SniffingSubtitleParser(format, contentTypeForFormatId, delegate)
        }
        return FaultTolerantSubtitleParser(delegate.create(format))
    }

    private class FaultTolerantSubtitleParser(
        private val inner: SubtitleParser,
    ) : SubtitleParser {
        override fun parse(
            data: ByteArray,
            offset: Int,
            length: Int,
            outputOptions: SubtitleParser.OutputOptions,
            output: Consumer<CuesWithTiming>,
        ) {
            if (length <= 0) return
            // Unparsable external payloads (such as an HTML error page labelled text/vtt) emit
            // zero cues rather than throwing so the text track still finishes cleanly at EOS.
            runCatching { inner.parse(data, offset, length, outputOptions, output) }
        }

        override fun reset() = inner.reset()

        override fun getCueReplacementBehavior(): Int = inner.cueReplacementBehavior
    }

    private class SniffingSubtitleParser(
        private val format: Format,
        private val contentTypeForFormatId: (String?) -> String?,
        private val delegate: SubtitleParser.Factory,
    ) : SubtitleParser {
        override fun parse(
            data: ByteArray,
            offset: Int,
            length: Int,
            outputOptions: SubtitleParser.OutputOptions,
            output: Consumer<CuesWithTiming>,
        ) {
            if (length <= 0) return
            val mime = detectMimeType(
                contentType = contentTypeForFormatId(format.id),
                data = data,
                offset = offset,
                length = length,
            )
            val resolvedFormat = format.buildUpon().setSampleMimeType(mime).build()
            runCatching { delegate.create(resolvedFormat).parse(data, offset, length, outputOptions, output) }
        }

        override fun getCueReplacementBehavior(): Int = Format.CUE_REPLACEMENT_BEHAVIOR_MERGE
    }

    companion object {
        const val AUTO_SUBTITLE_MIME = "application/x-velvet-auto-subtitle"

        /**
         * Determines the Media3 subtitle MIME type from HTTP `Content-Type` or payload header
         * bytes (`WEBVTT`, `[Script Info]`), falling back to SubRip (`application/x-subrip`).
         */
        fun detectMimeType(
            contentType: String?,
            data: ByteArray,
            offset: Int = 0,
            length: Int = data.size - offset,
        ): String {
            fromContentType(contentType)?.let { return it }
            val start = skipBomAndWhitespace(data, offset, offset + length.coerceAtLeast(0))
            val end = (offset + length).coerceAtMost(data.size)
            val headLen = (end - start).coerceAtMost(256).coerceAtLeast(0)
            if (headLen > 0) {
                val head = String(data, start, headLen, Charsets.UTF_8)
                if (head.startsWith("WEBVTT")) return MimeTypes.TEXT_VTT
                if (head.startsWith("[Script Info]") || "\n[Script Info]" in head) return MimeTypes.TEXT_SSA
            }
            return MimeTypes.APPLICATION_SUBRIP
        }

        internal fun fromContentType(contentType: String?): String? {
            val base = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ENGLISH) ?: return null
            return when (base) {
                "text/vtt", "application/vtt" -> MimeTypes.TEXT_VTT
                "text/x-ssa", "text/x-ass", "application/x-ssa", "application/x-ass" -> MimeTypes.TEXT_SSA
                "application/x-subrip", "text/srt", "application/x-srt" -> MimeTypes.APPLICATION_SUBRIP
                else -> null
            }
        }

        private fun skipBomAndWhitespace(data: ByteArray, start: Int, end: Int): Int {
            var i = start.coerceAtLeast(0)
            if (i + 3 <= end &&
                data[i] == 0xEF.toByte() &&
                data[i + 1] == 0xBB.toByte() &&
                data[i + 2] == 0xBF.toByte()
            ) {
                i += 3
            }
            while (i < end) {
                val b = data[i].toInt() and 0xFF
                if (b == ' '.code || b == '\t'.code || b == '\r'.code || b == '\n'.code) i++ else break
            }
            return i
        }
    }
}
