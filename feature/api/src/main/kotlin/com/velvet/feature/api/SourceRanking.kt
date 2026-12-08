package com.velvet.feature.api

import com.velvet.core.model.StreamSource

/**
 * Which source plays when the viewer has not chosen one. The standing
 * preference is the best picture, then the best sound this TV can pass
 * through, in that order:
 *
 * 1. resolution: 4K, then 1080p, 720p, 480p;
 * 2. dynamic range: Dolby Vision, HDR10+, HDR10, then SDR or unstated;
 * 3. audio: E-AC-3 Atmos (passed through), TrueHD Atmos (the TV decodes it to
 *    PCM, so it ranks below), other lossless, multichannel, unstated, stereo;
 * 4. a source served directly over HTTP, such as a home library, before one
 *    that has to be fetched;
 * 5. size: among files of a sane size the larger one, which has the higher
 *    bitrate; then files of unstated size; last, files over [OVERSIZE_GB],
 *    so a full-disc remux does not beat an equal web release;
 * 6. the addon's own order.
 *
 * Sources keep their list order on screen; only the default changes.
 */
fun defaultSourceIndex(sources: List<SourceOption>): Int =
    sources.indices.maxWithOrNull(
        compareBy<Int>({ resolutionRank(sources[it].quality) }, { dynamicRangeRank(sources[it].dynamicRange) }, { audioRank(sources[it].audio) })
            .thenBy { if (sources[it].stream is StreamSource.DirectHttp) 1 else 0 }
            .thenBy { sizeRank(sizeGb(sources[it].sizeLabel)) }
            .thenBy { -it },
    ) ?: 0

internal fun resolutionRank(quality: String): Int = when {
    quality.contains("4K", ignoreCase = true) || quality.contains("2160") -> 4
    quality.contains("1080") -> 3
    quality.contains("720") -> 2
    quality.contains("480") -> 1
    else -> 0
}

internal fun dynamicRangeRank(range: String): Int = when {
    range.contains("Dolby Vision", ignoreCase = true) -> 4
    range.contains("HDR10+", ignoreCase = true) -> 3
    range.contains("HDR", ignoreCase = true) -> 2
    else -> 1
}

internal fun audioRank(audio: String): Int {
    val atmos = audio.contains("Atmos", ignoreCase = true)
    val trueHd = audio.contains("TrueHD", ignoreCase = true)
    val lossless = trueHd || audio.contains("DTS-HD", ignoreCase = true) || audio.contains("DTS:X", ignoreCase = true)
    return when {
        atmos && !trueHd && audio.contains("E-AC-3", ignoreCase = true) -> 60
        atmos && trueHd -> 50
        lossless -> 40
        Regex("[57]\\.1").containsMatchIn(audio) || atmos -> 30
        audio.isBlank() -> 25
        Regex("2\\.0").containsMatchIn(audio) || audio.contains("AAC", ignoreCase = true) -> 20
        // A named codec with no channel count is most often multichannel.
        else -> 30
    }
}

/** Above this a file is a disc remux: far more data than a TV on a home network needs. */
const val OVERSIZE_GB = 45.0

/** Higher is better. Sane sizes score 1000 and up, growing with size; unknown 500; oversize below, shrinking with size. */
internal fun sizeRank(gb: Double?): Double = when {
    gb == null -> 500.0
    gb <= OVERSIZE_GB -> 1000.0 + gb
    else -> 400.0 - gb
}

internal fun sizeGb(label: String): Double? {
    val match = Regex("(\\d+(?:\\.\\d+)?)\\s*(GB|MB)", RegexOption.IGNORE_CASE).find(label) ?: return null
    val value = match.groupValues[1].toDoubleOrNull() ?: return null
    return if (match.groupValues[2].equals("MB", ignoreCase = true)) value / 1024.0 else value
}

/**
 * What identifies a viewer's manual choice well enough to find it again: the
 * binge group when the addon gives one (it survives from episode to episode),
 * otherwise the facts the list shows, without the size, which differs per file.
 */
val SourceOption.pickKey: String get() = bingeGroup ?: "$addonName|$quality|$dynamicRange|$audio"

/** The source to start with: the viewer's remembered choice for this title when it is still offered, else the default. */
fun chooseSource(sources: List<SourceOption>, rememberedPickKey: String?): Int {
    if (rememberedPickKey != null) {
        val remembered = sources.indexOfFirst { it.pickKey == rememberedPickKey }
        if (remembered >= 0) return remembered
    }
    return defaultSourceIndex(sources)
}

/** Remembers which source the viewer picked by hand, per title. */
interface SourcePicks {
    fun pickFor(titleId: String): String?
    fun remember(titleId: String, pickKey: String)
}

/** Remembers for as long as the process lives. The app supplies a stored one. */
class InMemorySourcePicks : SourcePicks {
    private val picks = HashMap<String, String>()
    override fun pickFor(titleId: String): String? = picks[titleId]
    override fun remember(titleId: String, pickKey: String) {
        picks[titleId] = pickKey
    }
}
