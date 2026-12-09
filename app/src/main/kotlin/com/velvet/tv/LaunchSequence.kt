package com.velvet.tv

/**
 * Orders playback opens from launch intents. Every open takes a new generation; a relaunch that
 * first has to look up the Room resume record starts playback only if no newer open (an explicit
 * stream intent or another relaunch) happened while the lookup was suspended. A newer open wins.
 */
class LaunchSequence {
    private var generation = 0L

    @Synchronized
    private fun next(): Long = ++generation

    @Synchronized
    private fun isCurrent(token: Long): Boolean = token == generation

    /** An explicit open: starts now and makes every pending relaunch lookup stale. */
    fun startNow(start: () -> Unit) {
        next()
        start()
    }

    /** A relaunch: [lookup] the saved state, then [start] with it unless a newer open won meanwhile. */
    suspend fun <T : Any> resumeThenStart(lookup: suspend () -> T?, start: (T) -> Unit, none: () -> Unit = {}): Boolean {
        val token = next()
        val saved = lookup()
        if (!isCurrent(token)) return false
        if (saved == null) {
            none()
            return false
        }
        start(saved)
        return true
    }
}
