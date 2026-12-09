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
 * can be worked out, and files over [OVERSIZE_BYTES] rank last by size instead.
 *
 * Sources keep their list order on screen; only the default changes.
 */
fun defaultSourceIndex(
    sources: List<SourceOption>,
    runtimeMs: Long,
    originalLanguage: String? = null,
): Int = rankedSourceIndices(sources, runtimeMs, originalLanguage).firstOrNull() ?: 0

/** Below this many seeders a torrent is not expected to start in reasonable time. */
const val MIN_SEEDERS = 5

/** Every source's place in the list, best first, by playability, original-language match, then quality. */
fun rankedSourceIndices(
    sources: List<SourceOption>,
    runtimeMs: Long,
    originalLanguage: String? = null,
): List<Int> =
    sources.indices.sortedWith(
        compareBy<Int>(
            { if (sources[it].overBitrateCap(runtimeMs)) 0 else 1 },
            { if (sources[it].poorlySeeded) 0 else 1 },
            { sourceLanguageRank(sources[it], originalLanguage) },
            { resolutionRank(sources[it].quality) },
            { dynamicRangeRank(sources[it].dynamicRange) },
            { audioRank(sources[it].audio) },
        )
            .thenBy { if (sources[it].stream is StreamSource.DirectHttp) 1 else 0 }
            // A count the addon does not state is taken as just enough: it neither loses to every
            // stated count nor beats one that is known to be good.
            .thenBy { sources[it].seeders ?: MIN_SEEDERS }
            .thenBy { sizeRank(sources[it].sizeBytes, runtimeKnown = runtimeMs > 0L) }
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

/** Size over runtime in Mbit/s (a million bits a second), from bytes and milliseconds. Null when either is unknown. */
internal fun averageMbit(bytes: Long?, runtimeMs: Long): Double? = if (bytes == null || runtimeMs <= 0L) null else bytes * 8.0 / 1_000_000.0 / (runtimeMs / 1000.0)

/** A torrent the streaming server cannot deliver as fast as it plays. A direct source does not come through that server. */
fun SourceOption.overBitrateCap(runtimeMs: Long): Boolean =
    stream is StreamSource.RemoteTorrent && (averageMbit(sizeBytes, runtimeMs) ?: 0.0) > MAX_AVERAGE_MBIT

/** Without a runtime, above this many bytes (45 GB) a file is taken for a disc remux. */
const val OVERSIZE_BYTES = 45_000_000_000L

/**
 * Higher is better. Known sizes score 1000 and up, growing with size; unknown 500. Only when
 * the runtime is unknown, so that no bitrate tells, oversize files score below, shrinking with size.
 */
internal fun sizeRank(bytes: Long?, runtimeKnown: Boolean): Double = when {
    bytes == null -> 500.0
    runtimeKnown || bytes <= OVERSIZE_BYTES -> 1000.0 + bytes / 1e9
    else -> 400.0 - bytes / 1e9
}

private val SIZE_WITH_PREFIX = Regex("(\\d+(?:[.,]\\d+)?)\\s*([KMGT])(i?)B\\b", RegexOption.IGNORE_CASE)
private val SIZE_IN_BYTES = Regex("(\\d+)\\s*B\\b", RegexOption.IGNORE_CASE)

/**
 * The size a text states, in bytes, with the unit as it is written: KB, MB, GB
 * and TB count in thousands, KiB, MiB, GiB and TiB in 1024s. A plain count of
 * bytes ("123456 B") is taken only when no larger unit is written anywhere in
 * the text. Null when the text states no size.
 */
fun parseSizeBytes(text: String): Long? {
    val match = SIZE_WITH_PREFIX.find(text)
    if (match == null) return SIZE_IN_BYTES.find(text)?.groupValues?.get(1)?.toLongOrNull()
    val value = match.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
    val step = if (match.groupValues[3].isEmpty()) 1000.0 else 1024.0
    val power = "KMGT".indexOf(match.groupValues[2].uppercase()) + 1
    return Math.round(value * Math.pow(step, power.toDouble()))
}

/** A size as the source list shows it. A gigabyte is a thousand megabytes here, as on the sources' own pages. */
fun formatBytes(bytes: Long): String {
    val gb = bytes / 1_000_000_000.0
    return if (gb >= 1.0) "%.1f GB".format(java.util.Locale.US, gb) else "%d MB".format(java.util.Locale.US, bytes / 1_000_000)
}

/** The length the catalog gives what Play starts, in milliseconds: the episode's when it states one, else the title's. Zero when neither does. */
fun catalogRuntimeMs(title: Title?, episode: Episode?): Long = (episode?.runtimeMinutes ?: title?.runtimeMinutes ?: 0) * 60_000L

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

/**
 * Stable non-URL identity for a stream across addon refreshes where signed
 * HTTP URLs rotate and list order can shift.
 */
fun stableStreamKey(
    addonId: String,
    addonName: String,
    name: String?,
    description: String?,
    filename: String?,
    videoHash: String?,
    bingeGroup: String?,
    sizeBytes: Long?,
    infoHash: String? = null,
    fileIdx: Int? = null,
    subtitleSignature: String = "",
): String {
    val identity = listOf(
        addonId.trim(),
        addonName.trim(),
        name.orEmpty().trim(),
        description.orEmpty().trim(),
        filename.orEmpty().trim(),
        videoHash.orEmpty().trim(),
        bingeGroup.orEmpty().trim(),
        sizeBytes?.toString().orEmpty(),
        infoHash.orEmpty().lowercase(),
        fileIdx?.toString().orEmpty(),
        subtitleSignature.trim(),
    ).joinToString("\u0000")
    return MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8)).take(8).joinToString("") { "%02x".format(it) }
}

