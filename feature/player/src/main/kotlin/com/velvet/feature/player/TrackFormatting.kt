package com.velvet.feature.player

import androidx.media3.common.MimeTypes
import com.velvet.core.model.tracks.AudioOutput
import com.velvet.core.model.tracks.LanguageCodes
import com.velvet.core.model.tracks.LiveAudioTrack
import com.velvet.core.model.tracks.LiveTextTrack
import com.velvet.core.model.tracks.PlayerTracks
import com.velvet.feature.api.SourceOption
import com.velvet.ui.MenuItem
import java.util.Locale
import kotlin.math.abs

/** Human-readable display name for a BCP 47 / ISO 639 language tag, or `"Unknown"` when undetermined. */
fun languageDisplayName(tag: String?): String {
    val full = LanguageCodes.fullTag(tag) ?: return "Unknown"
    val locale = Locale.forLanguageTag(full)
    val base = locale.getDisplayLanguage(Locale.ENGLISH).takeIf { it.isNotBlank() && !it.equals(full, ignoreCase = true) }
        ?: full.uppercase(Locale.ENGLISH)
    val script = when (locale.script.lowercase(Locale.ENGLISH)) {
        "hant" -> "Traditional"
        "hans" -> "Simplified"
        else -> null
    }
    val region = locale.getDisplayCountry(Locale.ENGLISH).takeIf { it.isNotBlank() }
    val qualifier = listOfNotNull(script, region).joinToString(", ")
    return if (qualifier.isNotEmpty()) "$base ($qualifier)" else base
}

/** Short codec name for an audio sample MIME type. */
fun shortAudioCodec(mimeType: String?): String? = when (mimeType?.lowercase(Locale.ENGLISH)) {
    MimeTypes.AUDIO_TRUEHD -> "TrueHD"
    MimeTypes.AUDIO_DTS_HD -> "DTS-HD"
    MimeTypes.AUDIO_DTS_X -> "DTS:X"
    MimeTypes.AUDIO_E_AC3_JOC -> "E-AC-3 Atmos"
    MimeTypes.AUDIO_E_AC3 -> "E-AC-3"
    MimeTypes.AUDIO_DTS -> "DTS"
    MimeTypes.AUDIO_AC3 -> "AC-3"
    MimeTypes.AUDIO_AAC -> "AAC"
    MimeTypes.AUDIO_OPUS -> "Opus"
    MimeTypes.AUDIO_FLAC -> "FLAC"
    MimeTypes.AUDIO_MPEG -> "MP3"
    MimeTypes.AUDIO_VORBIS -> "Vorbis"
    MimeTypes.AUDIO_RAW -> "PCM"
    else -> null
}

/** Short channel layout string (`7.1`, `5.1`, `2.0`, `1.0`). */
fun shortChannelLayout(channels: Int): String? = when {
    channels == 8 -> "7.1"
    channels == 6 -> "5.1"
    channels == 2 -> "2.0"
    channels == 1 -> "1.0"
    channels > 0 -> "${channels}ch"
    else -> null
}

/** Formats one live audio track for the Audio menu: language, codec/channels/label, optional PCM tag. */
fun audioTrackMenuItem(track: LiveAudioTrack): MenuItem {
    val c = track.candidate
    val lang = languageDisplayName(c.language)
    val customLabel = c.label?.trim()?.takeIf { it.isNotEmpty() }
    val label = if (lang == "Unknown" && customLabel != null) customLabel else lang

    val codec = shortAudioCodec(c.codec)
    val channels = shortChannelLayout(c.channelCount)
    val atmos = c.isAtmos && (codec == null || "Atmos" !in codec)
    val role = when {
        c.flaggedDescribesVideo || customLabel?.contains("description", ignoreCase = true) == true ||
            customLabel?.contains("descriptive", ignoreCase = true) == true -> "Audio Description"
        c.flaggedCommentary || customLabel?.contains("commentary", ignoreCase = true) == true -> "Commentary"
        else -> null
    }
    val extraLabel = customLabel?.takeIf { text ->
        lang != "Unknown" &&
            role == null &&
            hasMeaningfulAudioExtra(text, lang, codec, channels)
    }

    val parts = buildList {
        if (codec != null) add(if (atmos) "$codec Atmos" else codec) else if (atmos) add("Atmos")
        if (channels != null) add(channels)
        if (role != null) add(role)
        if (extraLabel != null) add(extraLabel)
    }

    val pcmTag = if (isLosslessDecodedToPcm(track)) {
        if (channels != null) "PCM $channels" else "PCM"
    } else {
        null
    }

    return MenuItem(
        label = label,
        detail = parts.joinToString(" · ").takeIf { it.isNotEmpty() },
        tag = pcmTag,
    )
}

