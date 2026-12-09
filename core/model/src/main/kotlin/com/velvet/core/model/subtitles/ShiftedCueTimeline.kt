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
    ) {
        /** Where the entry ended when the next one, which ended it, was removed. */
        internal var cutUs: Long? = null
    }

    private val entries = ArrayList<Entry<T>>()

    val size: Int get() = entries.size

    /** Start times of the entries held, in order. */
    val startsUs: List<Long> get() = entries.map { it.startUs }

    /**
     * Adds one sample. A sample already held (same span and cues, as a source delivers again after a
     * seek) is ignored, so the timeline can be kept across seeks. Returns whether it was added.
     */
    fun add(startUs: Long, durationUs: Long?, cues: List<T>): Boolean {
        val entry = Entry(startUs, durationUs?.let { startUs + it }, cues)
        val held = entries.firstOrNull { it.startUs == entry.startUs && it.endUs == entry.endUs && it.cues == cues }
        if (held != null) {
            // Delivered again (the source read past it after a seek): it runs on as read, not cut.
            held.cutUs = null
            return false
        }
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

    /**
     * The next time after [positionUs] (with [offsetUs] applied, in renderer time) at which the cues
     * on screen change: a later entry starts or a showing one ends. Null when nothing will change,
     * which is the end for a finished stream even if an open-ended entry is still on screen.
     */
    fun nextChangeAfter(positionUs: Long, offsetUs: Long): Long? {
        val t = positionUs - offsetUs
        var next: Long? = null
        for (i in entries.indices) {
            val start = entries[i].startUs
            val candidate = when {
                start > t -> start
                else -> endOf(i)?.takeIf { it > t }
            } ?: continue
            if (next == null || candidate < next) next = candidate
        }
        return next?.let { it + offsetUs }
    }

    /**
     * Entries that ended at or before [positionUs] with [offsetUs] applied, so off screen and behind
     * the playhead, wherever they are in the timeline, earliest first (one linear pass, no sort). A
     * long-running entry does not shield later ones that already ended.
     */
    fun endedBy(positionUs: Long, offsetUs: Long): List<Entry<T>> {
        val t = positionUs - offsetUs
        return entries.indices.filter { i -> endOf(i)?.let { it <= t } == true }.map { entries[it] }
    }

    /**
     * After a seek to [timeUs] (renderer time): entries whose end is still unknown (the next sample,
     * which ends them, was not read) end there, so a retained bitmap cue is not shown again across
     * the jump. An entry the source delivers again is restored.
     */
    fun endOpenEntriesAt(timeUs: Long) {
        for (i in entries.indices) {
            if (entries[i].startUs < timeUs && endOf(i) == null) entries[i].cutUs = timeUs
        }
    }

    /** Entries starting after [timeUs] (renderer time, no offset), latest first. */
    fun startingAfter(timeUs: Long): List<Entry<T>> = entries.filter { it.startUs > timeUs }.asReversed()

    /**
     * Removes [entry]. The entry before it keeps the end it had, even when [entry] was what ended
     * it, so removing never brings an earlier cue back on screen.
     */
    fun remove(entry: Entry<T>): Boolean {
        val index = entries.indexOf(entry)
        if (index < 0) return false
        if (index > 0) entries[index - 1].let { previous -> previous.cutUs = endOf(index - 1) }
        entries.removeAt(index)
        return true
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
        val end = when (mode) {
            Mode.REPLACE -> listOfNotNull(entry.endUs, nextStart).minOrNull()
            Mode.MERGE -> entry.endUs ?: nextStart
        }
        return listOfNotNull(end, entry.cutUs).minOrNull()
    }
}
