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
        /**
         * The implicit end: the start of the sample read right after this one in the same
         * contiguous read run (see [startNewRun]). Stored when that sample is read, so removing
         * it later (eviction, or a seek dropping open entries) never changes this end, and a cue
         * cached in another run never becomes it.
         */
        internal var nextReadStartUs: Long? = null
    }

    private val entries = ArrayList<Entry<T>>()
    private var lastReadInRun: Entry<T>? = null

    /**
     * Starts a new contiguous read run (call at every seek or position reset). An implicit end
     * (the next sample's start, in replace mode or for an entry without its own end) comes only
     * from the sample read next in the same run, never from one cached in another run.
     */
    fun startNewRun() {
        lastReadInRun = null
    }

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
        followsInRun(held ?: entry)
        if (held != null) return false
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
     * the playhead, wherever they are in the timeline, the one that ended longest ago first. A
     * long-running entry does not shield later ones that already ended. One sort per call; the
     * renderer calls it once per eviction pass, which frees a batch.
     */
    fun endedBy(positionUs: Long, offsetUs: Long): List<Entry<T>> {
        val t = positionUs - offsetUs
        return entries.indices
            .mapNotNull { i -> endOf(i)?.takeIf { it <= t }?.let { end -> end to entries[i] } }
            .sortedBy { it.first }
            .map { it.second }
    }

    /**
     * After a seek: removes the entries whose end is still unknown (the sample that ends them was
     * not read before the jump), so they cannot show at any position or offset afterwards, nor come
     * back on a seek back. One the source delivers again is added again and runs until its own end.
     * Returns the removed entries.
     */
    fun removeOpenEntries(): List<Entry<T>> {
        val open = entries.indices.filter { endOf(it) == null }.map { entries[it] }
        open.forEach { remove(it) }
        return open
    }

    /** Entries starting after [timeUs] (renderer time, no offset), latest first. */
    fun startingAfter(timeUs: Long): List<Entry<T>> = entries.filter { it.startUs > timeUs }.asReversed()

    /**
     * Removes [entry]. Ends are stored when read, so removing never brings an earlier cue back on
     * screen.
     */
    fun remove(entry: Entry<T>): Boolean {
        if (lastReadInRun === entry) lastReadInRun = null
        return entries.remove(entry)
    }

    /** [entry] was read now: it ends the one read before it in this run (the earliest end wins). */
    private fun followsInRun(entry: Entry<T>) {
        val previous = lastReadInRun
        if (previous != null && previous !== entry && previous.startUs < entry.startUs) {
            previous.nextReadStartUs = minOf(previous.nextReadStartUs ?: Long.MAX_VALUE, entry.startUs)
        }
        lastReadInRun = entry
    }

    fun clear() {
        entries.clear()
        lastReadInRun = null
    }

    private fun covers(index: Int, t: Long): Boolean {
        val entry = entries[index]
        if (entry.startUs > t) return false
        val end = endOf(index)
        return end == null || t < end
    }

    /**
     * An entry's end: its own, else (open-ended) the start of the next entry read in the same run,
     * else unknown.
     */
    private fun endOf(index: Int): Long? {
        val entry = entries[index]
        return when (mode) {
            Mode.REPLACE -> listOfNotNull(entry.endUs, entry.nextReadStartUs).minOrNull()
            Mode.MERGE -> entry.endUs ?: entry.nextReadStartUs
        }
    }
}