/** True when a lossless receiver codec (TrueHD, DTS-HD, DTS:X) is being decoded to PCM. */
internal fun isLosslessDecodedToPcm(track: LiveAudioTrack): Boolean =
    track.candidate.output == AudioOutput.DECODED && track.candidate.codec in LOSSLESS_RECEIVER_CODECS

/**
 * Whether the player top bar shows the PCM warning badge. Reads the actually selected audio track
 * when tracks are known (both during real playback and in preview/demo mode), only warning for
 * lossless receiver codecs (TrueHD, DTS-HD, DTS:X) that are being decoded to PCM.
 */
internal fun showPcmBadge(
    source: SourceOption,
    engineDecodingToPcm: Boolean?,
    tracks: PlayerTracks,
): Boolean {
    val selected = tracks.selectedAudioTrack
    if (selected != null) {
        if (selected.candidate.codec !in LOSSLESS_RECEIVER_CODECS) return false
        return engineDecodingToPcm ?: (selected.candidate.output == AudioOutput.DECODED)
    }
    if (!source.decodesToPcm) return false
    return engineDecodingToPcm ?: true
}

/** Formats the PCM warning badge from the actually selected audio track, falling back to [source]. */
internal fun pcmBadge(source: SourceOption, selectedAudio: LiveAudioTrack?): Pair<String, String> {
    val codec = selectedAudio?.candidate?.codec?.let(::shortAudioCodec)
    if (codec != null) {
        val layout = shortChannelLayout(selectedAudio.candidate.channelCount)
        return (if (layout != null) "PCM $layout" else "PCM") to "$codec decoded on TV"
    }
    return pcmBadge(source)
}

private val LOSSLESS_RECEIVER_CODECS = setOf(
    MimeTypes.AUDIO_TRUEHD,
    MimeTypes.AUDIO_DTS_HD,
    MimeTypes.AUDIO_DTS_X,
)

/** Short format name for a subtitle MIME type. */
fun shortSubtitleFormat(mimeType: String?): String? = when (mimeType?.lowercase(Locale.ENGLISH)) {
    MimeTypes.APPLICATION_SUBRIP, "text/srt" -> "SRT"
    MimeTypes.TEXT_VTT, "application/vtt" -> "VTT"
    MimeTypes.TEXT_SSA, "text/x-ass" -> "ASS"
    MimeTypes.APPLICATION_TX3G -> "tx3g"
    MimeTypes.APPLICATION_PGS, "application/x-pgs" -> "PGS"
    MimeTypes.APPLICATION_VOBSUB -> "VobSub"
    MimeTypes.APPLICATION_DVBSUBS -> "DVB"
    MimeTypes.APPLICATION_CEA608, MimeTypes.APPLICATION_CEA708 -> "CC"
    else -> null
}

/** Formats one live subtitle track for the Subtitles menu. */
fun subtitleTrackMenuItem(track: LiveTextTrack): MenuItem {
    val c = track.candidate
    val lang = languageDisplayName(c.language)
    val customLabel = c.label?.trim()?.takeIf { it.isNotEmpty() }
    val label = if (lang == "Unknown" && customLabel != null) customLabel else lang

    val lowerLabel = customLabel?.lowercase(Locale.ENGLISH).orEmpty()
    val forced = c.flaggedForced || (FORCED_WORD.containsMatchIn(lowerLabel) && !NOT_FORCED.containsMatchIn(lowerLabel))
    val sdh = c.flaggedHearingImpaired || "sdh" in lowerLabel || "hearing impaired" in lowerLabel || "hearing-impaired" in lowerLabel
    val commentary = c.flaggedCommentary || "commentary" in lowerLabel
    val format = shortSubtitleFormat(track.mimeType)

    val extraLabel = customLabel?.takeIf { text ->
        lang != "Unknown" &&
            hasMeaningfulSubtitleExtra(text, lang, format)
    }

    val parts = buildList {
        if (forced) add("Forced")
        if (sdh) add("SDH")
        if (commentary) add("Commentary")
        if (extraLabel != null) add(extraLabel)
        if (format != null) add(format)
        if (c.external) add("Addon")
    }

    return MenuItem(
        label = label,
        detail = parts.joinToString(" · ").takeIf { it.isNotEmpty() },
    )
}

