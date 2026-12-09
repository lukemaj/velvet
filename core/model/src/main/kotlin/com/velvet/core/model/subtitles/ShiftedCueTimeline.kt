package com.velvet.core.model.subtitles

/**
 * Text subtitle cues the player has read (SRT, WebVTT, SSA/ASS: cues that overlap freely and each
 * carry their own end), kept so they can be shown shifted in time. A positive offset shows each cue
 * later, a negative one earlier: at playback position `p` the cues on screen are the ones active at
 * `p - offset`. The offset is passed on every query, so a change applies at once to the cue on
 * screen and to every later one.
 *
 * Replace-mode subtitles (tx3g, PGS, VobSub, DVB), whose cues end when the next one starts, are not
 * kept here and cannot be shifted (decision D-e on Issue #7).
 *
 * Times are in microseconds of one timeline (the renderer's). [T] is the cue payload; the timeline
 * never looks inside it. Entries are kept in start order and found by binary search, so a lookup
 * costs the cues near the time asked for, not the whole history.
 */
class ShiftedCueTimeline<T> {

    /** One read sample. Identity matters: the renderer re-outputs only when the set of entries changes. */
    class Entry<T> internal constructor(val startUs: Long, val endUs: Long, val cues: List<T>)

    private val entries = ArrayList<Entry<T>>()

    /** Entries lasting longer than [WINDOW_US]: few (signs, songs), checked one by one. */
    private val long = ArrayList<Entry<T>>()

    /** The latest end held, to tell without a scan whether anything is still to come. */
    private var maxEndUs = Long.MIN_VALUE

    /** Set when the entry with the latest end was removed; recomputed once, on the next query. */
    private var maxEndStale = false

    /** Full scans made to recompute the latest end (one per query after removals, at most). */
    internal var maxEndRecomputes = 0
        private set

    val size: Int get() = entries.size

    /** Start times of the entries held, in order. */
    val startsUs: List<Long> get() = entries.map { it.startUs }

    /**
     * Adds one sample lasting [durationUs]. A sample already held (same span and cues, as a source
     * delivers again after a seek) is ignored, so the timeline can be kept across seeks. Returns
     * the entry added, or null when it was already held.
     */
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

    /** Entries on screen at [positionUs] with [offsetUs] applied, in stock Media3's display order. */
    fun activeAt(positionUs: Long, offsetUs: Long): List<Entry<T>> {
        val t = positionUs - offsetUs
        val active = ArrayList<Entry<T>>()
        // A cue on screen at t started within WINDOW_US before it, or is one of the few long ones.
        var i = firstStartingAtOrAfter(t - WINDOW_US)
        while (i < entries.size && entries[i].startUs <= t) {
            val entry = entries[i]
            if (t < entry.endUs && entry.endUs - entry.startUs <= WINDOW_US) active += entry
            i++
        }
        for (entry in long) if (entry.startUs <= t && t < entry.endUs) active += entry
        // Stock Media3's order (MergingCuesResolver): earlier start first, then the longer cue,
        // then the order read.
        if (active.size > 1) active.sortWith(compareBy<Entry<T>> { it.startUs }.thenByDescending { it.endUs - it.startUs })
        return active
    }

    /** Whether any cue held is still on screen or still to come at [positionUs] with [offsetUs]. */
    fun hasCuesAfter(positionUs: Long, offsetUs: Long): Boolean {
        if (maxEndStale) {
            maxEndUs = entries.maxOfOrNull { it.endUs } ?: Long.MIN_VALUE
            maxEndStale = false
            maxEndRecomputes++
        }
        return maxEndUs > positionUs - offsetUs
    }

    /**
     * Entries that ended at or before [positionUs] with [offsetUs] applied, so off screen and behind
     * the playhead, the one that ended longest ago first. A long-running entry does not shield later
     * ones that already ended. One sort per call; the renderer calls it once per eviction pass,
     * which frees a batch.
     */
    fun endedBy(positionUs: Long, offsetUs: Long): List<Entry<T>> {
        val t = positionUs - offsetUs
        return entries.filter { it.endUs <= t }.sortedBy { it.endUs }
    }

    /** Entries starting after [timeUs] (renderer time, no offset), latest first. */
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

    /** Index of the first entry starting at or after [timeUs] (binary search). */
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
        /** Cues shorter than this are found by start time near the time asked for. */
        const val WINDOW_US = 30_000_000L
    }
}