private fun sameStreamKind(a: StreamSource?, b: StreamSource?): Boolean = when {
    a is StreamSource.DirectHttp && b is StreamSource.DirectHttp -> true
    a is StreamSource.RemoteTorrent && b is StreamSource.RemoteTorrent -> true
    else -> a == null && b == null
}

/** True when [other] has the same non-URL stable identity as this option. */
fun SourceOption.sameStableIdentityAs(other: SourceOption): Boolean =
    if (refreshKey != null || other.refreshKey != null) {
        refreshKey != null && refreshKey == other.refreshKey
    } else {
        sameStreamKind(stream, other.stream) &&
            addonName == other.addonName &&
            bingeGroup == other.bingeGroup &&
            quality == other.quality &&
            dynamicRange == other.dynamicRange &&
            audio == other.audio &&
            sizeBytes == other.sizeBytes &&
            decodesToPcm == other.decodesToPcm
    }

/** 0-based position of [index] among entries in [sources] sharing its stable identity. */
fun stableIdentityOccurrence(sources: List<SourceOption>, index: Int): Int {
    val target = sources.getOrNull(index) ?: return 0
    return (0 until index).count { sources[it].sameStableIdentityAs(target) }
}

/**
 * Finds the counterpart of [wanted] in [fresh]:
 * 1. Exact stream match (same URL/headers or torrent fingerprint) if still present.
 * 2. Stable non-URL identity match, preferring [preferredOccurrence] among equal keys.
 * 3. Normal source ranking when the original source is gone.
 */
fun matchRefreshedSourceIndex(
    wanted: SourceOption,
    fresh: List<SourceOption>,
    runtimeMs: Long,
    preferredOccurrence: Int = 0,
    originalLanguage: String? = null,
): Int {
    if (fresh.isEmpty()) return -1
    val exactStream = wanted.stream?.let(::sourceFingerprint)
    if (exactStream != null) {
        val exactMatches = fresh.indices.filter { fresh[it].stream?.let(::sourceFingerprint) == exactStream }
        if (exactMatches.isNotEmpty()) {
            val sameIdentityExact = exactMatches.filter { fresh[it].sameStableIdentityAs(wanted) }
            val pool = sameIdentityExact.ifEmpty { exactMatches }
            return pool.getOrElse(preferredOccurrence) { pool.first() }
        }
    }
    val stableMatches = fresh.indices.filter { fresh[it].sameStableIdentityAs(wanted) }
    if (stableMatches.isNotEmpty()) {
        return stableMatches.getOrElse(preferredOccurrence) { stableMatches.first() }
    }
    return defaultSourceIndex(fresh, runtimeMs, originalLanguage)
}

/** A viewer's manual choice: the exact stream, and the group that finds its like in another episode. */
data class SourcePick(val exact: String?, val group: String)

val SourceOption.pick: SourcePick get() = SourcePick(stream?.let(::sourceFingerprint), pickKey)

/**
 * The source to start with: the very stream the viewer chose when it is still
 * offered, else one of the same group (the next episode's), else the default
 * for a video [runtimeMs] long (zero when unknown).
 */
fun chooseSource(
    sources: List<SourceOption>,
    remembered: SourcePick?,
    runtimeMs: Long,
    originalLanguage: String? = null,
): Int {
    if (remembered != null) {
        val same = if (remembered.exact == null) -1 else sources.indexOfFirst { it.stream?.let(::sourceFingerprint) == remembered.exact }
        if (same >= 0) return same
        val alike = sources.indexOfFirst { it.pickKey == remembered.group }
        if (alike >= 0) return alike
    }
    return defaultSourceIndex(sources, runtimeMs, originalLanguage)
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
