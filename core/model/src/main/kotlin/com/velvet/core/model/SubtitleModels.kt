package com.velvet.core.model

import kotlinx.serialization.Serializable

@Serializable
enum class SubtitleFormat(
    val mimeType: String,
    val isSupportedV1: Boolean,
    val isExternalSupported: Boolean,
    val isEmbeddedSupported: Boolean,
) {
    SRT("application/x-subrip", true, true, true),
    WEBVTT("text/vtt", true, true, true),
    SSA_ASS("text/x-ssa", true, false, true),
    PGS("application/pgs", true, false, true),
    TX3G("application/x-quicktime-tx3g", true, false, true),
    UNSUPPORTED("application/octet-stream", false, false, false),
    ;

    companion object {
        fun fromMimeType(mimeType: String?): SubtitleFormat = when (mimeType?.substringBefore(';')?.trim()?.lowercase()) {
            "application/x-subrip", "text/srt", "application/x-srt" -> SRT
            "text/vtt", "application/vtt" -> WEBVTT
            "text/x-ssa", "text/x-ass", "application/x-ssa", "application/x-ass" -> SSA_ASS
            "application/pgs", "application/x-pgs" -> PGS
            "application/x-quicktime-tx3g" -> TX3G
            else -> UNSUPPORTED
        }

        fun fromDeclaredFormat(declared: String?): SubtitleFormat {
            val norm = declared?.substringBefore(';')?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return UNSUPPORTED
            fromMimeType(norm).takeIf { it != UNSUPPORTED }?.let { return it }
            return when (norm) {
                "srt", "subrip" -> SRT
                "vtt", "webvtt" -> WEBVTT
                "ass", "ssa" -> SSA_ASS
                "pgs", "sup" -> PGS
                "tx3g" -> TX3G
                else -> UNSUPPORTED
            }
        }

        fun fromUrlOrExtension(urlOrName: String?): SubtitleFormat {
            val clean = urlOrName?.substringBefore('?')?.substringBefore('#')?.trim()?.lowercase() ?: return UNSUPPORTED
            return when {
                clean.endsWith(".srt") -> SRT
                clean.endsWith(".vtt") || clean.endsWith(".webvtt") -> WEBVTT
                clean.endsWith(".ass") || clean.endsWith(".ssa") -> SSA_ASS
                clean.endsWith(".sup") || clean.endsWith(".pgs") -> PGS
                clean.endsWith(".tx3g") -> TX3G
                else -> UNSUPPORTED
            }
        }
    }
}

@Serializable
data class ExternalSubtitle(
    val id: String,
    val lang: String,
    val url: String,
    val label: String? = null,
    val addonId: String? = null,
    val format: SubtitleFormat = SubtitleFormat.fromUrlOrExtension(url),
) {
    override fun toString(): String = "ExternalSubtitle(id=$id, lang=$lang, format=$format, url=${TelemetryRedactor.redactUrl(url)})"
}

@Serializable
data class SubtitleCue(val startMs: Long, val endMs: Long, val text: String) {
    init {
        require(startMs >= 0L) { "startMs must be non-negative" }
        require(endMs >= startMs) { "endMs must be >= startMs" }
    }
}

data class ParsedSubtitleTrack(val format: SubtitleFormat, val cues: List<SubtitleCue>) {
    fun cuesAt(positionMs: Long): List<SubtitleCue> =
        if (positionMs < 0L || cues.isEmpty()) emptyList() else cues.filter { positionMs in it.startMs until it.endMs }
}

sealed interface SubtitleParseResult {
    data class Supported(val track: ParsedSubtitleTrack) : SubtitleParseResult
    data class UnsupportedGraceful(val detectedFormat: String, val reason: String) : SubtitleParseResult
}

/** Pure Kotlin parser for v1 external subtitle formats (SRT and WebVTT). */
object SubtitleParser {
    private val SRT_TIMING_REGEX = Regex("""(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})""")
    private val VTT_TIMING_REGEX = Regex("""(?:(\d{1,2}):)?(\d{2}):(\d{2})\.(\d{1,3})\s*-->\s*(?:(\d{1,2}):)?(\d{2}):(\d{2})\.(\d{1,3})""")
    private val INLINE_TAG_REGEX = Regex("""<[^>]+>""")
    private val BLANK_BLOCK_REGEX = Regex("""\n{2,}""")

    fun parseExternal(rawContent: String, hintedFormat: SubtitleFormat = SubtitleFormat.UNSUPPORTED): SubtitleParseResult {
        val cleaned = rawContent.removePrefix("\uFEFF").replace("\r\n", "\n").replace("\r", "\n")
        if (cleaned.isBlank()) return SubtitleParseResult.UnsupportedGraceful("empty", "Subtitle content is blank")
        if (cleaned.contains('\u0000')) return SubtitleParseResult.UnsupportedGraceful("binary", "Binary subtitle payload is unsupported as text")

        val format = when {
            cleaned.trimStart().startsWith("WEBVTT") || hintedFormat == SubtitleFormat.WEBVTT -> SubtitleFormat.WEBVTT
            hintedFormat == SubtitleFormat.SRT -> SubtitleFormat.SRT
            SRT_TIMING_REGEX.containsMatchIn(cleaned) -> SubtitleFormat.SRT
            VTT_TIMING_REGEX.containsMatchIn(cleaned) -> SubtitleFormat.WEBVTT
            cleaned.contains("[Script Info]") -> return SubtitleParseResult.UnsupportedGraceful(
                "SSA_ASS_EXTERNAL", "v1 supports SSA/ASS embedded in container via Media3, not external side-load parsing",
            )
            else -> return SubtitleParseResult.UnsupportedGraceful(hintedFormat.name, "Unrecognized or unsupported external subtitle format")
        }
        val cues = when (format) {
            SubtitleFormat.SRT -> parseBlocks(cleaned, SRT_TIMING_REGEX, skipVttHeaders = false)
            SubtitleFormat.WEBVTT -> parseBlocks(cleaned, VTT_TIMING_REGEX, skipVttHeaders = true)
            else -> emptyList()
        }
        return if (cues.isEmpty()) SubtitleParseResult.UnsupportedGraceful(format.name, "No valid timed cues parsed")
        else SubtitleParseResult.Supported(ParsedSubtitleTrack(format, cues.sortedBy { it.startMs }))
    }

