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

fun shortChannelLayout(channels: Int): String? = when {
    channels == 8 -> "7.1"
    channels == 6 -> "5.1"
    channels == 2 -> "2.0"
    channels == 1 -> "1.0"
    channels > 0 -> "${channels}ch"
    else -> null
}

fun audioTrackMenuItem(track: LiveAudioTrack): MenuItem {
    val c = track.candidate
    val lang = languageDisplayName(c.language)
    val custom = c.label?.trim()?.takeIf { it.isNotEmpty() }
    val codec = shortAudioCodec(c.codec)
    val channels = shortChannelLayout(c.channelCount)
    val atmos = c.isAtmos && (codec == null || "Atmos" !in codec)
    val role = when {
        c.flaggedDescribesVideo || custom?.contains("description", true) == true || custom?.contains("descriptive", true) == true -> "Audio Description"
        c.flaggedCommentary || custom?.contains("commentary", true) == true -> "Commentary"
        else -> null
    }
    val extra = custom?.takeIf { lang != "Unknown" && role == null && hasMeaningfulExtra(it, lang, listOfNotNull(codec, channels), REDUNDANT_AUDIO_TOKENS) }
    val parts = listOfNotNull(
        when {
            codec != null -> if (atmos) "$codec Atmos" else codec
            atmos -> "Atmos"
            else -> null
        },
        channels,
        role,
        extra,
    )
    val pcmTag = if (isLosslessDecodedToPcm(track)) (if (channels != null) "PCM $channels" else "PCM") else null
    return MenuItem(
        label = if (lang == "Unknown" && custom != null) custom else lang,
        detail = parts.joinToString(" · ").takeIf { it.isNotEmpty() },
        tag = pcmTag,
    )
}

internal fun isLosslessDecodedToPcm(track: LiveAudioTrack): Boolean =
    track.candidate.output == AudioOutput.DECODED && track.candidate.codec in LOSSLESS_RECEIVER_CODECS

internal fun showPcmBadge(source: SourceOption, engineDecodingToPcm: Boolean?, tracks: PlayerTracks): Boolean {
    val selected = tracks.selectedAudioTrack
    if (selected != null) {
        if (selected.candidate.codec !in LOSSLESS_RECEIVER_CODECS) return false
        return engineDecodingToPcm ?: (selected.candidate.output == AudioOutput.DECODED)
    }
    return source.decodesToPcm && (engineDecodingToPcm ?: true)
}

internal fun pcmBadge(source: SourceOption, selectedAudio: LiveAudioTrack?): Pair<String, String> {
    val codec = selectedAudio?.candidate?.codec?.let(::shortAudioCodec) ?: return pcmBadge(source)
    val layout = shortChannelLayout(selectedAudio.candidate.channelCount)
    return (if (layout != null) "PCM $layout" else "PCM") to "$codec decoded on TV"
}

private val LOSSLESS_RECEIVER_CODECS = setOf(MimeTypes.AUDIO_TRUEHD, MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_X)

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

fun subtitleTrackMenuItem(track: LiveTextTrack): MenuItem {
    val c = track.candidate
    val lang = languageDisplayName(c.language)
    val custom = c.label?.trim()?.takeIf { it.isNotEmpty() }
    val lower = custom?.lowercase(Locale.ENGLISH).orEmpty()
    val forced = c.flaggedForced || (FORCED_WORD.containsMatchIn(lower) && !NOT_FORCED.containsMatchIn(lower))
    val sdh = c.flaggedHearingImpaired || "sdh" in lower || "hearing impaired" in lower || "hearing-impaired" in lower
    val commentary = c.flaggedCommentary || "commentary" in lower
    val format = shortSubtitleFormat(track.mimeType)
    val extra = custom?.takeIf { lang != "Unknown" && hasMeaningfulExtra(it, lang, listOfNotNull(format), REDUNDANT_SUBTITLE_TOKENS) }
    val parts = listOfNotNull(
        if (forced) "Forced" else null,
        if (sdh) "SDH" else null,
        if (commentary) "Commentary" else null,
        extra,
        format,
        if (c.external) "Addon" else null,
    )
    return MenuItem(
        label = if (lang == "Unknown" && custom != null) custom else lang,
        detail = parts.joinToString(" · ").takeIf { it.isNotEmpty() },
    )
}

fun formatSubtitleOffset(offsetMs: Long): String {
    if (offsetMs == 0L) return "0.0 s"
    val sign = if (offsetMs > 0L) "+" else "−"
    val mag = abs(offsetMs)
    return if (mag % 100L == 0L) "$sign${mag / 1000L}.${(mag % 1000L) / 100L} s" else "$sign$mag ms"
}

fun timingDisabledReason(track: LiveTextTrack?): String = when {
    track == null -> "Turn on subtitles to adjust timing"
    else -> when (shortSubtitleFormat(track.mimeType)) {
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

private fun hasMeaningfulExtra(label: String, languageName: String, dynamicTokens: List<String>, staticTokens: List<String>): Boolean {
    var rest = stripToken(label, languageName)
    val baseLang = languageName.substringBefore(" (").trim()
    if (baseLang != languageName) rest = stripToken(rest, baseLang)
    for (token in dynamicTokens) rest = stripToken(rest, token)
    for (token in staticTokens) rest = stripToken(rest, token)
    return rest.any { it.isLetterOrDigit() }
}

private fun stripToken(text: String, token: String): String =
    if (token.isBlank()) text else Regex("""(?i)(?<![A-Za-z0-9])${Regex.escape(token)}(?![A-Za-z0-9])""").replace(text, " ")

private val REDUNDANT_SUBTITLE_TOKENS = listOf(
    "hearing impaired", "hearing-impaired", "forced", "sdh", "commentary",
    "pgs", "srt", "subrip", "vtt", "webvtt", "ass", "ssa", "tx3g", "vobsub", "dvb", "cc",
    "subtitles", "subtitle", "subs", "addon", "full",
)

private val REDUNDANT_AUDIO_TOKENS = listOf(
    "audio description", "descriptive", "commentary", "dolby atmos", "atmos", "joc",
    "truehd", "dts-hd", "dts-hd ma", "dts:x", "dts", "e-ac-3", "eac3", "ddp", "dd+",
    "ac-3", "ac3", "aac", "opus", "flac", "mp3", "vorbis", "pcm",
    "7.1", "5.1", "2.0", "1.0", "surround", "stereo", "mono",
)
