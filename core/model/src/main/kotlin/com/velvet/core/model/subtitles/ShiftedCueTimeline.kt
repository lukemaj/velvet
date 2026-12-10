package com.velvet.core.model.subtitles

/**
 * Sorted microsecond timeline for merge-mode text cues (SRT, WebVTT, SSA/ASS) supporting live
 * time-shifting (`p - offset`). Replace-mode tracks (tx3g, PGS, VobSub, DVB) are not stored here.
 */
class ShiftedCueTimeline<T> {
    class Entry<T> internal constructor(val startUs: Long, val endUs: Long, val cues: List<T>)

    private val entries = ArrayList<Entry<T>>()
    private val long = ArrayList<Entry<T>>()
    private var maxEndUs = Long.MIN_VALUE
    private var maxEndStale = false

    internal var maxEndRecomputes = 0
        private set

    val size: Int get() = entries.size
    val startsUs: List<Long> get() = entries.map { it.startUs }

    fun add(startUs: Long, durationUs: Long, cues: List<T>): Entry<T>? {
        val endUs = startUs + durationUs
        var index = firstStartingAtOrAfter(startUs)
        while (index < entries.size && entries[index].startUs == startUs) {
            val held = entries[index]
            if (held.endUs == endUs && held.cues == cues) return null
            index++
        }
        val entry = Entry(startUs, endUs, cues)
        entries.add(index, entry)
        if (durationUs > WINDOW_US) long += entry
        if (!maxEndStale && endUs > maxEndUs) maxEndUs = endUs
        return entry
    }

    fun activeAt(positionUs: Long, offsetUs: Long): List<Entry<T>> {
        val t = positionUs - offsetUs
        val active = ArrayList<Entry<T>>()
        var i = firstStartingAtOrAfter(t - WINDOW_US)
        while (i < entries.size && entries[i].startUs <= t) {
            val entry = entries[i]
            if (t < entry.endUs && entry.endUs - entry.startUs <= WINDOW_US) active += entry
            i++
        }
        for (entry in long) if (entry.startUs <= t && t < entry.endUs) active += entry
        if (active.size > 1) active.sortWith(compareBy<Entry<T>> { it.startUs }.thenByDescending { it.endUs - it.startUs })
        return active
    }

    fun hasCuesAfter(positionUs: Long, offsetUs: Long): Boolean {
        if (maxEndStale) {
            maxEndUs = entries.maxOfOrNull { it.endUs } ?: Long.MIN_VALUE
            maxEndStale = false
            maxEndRecomputes++
        }
        return maxEndUs > positionUs - offsetUs
    }

    fun endedBy(positionUs: Long, offsetUs: Long): List<Entry<T>> =
        entries.filter { it.endUs <= positionUs - offsetUs }.sortedBy { it.endUs }

    fun startingAfter(timeUs: Long): List<Entry<T>> =
        entries.subList(firstStartingAtOrAfter(timeUs + 1), entries.size).asReversed().toList()

    fun remove(entry: Entry<T>): Boolean {
        var i = firstStartingAtOrAfter(entry.startUs)
        while (i < entries.size && entries[i].startUs == entry.startUs) {
            if (entries[i] === entry) {
                entries.removeAt(i)
                if (entry.endUs - entry.startUs > WINDOW_US) long.remove(entry)
                if (entry.endUs == maxEndUs) maxEndStale = true
                return true
            }
            i++
        }
        return false
    }

    fun clear() {
        entries.clear()
        long.clear()
        maxEndUs = Long.MIN_VALUE
        maxEndStale = false
    }

    private fun firstStartingAtOrAfter(timeUs: Long): Int {
        var low = 0
        var high = entries.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (entries[mid].startUs < timeUs) low = mid + 1 else high = mid
        }
        return low
    }

    private companion object {
        const val WINDOW_US = 30_000_000L
    }
}
