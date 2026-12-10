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

/** Isolates external subtitle downloads from stream headers and captures `Content-Type` for sniffing. */
@OptIn(UnstableApi::class)
internal class HeaderIsolatingDataSourceFactory(
    private val videoFactory: DataSource.Factory,
    private val subtitleFactory: DataSource.Factory,
    private val isSubtitleUri: (Uri) -> Boolean,
    private val subtitleContentTypes: ConcurrentHashMap<String, String>,
) : DataSource.Factory {

    override fun createDataSource(): DataSource = object : DataSource {
        private val listeners = mutableListOf<TransferListener>()
        private var active: DataSource? = null
        private var currentIsSubtitle = false
        private var failedSubtitle = false

        override fun addTransferListener(transferListener: TransferListener) {
            listeners += transferListener
            active?.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val isSub = isSubtitleUri(dataSpec.uri)
            currentIsSubtitle = isSub
            failedSubtitle = false
            val delegate = (if (isSub) subtitleFactory else videoFactory).createDataSource()
            listeners.forEach(delegate::addTransferListener)
            active = delegate
            val result = try {
                delegate.open(dataSpec)
            } catch (e: IOException) {
                if (!isSub) throw e
                // Failed external subtitle becomes an empty ended text track so video keeps playing.
                failedSubtitle = true
                runCatching { delegate.close() }
                active = null
                return 0L
            }
            if (isSub) {
                delegate.responseHeaders.entries.firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
                    ?.value?.firstOrNull()?.takeIf { it.isNotBlank() }
                    ?.let { subtitleContentTypes[dataSpec.uri.toString()] = it }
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
        override fun getResponseHeaders(): Map<String, List<String>> = active?.responseHeaders ?: emptyMap()

        override fun close() {
            val current = active
            active = null; currentIsSubtitle = false; failedSubtitle = false
            current?.close()
        }
    }
}

/** Detects extensionless addon subtitle formats from HTTP `Content-Type` or payload header bytes. */
@OptIn(UnstableApi::class)
internal class SniffingSubtitleParserFactory(
    private val contentTypeForFormatId: (String?) -> String?,
    private val delegate: SubtitleParser.Factory = DefaultSubtitleParserFactory(),
) : SubtitleParser.Factory {

    override fun supportsFormat(format: Format): Boolean =
        format.sampleMimeType == AUTO_SUBTITLE_MIME || delegate.supportsFormat(format)

    override fun getCueReplacementBehavior(format: Format): Int =
        if (format.sampleMimeType == AUTO_SUBTITLE_MIME) Format.CUE_REPLACEMENT_BEHAVIOR_MERGE
        else delegate.getCueReplacementBehavior(format)

    override fun create(format: Format): SubtitleParser {
        if (format.sampleMimeType == AUTO_SUBTITLE_MIME) {
            return object : SubtitleParser {
                override fun parse(data: ByteArray, offset: Int, length: Int, options: SubtitleParser.OutputOptions, output: Consumer<CuesWithTiming>) {
                    if (length <= 0) return
                    val mime = detectMimeType(contentTypeForFormatId(format.id), data, offset, length)
                    runCatching { delegate.create(format.buildUpon().setSampleMimeType(mime).build()).parse(data, offset, length, options, output) }
                }
                override fun getCueReplacementBehavior(): Int = Format.CUE_REPLACEMENT_BEHAVIOR_MERGE
            }
        }
        val inner = delegate.create(format)
        return object : SubtitleParser {
            override fun parse(data: ByteArray, offset: Int, length: Int, options: SubtitleParser.OutputOptions, output: Consumer<CuesWithTiming>) {
                if (length > 0) runCatching { inner.parse(data, offset, length, options, output) }
            }
            override fun reset() = inner.reset()
            override fun getCueReplacementBehavior(): Int = inner.cueReplacementBehavior
        }
    }

    companion object {
        const val AUTO_SUBTITLE_MIME = "application/x-velvet-auto-subtitle"

        fun detectMimeType(contentType: String?, data: ByteArray, offset: Int = 0, length: Int = data.size - offset): String {
            fromContentType(contentType)?.let { return it }
            val end = (offset + length.coerceAtLeast(0)).coerceAtMost(data.size)
            var start = offset.coerceAtLeast(0)
            if (start + 3 <= end && data[start] == 0xEF.toByte() && data[start + 1] == 0xBB.toByte() && data[start + 2] == 0xBF.toByte()) {
                start += 3
            }
            while (start < end) {
                val b = data[start].toInt() and 0xFF
                if (b == ' '.code || b == '\t'.code || b == '\r'.code || b == '\n'.code) start++ else break
            }
            val headLen = (end - start).coerceAtMost(256).coerceAtLeast(0)
            if (headLen > 0) {
                val head = String(data, start, headLen, Charsets.UTF_8)
                if (head.startsWith("WEBVTT")) return MimeTypes.TEXT_VTT
                if (head.startsWith("[Script Info]") || "\n[Script Info]" in head) return MimeTypes.TEXT_SSA
            }
            return MimeTypes.APPLICATION_SUBRIP
        }

        internal fun fromContentType(contentType: String?): String? = when (
            contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ENGLISH)
        ) {
            "text/vtt", "application/vtt" -> MimeTypes.TEXT_VTT
            "text/x-ssa", "text/x-ass", "application/x-ssa", "application/x-ass" -> MimeTypes.TEXT_SSA
            "application/x-subrip", "text/srt", "application/x-srt" -> MimeTypes.APPLICATION_SUBRIP
            else -> null
        }
    }
}
