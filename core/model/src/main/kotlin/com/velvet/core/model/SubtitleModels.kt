package com.velvet.core.model

import kotlinx.serialization.Serializable

@Serializable
enum class SubtitleFormat(
    val mimeType: String,
    val isSupportedV1: Boolean,
    val isExternalSupported: Boolean,
    val isEmbeddedSupported: Boolean,
) {
    SRT("application/x-subrip", isSupportedV1 = true, isExternalSupported = true, isEmbeddedSupported = true),
    WEBVTT("text/vtt", isSupportedV1 = true, isExternalSupported = true, isEmbeddedSupported = true),
    SSA_ASS("text/x-ssa", isSupportedV1 = true, isExternalSupported = false, isEmbeddedSupported = true),
    PGS("application/pgs", isSupportedV1 = true, isExternalSupported = false, isEmbeddedSupported = true),
    TX3G("application/x-quicktime-tx3g", isSupportedV1 = true, isExternalSupported = false, isEmbeddedSupported = true),
    UNSUPPORTED("application/octet-stream", isSupportedV1 = false, isExternalSupported = false, isEmbeddedSupported = false),
    ;

    companion object {
        fun fromMimeType(mimeType: String?): SubtitleFormat {
            val normalized = mimeType?.substringBefore(';')?.trim()?.lowercase() ?: return UNSUPPORTED
            return when {
                normalized == "application/x-subrip" || normalized == "text/srt" || normalized == "application/x-srt" -> SRT
                normalized == "text/vtt" || normalized == "application/vtt" -> WEBVTT
                normalized == "text/x-ssa" || normalized == "text/x-ass" || normalized == "application/x-ssa" || normalized == "application/x-ass" -> SSA_ASS
                normalized == "application/pgs" || normalized == "application/x-pgs" -> PGS
                normalized == "application/x-quicktime-tx3g" -> TX3G
                else -> UNSUPPORTED
            }
        }

        /** Parses either a MIME type or a short addon format name (`vtt`, `webvtt`, `srt`, `ass`, `ssa`). */
        fun fromDeclaredFormat(declared: String?): SubtitleFormat {
            val normalized = declared?.substringBefore(';')?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                ?: return UNSUPPORTED
            val byMime = fromMimeType(normalized)
            if (byMime != UNSUPPORTED) return byMime
            return when (normalized) {
                "srt", "subrip" -> SRT
                "vtt", "webvtt" -> WEBVTT
                "ass", "ssa" -> SSA_ASS
                "pgs", "sup" -> PGS
                "tx3g" -> TX3G
                else -> UNSUPPORTED
            }
        }

        fun fromUrlOrExtension(urlOrName: String?): SubtitleFormat {
            val clean = urlOrName?.substringBefore('?')?.substringBefore('#')?.trim()?.lowercase()
                ?: return UNSUPPORTED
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
    override fun toString(): String =
        "ExternalSubtitle(id=$id, lang=$lang, format=$format, url=${TelemetryRedactor.redactUrl(url)})"
}

@Serializable
data class SubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val text: String,
) {
    init {
        require(startMs >= 0L) { "startMs must be non-negative" }
        require(endMs >= startMs) { "endMs must be >= startMs" }
    }
}

data class ParsedSubtitleTrack(
    val format: SubtitleFormat,
    val cues: List<SubtitleCue>,
) {
    /**
     * Returns all active timed cues at [positionMs], invariant before and after arbitrary seeks.
     */
    fun cuesAt(positionMs: Long): List<SubtitleCue> {
        if (positionMs < 0L || cues.isEmpty()) return emptyList()
        return cues.filter { positionMs in it.startMs until it.endMs }
    }
}

sealed interface SubtitleParseResult {
    data class Supported(val track: ParsedSubtitleTrack) : SubtitleParseResult
    data class UnsupportedGraceful(val detectedFormat: String, val reason: String) : SubtitleParseResult
}

/**
 * Pure Kotlin parser for v1 external subtitle formats (SRT and WebVTT) with graceful
 * non-throwing degradation on unsupported or malformed inputs.
 */
object SubtitleParser {
    private val SRT_TIMING_REGEX = Regex(
        """(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})""",
    )
    private val VTT_TIMING_REGEX = Regex(
        """(?:(\d{1,2}):)?(\d{2}):(\d{2})\.(\d{1,3})\s*-->\s*(?:(\d{1,2}):)?(\d{2}):(\d{2})\.(\d{1,3})""",
    )
    private val INLINE_TAG_REGEX = Regex("""<[^>]+>""")

    fun parseExternal(
        rawContent: String,
        hintedFormat: SubtitleFormat = SubtitleFormat.UNSUPPORTED,
    ): SubtitleParseResult {
        val cleaned = rawContent.removePrefix("\uFEFF").replace("\r\n", "\n").replace("\r", "\n")
        if (cleaned.isBlank()) {
            return SubtitleParseResult.UnsupportedGraceful("empty", "Subtitle content is blank")
        }
        if (cleaned.contains('\u0000')) {
            return SubtitleParseResult.UnsupportedGraceful("binary", "Binary subtitle payload is unsupported as text")
        }

        val format = when {
            cleaned.trimStart().startsWith("WEBVTT") -> SubtitleFormat.WEBVTT
            hintedFormat == SubtitleFormat.WEBVTT -> SubtitleFormat.WEBVTT
            hintedFormat == SubtitleFormat.SRT -> SubtitleFormat.SRT
            SRT_TIMING_REGEX.containsMatchIn(cleaned) -> SubtitleFormat.SRT
            VTT_TIMING_REGEX.containsMatchIn(cleaned) -> SubtitleFormat.WEBVTT
            cleaned.contains("[Script Info]") -> {
                return SubtitleParseResult.UnsupportedGraceful(
                    detectedFormat = "SSA_ASS_EXTERNAL",
                    reason = "v1 supports SSA/ASS embedded in container via Media3, not external side-load parsing",
                )
            }
            else -> {
                return SubtitleParseResult.UnsupportedGraceful(
                    detectedFormat = hintedFormat.name,
                    reason = "Unrecognized or unsupported external subtitle format",
                )
            }
        }

        val cues = when (format) {
            SubtitleFormat.SRT -> parseSrt(cleaned)
            SubtitleFormat.WEBVTT -> parseVtt(cleaned)
            else -> emptyList()
        }

        if (cues.isEmpty()) {
            return SubtitleParseResult.UnsupportedGraceful(format.name, "No valid timed cues parsed")
        }

        return SubtitleParseResult.Supported(
            ParsedSubtitleTrack(
                format = format,
                cues = cues.sortedBy { it.startMs },
            ),
        )
    }

    private fun parseSrt(content: String): List<SubtitleCue> {
        val blocks = content.split(Regex("""\n{2,}"""))
        val cues = mutableListOf<SubtitleCue>()
        for (block in blocks) {
            val lines = block.lines().map { it.trimEnd() }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) continue
            val timingIdx = lines.indexOfFirst { SRT_TIMING_REGEX.containsMatchIn(it) }
            if (timingIdx < 0) continue
            val match = SRT_TIMING_REGEX.find(lines[timingIdx]) ?: continue
            val startMs = toMillis(
                match.groupValues[1].toLong(),
                match.groupValues[2].toLong(),
                match.groupValues[3].toLong(),
                normalizeMillis(match.groupValues[4]),
            )
            val endMs = toMillis(
                match.groupValues[5].toLong(),
                match.groupValues[6].toLong(),
                match.groupValues[7].toLong(),
                normalizeMillis(match.groupValues[8]),
            )
            if (endMs <= startMs) continue
            val text = lines.drop(timingIdx + 1)
                .joinToString("\n")
                .let { INLINE_TAG_REGEX.replace(it, "") }
                .trim()
            if (text.isNotEmpty()) {
                cues.add(SubtitleCue(startMs = startMs, endMs = endMs, text = text))
            }
        }
        return cues
    }

    private fun parseVtt(content: String): List<SubtitleCue> {
        val blocks = content.split(Regex("""\n{2,}"""))
        val cues = mutableListOf<SubtitleCue>()
        for (block in blocks) {
            val lines = block.lines().map { it.trimEnd() }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) continue
            val first = lines.first().trim()
            if (first.startsWith("WEBVTT") || first.startsWith("NOTE") || first.startsWith("STYLE") || first.startsWith("REGION")) {
                continue
            }
            val timingIdx = lines.indexOfFirst { VTT_TIMING_REGEX.containsMatchIn(it) }
            if (timingIdx < 0) continue
            val match = VTT_TIMING_REGEX.find(lines[timingIdx]) ?: continue
            val startHours = match.groupValues[1].ifEmpty { "0" }.toLong()
            val startMs = toMillis(
                startHours,
                match.groupValues[2].toLong(),
                match.groupValues[3].toLong(),
                normalizeMillis(match.groupValues[4]),
            )
            val endHours = match.groupValues[5].ifEmpty { "0" }.toLong()
            val endMs = toMillis(
                endHours,
                match.groupValues[6].toLong(),
                match.groupValues[7].toLong(),
                normalizeMillis(match.groupValues[8]),
            )
            if (endMs <= startMs) continue
            val text = lines.drop(timingIdx + 1)
                .joinToString("\n")
                .let { INLINE_TAG_REGEX.replace(it, "") }
                .trim()
            if (text.isNotEmpty()) {
                cues.add(SubtitleCue(startMs = startMs, endMs = endMs, text = text))
            }
        }
        return cues
    }

    private fun normalizeMillis(raw: String): Long =
        when (raw.length) {
            1 -> raw.toLong() * 100L
            2 -> raw.toLong() * 10L
            else -> raw.take(3).toLong()
        }

    private fun toMillis(hours: Long, minutes: Long, seconds: Long, millis: Long): Long =
        ((hours * 60L + minutes) * 60L + seconds) * 1000L + millis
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
    val isPlayableInV1: Boolean
        get() = format.isSupportedV1 && if (isExternal) format.isExternalSupported else format.isEmbeddedSupported
}

