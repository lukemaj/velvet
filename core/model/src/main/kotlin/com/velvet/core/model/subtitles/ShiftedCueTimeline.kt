package com.velvet.core.model.subtitles

/**
 * Subtitle cues the player has read, kept so they can be shown shifted in time. A positive offset
 * shows each cue later, a negative one earlier: at playback position `p` the cues on screen are the
 * ones active at `p - offset`. The offset is passed on every query, so a change applies at once to
 * the cue on screen and to every later one.
 *
 * Times are in microseconds of one timeline (the renderer's). [T] is the cue payload; the
 * timeline never looks inside it.
 */
class ShiftedCueTimeline<T>(var mode: Mode = Mode.MERGE) {

    enum class Mode {
        /** Cues overlap freely (SRT, SSA/ASS, WebVTT): every entry whose span covers the time shows. */
        MERGE,

        /** Each entry replaces the one before (tx3g, PGS): only the latest entry that started shows. */
        REPLACE,
    }

    /** One read sample. Identity matters: the renderer re-outputs only when the set of entries changes. */
    class Entry<T> internal constructor(
        val startUs: Long,
        /** Null when the source gave no end: the entry lasts until the next one starts. */
        val endUs: Long?,
        val cues: List<T>,
    )

    private val entries = ArrayList<Entry<T>>()

    val size: Int get() = entries.size

    /**
     * Adds one sample. A sample already held (same span and cues, as a source delivers again after a
     * seek) is ignored, so the timeline can be kept across seeks. Returns whether it was added.
     */
    fun add(startUs: Long, durationUs: Long?, cues: List<T>): Boolean {
        val entry = Entry(startUs, durationUs?.let { startUs + it }, cues)
        if (entries.any { it.startUs == entry.startUs && it.endUs == entry.endUs && it.cues == cues }) return false
        // Samples arrive in start order; keep that order if one arrives late.
        var index = entries.size
        while (index > 0 && entries[index - 1].startUs > startUs) index--
        entries.add(index, entry)
        return true
    }

    /** Entries on screen at [positionUs] with [offsetUs] applied, in start order. */
    fun activeAt(positionUs: Long, offsetUs: Long): List<Entry<T>> {
        val t = positionUs - offsetUs
        return when (mode) {
            Mode.MERGE -> entries.indices.filter { i -> covers(i, t) }.map { entries[it] }
            Mode.REPLACE -> {
                val last = entries.indexOfLast { it.startUs <= t }
                if (last >= 0 && covers(last, t)) listOf(entries[last]) else emptyList()
            }
        }
    }

    /** Whether anything is left to show at or after [positionUs] with [offsetUs] applied. */
    fun hasCuesAtOrAfter(positionUs: Long, offsetUs: Long): Boolean {
        val t = positionUs - offsetUs
        return entries.indices.any { i -> entries[i].startUs >= t || covers(i, t) }
    }

    /**
     * Drops entries that ended more than [retainUs] before the shifted position. What is kept is
     * what a later offset change by up to [retainUs] can bring back on screen.
     */
    fun discardEndedBefore(positionUs: Long, offsetUs: Long, retainUs: Long) {
        val cutoff = positionUs - offsetUs - retainUs
        val keepFrom = when (mode) {
            // A replacing entry ends when the next one starts, so only drop entries before the one
            // that was showing at the cutoff.
            Mode.REPLACE -> entries.indexOfLast { it.startUs <= cutoff }.coerceAtLeast(0)
            Mode.MERGE -> 0
        }
        val ended = entries.indices
            .filter { i -> i < keepFrom || endOf(i)?.let { it <= cutoff } == true }
            .map { entries[it] }
            .toSet()
        entries.removeAll(ended)
    }

    fun clear() = entries.clear()

    private fun covers(index: Int, t: Long): Boolean {
        val entry = entries[index]
        if (entry.startUs > t) return false
        val end = endOf(index)
        return end == null || t < end
    }

    /** An entry's end: its own, else (open-ended) the next entry's start, else unknown. */
    private fun endOf(index: Int): Long? {
        val entry = entries[index]
        val nextStart = entries.getOrNull(index + 1)?.startUs
        return when (mode) {
            Mode.REPLACE -> listOfNotNull(entry.endUs, nextStart).minOrNull()
            Mode.MERGE -> entry.endUs ?: nextStart
        }
    }
}
