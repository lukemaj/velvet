package com.velvet.feature.api

import com.velvet.core.model.StreamSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.security.MessageDigest

const val MIN_SEEDERS = 5
const val MAX_AVERAGE_MBIT = 60.0
const val OVERSIZE_BYTES = 45_000_000_000L

fun defaultSourceIndex(sources: List<SourceOption>, runtimeMs: Long, originalLanguage: String? = null): Int =
    rankedSourceIndices(sources, runtimeMs, originalLanguage).firstOrNull() ?: 0

fun rankedSourceIndices(sources: List<SourceOption>, runtimeMs: Long, originalLanguage: String? = null): List<Int> =
    sources.indices.sortedWith(
        compareBy<Int>(
            { sourceLanguageRank(sources[it], originalLanguage) },
            // A direct stream (a self-hosted library, say) plays before any torrent; torrents are the fallback.
            { if (sources[it].stream is StreamSource.DirectHttp) 1 else 0 },
            { if (sources[it].overBitrateCap(runtimeMs)) 0 else 1 },
            { if (sources[it].poorlySeeded) 0 else 1 },
            { resolutionRank(sources[it].quality) },
            { dynamicRangeRank(sources[it].dynamicRange) },
            { audioRank(sources[it].audio) },
        )
            .thenBy { sources[it].seeders ?: MIN_SEEDERS }
            .thenBy { sizeRank(sources[it].sizeBytes, runtimeKnown = runtimeMs > 0L) }
            .thenBy { -it }
            .reversed(),
    )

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
        else -> 30
    }
}

internal fun averageMbit(bytes: Long?, runtimeMs: Long): Double? =
    if (bytes == null || runtimeMs <= 0L) null else bytes * 8.0 / 1_000_000.0 / (runtimeMs / 1000.0)

fun SourceOption.overBitrateCap(runtimeMs: Long): Boolean =
    stream is StreamSource.RemoteTorrent && (averageMbit(sizeBytes, runtimeMs) ?: 0.0) > MAX_AVERAGE_MBIT

internal fun sizeRank(bytes: Long?, runtimeKnown: Boolean): Double = when {
    bytes == null -> 500.0
    runtimeKnown || bytes <= OVERSIZE_BYTES -> 1000.0 + bytes / 1e9
    else -> 400.0 - bytes / 1e9
}

private val SIZE_WITH_PREFIX = Regex("(\\d+(?:[.,]\\d+)?)\\s*([KMGT])(i?)B\\b", RegexOption.IGNORE_CASE)
private val SIZE_IN_BYTES = Regex("(\\d+)\\s*B\\b", RegexOption.IGNORE_CASE)

fun parseSizeBytes(text: String): Long? {
    val match = SIZE_WITH_PREFIX.find(text) ?: return SIZE_IN_BYTES.find(text)?.groupValues?.get(1)?.toLongOrNull()
    val value = match.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
    val step = if (match.groupValues[3].isEmpty()) 1000.0 else 1024.0
    val power = "KMGT".indexOf(match.groupValues[2].uppercase()) + 1
    return Math.round(value * Math.pow(step, power.toDouble()))
}

fun formatBytes(bytes: Long): String {
    val gb = bytes / 1_000_000_000.0
    return if (gb >= 1.0) "%.1f GB".format(java.util.Locale.US, gb) else "%d MB".format(java.util.Locale.US, bytes / 1_000_000)
}

fun catalogRuntimeMs(title: Title?, episode: Episode?): Long = (episode?.runtimeMinutes ?: title?.runtimeMinutes ?: 0) * 60_000L

val SourceOption.pickKey: String get() = bingeGroup ?: "$addonName|$quality|$dynamicRange|$audio"

fun shortSha256(identity: String): String =
    MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8)).take(8).joinToString("") { "%02x".format(it) }

fun sourceFingerprint(source: StreamSource): String = shortSha256(
    when (source) {
        is StreamSource.DirectHttp -> "http|${source.url}|" +
            source.requestHeaders.map { (name, value) -> "${name.trim().lowercase()}=${value.trim()}" }.sorted().joinToString("\n")
        is StreamSource.RemoteTorrent -> "torrent|${source.infoHash.lowercase()}|${source.fileIdx}|${source.seriesInfo?.season}|${source.seriesInfo?.episode}"
    },
)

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
): String = shortSha256(
    listOf(
        addonId.trim(), addonName.trim(), name.orEmpty().trim(), description.orEmpty().trim(), filename.orEmpty().trim(),
        videoHash.orEmpty().trim(), bingeGroup.orEmpty().trim(), sizeBytes?.toString().orEmpty(),
        infoHash.orEmpty().lowercase(), fileIdx?.toString().orEmpty(),
    ).joinToString("\u0000"),
)

private fun sameStreamKind(a: StreamSource?, b: StreamSource?): Boolean = when {
    a is StreamSource.DirectHttp && b is StreamSource.DirectHttp -> true
    a is StreamSource.RemoteTorrent && b is StreamSource.RemoteTorrent -> true
    else -> a == null && b == null
}

fun SourceOption.sameStableIdentityAs(other: SourceOption): Boolean =
    if (refreshKey != null || other.refreshKey != null) refreshKey != null && refreshKey == other.refreshKey
    else sameStreamKind(stream, other.stream) && addonName == other.addonName && bingeGroup == other.bingeGroup &&
        quality == other.quality && dynamicRange == other.dynamicRange && audio == other.audio &&
        sizeBytes == other.sizeBytes && decodesToPcm == other.decodesToPcm

fun matchRefreshedSourceIndex(
    wanted: SourceOption,
    fresh: List<SourceOption>,
    runtimeMs: Long,
    previous: List<SourceOption> = emptyList(),
    originalLanguage: String? = null,
): Int {
    if (fresh.isEmpty()) return -1
    val exactStream = wanted.stream?.let(::sourceFingerprint)
    val siblingStreams = if (previous.isEmpty()) emptySet() else previous.mapNotNullTo(HashSet(previous.size)) { it.stream?.let(::sourceFingerprint) }.apply {
        if (exactStream != null) remove(exactStream)
    }
    val candidates = if (siblingStreams.isEmpty()) fresh.indices.toList() else fresh.indices.filter { idx ->
        val fp = fresh[idx].stream?.let(::sourceFingerprint)
        fp == null || fp !in siblingStreams
    }
    if (exactStream != null) candidates.firstOrNull { fresh[it].stream?.let(::sourceFingerprint) == exactStream }?.let { return it }
    candidates.firstOrNull { fresh[it].sameStableIdentityAs(wanted) }?.let { return it }
    return defaultSourceIndex(fresh, runtimeMs, originalLanguage)
}

data class SourcePick(val exact: String?, val group: String)
val SourceOption.pick: SourcePick get() = SourcePick(stream?.let(::sourceFingerprint), pickKey)

fun chooseSource(sources: List<SourceOption>, remembered: SourcePick?, runtimeMs: Long, originalLanguage: String? = null): Int {
    if (remembered != null) {
        val same = if (remembered.exact == null) -1 else sources.indexOfFirst { it.stream?.let(::sourceFingerprint) == remembered.exact }
        if (same >= 0) return same
        val alike = sources.indexOfFirst { it.pickKey == remembered.group }
        if (alike >= 0) return alike
    }
    return defaultSourceIndex(sources, runtimeMs, originalLanguage)
}

interface SourcePicks {
    fun pickFor(titleId: String): SourcePick?
    fun remember(titleId: String, pick: SourcePick)
    val changes: StateFlow<Int>
}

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
