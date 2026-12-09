package com.velvet.feature.api

import com.velvet.core.model.StreamSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.security.MessageDigest

/**
 * Which source plays when the viewer has not chosen one. The standing
 * preference is the best picture, then the best sound this TV can pass
 * through, in that order:
 *
 * 1. resolution: 4K, then 1080p, 720p, 480p;
 * 2. dynamic range: Dolby Vision, HDR10+, HDR10, then SDR or unstated;
 * 3. audio: E-AC-3 Atmos, also written "JOC" (passed through), TrueHD Atmos
 *    (the TV decodes it to PCM, so it ranks below), DTS:X, TrueHD, DTS-HD,
 *    multichannel, unstated, stereo;
 * 4. a source served directly over HTTP, such as a home library, before one
 *    that has to be fetched;
 * 5. seeders: of torrents equal in picture and sound, the one more peers
 *    hold; one whose addon does not say counts as having [MIN_SEEDERS];
 * 6. size: the larger file, which has the higher bitrate; then files of
 *    unstated size;
 * 7. the addon's own order.
 *
 * Before all of that comes whether the source can be expected to play. A
 * torrent whose average bitrate (its size over the runtime) is above
 * [MAX_AVERAGE_MBIT] ranks below every source within that cap, whatever its
 * picture: the streaming server does not deliver it fast enough. Then a
 * torrent the addon gives fewer than [MIN_SEEDERS] seeders ranks below every
 * other source, because the best picture nobody is sharing does not play.
 *
 * [runtimeMs] is the video's length, zero when unknown. Without it no bitrate
 * can be worked out, and files over [OVERSIZE_GB] rank last by size instead.
 *
 * Sources keep their list order on screen; only the default changes.
 */
fun defaultSourceIndex(sources: List<SourceOption>, runtimeMs: Long): Int = rankedSourceIndices(sources, runtimeMs).firstOrNull() ?: 0

/** Below this many seeders a torrent is not expected to start in reasonable time. */
const val MIN_SEEDERS = 5

/** Every source's place in the list, best first, by the order [defaultSourceIndex] describes. */
fun rankedSourceIndices(sources: List<SourceOption>, runtimeMs: Long): List<Int> =
    sources.indices.sortedWith(
        compareBy<Int>({ if (sources[it].overBitrateCap(runtimeMs)) 0 else 1 }, { if (sources[it].poorlySeeded) 0 else 1 }, { resolutionRank(sources[it].quality) }, { dynamicRangeRank(sources[it].dynamicRange) }, { audioRank(sources[it].audio) })
            .thenBy { if (sources[it].stream is StreamSource.DirectHttp) 1 else 0 }
            // A count the addon does not state is taken as just enough: it neither loses to every
            // stated count nor beats one that is known to be good.
            .thenBy { sources[it].seeders ?: MIN_SEEDERS }
            .thenBy { sizeRank(sizeGb(sources[it].sizeLabel), runtimeKnown = runtimeMs > 0L) }
            .thenBy { -it }
            .reversed(),
    )

/** A torrent its addon says almost nobody holds. One whose addon does not say is given the benefit of the doubt. */
val SourceOption.poorlySeeded: Boolean get() = stream is StreamSource.RemoteTorrent && seeders != null && seeders < MIN_SEEDERS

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

private val MULTICHANNEL = Regex("[57]\\.1")
private val STEREO = Regex("2\\.0")
private val JOC = Regex("\\bJOC\\b", RegexOption.IGNORE_CASE)
private val SIZE_LABEL = Regex("(\\d+(?:\\.\\d+)?)\\s*(GB|MB)", RegexOption.IGNORE_CASE)

internal fun audioRank(audio: String): Int {
    // "JOC" is how a release names Atmos carried in Dolby Digital Plus.
    val atmos = audio.contains("Atmos", ignoreCase = true) || JOC.containsMatchIn(audio)
    val trueHd = audio.contains("TrueHD", ignoreCase = true)
    val eac3 = audio.contains("E-AC-3", ignoreCase = true)
    return when {
        atmos && eac3 && !trueHd -> 60
        atmos && trueHd -> 50
        audio.contains("DTS:X", ignoreCase = true) -> 45
        trueHd -> 42
        audio.contains("DTS-HD", ignoreCase = true) -> 40
        MULTICHANNEL.containsMatchIn(audio) || atmos -> 30
        audio.isBlank() -> 25
        STEREO.containsMatchIn(audio) || audio.contains("AAC", ignoreCase = true) -> 20
        // A named codec with no channel count is most often multichannel.
        else -> 30
    }
}

