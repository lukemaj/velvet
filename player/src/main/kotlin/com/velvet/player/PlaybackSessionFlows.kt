package com.velvet.player

/**
 * One token per playback session. `start()` begins a new session and `onStop()`/`release()`
 * end it; asynchronous work checks its token after every suspension point and gives up when
 * a newer session (or a stop) has taken over, so an old request can never drive the player.
 */
internal class PlaybackSessionGuard {
    private var token: Long = 0L

    @Synchronized
    fun begin(): Long = ++token

    @Synchronized
    fun end() {
        token++
    }

    @Synchronized
    fun current(): Long = token

    @Synchronized
    fun isCurrent(sessionToken: Long): Boolean = sessionToken == token
}

/** Startup: resume lookup, then URL resolution, then player build; each step re-checks the session. */
internal class StartFlow<R>(
    private val guard: PlaybackSessionGuard,
    private val lookupResume: suspend () -> R?,
    private val resolveUrl: suspend (R?) -> String,
    private val build: (url: String, resume: R?) -> Unit,
) {
    /** Returns true when this session built a player. */
    suspend fun run(sessionToken: Long): Boolean {
        val resume = lookupResume()
        if (!guard.isCurrent(sessionToken)) return false
        val url = resolveUrl(resume)
        if (!guard.isCurrent(sessionToken)) return false
        build(url, resume)
        return true
    }
}

/** Expired-URL (404/410) recovery: re-resolve, persist, then re-prepare; each step re-checks the session. */
internal class ExpiredUrlRecoveryFlow(
    private val guard: PlaybackSessionGuard,
    private val savedPosition: suspend () -> Long,
    private val resolveUrl: suspend () -> String,
    private val persist: suspend (url: String, positionMs: Long) -> Unit,
    /** Returns false when the player it was meant for has been replaced. */
    private val apply: (url: String, positionMs: Long) -> Boolean,
) {
    /** Returns true when the recovered stream was applied to this session's player. */
    suspend fun run(sessionToken: Long): Boolean {
        val position = savedPosition()
        if (!guard.isCurrent(sessionToken)) return false
        val url = resolveUrl()
        if (!guard.isCurrent(sessionToken)) return false
        persist(url, position)
        if (!guard.isCurrent(sessionToken)) return false
        return apply(url, position)
    }
}