    private fun parseBlocks(content: String, regex: Regex, skipVttHeaders: Boolean): List<SubtitleCue> = buildList {
        for (block in content.split(BLANK_BLOCK_REGEX)) {
            val lines = block.lines().map { it.trimEnd() }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) continue
            if (skipVttHeaders) {
                val first = lines.first().trim()
                if (first.startsWith("WEBVTT") || first.startsWith("NOTE") || first.startsWith("STYLE") || first.startsWith("REGION")) continue
            }
            val timingIdx = lines.indexOfFirst { regex.containsMatchIn(it) }
            if (timingIdx < 0) continue
            val m = regex.find(lines[timingIdx]) ?: continue
            val startMs = toMillis(m.groupValues[1].ifEmpty { "0" }.toLong(), m.groupValues[2].toLong(), m.groupValues[3].toLong(), normalizeMillis(m.groupValues[4]))
            val endMs = toMillis(m.groupValues[5].ifEmpty { "0" }.toLong(), m.groupValues[6].toLong(), m.groupValues[7].toLong(), normalizeMillis(m.groupValues[8]))
            if (endMs <= startMs) continue
            val text = INLINE_TAG_REGEX.replace(lines.drop(timingIdx + 1).joinToString("\n"), "").trim()
            if (text.isNotEmpty()) add(SubtitleCue(startMs, endMs, text))
        }
    }

    private fun normalizeMillis(raw: String): Long = when (raw.length) {
        1 -> raw.toLong() * 100L
        2 -> raw.toLong() * 10L
        else -> raw.take(3).toLong()
    }

    private fun toMillis(h: Long, m: Long, s: Long, ms: Long): Long = ((h * 60L + m) * 60L + s) * 1000L + ms
}

@Serializable
data class SubtitleTrackDescriptor(
    val id: String,
    val language: String?,
    val mimeType: String?,
    val format: SubtitleFormat = SubtitleFormat.fromMimeType(mimeType),
    val isForced: Boolean = false,
    val isDefault: Boolean = false,
    val isExternal: Boolean = false,
    val label: String? = null,
) {
    val isPlayableInV1: Boolean get() = format.isSupportedV1 && if (isExternal) format.isExternalSupported else format.isEmbeddedSupported
}

sealed interface SubtitleSelectionResult {
    data class Selected(val track: SubtitleTrackDescriptor, val reason: String) : SubtitleSelectionResult
    data class Disabled(val reason: String) : SubtitleSelectionResult
}

/** Pure v1 subtitle track selection policy. */
object SubtitleTrackPolicy {
    fun selectTrack(
        availableTracks: List<SubtitleTrackDescriptor>,
        subtitlesEnabledByUser: Boolean,
        preferredSubtitleLanguage: String?,
        activeAudioLanguage: String?,
        preferredAudioLanguage: String?,
    ): SubtitleSelectionResult {
        val supported = availableTracks.filter { it.isPlayableInV1 }
        if (supported.isEmpty()) {
            return SubtitleSelectionResult.Disabled(if (availableTracks.isEmpty()) "no_subtitle_tracks" else "only_unsupported_formats_ignored_gracefully")
        }
        if (!subtitlesEnabledByUser) {
            if (languagesMatch(activeAudioLanguage, preferredAudioLanguage)) {
                supported.firstOrNull { it.isForced && languagesMatch(it.language, preferredAudioLanguage) }
                    ?.let { return SubtitleSelectionResult.Selected(it, "forced_track_auto_enabled_matching_audio") }
            }
            return SubtitleSelectionResult.Disabled("subtitles_disabled_no_applicable_forced_track")
        }
        supported.firstOrNull { !it.isForced && languagesMatch(it.language, preferredSubtitleLanguage) }
            ?.let { return SubtitleSelectionResult.Selected(it, "preferred_language") }
        supported.firstOrNull { languagesMatch(it.language, preferredSubtitleLanguage) }
            ?.let { return SubtitleSelectionResult.Selected(it, "preferred_language_fallback") }
        return SubtitleSelectionResult.Selected(supported.firstOrNull { it.isDefault } ?: supported.first(), "default_or_first_supported")
    }

    internal fun languagesMatch(a: String?, b: String?): Boolean {
        val normA = normalizeLang(a) ?: return false
        val normB = normalizeLang(b) ?: return false
        return normA == normB
    }

    private fun normalizeLang(raw: String?): String? =
        raw?.trim()?.lowercase()?.substringBefore('-')?.substringBefore('_')?.takeIf { it.isNotEmpty() }?.let { ISO_639_2_TO_1[it] ?: it }

    private val ISO_639_2_TO_1 = mapOf(
        "eng" to "en", "pol" to "pl", "spa" to "es", "fra" to "fr", "fre" to "fr",
        "deu" to "de", "ger" to "de", "ita" to "it", "por" to "pt", "jpn" to "ja",
        "kor" to "ko", "zho" to "zh", "chi" to "zh", "rus" to "ru", "nld" to "nl", "dut" to "nl",
    )
}