/** The most a torrent may average, in Mbit/s, to play by default: the streaming server sustains about 80 through the VPN. */
const val MAX_AVERAGE_MBIT = 60.0

/** Size over runtime, in Mbit/s, with the gigabyte the size labels use (a thousand megabytes). Null when either is unknown. */
internal fun averageMbit(gb: Double?, runtimeMs: Long): Double? = if (gb == null || runtimeMs <= 0L) null else gb * 8_000.0 / (runtimeMs / 1000.0)

/** A torrent the streaming server cannot deliver as fast as it plays. A direct source does not come through that server. */
fun SourceOption.overBitrateCap(runtimeMs: Long): Boolean =
    stream is StreamSource.RemoteTorrent && (averageMbit(sizeGb(sizeLabel), runtimeMs) ?: 0.0) > MAX_AVERAGE_MBIT

/** Without a runtime, above this a file is taken for a disc remux. */
const val OVERSIZE_GB = 45.0

/**
 * Higher is better. Known sizes score 1000 and up, growing with size; unknown 500. Only when
 * the runtime is unknown, so that no bitrate tells, oversize files score below, shrinking with size.
 */
internal fun sizeRank(gb: Double?, runtimeKnown: Boolean): Double = when {
    gb == null -> 500.0
    runtimeKnown || gb <= OVERSIZE_GB -> 1000.0 + gb
    else -> 400.0 - gb
}

internal fun sizeGb(label: String): Double? {
    val match = SIZE_LABEL.find(label) ?: return null
    val value = match.groupValues[1].toDoubleOrNull() ?: return null
    return if (match.groupValues[2].equals("MB", ignoreCase = true)) value / 1024.0 else value
}

/**
 * What identifies a viewer's manual choice well enough to find it again: the
 * binge group when the addon gives one (it survives from episode to episode),
 * otherwise the facts the list shows, without the size, which differs per file.
 */
val SourceOption.pickKey: String get() = bingeGroup ?: "$addonName|$quality|$dynamicRange|$audio"

/**
 * Names one exact stream without revealing it: a short hash of what makes it
 * that stream. Two sources with the same labels still differ here.
 */
fun sourceFingerprint(source: StreamSource): String {
    val identity = when (source) {
        // The same address fetched with other headers is another stream. Header names are
        // compared without case and in a fixed order; only the hash of all this is kept.
        is StreamSource.DirectHttp -> "http|${source.url}|" +
            source.requestHeaders.map { (name, value) -> "${name.trim().lowercase()}=${value.trim()}" }.sorted().joinToString("\n")
        is StreamSource.RemoteTorrent -> "torrent|${source.infoHash.lowercase()}|${source.fileIdx}|${source.seriesInfo?.season}|${source.seriesInfo?.episode}"
    }
    return MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8)).take(8).joinToString("") { "%02x".format(it) }
}

/** A viewer's manual choice: the exact stream, and the group that finds its like in another episode. */
data class SourcePick(val exact: String?, val group: String)

val SourceOption.pick: SourcePick get() = SourcePick(stream?.let(::sourceFingerprint), pickKey)

/**
 * The source to start with: the very stream the viewer chose when it is still
 * offered, else one of the same group (the next episode's), else the default
 * for a video [runtimeMs] long (zero when unknown).
 */
fun chooseSource(sources: List<SourceOption>, remembered: SourcePick?, runtimeMs: Long): Int {
    if (remembered != null) {
        val same = if (remembered.exact == null) -1 else sources.indexOfFirst { it.stream?.let(::sourceFingerprint) == remembered.exact }
        if (same >= 0) return same
        val alike = sources.indexOfFirst { it.pickKey == remembered.group }
        if (alike >= 0) return alike
    }
    return defaultSourceIndex(sources, runtimeMs)
}

/** Remembers which source the viewer picked by hand, per title. The app's stored one keeps them per account. */
interface SourcePicks {
    fun pickFor(titleId: String): SourcePick?
    fun remember(titleId: String, pick: SourcePick)

    /**
     * Moves on every time a choice is remembered. A screen that shows which
     * source will play watches it, so what it shows is never an older choice
     * than the one a player made while that screen was underneath.
     */
    val changes: StateFlow<Int>
}

/** Remembers for as long as the process lives. The app supplies a stored one. */
class InMemorySourcePicks : SourcePicks {
    private val picks = HashMap<String, SourcePick>()
    private val remembered = MutableStateFlow(0)
    override val changes: StateFlow<Int> = remembered
    override fun pickFor(titleId: String): SourcePick? = picks[titleId]
    override fun remember(titleId: String, pick: SourcePick) {
        picks[titleId] = pick
        remembered.update { it + 1 }
    }
}