sealed interface SubtitleSelectionResult {
    data class Selected(val track: SubtitleTrackDescriptor, val reason: String) : SubtitleSelectionResult
    data class Disabled(val reason: String) : SubtitleSelectionResult
}

/**
 * Pure v1 subtitle track selection policy:
 * - Filters out unsupported formats gracefully (never errors or stalls).
 * - Auto-enables a forced subtitle track when audio matches the user's preferred language,
 *   even if general subtitles are toggled off.
 */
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
            val reason = if (availableTracks.isEmpty()) "no_subtitle_tracks" else "only_unsupported_formats_ignored_gracefully"
            return SubtitleSelectionResult.Disabled(reason)
        }

        if (!subtitlesEnabledByUser) {
            val audioMatchesPreferred = languagesMatch(activeAudioLanguage, preferredAudioLanguage)
            if (audioMatchesPreferred) {
                val forcedTrack = supported.firstOrNull { track ->
                    track.isForced && languagesMatch(track.language, preferredAudioLanguage)
                }
                if (forcedTrack != null) {
                    return SubtitleSelectionResult.Selected(forcedTrack, "forced_track_auto_enabled_matching_audio")
                }
            }
            return SubtitleSelectionResult.Disabled("subtitles_disabled_no_applicable_forced_track")
        }

        val preferredNonForced = supported.firstOrNull { !it.isForced && languagesMatch(it.language, preferredSubtitleLanguage) }
        if (preferredNonForced != null) {
            return SubtitleSelectionResult.Selected(preferredNonForced, "preferred_language")
        }

        val preferredAny = supported.firstOrNull { languagesMatch(it.language, preferredSubtitleLanguage) }
        if (preferredAny != null) {
            return SubtitleSelectionResult.Selected(preferredAny, "preferred_language_fallback")
        }

        val defaultTrack = supported.firstOrNull { it.isDefault } ?: supported.first()
        return SubtitleSelectionResult.Selected(defaultTrack, "default_or_first_supported")
    }

    internal fun languagesMatch(a: String?, b: String?): Boolean {
        val normA = normalizeLang(a) ?: return false
        val normB = normalizeLang(b) ?: return false
        return normA == normB
    }

    private fun normalizeLang(raw: String?): String? {
        val base = raw?.trim()?.lowercase()?.substringBefore('-')?.substringBefore('_')?.takeIf { it.isNotEmpty() }
            ?: return null
        return ISO_639_2_TO_1[base] ?: base
    }

    private val ISO_639_2_TO_1 = mapOf(
        "eng" to "en",
        "pol" to "pl",
        "spa" to "es",
        "fra" to "fr",
        "fre" to "fr",
        "deu" to "de",
        "ger" to "de",
        "ita" to "it",
        "por" to "pt",
        "jpn" to "ja",
        "kor" to "ko",
        "zho" to "zh",
        "chi" to "zh",
        "rus" to "ru",
        "nld" to "nl",
        "dut" to "nl",
    )
}