/** Formats a subtitle timing offset (`0.0 s`, `+0.4 s`, `-1.2 s`). Positive shows subtitles later. */
fun formatSubtitleOffset(offsetMs: Long): String {
    if (offsetMs == 0L) return "0.0 s"
    val sign = if (offsetMs > 0L) "+" else "−"
    val magnitude = abs(offsetMs)
    return if (magnitude % 100L == 0L) {
        "$sign${magnitude / 1000L}.${(magnitude % 1000L) / 100L} s"
    } else {
        "$sign$magnitude ms"
    }
}

/** One-line reason why subtitle timing adjustment is disabled (Issue #7 decision D-e). */
fun timingDisabledReason(track: LiveTextTrack?): String {
    if (track == null) return "Turn on subtitles to adjust timing"
    return when (shortSubtitleFormat(track.mimeType)) {
        "tx3g" -> "Not adjustable for tx3g tracks"
        "PGS" -> "Not adjustable for PGS image subtitles"
        "VobSub" -> "Not adjustable for VobSub image subtitles"
        "DVB" -> "Not adjustable for DVB image subtitles"
        "CC" -> "Not adjustable for closed captions"
        else -> "Not adjustable for this subtitle format"
    }
}

private val FORCED_WORD = Regex("""\bforced\b""")
private val NOT_FORCED = Regex("""\b(non|not|un)[\s-]?forced\b""")

private fun hasMeaningfulSubtitleExtra(label: String, languageName: String, format: String?): Boolean {
    var rest = stripToken(label, languageName)
    // Also strip base language name without region/script suffix (e.g. "Portuguese" from "Portuguese (Brazil)").
    val baseLang = languageName.substringBefore(" (").trim()
    if (baseLang != languageName) rest = stripToken(rest, baseLang)
    if (format != null) rest = stripToken(rest, format)
    for (token in REDUNDANT_SUBTITLE_TOKENS) {
        rest = stripToken(rest, token)
    }
    return rest.any { it.isLetterOrDigit() }
}

private fun hasMeaningfulAudioExtra(label: String, languageName: String, codec: String?, channels: String?): Boolean {
    var rest = stripToken(label, languageName)
    val baseLang = languageName.substringBefore(" (").trim()
    if (baseLang != languageName) rest = stripToken(rest, baseLang)
    if (codec != null) rest = stripToken(rest, codec)
    if (channels != null) rest = stripToken(rest, channels)
    for (token in REDUNDANT_AUDIO_TOKENS) {
        rest = stripToken(rest, token)
    }
    return rest.any { it.isLetterOrDigit() }
}

private fun stripToken(text: String, token: String): String {
    if (token.isBlank()) return text
    return Regex("""(?i)(?<![A-Za-z0-9])${Regex.escape(token)}(?![A-Za-z0-9])""").replace(text, " ")
}

private val REDUNDANT_SUBTITLE_TOKENS = listOf(
    "hearing impaired", "hearing-impaired", "forced", "sdh", "commentary",
    "pgs", "srt", "subrip", "vtt", "webvtt", "ass", "ssa", "tx3g", "vobsub", "dvb", "cc",
    "subtitles", "subtitle", "subs", "addon", "full",
)

private val REDUNDANT_AUDIO_TOKENS = listOf(
    "audio description", "descriptive", "commentary",
    "dolby atmos", "atmos", "joc", "truehd", "dts-hd", "dts-hd ma", "dts:x", "dts",
    "e-ac-3", "eac3", "ddp", "dd+", "ac-3", "ac3", "aac", "opus", "flac", "mp3", "vorbis", "pcm",
    "7.1", "5.1", "2.0", "1.0", "surround", "stereo", "mono",
)
